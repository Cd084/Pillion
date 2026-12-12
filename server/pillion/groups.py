"""Buddy groups: people on this server travelling together, with quick
messages they can send each other in about one tap ("Stopping for fuel",
"Object on the road", "S.O.S.").

Someone starts a group, names it and sets its quick messages, so everyone
knows what they mean before they're ever used. The group gets a 4-digit code
(and a QR code with it); anyone on this server who enters or scans it joins,
while the group lasts. A quick message can carry the sender's position (each
message says whether it does). Anyone can leave whenever they like.

A group lasts 24 hours past its last trip: the last time two of its members
were within 2 km of each other and both moving. Then it's deleted. A new
group has 24 hours to get its first trip, or, if it was given a first ride
date, until the end of that day.

To tell, phones on the road send where they are about once a minute. Those
positions are kept in memory only, for a few minutes, and never written down.

The group map: each member can choose to show where they are to the group
while they're on the road (off unless they turn it on). Only members who show
theirs see the others. Each member can also set how far away buddies may be
and still show on their map. A phone leaving the road takes itself off
straight away.

Shared routes: the person who started the group can set one route for it
(stops planned in the app or on the web, or a GPX file). Everyone in the group
gets it to open in their own maps app, and the group map says who's ahead,
who's behind and who's off the route.

Sent quick messages are kept for a day so a phone that was offline for a
moment still gets them, then deleted with their positions.
"""
from __future__ import annotations

import json
import math
import secrets
import sqlite3
import time
import uuid
from typing import Any

from . import config, routes

KEEP_S = 24 * 3600         # sent quick messages (and positions) are deleted after this
LAST_S = 24 * 3600         # a group is deleted this long after its last trip
TOGETHER_M = 2000          # "travelling together": within this many metres...
MOVING_MPS = 3.0           # ...and both going faster than this (about 11 km/h)
HERE_FRESH_S = 5 * 60      # a phone's position counts for this long
MAX_GROUPS = 10            # per user
MAX_MEMBERS = 20
MAX_MESSAGES = 12
MAX_TEXT = 80
MAX_AHEAD_S = 60 * 86400   # a first ride date can be up to this far ahead
MAX_MAP_KM = 1000          # the farthest "show buddies within" choice
CODE_LEN = 4

DEFAULT_MESSAGES = [
    {"text": "Stopping for fuel", "position": False, "sos": False},
    {"text": "Need a break", "position": False, "sos": False},
    {"text": "Object on the road, watch out", "position": True, "sos": False},
    {"text": "Police ahead", "position": True, "sos": False},
    {"text": "I've been pulled over by the police", "position": True, "sos": False},
    {"text": "Running late, go on without me", "position": False, "sos": False},
    {"text": "S.O.S. I need help", "position": True, "sos": True},
]

_ready: set[str] = set()   # databases already set up


def _db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    path = str(config.DATA_DIR / "history.db")
    c = sqlite3.connect(path)
    if path in _ready:
        return c
    c.execute("""CREATE TABLE IF NOT EXISTS grp (
        id TEXT PRIMARY KEY, name TEXT, code TEXT UNIQUE, owner TEXT, created INTEGER, messages TEXT,
        active INTEGER)""")
    c.execute("""CREATE TABLE IF NOT EXISTS grp_member (
        grp TEXT, profile TEXT, joined INTEGER, PRIMARY KEY (grp, profile))""")
    c.execute("""CREATE TABLE IF NOT EXISTS grp_msg (
        id INTEGER PRIMARY KEY AUTOINCREMENT, grp TEXT, sender TEXT, sender_name TEXT, text TEXT,
        sos INTEGER, lat REAL, lon REAL, ts INTEGER)""")
    # Groups from the first 0.11 builds: no "active" column, 8-letter codes.
    if "active" not in [r[1] for r in c.execute("PRAGMA table_info(grp)")]:
        c.execute("ALTER TABLE grp ADD COLUMN active INTEGER")
    if "first_ride" not in [r[1] for r in c.execute("PRAGMA table_info(grp)")]:
        c.execute("ALTER TABLE grp ADD COLUMN first_ride INTEGER")
    if "share" not in [r[1] for r in c.execute("PRAGMA table_info(grp_member)")]:   # 0.13: the group map
        c.execute("ALTER TABLE grp_member ADD COLUMN share INTEGER DEFAULT 0")
        c.execute("ALTER TABLE grp_member ADD COLUMN map_km INTEGER DEFAULT 0")
    if "route" not in [r[1] for r in c.execute("PRAGMA table_info(grp)")]:   # 0.14: shared routes
        c.execute("ALTER TABLE grp ADD COLUMN route TEXT")
    c.execute("UPDATE grp SET active=created WHERE active IS NULL")
    for (gid,) in c.execute("SELECT id FROM grp WHERE length(code) != ?", (CODE_LEN,)).fetchall():
        c.execute("UPDATE grp SET code=? WHERE id=?", (_code(c), gid))
    c.commit()
    _ready.add(path)
    return c


def _code(c: sqlite3.Connection) -> str:
    """A 4-digit code no other group has."""
    used = {r[0] for r in c.execute("SELECT code FROM grp")}
    if len(used) >= 9000:
        raise GroupError("too many groups on this server")
    while True:
        code = f"{secrets.randbelow(10 ** CODE_LEN):0{CODE_LEN}d}"
        if code not in used:
            return code


def clean_code(s: str) -> str:
    """What someone typed or scanned, as a code: "12 34", "pillion://join/1234" -> "1234"."""
    return "".join(ch for ch in str(s or "") if ch.isdigit())[-CODE_LEN:]


def _clean_messages(items: Any) -> list[dict]:
    out = []
    for m in items if isinstance(items, list) else []:
        if not isinstance(m, dict):
            continue
        text = " ".join(str(m.get("text") or "").split())[:MAX_TEXT]
        if not text:
            continue
        sos = bool(m.get("sos"))
        out.append({"id": str(m.get("id") or uuid.uuid4().hex[:8])[:16], "text": text,
                    "position": bool(m.get("position")) or sos, "sos": sos})
    return out[:MAX_MESSAGES]


def _clean_first_ride(v: Any) -> int | None:
    """The end of the first ride's day (unix seconds, worked out by the phone or
    browser in its own time zone). 0, empty or past: no date."""
    try:
        t = int(float(v or 0))
    except (TypeError, ValueError):
        raise GroupError("that first ride date isn't a date")
    if t <= time.time():
        return None
    if t > time.time() + MAX_AHEAD_S:
        raise GroupError("pick a first ride date within the next 60 days")
    return t


def _ends(active: int, first_ride: int | None) -> int:
    return max(active + LAST_S, first_ride or 0)


def _clean_name(s: Any) -> str:
    return " ".join(str(s or "").split())[:40]


def _names(cfg: dict) -> dict[str, str]:
    return {p["id"]: p.get("name") or "Someone" for p in cfg["profiles"]}


_COLS = "g.id, g.name, g.code, g.owner, g.created, g.messages, g.active, g.first_ride, g.route"


def _view(c: sqlite3.Connection, cfg: dict, row: tuple, me: str) -> dict:
    gid, name, code, owner, created, messages, active, first_ride, route = row
    names = _names(cfg)
    rows = c.execute("SELECT profile, share, map_km FROM grp_member WHERE grp=? ORDER BY joined", (gid,)).fetchall()
    members = [{"id": pid, "name": names.get(pid, "Someone"), "owner": pid == owner, "me": pid == me,
                "sharing": bool(share)} for pid, share, _ in rows if pid in names]
    mine_ = next((r for r in rows if r[0] == me), (me, 0, 0))
    return {"id": gid, "name": name, "code": code, "owner": owner == me, "members": members,
            "share": bool(mine_[1]), "map_km": mine_[2] or 0,
            "max_members": MAX_MEMBERS, "messages": json.loads(messages or "[]"),
            "created": created, "last_trip": active if active != created else None,
            "first_ride": first_ride, "ends": _ends(active or created, first_ride),
            "route": _route_summary(route)}


def expire() -> list[str]:
    """Delete groups whose last trip was over a day ago (and whose first ride
    day is over). Returns their names."""
    now = int(time.time())
    with _db() as c:
        gone = c.execute("SELECT id, name FROM grp WHERE MAX(active + ?, COALESCE(first_ride, 0)) < ?",
                         (LAST_S, now)).fetchall()
        for gid, _ in gone:
            _delete(c, gid)
    return [n for _, n in gone]


def _delete(c: sqlite3.Connection, gid: str) -> None:
    c.execute("DELETE FROM grp WHERE id=?", (gid,))
    c.execute("DELETE FROM grp_member WHERE grp=?", (gid,))
    c.execute("DELETE FROM grp_msg WHERE grp=?", (gid,))


def mine(cfg: dict, me: str) -> list[dict]:
    """The groups [me] is in."""
    expire()
    with _db() as c:
        rows = c.execute(f"SELECT {_COLS} FROM grp g JOIN grp_member m ON m.grp = g.id "
                         "WHERE m.profile=? ORDER BY m.joined", (me,)).fetchall()
        return [_view(c, cfg, r, me) for r in rows]


def _member(c: sqlite3.Connection, gid: str, me: str) -> tuple | None:
    if not c.execute("SELECT 1 FROM grp_member WHERE grp=? AND profile=?", (gid, me)).fetchone():
        return None
    return c.execute(f"SELECT {_COLS} FROM grp g WHERE g.id=?", (gid,)).fetchone()


class GroupError(Exception):
    pass


def _room_for_me(c: sqlite3.Connection, me: str) -> None:
    if c.execute("SELECT COUNT(*) FROM grp_member WHERE profile=?", (me,)).fetchone()[0] >= MAX_GROUPS:
        raise GroupError(f"you're already in {MAX_GROUPS} groups")


def create(cfg: dict, me: str, name: str, messages: Any = None, first_ride: Any = None) -> dict:
    """Start a group, with its name, quick messages (the usual ones if none
    are given) and maybe a first ride date. [me] owns it."""
    name = _clean_name(name) or "Buddies"
    first = _clean_first_ride(first_ride)
    if messages is None:
        msgs = _clean_messages([{**m, "id": uuid.uuid4().hex[:8]} for m in DEFAULT_MESSAGES])
    else:
        msgs = _clean_messages(messages)
        if not msgs:
            raise GroupError("add at least one quick message")
    with _db() as c:
        _room_for_me(c, me)
        gid, now = uuid.uuid4().hex[:12], int(time.time())
        c.execute("INSERT INTO grp (id, name, code, owner, created, messages, active, first_ride) "
                  "VALUES (?,?,?,?,?,?,?,?)", (gid, name, _code(c), me, now, json.dumps(msgs), now, first))
        c.execute("INSERT INTO grp_member (grp, profile, joined) VALUES (?,?,?)", (gid, me, now))
        return _view(c, cfg, _member(c, gid, me), me)


def join(cfg: dict, me: str, code: str) -> dict:
    code = clean_code(code)
    expire()
    with _db() as c:
        row = c.execute("SELECT id FROM grp WHERE code=?", (code,)).fetchone() if len(code) == CODE_LEN else None
        if not row:
            raise GroupError("no group has that code (it may have ended)")
        gid = row[0]
        if not _member(c, gid, me):
            _room_for_me(c, me)
            if c.execute("SELECT COUNT(*) FROM grp_member WHERE grp=?", (gid,)).fetchone()[0] >= MAX_MEMBERS:
                raise GroupError(f"that group is full ({MAX_MEMBERS} people)")
            c.execute("INSERT INTO grp_member (grp, profile, joined) VALUES (?,?,?)", (gid, me, int(time.time())))
        return _view(c, cfg, _member(c, gid, me), me)


def _owned(c: sqlite3.Connection, gid: str, me: str, what: str) -> tuple:
    row = _member(c, gid, me)
    if not row:
        raise GroupError("no such group (it may have ended)")
    if row[3] != me:
        raise GroupError(f"only the person who started the group can {what}")
    return row


def update(cfg: dict, me: str, gid: str, body: dict) -> dict:
    """Rename the group, change its quick messages or first ride date, or give
    it a new code. Only its owner can."""
    with _db() as c:
        row = _owned(c, gid, me, "change it")
        if "name" in body:
            c.execute("UPDATE grp SET name=? WHERE id=?", (_clean_name(body.get("name")) or row[1], gid))
        if "messages" in body:
            msgs = _clean_messages(body["messages"])
            if not msgs:
                raise GroupError("a group needs at least one quick message")
            c.execute("UPDATE grp SET messages=? WHERE id=?", (json.dumps(msgs), gid))
        if "first_ride" in body:
            c.execute("UPDATE grp SET first_ride=? WHERE id=?", (_clean_first_ride(body["first_ride"]), gid))
        if body.get("new_code"):
            c.execute("UPDATE grp SET code=? WHERE id=?", (_code(c), gid))
        return _view(c, cfg, _member(c, gid, me), me)


def set_mine(cfg: dict, me: str, gid: str, body: dict) -> dict:
    """[me]'s own choices for a group: {share: show me on the group map while
    I'm on the road, map_km: show buddies within this many km (0: any distance)}."""
    with _db() as c:
        if not _member(c, gid, me):
            raise GroupError("no such group (it may have ended)")
        if "share" in body:
            c.execute("UPDATE grp_member SET share=? WHERE grp=? AND profile=?", (1 if body["share"] else 0, gid, me))
        if "map_km" in body:
            try:
                km = int(float(body["map_km"] or 0))
            except (TypeError, ValueError):
                raise GroupError("that distance isn't a number")
            c.execute("UPDATE grp_member SET map_km=? WHERE grp=? AND profile=?",
                      (max(0, min(km, MAX_MAP_KM)), gid, me))
        return _view(c, cfg, _member(c, gid, me), me)


def end(me: str, gid: str) -> str:
    """The owner ends the group for everyone. Returns its name."""
    with _db() as c:
        row = _owned(c, gid, me, "end it")
        _delete(c, gid)
        return row[1]


def remove_member(cfg: dict, me: str, gid: str, who: str) -> None:
    """Leave (who == me), or the owner removes someone. The last one out
    deletes the group; if the owner leaves, the longest-standing member takes over."""
    with _db() as c:
        row = _member(c, gid, me)
        if not row:
            raise GroupError("no such group (it may have ended)")
        if who != me and row[3] != me:
            raise GroupError("only the person who started the group can remove people")
        c.execute("DELETE FROM grp_member WHERE grp=? AND profile=?", (gid, who))
        _tidy(c, gid, row[3])


def _tidy(c: sqlite3.Connection, gid: str, owner: str) -> None:
    left = c.execute("SELECT profile FROM grp_member WHERE grp=? ORDER BY joined", (gid,)).fetchall()
    if not left:
        _delete(c, gid)
    elif owner not in [p for (p,) in left]:
        c.execute("UPDATE grp SET owner=? WHERE id=?", (left[0][0], gid))


def forget_profile(pid: str) -> None:
    """A user was removed from the server: out of every group."""
    _here.pop(pid, None)
    with _db() as c:
        for gid, owner in c.execute("SELECT g.id, g.owner FROM grp g JOIN grp_member m ON m.grp=g.id "
                                    "WHERE m.profile=?", (pid,)).fetchall():
            c.execute("DELETE FROM grp_member WHERE grp=? AND profile=?", (gid, pid))
            _tidy(c, gid, owner)
        c.execute("DELETE FROM grp_msg WHERE sender=?", (pid,))


# ---------------------------------------------------------------- travelling together

# profile -> (lat, lon, speed m/s, when, heading degrees or None). Memory only, never saved.
_here: dict[str, tuple] = {}


def _metres(a: tuple, b: tuple) -> float:
    r = 6_371_000.0
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dp, dl = p2 - p1, math.radians(b[1] - a[1])
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(h))


def here(me: str, lat: Any, lon: Any, speed: Any, heading: Any = None) -> list[str]:
    """A phone on the road says where it is. Every group of [me]'s with
    another member within 2 km, both moving, has a trip now and lasts another
    day. Returns those groups' ids."""
    try:
        h = float(heading) % 360 if heading is not None else None
        fix = (float(lat), float(lon), float(speed or 0), time.time(), h)
    except (TypeError, ValueError):
        return []
    if not (-90 <= fix[0] <= 90 and -180 <= fix[1] <= 180):
        return []
    now = fix[3]
    for pid in [p for p, f in _here.items() if f[3] < now - HERE_FRESH_S]:
        del _here[pid]
    _here[me] = fix
    if fix[2] < MOVING_MPS:
        return []
    together = []
    with _db() as c:
        for (gid,) in c.execute("SELECT grp FROM grp_member WHERE profile=?", (me,)).fetchall():
            for (pid,) in c.execute("SELECT profile FROM grp_member WHERE grp=? AND profile!=?", (gid, me)):
                f = _here.get(pid)
                if f and f[2] >= MOVING_MPS and _metres(fix, f) <= TOGETHER_M:
                    together.append(gid)
                    break
        for gid in together:
            c.execute("UPDATE grp SET active=? WHERE id=? AND active < ?", (int(now), gid, int(now) - 60))
    return together


def gone(me: str) -> None:
    """[me]'s phone left the road: off every group map now."""
    _here.pop(me, None)


def positions(cfg: dict, me: str, gid: str) -> dict:
    """The group map for [me]: where the members showing theirs are, if [me]
    shows theirs too, within [me]'s distance limit. Positions over 5 minutes
    old are left out."""
    now = time.time()
    with _db() as c:
        grow = _member(c, gid, me)
        if not grow:
            raise GroupError("no such group (it may have ended)")
        rows = c.execute("SELECT profile, share, map_km FROM grp_member WHERE grp=?", (gid,)).fetchall()
    ln = _line(gid, grow[8])
    mine_ = next(r for r in rows if r[0] == me)
    names = _names(cfg)

    def spot(pid: str) -> dict | None:
        f = _here.get(pid)
        if not f or f[3] < now - HERE_FRESH_S:
            return None
        return {"id": pid, "name": names.get(pid, "Someone"), "lat": round(f[0], 6), "lon": round(f[1], 6),
                "speed": round(f[2], 1), "heading": None if f[4] is None else round(f[4]), "age": int(now - f[3])}

    me_spot = spot(me)
    out = {"sharing": bool(mine_[1]), "map_km": mine_[2] or 0, "me": me_spot, "buddies": [],
           "others_sharing": sum(1 for pid, share, _ in rows if share and pid != me and pid in names),
           "route_updated": ln[0] if ln else None}
    if ln and me_spot:
        # Where I am on the route, and the next stop ahead (your own position
        # is always yours to see, shared or not).
        _on_route(ln, me_spot)
        if not me_spot["off_route"]:
            nxt = next((st for st in ln[3] if st["along_m"] > me_spot["along_m"] + 150), None)
            if nxt:
                me_spot["next_stop"] = {"name": nxt["name"], "lat": nxt["lat"], "lon": nxt["lon"],
                                        "metres": nxt["along_m"] - me_spot["along_m"]}
    if not mine_[1]:
        return out
    for pid, share, _ in rows:
        if pid == me or not share or pid not in names:
            continue
        b = spot(pid)
        if not b:
            continue
        if mine_[2] and me_spot and _metres((me_spot["lat"], me_spot["lon"]), (b["lat"], b["lon"])) > mine_[2] * 1000:
            continue
        if ln:
            _on_route(ln, b)
        out["buddies"].append(b)
    return out


# ---------------------------------------------------------------- shared routes

# gid -> (updated, line, cumulative metres, stops with "along_m")
_lines: dict[str, tuple] = {}


def _route_summary(raw: str | None) -> dict | None:
    if not raw:
        return None
    r = json.loads(raw)
    out = {k: r.get(k) for k in ("name", "stops", "distance_m", "duration_s", "updated", "by", "from_gpx",
                                 "avoid", "has_highway", "has_toll", "has_ferry", "avoid_ignored", "router")}
    out["avoid"] = out["avoid"] or []
    out["points"] = len(r.get("line") or [])
    return out


def check_owner(me: str, gid: str) -> str:
    """Only the group's owner may change its route. Returns the group's name."""
    with _db() as c:
        return _owned(c, gid, me, "change the route")[1]


def set_route(cfg: dict, me: str, gid: str, route: dict | None) -> dict:
    """The owner sets the group's route ({name, stops, line, distance_m,
    duration_s, from_gpx, avoid, has_highway, ...}), or with None takes it away."""
    with _db() as c:
        _owned(c, gid, me, "change the route")
        if route is None:
            c.execute("UPDATE grp SET route=NULL WHERE id=?", (gid,))
        else:
            keep = {k: route.get(k) for k in ("name", "stops", "line", "distance_m", "duration_s", "from_gpx",
                                              "avoid", "has_highway", "has_toll", "has_ferry", "avoid_ignored", "router")}
            keep["line"] = [list(p) for p in keep.get("line") or []]
            keep.update(updated=int(time.time()), by=_names(cfg).get(me, "Someone"))
            c.execute("UPDATE grp SET route=? WHERE id=?", (json.dumps(keep, separators=(",", ":")), gid))
        _lines.pop(gid, None)
        return _view(c, cfg, _member(c, gid, me), me)


def route(me: str, gid: str) -> dict | None:
    """The group's route with its line ([[lat, lon], ...]), or None."""
    with _db() as c:
        row = _member(c, gid, me)
    if not row:
        raise GroupError("no such group (it may have ended)")
    if not row[8]:
        return None
    return {**_route_summary(row[8]), "line": json.loads(row[8]).get("line") or [], "group": row[1]}


def _line(gid: str, raw: str | None) -> tuple | None:
    if not raw:
        return None
    r = json.loads(raw)
    hit = _lines.get(gid)
    if hit and hit[0] == r.get("updated"):
        return hit
    line = [tuple(p) for p in r.get("line") or []]
    if len(line) < 2:
        return None
    cum = routes.cumulative(line)
    stops = [{**s, "along_m": round(routes.project(line, cum, (s["lat"], s["lon"]))[0])} for s in r.get("stops") or []]
    hit = (r.get("updated"), line, cum, stops)
    _lines[gid] = hit
    return hit


def _on_route(ln: tuple, spot: dict) -> None:
    """Adds along_m / off_m (and off_route) to a map spot."""
    along, off = routes.project(ln[1], ln[2], (spot["lat"], spot["lon"]))
    spot["along_m"], spot["off_m"] = round(along), round(off)
    spot["off_route"] = off > routes.OFF_ROUTE_M


# ---------------------------------------------------------------- quick messages

def send(cfg: dict, me: str, gid: str, msg_id: str, lat: float | None, lon: float | None) -> dict:
    """[me] sends one of the group's quick messages. The position goes only if
    the message says so."""
    with _db() as c:
        row = _member(c, gid, me)
        if not row:
            raise GroupError("no such group (it may have ended)")
        m = next((m for m in json.loads(row[5] or "[]") if m["id"] == msg_id), None)
        if not m:
            raise GroupError("that quick message has changed")
        pos = m["position"] and lat is not None and lon is not None
        name = _names(cfg).get(me, "Someone")
        cur = c.execute("INSERT INTO grp_msg (grp, sender, sender_name, text, sos, lat, lon, ts) VALUES (?,?,?,?,?,?,?,?)",
                        (gid, me, name, m["text"], 1 if m["sos"] else 0,
                         float(lat) if pos else None, float(lon) if pos else None, int(time.time() * 1000)))
        c.execute("DELETE FROM grp_msg WHERE ts < ?", (int((time.time() - KEEP_S) * 1000),))
        return {"id": cur.lastrowid, "group": row[1], "text": m["text"]}


def latest_id() -> int:
    with _db() as c:
        return c.execute("SELECT COALESCE(MAX(id), 0) FROM grp_msg").fetchone()[0]


def inbox(me: str, after: int, since_ms: int) -> list[dict]:
    """Quick messages to [me] (from their groups, not their own) newer than
    message [after] and sent after [since_ms]."""
    with _db() as c:
        rows = c.execute(
            "SELECT q.id, q.grp, g.name, q.sender_name, q.text, q.sos, q.lat, q.lon, q.ts FROM grp_msg q "
            "JOIN grp g ON g.id = q.grp JOIN grp_member m ON m.grp = q.grp AND m.profile = ? "
            "WHERE q.id > ? AND q.ts >= ? AND q.sender != ? ORDER BY q.id LIMIT 50",
            (me, after, since_ms, me)).fetchall()
    return [{"id": i, "group_id": g, "group": gn, "from": f, "text": t, "sos": bool(s),
             "lat": la, "lon": lo, "ts": ts} for i, g, gn, f, t, s, la, lo, ts in rows]
