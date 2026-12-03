"""Work out what we know about the ride from the phone's GPS fix."""
from __future__ import annotations

import logging
import math
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

import httpx

from . import ha

log = logging.getLogger("pillion.ride")

_zone_cache: dict = {"at": 0.0, "zones": []}


def _haversine_km(a_lat, a_lon, b_lat, b_lon) -> float:
    r = 6371.0
    p1, p2 = math.radians(a_lat), math.radians(b_lat)
    dp, dl = p2 - p1, math.radians(b_lon - a_lon)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(h))


def _bearing(a_lat, a_lon, b_lat, b_lon) -> float:
    p1, p2 = math.radians(a_lat), math.radians(b_lat)
    dl = math.radians(b_lon - a_lon)
    x = math.sin(dl) * math.cos(p2)
    y = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(x, y)) + 360) % 360


async def _zones(cfg: dict) -> list[dict]:
    """Home Assistant zones (home, work, ...), refreshed every 10 minutes."""
    if time.time() - _zone_cache["at"] < 600 and _zone_cache["zones"]:
        return _zone_cache["zones"]
    zones = []
    try:
        for s in await ha.states(cfg):
            if s["entity_id"].startswith("zone.") and "latitude" in s["attributes"]:
                a = s["attributes"]
                zones.append({"id": s["entity_id"], "name": a.get("friendly_name", s["entity_id"]),
                              "lat": a["latitude"], "lon": a["longitude"], "radius_m": a.get("radius", 100)})
        _zone_cache.update(at=time.time(), zones=zones)
    except Exception as e:
        log.warning("could not read HA zones: %r", e)
    return zones


async def _home(cfg: dict, prof: dict) -> tuple[float, float] | None:
    h = prof["home"]
    if h.get("source") == "manual" and h.get("lat") is not None:
        return float(h["lat"]), float(h["lon"])
    for z in await _zones(cfg):
        if z["id"] == "zone.home":
            return z["lat"], z["lon"]
    return None


async def _route_minutes(cfg: dict, lat, lon, hlat, hlon) -> float | None:
    eta = cfg["eta"]
    try:
        async with httpx.AsyncClient(timeout=4) as c:
            if eta["provider"] == "osrm":
                url = f"{eta['osrm_url'].rstrip('/')}/route/v1/driving/{lon},{lat};{hlon},{hlat}?overview=false"
                r = await c.get(url)
                r.raise_for_status()
                return r.json()["routes"][0]["duration"] / 60
            if eta["provider"] == "google" and eta.get("google_key"):
                r = await c.post(
                    "https://routes.googleapis.com/directions/v2:computeRoutes",
                    headers={"X-Goog-Api-Key": eta["google_key"], "X-Goog-FieldMask": "routes.duration"},
                    json={"origin": {"location": {"latLng": {"latitude": lat, "longitude": lon}}},
                          "destination": {"location": {"latLng": {"latitude": hlat, "longitude": hlon}}},
                          "travelMode": "TWO_WHEELER", "routingPreference": "TRAFFIC_AWARE"})
                r.raise_for_status()
                return int(r.json()["routes"][0]["duration"].rstrip("s")) / 60
    except Exception as e:
        log.warning("route lookup failed: %r", e)
    return None


def zone(cfg: dict) -> ZoneInfo:
    try:
        return ZoneInfo(cfg.get("timezone") or "UTC")
    except Exception:
        return ZoneInfo("UTC")


async def describe(cfg: dict, prof: dict, loc: dict | None) -> dict:
    now = datetime.now(zone(cfg))
    ride: dict = {"local_time": now.strftime("%A %H:%M")}
    if not loc or loc.get("lat") is None:
        ride["location"] = "unknown (no GPS fix)"
        return ride
    lat, lon = float(loc["lat"]), float(loc["lon"])
    speed_kmh = (loc.get("speed_mps") or 0) * 3.6
    moving = speed_kmh > 8
    ride["moving"] = moving
    ride["speed_kmh"] = round(speed_kmh)

    for z in await _zones(cfg):
        if _haversine_km(lat, lon, z["lat"], z["lon"]) * 1000 <= z["radius_m"]:
            ride["currently_at"] = z["name"]

    home = await _home(cfg, prof)
    if home:
        dist = _haversine_km(lat, lon, *home)
        ride["km_from_home"] = round(dist, 1)
        if dist < 0.2:
            ride["currently_at"] = "home"
        if moving and loc.get("bearing") is not None:
            diff = abs((_bearing(lat, lon, *home) - float(loc["bearing"]) + 180) % 360 - 180)
            ride["heading_towards_home"] = diff < 60
        if dist >= 0.2:
            mins = await _route_minutes(cfg, lat, lon, *home)
            if mins is not None:
                arrive = now + timedelta(minutes=mins)
                ride["minutes_to_home_by_road"] = round(mins)
                ride["eta_home_if_going_straight_there"] = arrive.strftime("%H:%M")
    return ride
