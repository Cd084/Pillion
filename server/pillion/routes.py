"""Shared routes for buddy groups: the group's creator plans one route (a start,
stops and an end, or a GPX file) and everyone in the group gets it, to open
in their own maps app.

The roads between the stops come from an OSRM router (the same one used for
arrival times, set on the admin page; the public demo by default). Place
search uses OpenStreetMap's Nominatim. Both are asked from this server, so the
phones only talk to it.

The route line is kept with the group (simplified to at most a couple of
thousand points) so phones can draw it and the server can tell who's ahead,
who's behind and who's off the route.
"""
from __future__ import annotations

import asyncio
import logging
import math
import time
import xml.etree.ElementTree as ET
from typing import Any

import httpx

log = logging.getLogger("pillion.routes")

MAX_STOPS = 25
MAX_LINE = 2000          # points kept in a route line
SIMPLIFY_M = 12          # line detail: points within this many metres of a straight stretch go
MAX_GPX = 5_000_000      # bytes
OFF_ROUTE_M = 500        # farther than this from the line is "off the route"
UA = {"User-Agent": "Pillion (self-hosted messaging assistant)"}


class RouteError(Exception):
    pass


# ---------------------------------------------------------------- stops

def _num(v: Any, lo: float, hi: float) -> float | None:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if lo <= f <= hi and math.isfinite(f) else None


def clean_stops(items: Any) -> list[dict]:
    """[{name, lat, lon}] -> checked, at most MAX_STOPS."""
    out = []
    for s in items if isinstance(items, list) else []:
        if not isinstance(s, dict):
            continue
        lat, lon = _num(s.get("lat"), -90, 90), _num(s.get("lon"), -180, 180)
        if lat is None or lon is None:
            continue
        name = " ".join(str(s.get("name") or "").split())[:80] or f"Stop {len(out) + 1}"
        out.append({"name": name, "lat": round(lat, 6), "lon": round(lon, 6)})
    if len(out) > MAX_STOPS:
        raise RouteError(f"a route can have at most {MAX_STOPS} stops")
    return out


# ---------------------------------------------------------------- geometry

def metres(a: tuple, b: tuple) -> float:
    r = 6_371_000.0
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dp, dl = p2 - p1, math.radians(b[1] - a[1])
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h)))


def _xy(p: tuple, lat0: float) -> tuple[float, float]:
    """Metres on a flat map around latitude lat0 (fine for short stretches)."""
    return (math.radians(p[1]) * 6_371_000 * math.cos(math.radians(lat0)), math.radians(p[0]) * 6_371_000)


def _seg(p: tuple, a: tuple, b: tuple) -> tuple[float, float]:
    """Distance (m) from p to the stretch a-b, and how far along it (0..1)."""
    lat0 = a[0]
    px, py = _xy(p, lat0)
    ax, ay = _xy(a, lat0)
    bx, by = _xy(b, lat0)
    dx, dy = bx - ax, by - ay
    l2 = dx * dx + dy * dy
    t = 0.0 if l2 == 0 else max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / l2))
    return math.hypot(px - (ax + t * dx), py - (ay + t * dy)), t


def simplify(line: list[tuple], tol: float = SIMPLIFY_M) -> list[tuple]:
    """Douglas-Peucker, then thinned evenly if still too long."""
    if len(line) < 3:
        return line
    # Drop points bunched within a few metres first (keeps the next step quick).
    thin = [line[0]]
    for p in line[1:-1]:
        if metres(thin[-1], p) >= 5:
            thin.append(p)
    line = thin + [line[-1]]
    keep = [False] * len(line)
    keep[0] = keep[-1] = True
    stack = [(0, len(line) - 1)]
    while stack:
        i, j = stack.pop()
        far, idx = 0.0, -1
        for k in range(i + 1, j):
            d, _ = _seg(line[k], line[i], line[j])
            if d > far:
                far, idx = d, k
        if far > tol and idx > 0:
            keep[idx] = True
            stack += [(i, idx), (idx, j)]
    out = [p for p, k in zip(line, keep) if k]
    if len(out) > MAX_LINE:
        step = len(out) / (MAX_LINE - 1)
        out = [out[int(i * step)] for i in range(MAX_LINE - 1)] + [out[-1]]
    return out


def cumulative(line: list) -> list[float]:
    cum = [0.0]
    for a, b in zip(line, line[1:]):
        cum.append(cum[-1] + metres(a, b))
    return cum


def project(line: list, cum: list[float], p: tuple) -> tuple[float, float]:
    """(metres along the route, metres away from it) for point p."""
    best = (math.inf, 0.0)
    for i in range(len(line) - 1):
        d, t = _seg(p, line[i], line[i + 1])
        if d < best[0]:
            best = (d, cum[i] + t * (cum[i + 1] - cum[i]))
    if len(line) == 1:
        best = (metres(p, line[0]), 0.0)
    return best[1], best[0]


# ---------------------------------------------------------------- routing

async def plan(cfg: dict, stops: list[dict]) -> dict:
    """The roads between the stops, from OSRM: {line, distance_m, duration_s}."""
    if len(stops) < 2:
        raise RouteError("a route needs at least a start and an end")
    base = (cfg.get("eta") or {}).get("osrm_url") or "https://router.project-osrm.org"
    coords = ";".join(f"{s['lon']},{s['lat']}" for s in stops)
    url = f"{base.rstrip('/')}/route/v1/driving/{coords}"
    try:
        async with httpx.AsyncClient(timeout=20, headers=UA) as c:
            r = await c.get(url, params={"overview": "full", "geometries": "geojson"})
            data = r.json()
    except Exception as e:
        log.warning("routing failed: %r", e)
        raise RouteError("the route service didn't answer, try again in a minute")
    if data.get("code") != "Ok" or not data.get("routes"):
        raise RouteError("no roads found between those stops" if data.get("code") == "NoRoute"
                         else f"the route service said: {data.get('message') or data.get('code') or 'error'}")
    rt = data["routes"][0]
    line = [(round(lat, 6), round(lon, 6)) for lon, lat in rt["geometry"]["coordinates"]]
    return {"line": simplify(line), "distance_m": round(rt["distance"]), "duration_s": round(rt["duration"])}


def from_track(points: list[tuple]) -> dict:
    """A GPX track used as the route as it is."""
    line = simplify([(round(a, 6), round(b, 6)) for a, b in points])
    return {"line": line, "distance_m": round(cumulative(line)[-1]) if len(line) > 1 else 0, "duration_s": None}


# ---------------------------------------------------------------- GPX

def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def parse_gpx(text: str) -> tuple[list[dict], list[tuple]]:
    """GPX -> (stops, track). Stops come from waypoints or a planned route
    (<wpt>/<rtept>); the track (<trkpt>) is the exact way, if there is one."""
    if len(text) > MAX_GPX:
        raise RouteError("that GPX file is too big (5 MB at most)")
    if "<!ENTITY" in text or "<!DOCTYPE" in text:
        raise RouteError("that GPX file isn't allowed (it declares entities)")
    try:
        root = ET.fromstring(text)
    except ET.ParseError:
        raise RouteError("that isn't a GPX file")
    if _local(root.tag) != "gpx":
        raise RouteError("that isn't a GPX file")

    def pt(e) -> tuple | None:
        lat, lon = _num(e.get("lat"), -90, 90), _num(e.get("lon"), -180, 180)
        return None if lat is None or lon is None else (lat, lon)

    def name(e) -> str:
        for ch in e:
            if _local(ch.tag) == "name" and ch.text:
                return ch.text.strip()
        return ""

    wpts, rtepts, trk = [], [], []
    for e in root.iter():
        t = _local(e.tag)
        if t in ("wpt", "rtept"):
            p = pt(e)
            if p:
                (wpts if t == "wpt" else rtepts).append({"name": name(e), "lat": p[0], "lon": p[1]})
        elif t == "trkpt":
            p = pt(e)
            if p:
                trk.append(p)
    stops = rtepts or wpts
    if not stops and trk:
        stops = [{"name": "Start", "lat": trk[0][0], "lon": trk[0][1]},
                 {"name": "End", "lat": trk[-1][0], "lon": trk[-1][1]}]
    if len(stops) > MAX_STOPS:
        # Keep the start, the end and evenly spread stops between.
        step = (len(stops) - 1) / (MAX_STOPS - 1)
        stops = [stops[round(i * step)] for i in range(MAX_STOPS)]
    if len(stops) < 2:
        raise RouteError("no route in that GPX file (it needs a track, a route or at least two waypoints)")
    for i, s in enumerate(stops):
        s["name"] = s["name"] or ("Start" if i == 0 else "End" if i == len(stops) - 1 else f"Stop {i}")
    return clean_stops(stops), trk


def to_gpx(name: str, stops: list[dict], line: list) -> str:
    from xml.sax.saxutils import escape
    out = ['<?xml version="1.0" encoding="UTF-8"?>',
           '<gpx version="1.1" creator="Pillion" xmlns="http://www.topografix.com/GPX/1/1">',
           f"<metadata><name>{escape(name)}</name></metadata>"]
    for s in stops:
        out.append(f'<wpt lat="{s["lat"]}" lon="{s["lon"]}"><name>{escape(s["name"])}</name></wpt>')
    out.append(f"<rte><name>{escape(name)}</name>")
    for s in stops:
        out.append(f'<rtept lat="{s["lat"]}" lon="{s["lon"]}"><name>{escape(s["name"])}</name></rtept>')
    out.append("</rte>")
    if line:
        out.append(f"<trk><name>{escape(name)}</name><trkseg>")
        out += [f'<trkpt lat="{a}" lon="{b}"/>' for a, b in line]
        out.append("</trkseg></trk>")
    out.append("</gpx>")
    return "\n".join(out)


# ---------------------------------------------------------------- place search

_search_lock = asyncio.Lock()
_last_search = 0.0
_search_cache: dict[str, tuple[float, list]] = {}


async def search(q: str, near: tuple | None = None) -> list[dict]:
    """Places matching q (Nominatim): [{name, detail, lat, lon}], nearest first
    when [near] is given. At most one request a second (Nominatim's rule)."""
    global _last_search
    q = " ".join((q or "").split())[:120]
    if len(q) < 3:
        return []
    hit = _search_cache.get(q.lower())
    if hit and hit[0] > time.time() - 3600:
        res = hit[1]
    else:
        async with _search_lock:
            wait = 1.05 - (time.time() - _last_search)
            if wait > 0:
                await asyncio.sleep(wait)
            _last_search = time.time()
            try:
                async with httpx.AsyncClient(timeout=8, headers=UA) as c:
                    r = await c.get("https://nominatim.openstreetmap.org/search",
                                    params={"q": q, "format": "jsonv2", "limit": 8, "addressdetails": 0})
                    res = r.json() if r.status_code == 200 else []
            except Exception as e:
                log.warning("place search failed: %r", e)
                raise RouteError("place search didn't answer, try again in a moment")
        _search_cache[q.lower()] = (time.time(), res)
        if len(_search_cache) > 500:
            _search_cache.clear()
    out = []
    for p in res if isinstance(res, list) else []:
        try:
            lat, lon = float(p["lat"]), float(p["lon"])
        except (KeyError, TypeError, ValueError):
            continue
        full = str(p.get("display_name") or "")
        name = str(p.get("name") or "") or full.split(",")[0]
        detail = ", ".join(x.strip() for x in full.split(",")[1:4] if x.strip())
        out.append({"name": name[:80], "detail": detail[:120], "lat": round(lat, 6), "lon": round(lon, 6)})
    if near:
        out.sort(key=lambda s: metres(near, (s["lat"], s["lon"])))
    return out[:6]
