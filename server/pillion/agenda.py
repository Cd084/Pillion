"""Calendar context: what the rider has on around now, and whether they seem
to be heading to it. Also: where the people in this chat live, if the rider
entered their address.

Events come from two places and are merged:
  * the phone's own calendars (Google, Outlook, shared ... whatever syncs to
    the phone), sent with each message
  * private calendar links (ICS) the rider adds on their settings page

For upcoming events with a place, we work out distance, whether the rider is
riding towards it, and the time by road, so the AI can guess "on my way to the
dentist" (as a guess, never a fact).
"""
from __future__ import annotations

import asyncio
import logging
import re
import time
from datetime import date, datetime, timedelta, timezone

import icalendar
import recurring_ical_events

from . import config, netguard, places

log = logging.getLogger("pillion.agenda")

FEED_TTL = 600  # seconds a downloaded calendar is reused
# Keyed by (link, may-use-LAN) so a copy fetched for a trusted rider is never
# handed to one who isn't.
_feeds: dict[tuple[str, bool], tuple[float, icalendar.Calendar | None]] = {}

ONLINE = re.compile(r"https?://|teams|zoom|meet\.google|webex|skype|online|virtual|phone call|\bcall\b", re.I)


# ---------------------------------------------------------------- ICS feeds

async def _feed(url: str, allow_lan: bool) -> icalendar.Calendar | None:
    url = re.sub(r"^webcals?://", "https://", url.strip())
    at, cal = _feeds.get((url, allow_lan), (0.0, None))
    if time.time() - at < FEED_TTL:
        return cal
    try:
        async with netguard.client(allow_lan, timeout=6, follow_redirects=True) as c:
            r = await c.get(url)
            r.raise_for_status()
        if len(r.content) > 5_000_000:
            raise ValueError("calendar too big")
        cal = icalendar.Calendar.from_ical(r.content)
    except Exception as e:
        log.warning("calendar feed failed (%s…): %r", url[:40], e)  # keep the last good copy, if any
    _feeds[(url, allow_lan)] = (time.time(), cal)
    return cal


def _as_dt(v, tz) -> tuple[datetime, bool]:
    """ICS start/end -> (aware datetime, all_day)."""
    if isinstance(v, datetime):
        return (v if v.tzinfo else v.replace(tzinfo=tz)).astimezone(tz), False
    if isinstance(v, date):
        return datetime(v.year, v.month, v.day, tzinfo=tz), True
    raise ValueError(v)


async def _feed_events(feed: dict, allow_lan: bool, start: datetime, end: datetime, tz) -> list[dict]:
    cal = await _feed(feed.get("ics_url") or "", allow_lan)
    if cal is None:
        return []
    out = []
    try:
        for e in recurring_ical_events.of(cal).between(start, end):
            if str(e.get("STATUS", "")).upper() == "CANCELLED":
                continue
            s, all_day = _as_dt(e.get("DTSTART").dt, tz)
            en = _as_dt(e.get("DTEND").dt, tz)[0] if e.get("DTEND") else s + (timedelta(days=1) if all_day else timedelta(hours=1))
            private = str(e.get("CLASS", "")).upper() in ("PRIVATE", "CONFIDENTIAL")
            out.append({"title": str(e.get("SUMMARY", "") or "(no title)"), "start": s, "end": en, "all_day": all_day,
                        "location": str(e.get("LOCATION", "") or ""), "calendar": feed.get("name") or "Calendar",
                        "private": private})
    except Exception as e:
        log.warning("could not read calendar %s: %r", feed.get("name"), e)
    return out


# ---------------------------------------------------------------- the summary for the AI

def _when(e: dict, now: datetime) -> str:
    s, en = e["start"], e["end"]
    if e["all_day"]:
        days = (s.date() - now.date()).days
        return "all day today" if days <= 0 else ("all day tomorrow" if days == 1 else f"all day {s:%A}")
    span = f"{s:%H:%M}-{en:%H:%M}"
    if en <= now:
        return f"ended {_mins(now - en)} ago ({span})"
    if s <= now:
        return f"happening now, until {en:%H:%M} ({span})"
    return f"starts in {_mins(s - now)} ({span}{'' if s.date() == now.date() else ', ' + s.strftime('%A')})"


def _mins(d: timedelta) -> str:
    m = round(d.total_seconds() / 60)
    return f"{m} min" if m < 90 else f"{m / 60:.1f} h".replace(".0 h", " h")


async def context(cfg: dict, prof: dict, phone_events: list[dict] | None, loc: dict | None, tz) -> list[dict]:
    """Events around now, as the AI should see them (soonest first)."""
    cal = prof.get("calendar") or {}
    if not cal.get("on", True):
        return []
    now = datetime.now(tz)
    start = now - timedelta(hours=float(cal.get("hours_before", 3)))
    end = now + timedelta(hours=float(cal.get("hours_after", 10)))

    events: list[dict] = []
    if cal.get("phone", True):
        for p in phone_events or []:
            try:
                s = datetime.fromtimestamp(p["start"] / 1000, timezone.utc)
                en = datetime.fromtimestamp(p["end"] / 1000, timezone.utc)
                all_day = bool(p.get("all_day"))
                if all_day:  # stored as UTC midnight: keep the date
                    s = datetime(s.year, s.month, s.day, tzinfo=tz)
                    en = datetime(en.year, en.month, en.day, tzinfo=tz)
                events.append({"title": p.get("title") or "(no title)", "start": s.astimezone(tz), "end": en.astimezone(tz),
                               "all_day": all_day, "location": p.get("location") or "",
                               "calendar": p.get("calendar") or "Phone", "private": bool(p.get("private"))})
            except Exception:
                continue
    feeds = [f for f in cal.get("feeds", []) if f.get("on", True) and f.get("ics_url")]
    allow_lan = prof["admin"]["allow_lan"]
    for got in await asyncio.gather(*(_feed_events(f, allow_lan, start, end, tz) for f in feeds)):
        events.extend(got)

    # In the window, no duplicates (the same meeting is often in two calendars).
    seen, keep = set(), []
    for e in sorted(events, key=lambda e: (e["start"], e["all_day"])):
        k = (e["title"].strip().lower(), e["start"].replace(second=0, microsecond=0))
        if e["end"] < start or e["start"] > end or k in seen:
            continue
        seen.add(k)
        keep.append(e)
    keep = keep[:12]

    routed = 0
    out = []
    for e in keep:  # in order, so the road-time lookups go to the soonest events
        place: dict = {}
        if e["location"] and ONLINE.search(e["location"]):
            place["online_meeting"] = True
        elif e["location"] and loc and not e["all_day"] and e["end"] > now:
            spot = await places.geocode(cfg, e["location"])
            if spot:
                soon = now < e["start"] < now + timedelta(hours=4) and routed < 2
                place = await places.info(cfg, spot, loc, now, starts=e["start"], route=soon)
                routed += "minutes_by_road" in place
        item = {"when": _when(e, now), "calendar": e["calendar"]}
        if e["private"]:
            item["title"] = "Private appointment (don't share details)"
        else:
            item["title"] = e["title"][:120]
            if e["location"]:
                item["location"] = e["location"][:120]
        item.update(place)
        out.append(item)
    return out


async def people(cfg: dict, prof: dict, sender: str, conversation: str, loc: dict | None, tz) -> list[dict]:
    """The rider's notes on the people in this chat, with where they live
    relative to the rider ("on my way to you")."""
    hay = f"{sender} {conversation}".lower()
    now = datetime.now(tz)
    out = []
    for c in prof["persona"].get("contacts", []):
        if c.get("blocked") or not c.get("match") or c["match"].lower() not in hay:
            continue
        item = {k: v for k, v in (("name", c["match"]), ("relationship", c.get("relationship", "")),
                                  ("tone", c.get("tone", "")), ("notes", c.get("notes", ""))) if v}
        if c.get("address"):
            spot = await places.geocode(cfg, c["address"])
            if spot:
                item["their_place"] = await places.info(cfg, spot, loc, now) or {"known": True}
        out.append(item)
    return out


async def preview(cfg: dict, prof: dict, tz) -> list[dict]:
    """For the settings page: what the calendar links show right now (no GPS)."""
    return await context(cfg, prof, None, None, tz)


async def prefetch(cfg: dict, prof: dict) -> None:
    """Download the rider's calendar links ahead of the first message."""
    feeds = [f for f in (prof.get("calendar") or {}).get("feeds", []) if f.get("on", True) and f.get("ics_url")]
    await asyncio.gather(*(_feed(f["ics_url"], prof["admin"]["allow_lan"]) for f in feeds))
