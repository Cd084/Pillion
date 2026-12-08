"""Work out what we know about the ride from the phone's GPS fix."""
from __future__ import annotations

import hashlib
import logging
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from . import ha, places

log = logging.getLogger("pillion.ride")

# Home Assistant zones, refreshed every 10 minutes. Keyed by address, token and
# LAN permission, so one rider can never be served another rider's zones.
_zone_cache: dict[str, tuple[float, list[dict]]] = {}


def _zkey(prof: dict) -> str:
    h = prof["ha"]
    raw = f'{h.get("url")}|{h.get("token")}|{prof["admin"]["allow_lan"]}'
    return hashlib.sha256(raw.encode()).hexdigest()


def zone(cfg: dict, prof: dict | None = None, phone_tz: str | None = None) -> ZoneInfo:
    """The rider's time zone: the phone's own (travel-proof), then the
    rider's setting, then the server default."""
    for name in (phone_tz, (prof or {}).get("timezone"), cfg.get("timezone"), "UTC"):
        if name:
            try:
                return ZoneInfo(name)
            except Exception:
                continue
    return ZoneInfo("UTC")


async def zones(prof: dict) -> list[dict]:
    """The rider's Home Assistant zones (home, work, ...)."""
    url = prof["ha"].get("url") or ""
    if not url or not prof["ha"].get("token"):
        return []
    at, cached = _zone_cache.get(_zkey(prof), (0.0, []))
    if time.time() - at < 600 and cached:
        return cached
    out = []
    try:
        for s in await ha.states(prof):
            if s["entity_id"].startswith("zone.") and "latitude" in s["attributes"]:
                a = s["attributes"]
                out.append({"id": s["entity_id"], "name": a.get("friendly_name", s["entity_id"]),
                            "lat": a["latitude"], "lon": a["longitude"], "radius_m": a.get("radius", 100)})
        _zone_cache[_zkey(prof)] = (time.time(), out)
    except Exception as e:
        log.warning("could not read HA zones for %s: %r", prof.get("name"), e)
    return out


def forget_zones(prof: dict) -> None:
    _zone_cache.pop(_zkey(prof), None)


async def home(cfg: dict, prof: dict) -> tuple[float, float] | None:
    h = prof["home"]
    src = h.get("source", "ha")
    if src == "address" and h.get("address"):
        return await places.geocode(cfg, h["address"])
    if src == "manual" and h.get("lat") is not None and h.get("lon") is not None:
        return float(h["lat"]), float(h["lon"])
    for z in await zones(prof):
        if z["id"] == "zone.home":
            return z["lat"], z["lon"]
    return None


def navigation(nav: dict | None, info: dict, events: list[dict], people: list[dict], now: datetime) -> dict | None:
    """The route set in Google Maps / Waze, as the phone read it from the maps
    app's notification: time and distance left and the arrival time, but not
    where to. Places we know (home, people's addresses, calendar places) whose
    road time matches are offered as a guess."""
    if not nav or nav.get("minutes_left") is None:
        return None
    left = float(nav["minutes_left"])
    out = {"app": str(nav.get("app") or "maps")[:30], "minutes_left": round(left)}
    if nav.get("km_left") is not None:
        out["km_left"] = round(float(nav["km_left"]), 1)
    out["arrive_at"] = (now + timedelta(minutes=left)).strftime("%H:%M")
    if nav.get("next"):
        out["next_turn"] = str(nav["next"])[:80]
    tol = max(4.0, left * 0.15)
    guesses = []
    if "minutes_to_home_by_road" in info:
        guesses.append((abs(info["minutes_to_home_by_road"] - left), "home"))
    for p in people:
        m = (p.get("their_place") or {}).get("minutes_by_road")
        if m is not None:
            guesses.append((abs(m - left), f"{p['name']}'s place"))
    for e in events:
        if e.get("minutes_by_road") is not None:
            guesses.append((abs(e["minutes_by_road"] - left), e.get("title") or "a calendar event"))
    close = sorted(g for g in guesses if g[0] <= tol)
    if close:
        out["probably_heading_to"] = close[0][1]
    return out


async def describe(cfg: dict, prof: dict, loc: dict | None, tz: ZoneInfo) -> dict:
    now = datetime.now(tz)
    ride: dict = {"local_time": now.strftime("%A %H:%M")}
    if not loc or loc.get("lat") is None:
        ride["location"] = "unknown (no GPS fix)"
        return ride
    lat, lon = float(loc["lat"]), float(loc["lon"])
    speed_kmh = (loc.get("speed_mps") or 0) * 3.6
    ride["moving"] = speed_kmh > 8
    ride["speed_kmh"] = round(speed_kmh)

    for z in await zones(prof):
        if places.haversine_km(lat, lon, z["lat"], z["lon"]) * 1000 <= z["radius_m"]:
            ride["currently_at"] = z["name"]

    spot = await home(cfg, prof)
    if spot:
        dist = places.haversine_km(lat, lon, *spot)
        ride["km_from_home"] = round(dist, 1)
        if dist < 0.2:
            ride["currently_at"] = "home"
        h = places.heading_towards(loc, spot, within=60)
        if h is not None:
            ride["heading_towards_home"] = h
        if dist >= 0.2:
            mins = await places.route_minutes(cfg, lat, lon, *spot)
            if mins is not None:
                ride["minutes_to_home_by_road"] = round(mins)
                ride["eta_home_if_going_straight_there"] = (now + timedelta(minutes=mins)).strftime("%H:%M")
    return ride
