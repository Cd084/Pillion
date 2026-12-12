"""AI-made routes: the user describes a trip in plain words ("a twisty half-day
loop with a coffee stop", "back roads to Kingston, no tolls") and gets a route
with stops to check and change before saving it as a group's shared route.

AI models, small local ones above all, are poor at geography: they name towns
hundreds of kilometres off or in a zigzag. So the AI never places anything on
the map itself:

1. It reads the request: a loop or a destination, how long, what to avoid,
   which stops (coffee, fuel, ...).
2. The server lists real towns and villages in the area from OpenStreetMap
   (around the start for a loop, between start and destination otherwise),
   each with its distance and direction.
3. The AI picks from that list. The server puts the picks in a sensible order
   (around the loop, or along the way), finds real cafés, fuel and so on near
   the chosen points, and gets the roads from the router like any route.
4. If the time comes out far from what was asked, the AI picks once more with
   the result in front of it; the closer of the two is kept.
"""
from __future__ import annotations

import json
import logging
import math
import re
import time
from typing import Any

from . import ai, ride, routes

log = logging.getLogger("pillion.trips")

MAX_VIA = 7
MAX_POI = 4
MAX_CANDIDATES = 60
FAR_KM = 1200          # a destination farther than this from the start is taken as wrong
TRIES_PER_HOUR = 20

# Kinds of stop the AI may ask for -> (OpenStreetMap search, label).
KINDS: dict[str, tuple[str, str]] = {
    "coffee": ("[amenity=cafe]", "Coffee"),
    "fuel": ("[amenity=fuel]", "Fuel"),
    "lunch": ("[amenity=restaurant]", "Food"),
    "fast_food": ("[amenity=fast_food]", "Food"),
    "ice_cream": ("[amenity=ice_cream]", "Ice cream"),
    "pub": ("[amenity=pub]", "Pub"),
    "viewpoint": ("[tourism=viewpoint]", "Viewpoint"),
    "picnic": ("[tourism=picnic_site]", "Picnic"),
    "charging": ("[amenity=charging_station]", "Charging"),
}

READ_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "loop": {"type": "boolean"},
        "end": {"type": "string"},
        "start": {"type": "string"},
        "minutes": {"type": "integer"},
        "style": {"type": "string", "enum": ["twisty", "scenic", "quiet", "quick", "any"]},
        "avoid": {"type": "array", "items": {"type": "string", "enum": list(routes.AVOIDS)}},
        "stops": {"type": "array", "items": {"type": "string", "enum": list(KINDS)}},
        "visit": {"type": "array", "items": {"type": "string"}},
    },
    "required": ["loop", "end", "start", "minutes", "style", "avoid", "stops", "visit"],
    "additionalProperties": False,
}

READ_PROMPT = """You read a request for a road trip and fill in fields for a \
route planner. Reply with JSON only:
- "loop": true if the trip should come back to where it starts (a ride out \
and back, "a loop", "a ride round ..."), false if it goes somewhere.
- "end": for a trip to somewhere, that place written as "Town, Province or \
State, Country"; otherwise "".
- "start": "" unless the user names a start other than where they are.
- "minutes": the time on the road they want. A short ride is about 90, an \
evening ride about 120, a half day about 240, a day about 420. 0 if they say \
nothing about time and give a destination.
- "style": twisty, scenic, quiet (back roads, small roads), quick, or any.
- "avoid": "highways" for twisty, scenic or back-road trips or if asked; \
"tolls" and "ferries" only if asked.
- "stops": the stops they ask for, in order (coffee, fuel, lunch, ...). Empty \
if they ask for none.
- "visit": places the user names that the trip must go through or turn \
round at ("to Squamish and back", "via Perth"), written like "end". Not the \
start, not the end. Empty if none."""

PICK_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "via": {"type": "array", "items": {"type": "string"}},
        "stops": {
            "type": "array",
            "items": {
                "type": "object",
                "properties": {"kind": {"type": "string", "enum": list(KINDS)}, "near": {"type": "string"}},
                "required": ["kind", "near"],
                "additionalProperties": False,
            },
        },
        "name": {"type": "string"},
        "summary": {"type": "string"},
    },
    "required": ["via", "stops", "name", "summary"],
    "additionalProperties": False,
}

PICK_PROMPT = """You plan a road trip by choosing places for the route to \
pass through, from a list of real towns and villages with their distance and \
direction from the start. Reply with JSON only:
- "via": 2 to 6 names copied exactly from the list, in the order to visit \
them. For a loop, go round in one direction and come back; don't zigzag. For \
a trip to a destination, pick places between the start and the end.
- Size it to the road distance given. For a loop, keep within the farthest \
distance given: pick places around that distance and closer, spread round \
the start in one direction.
- For twisty, scenic or quiet trips prefer villages along rivers, lakes and \
hills, and keep out of cities.
- "stops": for each stop asked for, "near" is one of your via names (or "end") \
where it fits: coffee about a third of the way, lunch around the middle, fuel \
around halfway.
- "name": a short name for the route (at most 5 words). "summary": one or two \
plain sentences for the user on what the route is like. Don't promise times."""


class TripError(Exception):
    pass


_busy: set[str] = set()
_recent: dict[str, list[float]] = {}


def _ok_to_try(pid: str) -> None:
    now = time.time()
    hits = [t for t in _recent.get(pid, []) if t > now - 3600]
    if len(hits) >= TRIES_PER_HOUR:
        raise TripError("that's a lot of AI routes this hour; try again a little later")
    if pid in _busy:
        raise TripError("still working on your last one")
    _recent[pid] = hits + [now]


# ---------------------------------------------------------------- geometry

def _bearing(a: tuple, b: tuple) -> float:
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dl = math.radians(b[1] - a[1])
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360) % 360


def _compass(deg: float) -> str:
    return ["N", "NE", "E", "SE", "S", "SW", "W", "NW"][round(deg / 45) % 8]


def _km(a: tuple, b: tuple) -> float:
    return routes.metres(a, b) / 1000


def _box(c: tuple, km: float) -> tuple:
    dlat = km / 111.0
    dlon = km / (111.0 * max(0.1, math.cos(math.radians(c[0]))))
    return (c[0] - dlat, c[1] - dlon, c[0] + dlat, c[1] + dlon)


def order_loop(start: tuple, picks: list[dict]) -> list[dict]:
    """Round the start in one direction, beginning with the AI's first pick
    and going the way its second pick lies."""
    if len(picks) < 3:
        return picks
    first = picks[0]
    b0 = _bearing(start, (first["lat"], first["lon"]))
    rel = lambda p: (_bearing(start, (p["lat"], p["lon"])) - b0) % 360
    out = sorted(picks, key=rel)
    if rel(picks[1]) > 180:   # it was heading the other way round
        out = [out[0]] + out[1:][::-1]
    return out


def order_along(start: tuple, end: tuple, picks: list[dict]) -> list[dict]:
    """Along the way from start to end."""
    lat0 = start[0]
    xy = lambda p: (math.radians(p[1]) * math.cos(math.radians(lat0)), math.radians(p[0]))
    sx, sy = xy(start)
    ex, ey = xy(end)
    dx, dy = ex - sx, ey - sy
    l2 = dx * dx + dy * dy or 1e-12
    along = lambda p: (((xy((p["lat"], p["lon"]))[0] - sx) * dx + (xy((p["lat"], p["lon"]))[1] - sy) * dy) / l2)
    return sorted(picks, key=along)


# ---------------------------------------------------------------- steps

def _loop_reach(want: dict, vehicle: str) -> float:
    """How far out a loop should go: out, round and back by road is about
    four times its farthest point."""
    return _target_km(want, vehicle) / 4


def _target_km(want: dict, vehicle: str) -> float:
    speed = 15 if vehicle == "bicycle" else 45 if want["style"] in ("twisty", "scenic", "quiet") else 65
    return want["minutes"] / 60 * speed


async def _candidates(start: tuple, end: tuple | None, want: dict, vehicle: str) -> list[dict]:
    """Real towns and villages to choose from, with distance and direction."""
    if end:
        d = _km(start, end)
        mid = ((start[0] + end[0]) / 2, (start[1] + end[1]) / 2)
        reach = d / 2 + max(20.0, 0.25 * d)
    else:
        mid = start
        reach = min(250.0, max(12.0, _loop_reach(want, vehicle) * 1.2))
    s, w, n, e = _box(mid, reach)
    quads = [(s, w, (s + n) / 2, (w + e) / 2), (s, (w + e) / 2, (s + n) / 2, e),
             ((s + n) / 2, w, n, (w + e) / 2), ((s + n) / 2, (w + e) / 2, n, e)]
    def keep(found: list[dict], limit: float, out: list[dict], seen: set) -> None:
        for f in found:
            p = (f["lat"], f["lon"])
            if _km(start, p) < 4 or _km(mid, p) > limit * 1.05:
                continue
            if end and (_km(end, p) < 12 or _km(start, p) + _km(p, end) > _km(start, end) * 1.12 + 8):
                continue   # at the destination, or too far off the way there
            key = f["name"].lower()
            if key in seen:
                continue
            seen.add(key)
            f["km"] = round(_km(start, p))
            f["dir"] = _compass(_bearing(start, p))
            out.append(f)

    out: list[dict] = []
    seen: set = set()
    try:
        found = await routes.in_box("[place=city]", (s, w, n, e), 20)
        found += await routes.in_box("[place=town]", (s, w, n, e), 50)
        for q in quads:
            found += await routes.in_box("[place=village]", q, 25)
        keep(found, reach, out, seen)
        if len(out) < 12:
            # Few towns (around big cities, where OpenStreetMap files most
            # places differently, or in empty country): suburbs and hamlets
            # too, and villages a bit farther out.
            found = await routes.in_box("[place=suburb]", (s, w, n, e), 40)
            found += await routes.in_box("[place=hamlet]", (s, w, n, e), 40)
            keep(found, reach, out, seen)
            if len(out) < 12 and not end:
                wide = _box(mid, reach * 1.5)
                keep(await routes.in_box("[place=village]", wide, 40), reach * 1.5, out, seen)
    except routes.RouteError:
        if not out:
            raise TripError("place search didn't answer, try again in a moment")
    if len(out) > MAX_CANDIDATES:
        big = [f for f in out if f["kind"] in ("city", "town", "administrative")]
        small = [f for f in out if f not in big]
        step = len(small) / max(1, MAX_CANDIDATES - len(big))
        out = big[:MAX_CANDIDATES] + [small[int(i * step)] for i in range(max(0, MAX_CANDIDATES - len(big)))]
    return out


def _match(name: str, cands: list[dict]) -> dict | None:
    n = re.split(r"\s+[—–-]\s+|\s*\(|,", str(name or ""))[0].strip().lower()
    return next((c for c in cands if c["name"].lower() == n), None)


_TIMEWORDS = re.compile(r"\d|\b(hours?|hrs?|mins?|minutes?|day|half|morning|afternoon|evening|night|short|quick|long)\b",
                        re.I)


def _minutes_from(ask: str) -> int | None:
    """The time asked for, from the user's own words where it's clear (small
    models misread "half day")."""
    t = ask.lower()
    m = re.search(r"(\d+(?:\.\d+)?)\s*(?:hours?|hrs?|h)\b", t)
    if m:
        return round(float(m.group(1)) * 60)
    m = re.search(r"(\d+)\s*(?:minutes?|mins?)\b", t)
    if m:
        return int(m.group(1))
    if re.search(r"\bhalf[- ]?a?[- ]?day\b", t):
        return 240
    if re.search(r"\b(full|whole|all)[- ]day\b|\ba day\b|\bday (ride|trip|out)\b", t):
        return 420
    return None


def _said(ask: str, place: str) -> bool:
    """Whether the user's words name this place (small models fill in the start)."""
    first = place.split(",")[0].strip().lower()
    return bool(first) and first in ask.lower()


async def _read(cfg: dict, prof: dict, ask: str, where: str) -> dict:
    info = {"request": ask, "starting at": where or "the user's position"}
    try:
        r = await ai.ask_json(cfg, prof, READ_PROMPT, json.dumps(info, ensure_ascii=False), READ_SCHEMA)
    except ai.AIError as e:
        raise TripError(f"the AI didn't answer: {e}")
    stops = [k for k in r.get("stops") or [] if k in KINDS][:MAX_POI]
    loop = bool(r.get("loop")) or not str(r.get("end") or "").strip()
    start = str(r.get("start") or "").strip()
    minutes = max(0, min(900, int(r.get("minutes") or 0)))
    said = _minutes_from(ask)
    if said:
        minutes = min(900, said)
    elif not loop and not _TIMEWORDS.search(ask):
        minutes = 0   # a trip somewhere with no time asked: no time to aim for
    return {"loop": loop, "end": str(r.get("end") or "").strip(), "start": start if _said(ask, start) else "",
            "minutes": minutes,
            "style": r.get("style") if r.get("style") in READ_SCHEMA["properties"]["style"]["enum"] else "any",
            "avoid": routes.clean_avoid(r.get("avoid")), "stops": stops,
            "visit": [str(v) for v in r.get("visit") or [] if _said(ask, str(v))][:3],
            "ferry_ok": "ferr" in ask.lower()}


async def _find(place: str, near: tuple) -> dict | None:
    try:
        found = await routes.search(place, near)
    except routes.RouteError:
        return None
    return next((f for f in found if _km(near, (f["lat"], f["lon"])) <= FAR_KM), None)


async def _route(cfg: dict, prof: dict, start: dict, end: dict | None, want: dict, pick: dict,
                 cands: list[dict]) -> dict:
    """The AI's picks -> stops in order, real stops added, roads found."""
    s0 = (start["lat"], start["lon"])
    picks, missing = [], []
    for name in [str(v) for v in pick.get("via") or []][:MAX_VIA]:
        c = _match(name, cands)
        if c and c not in picks:
            picks.append(c)
        elif not c and not (end and name.split(",")[0].strip().lower() == end["name"].lower()):
            missing.append(name)
    for m in want.get("must") or []:   # places the user named always go in
        if m not in picks:
            picks.append(m)
    if not picks and not end:
        raise TripError("the AI didn't pick any places from the list; try saying it another way")
    picks = order_along(s0, (end["lat"], end["lon"]), picks) if end else order_loop(s0, picks)

    extra: dict[int, list[dict]] = {}
    asked, wanted = list(want["stops"]), []
    for st in pick.get("stops") or []:
        if isinstance(st, dict) and st.get("kind") in asked:   # only stops the user asked for
            asked.remove(st["kind"])
            wanted.append((st["kind"], str(st.get("near") or "")))
    wanted += [(k, "") for k in asked]   # asked for but the AI didn't place them
    for kind, near in wanted[:MAX_POI]:
        if near.strip().lower() == "end" and end:
            at, idx = end, len(picks)
        else:
            c = _match(near, picks)
            idx = picks.index(c) if c else max(0, len(picks) // 2 - (1 if kind == "coffee" else 0))
            at = picks[idx] if picks else end
        poi = None
        for km in (10, 25):   # nearby first, then a little farther out
            try:
                poi = await routes.nearby(KINDS[kind][0], (at["lat"], at["lon"]), km)
            except routes.RouteError:
                break
            if poi:
                break
        if poi:
            extra.setdefault(idx, []).append({"name": f"{KINDS[kind][1]}: {poi['name']}"[:80],
                                              "lat": poi["lat"], "lon": poi["lon"]})
        else:
            missing.append(f"{KINDS[kind][1].lower()} near {at['name']}")

    stops = [{"name": start["name"], "lat": start["lat"], "lon": start["lon"]}]
    for i, p in enumerate(picks):
        stops.append({"name": p["name"], "lat": p["lat"], "lon": p["lon"]})
        stops += extra.get(i, [])
    if end:
        stops += extra.get(len(picks), [])
        stops.append({"name": end["name"], "lat": end["lat"], "lon": end["lon"]})
    else:
        stops.append({"name": f"Back to {start['name']}"[:80], "lat": start["lat"], "lon": start["lon"]})
    stops = routes.clean_stops(stops[:routes.MAX_STOPS])
    try:
        way = await routes.plan(cfg, stops, want["avoid"], prof["persona"].get("vehicle") or "")
    except routes.RouteError as e:
        raise TripError(str(e))
    # A place only reachable by ferry, when the user said nothing about ferries:
    # leave it out (the AI doesn't know which places are on islands).
    if way.get("ferry_legs") and not want.get("ferry_ok") and not want.get("_no_ferry_check"):
        ends = {(stops[i + 1]["lat"], stops[i + 1]["lon"]) for i in way["ferry_legs"] if i + 1 < len(stops)}
        island = [p for p in picks if (p["lat"], p["lon"]) in ends and p not in (want.get("must") or [])]
        if island:
            log.info("AI route: left out %s (ferry only)", ", ".join(p["name"] for p in island))
            keep = [p["name"] for p in picks if p not in island]
            return await _route(cfg, prof, start, end, {**want, "_no_ferry_check": True},
                                {**pick, "via": keep}, cands)
    return {"stops": stops, "avoid": want["avoid"], "missing": missing,
            "name": " ".join(str(pick.get("name") or "").split())[:80] or "AI route",
            "summary": " ".join(str(pick.get("summary") or "").split())[:400], **way}


def _badness(want: dict, start: dict, end: dict | None, got: dict) -> float:
    """How far a route is from what was asked: the time, or for a trip
    somewhere with no time asked, how roundabout it is."""
    mins = (got.get("duration_s") or 0) / 60
    if want["minutes"] and mins:
        return abs(math.log(mins / want["minutes"]))
    if end and got.get("distance_m"):
        straight = _km((start["lat"], start["lon"]), (end["lat"], end["lon"])) * 1000
        return max(0.0, got["distance_m"] / max(straight, 1) - 1.5)
    return 0.0


def _too_long(want: dict, start: dict, end: dict | None, got: dict) -> bool:
    mins = (got.get("duration_s") or 0) / 60
    if want["minutes"]:
        return mins > want["minutes"] * 1.25
    return _badness(want, start, end, got) > 0


async def _trim(cfg: dict, prof: dict, start: dict, end: dict | None, want: dict, pick: dict,
                cands: list[dict], got: dict) -> dict:
    """Too long: leave out the place farthest from the start (a loop) or from
    the straight way (a trip somewhere), find the roads again, up to 3 times.
    Sentences of the AI's summary naming a left-out place go too."""
    s0 = (start["lat"], start["lon"])
    via = [c for c in (_match(v, cands) for v in pick.get("via") or []) if c]
    must = want.get("must") or []
    via += [m for m in must if m not in via]
    gone: list[str] = []
    for _ in range(3):
        if len(via) <= (1 if end else 2) or not _too_long(want, start, end, got):
            break
        free = [c for c in via if c not in must]
        if not free:
            break
        if end:
            e0 = (end["lat"], end["lon"])
            worst = max(free, key=lambda c: _km(s0, (c["lat"], c["lon"])) + _km((c["lat"], c["lon"]), e0))
        else:
            worst = max(free, key=lambda c: _km(s0, (c["lat"], c["lon"])))
        via = [c for c in via if c is not worst]
        try:
            shorter = await _route(cfg, prof, start, end, want, {**pick, "via": [c["name"] for c in via]}, cands)
        except TripError:
            break
        if _badness(want, start, end, shorter) >= _badness(want, start, end, got):
            break
        got = shorter
        gone.append(worst["name"])
        log.info("AI route trimmed: left out %s, now %d km", worst["name"], got["distance_m"] / 1000)
    if gone:
        keep = [x for x in re.split(r"(?<=[.!?])\s+", got["summary"]) if not any(g.lower() in x.lower() for g in gone)]
        got["summary"] = " ".join(keep)
        if any(g.lower() in got["name"].lower() for g in gone):
            got["name"] = f"To {end['name']}" if end else f"{round(got['distance_m'] / 1000)} km loop"
    return got


async def make(cfg: dict, prof: dict, ask: str, start: dict | None) -> dict:
    """ask: the user's words; start: {name, lat, lon} (where they are, or the
    first stop they already have), else their home. Returns a route to check:
    {name, summary, stops, avoid, line, distance_m, duration_s, missing, ...}."""
    ask = " ".join((ask or "").split())[:400]
    if len(ask) < 4:
        raise TripError("say what kind of trip you'd like")
    if not start:
        h = await ride.home(cfg, prof)   # Home Assistant's home zone, an address, or set by hand
        if h:
            start = {"name": "Home", "lat": h[0], "lon": h[1]}
    if not start:
        raise TripError("no start: add a first stop, or set your home on your settings page")
    _ok_to_try(prof["id"])
    _busy.add(prof["id"])
    try:
        return await _make(cfg, prof, ask, start)
    finally:
        _busy.discard(prof["id"])


async def _make(cfg: dict, prof: dict, ask: str, start: dict) -> dict:
    t0 = time.monotonic()
    vehicle = prof["persona"].get("vehicle") or ""
    try:
        where = await routes.town((start["lat"], start["lon"]))
    except routes.RouteError:
        where = ""
    want = await _read(cfg, prof, ask, where)
    if want["start"]:
        f = await _find(want["start"], (start["lat"], start["lon"]))
        if f:
            start = {"name": f["name"], "lat": f["lat"], "lon": f["lon"]}
            where = f["name"]
    s0 = (start["lat"], start["lon"])
    end = None
    if not want["loop"]:
        f = await _find(want["end"], s0)
        if not f:
            raise TripError(f"couldn't find {want['end']} on the map")
        end = {"name": want["end"].split(",")[0].strip()[:80] or f["name"], "lat": f["lat"], "lon": f["lon"]}
    elif not want["minutes"]:
        want["minutes"] = 180
    must, unfound = [], []
    for place in want["visit"]:
        f = await _find(place, s0)
        if f and _km(s0, (f["lat"], f["lon"])) > 2:
            p = (f["lat"], f["lon"])
            must.append({"name": place.split(",")[0].strip()[:60], "kind": "asked for", "lat": f["lat"],
                         "lon": f["lon"], "km": round(_km(s0, p)), "dir": _compass(_bearing(s0, p))})
        elif not f:
            unfound.append(place)
    want["must"] = must
    cands = await _candidates(s0, (end["lat"], end["lon"]) if end else None, want, vehicle)
    cands = must + [c for c in cands if c["name"].lower() not in {m["name"].lower() for m in must}]
    if not cands and not end:
        raise TripError("no towns found around the start to make a loop with")

    target = _target_km(want, vehicle) if want["minutes"] else 0
    info: dict[str, Any] = {
        "request": ask,
        "start": where or "the user's position",
        "trip": f"to {end['name']} ({round(_km(s0, (end['lat'], end['lon'])))} km away in a straight line)" if end
        else "a loop back to the start",
        "road distance wanted": f"about {round(target)} km" if target else "no limit",
        **({"farthest place from the start": f"about {round(_loop_reach(want, vehicle))} km"} if not end else {}),
        "style": want["style"],
        "stops asked for": want["stops"] or "none",
        **({"must go through": [m["name"] for m in must]} if must else {}),
        "the user": ai.VEHICLES.get(vehicle, "drives a car (not said)"),
        "places": [f"{c['name']} — {c['kind'] or 'place'}, {c['km']} km {c['dir']}" for c in cands],
    }
    best, best_off = None, math.inf
    for attempt in range(2):
        try:
            pick = await ai.ask_json(cfg, prof, PICK_PROMPT, json.dumps(info, ensure_ascii=False, indent=1),
                                     PICK_SCHEMA)
            got = await _route(cfg, prof, start, end, want, pick, cands)
        except (ai.AIError, TripError) as e:
            if best or attempt:
                break
            log.info("AI route pick failed, once more: %s", e)
            info["earlier try"] = f"didn't work: {e}. Copy names exactly from the list."
            continue
        if _too_long(want, start, end, got):
            got = await _trim(cfg, prof, start, end, want, pick, cands, got)
        mins = (got.get("duration_s") or 0) / 60
        off = _badness(want, start, end, got)
        if off < best_off:
            best, best_off = got, off
        if attempt or off < math.log(1.4):
            break
        picked = f"you picked {', '.join(pick.get('via') or [])}: that's {round(got['distance_m'] / 1000)} km"
        if want["minutes"]:
            info["earlier try"] = (f"{picked}, about {round(mins)} minutes, but about {want['minutes']} minutes were "
                                   "wanted. " + ("Pick places closer to the start." if mins > want["minutes"]
                                                 else "Pick places farther from the start."))
        else:
            info["earlier try"] = f"{picked}, far more than the way there. Pick fewer places, closer to the straight way."
        log.info("AI route retry for %s: %s", prof["name"], info["earlier try"])
    if not best:
        raise TripError("couldn't make a route from that; try saying it another way")
    best["missing"] = unfound + best["missing"]
    best["minutes_wanted"] = want["minutes"]
    best["seconds"] = round(time.monotonic() - t0, 1)
    log.info("AI route for %s: %d stops, %d km, %.0f s", prof["name"], len(best["stops"]),
             best["distance_m"] / 1000, best["seconds"])
    return best
