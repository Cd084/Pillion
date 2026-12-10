"""Places: addresses to map points, distance, direction and time by road.

Shared by the ride context (home), calendar events and people's addresses.
"""
from __future__ import annotations

import logging
import math
import sqlite3
import time
from datetime import datetime, timedelta

import httpx

from . import config

log = logging.getLogger("pillion.places")


def haversine_km(a_lat, a_lon, b_lat, b_lon) -> float:
    r = 6371.0
    p1, p2 = math.radians(a_lat), math.radians(b_lat)
    dp, dl = p2 - p1, math.radians(b_lon - a_lon)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(h))


def bearing(a_lat, a_lon, b_lat, b_lon) -> float:
    p1, p2 = math.radians(a_lat), math.radians(b_lat)
    dl = math.radians(b_lon - a_lon)
    x = math.sin(dl) * math.cos(p2)
    y = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(x, y)) + 360) % 360


def heading_towards(loc: dict, spot: tuple[float, float], within: float = 45) -> bool | None:
    """None when we can't tell (not moving, no compass heading)."""
    if not loc or loc.get("bearing") is None or (loc.get("speed_mps") or 0) * 3.6 <= 8:
        return None
    diff = abs((bearing(float(loc["lat"]), float(loc["lon"]), *spot) - float(loc["bearing"]) + 180) % 360 - 180)
    return diff < within


async def route_minutes(cfg: dict, lat, lon, dlat, dlon) -> float | None:
    eta = cfg["eta"]
    try:
        async with httpx.AsyncClient(timeout=4) as c:
            if eta["provider"] == "osrm":
                url = f"{eta['osrm_url'].rstrip('/')}/route/v1/driving/{lon},{lat};{dlon},{dlat}?overview=false"
                r = await c.get(url)
                r.raise_for_status()
                return r.json()["routes"][0]["duration"] / 60
            if eta["provider"] == "google" and eta.get("google_key"):
                r = await c.post(
                    "https://routes.googleapis.com/directions/v2:computeRoutes",
                    headers={"X-Goog-Api-Key": eta["google_key"], "X-Goog-FieldMask": "routes.duration"},
                    json={"origin": {"location": {"latLng": {"latitude": lat, "longitude": lon}}},
                          "destination": {"location": {"latLng": {"latitude": dlat, "longitude": dlon}}},
                          "travelMode": "TWO_WHEELER", "routingPreference": "TRAFFIC_AWARE"})
                r.raise_for_status()
                return int(r.json()["routes"][0]["duration"].rstrip("s")) / 60
    except Exception as e:
        log.warning("route lookup failed: %r", e)
    return None


def _geo_db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(config.DATA_DIR / "history.db")
    c.execute("CREATE TABLE IF NOT EXISTS geocode (q TEXT PRIMARY KEY, lat REAL, lon REAL, ts INTEGER)")
    return c


async def geocode(cfg: dict, q: str) -> tuple[float, float] | None:
    """Address text -> coordinates. Hits are cached for good, misses for a day."""
    q = " ".join((q or "").split())[:200]
    if not q:
        return None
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
                                headers={"User-Agent": "Pillion (self-hosted messaging assistant)"})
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


async def info(cfg: dict, spot: tuple[float, float], loc: dict | None, now: datetime,
               starts: datetime | None = None, route: bool = True) -> dict:
    """What the AI should know about one place relative to the rider."""
    if not loc or loc.get("lat") is None:
        return {}
    lat, lon = float(loc["lat"]), float(loc["lon"])
    dist = haversine_km(lat, lon, *spot)
    out: dict = {"km_away": round(dist, 1)}
    if dist < 0.3:
        out["user_is_there"] = True
        return out
    h = heading_towards(loc, spot)
    if h is not None:
        out["user_heading_that_way"] = h
    if route and dist < 400:
        mins = await route_minutes(cfg, lat, lon, *spot)
        if mins is not None:
            arrive = now + timedelta(minutes=mins)
            out["minutes_by_road"] = round(mins)
            out["would_arrive"] = arrive.strftime("%H:%M")
            if starts is not None:
                late = (arrive - starts).total_seconds() / 60
                out["would_be_late_by_min" if late > 2 else "would_be_early_by_min"] = abs(round(late))
    return out
