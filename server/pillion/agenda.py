"""Calendar context: what the rider has on around now, and whether they seem
to be heading to it.

Events come from two places and are merged:
  * the phone's own calendars (Google, Outlook, shared ... whatever syncs to
    the phone), sent with each message
  * private calendar links (ICS) set up per rider on the web page

For upcoming events with a place, we work out distance, whether the rider is
riding towards it, and the time by road, so the AI can guess "on my way to the
dentist" (as a guess, never a fact).
"""
from __future__ import annotations

import asyncio
import logging
import re
import sqlite3
import time
from datetime import date, datetime, timedelta, timezone

import httpx
import icalendar
import recurring_ical_events

from . import config, ride

log = logging.getLogger("pillion.agenda")

FEED_TTL = 600  # seconds a downloaded calendar is reused
_feeds: dict[str, tuple[float, icalendar.Calendar | None]] = {}

ONLINE = re.compile(r"https?://|teams|zoom|meet\.google|webex|skype|online|virtual|phone call|\bcall\b", re.I)


# ---------------------------------------------------------------- ICS feeds

async def _feed(url: str) -> icalendar.Calendar | None:
    url = re.sub(r"^webcals?://", "https://", url.strip())
    at, cal = _feeds.get(url, (0.0, None))
    if time.time() - at < FEED_TTL:
        return cal
    try:
        async with httpx.AsyncClient(timeout=6, follow_redirects=True) as c:
            r = await c.get(url)
            r.raise_for_status()
        cal = icalendar.Calendar.from_ical(r.content)
    except Exception as e:
        log.warning("calendar feed failed (%s…): %r", url[:40], e)
        cal = cal  # keep the last good copy if there is one
    _feeds[url] = (time.time(), cal)
    return cal


def _as_dt(v, tz) -> tuple[datetime, bool]:
    """ICS start/end -> (aware datetime, all_day)."""
    if isinstance(v, datetime):
        return (v if v.tzinfo else v.replace(tzinfo=tz)).astimezone(tz), False
    if isinstance(v, date):
        return datetime(v.year, v.month, v.day, tzinfo=tz), True
    raise ValueError(v)


async def _feed_events(feed: dict, start: datetime, end: datetime, tz) -> list[dict]:
    cal = await _feed(feed.get("ics_url") or "")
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


# ---------------------------------------------------------------- places

def _geo_db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(config.DATA_DIR / "history.db")
    c.execute("CREATE TABLE IF NOT EXISTS geocode (q TEXT PRIMARY KEY, lat REAL, lon REAL, ts INTEGER)")
    return c


async def _geocode(cfg: dict, q: str) -> tuple[float, float] | None:
    """Event location text -> coordinates. Cached for good (misses for a day)."""
    q = " ".join(q.split())[:200]
    with _geo_db() as c:
        row = c.execute("SELECT lat, lon, ts FROM geocode WHERE q=?", (q,)).fetchone()
    if row and (row[0] is not None or time.time() - row[2] < 86400):
        return (row[0], row[1]) if row[0] is not None else None
    how = cfg["calendar"].get("geocoder", "osm")
    found = None
    try:
        async with httpx.AsyncClient(timeout=5) as c:
            if how == "google" and cfg["eta"].get("google_key"):
                r = await c.get("https://maps.googleapis.com/maps/api/geocode/json",
                                params={"address": q, "key": cfg["eta"]["google_key"]})
                res = r.json().get("results") or []
                if res:
                    g = res[0]["geometry"]["location"]
                    found = (g["lat"], g["lng"])
            elif how == "osm":
                # Nominatim's rules: identify the client, at most one request a second.
                r = await c.get("https://nominatim.openstreetmap.org/search", params={"q": q, "format": "json", "limit": 1},
                                headers={"User-Agent": "Pillion/0.4 (self-hosted rider assistant)"})
                res = r.json()
                if res:
                    found = (float(res[0]["lat"]), float(res[0]["lon"]))
            else:
                return None
    except Exception as e:
        log.warning("geocode failed for %r: %r", q[:40], e)
        return None  # don't cache network trouble
    with _geo_db() as c:
        c.execute("INSERT OR REPLACE INTO geocode VALUES (?,?,?,?)",
                  (q, found[0] if found else None, found[1] if found else None, int(time.time())))
    return found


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
    """Events around now, as the AI should see them (best first)."""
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
    for got in await asyncio.gather(*(_feed_events(f, start, end, tz) for f in feeds)):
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

    # Where are the next few in-person events, and is the rider heading there?
    lat = lon = None
    if loc and loc.get("lat") is not None:
        lat, lon = float(loc["lat"]), float(loc["lon"])
    moving = bool(loc and (loc.get("speed_mps") or 0) * 3.6 > 8)
    routed = 0

    async def where(e: dict) -> dict:
        nonlocal routed
        info: dict = {}
        if not e["location"]:
            return info
        if ONLINE.search(e["location"]):
            info["online_meeting"] = True
            return info
        if lat is None or e["all_day"] or e["end"] <= now:
            return info
        spot = await _geocode(cfg, e["location"])
        if not spot:
            return info
        dist = ride._haversine_km(lat, lon, *spot)
        info["km_away"] = round(dist, 1)
        if dist < 0.3:
            info["rider_is_there"] = True
            return info
        if moving and loc.get("bearing") is not None:
            diff = abs((ride._bearing(lat, lon, *spot) - float(loc["bearing"]) + 180) % 360 - 180)
            info["rider_heading_that_way"] = diff < 45
        if now < e["start"] < now + timedelta(hours=4) and routed < 2 and dist < 400:
            routed += 1
            mins = await ride._route_minutes(cfg, lat, lon, *spot)
            if mins is not None:
                arrive = now + timedelta(minutes=mins)
                info["minutes_by_road"] = round(mins)
                info["would_arrive"] = arrive.strftime("%H:%M")
                late = (arrive - e["start"]).total_seconds() / 60
                info["would_be_late_by_min" if late > 2 else "would_be_early_by_min"] = abs(round(late))
        return info

    places = []
    for e in keep:  # in order, so the route lookups go to the soonest events
        places.append(await where(e))

    out = []
    for e, p in zip(keep, places):
        item = {"when": _when(e, now), "calendar": e["calendar"]}
        if e["private"]:
            item["title"] = "Private appointment (don't share details)"
        else:
            item["title"] = e["title"][:120]
            if e["location"]:
                item["location"] = e["location"][:120]
        item.update(p)
        out.append(item)
    return out


async def preview(cfg: dict, prof: dict) -> list[dict]:
    """For the web page: what the linked calendars show right now (no GPS)."""
    tz = ride.zone(cfg)
    return await context(cfg, prof, None, None, tz)


async def prefetch(cfg: dict) -> None:
    """Download every rider's calendar links ahead of the first message."""
    urls = {f["ics_url"] for p in cfg["profiles"] for f in (p.get("calendar") or {}).get("feeds", [])
            if f.get("on", True) and f.get("ics_url")}
    await asyncio.gather(*(_feed(u) for u in urls))
