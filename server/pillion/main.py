"""Pillion server: AI replies, calendars and Home Assistant buttons for riders.

Three sets of endpoints:
  /api/...    the phone app (each rider's phone key)
  /rider/...  each rider's own settings page; public, signed in with a
              one-time link from the phone app (or from the admin)
  /, /admin/  the admin page; home network only, plus a password
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import io
import json
import logging
import os
import secrets
import sqlite3
import time
from collections import defaultdict, deque
from datetime import datetime
from pathlib import Path

import segno
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse, Response

from . import agenda, ai, config, groups, ha, learn, ride, routes, trips

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("pillion")

app = FastAPI(title="Pillion", docs_url=None, redoc_url=None, openapi_url=None)
STATIC = Path(__file__).parent / "static"
ADMIN_PASSWORD = os.environ.get("PILLION_ADMIN_PASSWORD", "")
# The admin page is home-network only: requests that came in through a
# Cloudflare tunnel carry Cf-Ray / Cf-Connecting-Ip headers and are turned away.
ADMIN_VIA_TUNNEL = os.environ.get("PILLION_ADMIN_VIA_TUNNEL", "").lower() in ("1", "true", "yes")

COOKIE = "pillion_rider"
SESSION_DAYS = 30
LINK_MINUTES = 10
MAX_BODY = 256_000
MAX_GPX_BODY = 6_000_000  # a GPX file for a group route


# ---------------------------------------------------------------- storage

DB = config.DATA_DIR / "history.db"


def _db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(DB)
    c.execute("""CREATE TABLE IF NOT EXISTS msg (
        profile TEXT, thread TEXT, sender TEXT, me INTEGER, text TEXT, ts INTEGER,
        UNIQUE(profile, thread, sender, text, ts))""")
    c.execute("""CREATE TABLE IF NOT EXISTS device (
        profile TEXT, id TEXT, name TEXT, version TEXT, mode TEXT, ip TEXT,
        first_seen INTEGER, last_seen INTEGER, PRIMARY KEY (profile, id))""")
    # Sign-in links and sessions for the rider page. Only hashes are stored.
    c.execute("CREATE TABLE IF NOT EXISTS login (hash TEXT PRIMARY KEY, profile TEXT, expires INTEGER)")
    c.execute("""CREATE TABLE IF NOT EXISTS session (hash TEXT PRIMARY KEY, profile TEXT, created INTEGER,
        expires INTEGER, agent TEXT)""")
    return c


def _h(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def _prof(cfg: dict, pid: str) -> dict | None:
    return next((p for p in cfg["profiles"] if p["id"] == pid), None)


# ---------------------------------------------------------------- auth

def _client_ip(request: Request) -> str:
    return request.headers.get("cf-connecting-ip") or (request.client.host if request.client else "?")


def _via_tunnel(request: Request) -> bool:
    return "cf-ray" in request.headers or "cf-connecting-ip" in request.headers


def _https(request: Request) -> bool:
    return request.headers.get("x-forwarded-proto", request.url.scheme) == "https"


_failures: dict[str, deque] = defaultdict(deque)
FAIL_LIMIT, FAIL_WINDOW = 10, 600


def _too_many_failures(ip: str) -> bool:
    q = _failures[ip]
    while q and q[0] < time.time() - FAIL_WINDOW:
        q.popleft()
    return len(q) >= FAIL_LIMIT


def phone_auth(request: Request) -> tuple[dict, dict]:
    """Every phone call carries its rider's key. Returns (config, profile)."""
    ip = _client_ip(request)
    if _too_many_failures(ip):
        raise HTTPException(429, "too many bad keys, try later")
    cfg = config.load()
    got = request.headers.get("Authorization", "").removeprefix("Bearer ").strip()
    prof = config.profile_for_token(cfg, got)
    if not prof:
        _failures[ip].append(time.time())
        log.warning("bad phone key from %s", ip)
        raise HTTPException(401, "bad key")
    _seen(prof["id"], request, ip)
    return cfg, prof


def admin_auth(request: Request) -> dict:
    """The admin page: home network only, plus a password if PILLION_ADMIN_PASSWORD is set."""
    if _via_tunnel(request) and not ADMIN_VIA_TUNNEL:
        raise HTTPException(404)
    if ADMIN_PASSWORD:
        ip = _client_ip(request)
        if _too_many_failures(ip):
            raise HTTPException(429, "too many attempts, try later")
        h = request.headers.get("Authorization", "")
        ok = False
        if h.startswith("Basic "):
            try:
                _, pw = base64.b64decode(h[6:]).decode().split(":", 1)
                ok = secrets.compare_digest(pw, ADMIN_PASSWORD)
            except Exception:
                ok = False
        if not ok:
            if h:
                _failures[ip].append(time.time())
            raise HTTPException(401, "login needed", headers={"WWW-Authenticate": 'Basic realm="Pillion"'})
    return config.load()


def rider_auth(request: Request) -> tuple[dict, dict, str]:
    """A rider signed in to their settings page. Returns (config, profile, session hash).

    Changes must carry the X-Pillion header: a cross-site page can't add it
    without a CORS preflight, which this server never allows, so another site
    can't make a signed-in rider's browser change their settings."""
    if request.method not in ("GET", "HEAD") and request.headers.get("x-pillion") != "1":
        raise HTTPException(403, "missing request header")
    sid = request.cookies.get(COOKIE, "")
    if not sid:
        raise HTTPException(401, "not signed in")
    with _db() as c:
        row = c.execute("SELECT profile, expires FROM session WHERE hash=?", (_h(sid),)).fetchone()
        if not row or row[1] < time.time():
            raise HTTPException(401, "not signed in")
        # Sliding expiry: in use = stays signed in.
        if row[1] - time.time() < (SESSION_DAYS - 1) * 86400:
            c.execute("UPDATE session SET expires=? WHERE hash=?", (int(time.time()) + SESSION_DAYS * 86400, _h(sid)))
    cfg = config.load()
    prof = _prof(cfg, row[0])
    if not prof:
        raise HTTPException(401, "this user no longer exists")
    return cfg, prof, _h(sid)


@app.middleware("http")
async def guard(request: Request, call_next):
    limit = MAX_GPX_BODY if request.url.path.endswith("/route/gpx") else MAX_BODY
    if int(request.headers.get("content-length") or 0) > limit:
        return JSONResponse({"detail": "request too big"}, status_code=413)
    resp = await call_next(request)
    resp.headers["X-Content-Type-Options"] = "nosniff"
    resp.headers["X-Frame-Options"] = "DENY"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.headers.setdefault("Cache-Control", "no-store")  # the favicon sets its own
    if resp.headers.get("content-type", "").startswith("text/html"):
        resp.headers["Content-Security-Policy"] = (
            "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
            "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        if _https(request):
            resp.headers["Strict-Transport-Security"] = "max-age=31536000"
    return resp


# ---------------------------------------------------------------- sign-in links

def _base_url(cfg: dict, request: Request) -> str:
    if cfg.get("public_url"):
        return cfg["public_url"].rstrip("/")
    host = request.headers.get("host", "")
    return f"{'https' if _https(request) else 'http'}://{host}"


def _make_link(cfg: dict, request: Request, pid: str) -> dict:
    """A one-time sign-in link for a rider's settings page, good for 10 minutes."""
    t = secrets.token_urlsafe(32)
    with _db() as c:
        c.execute("DELETE FROM login WHERE expires < ?", (int(time.time()),))
        c.execute("INSERT INTO login VALUES (?,?,?)", (_h(t), pid, int(time.time()) + LINK_MINUTES * 60))
    url = f"{_base_url(cfg, request)}/rider/login?t={t}"
    buf = io.BytesIO()
    segno.make(url, error="m").save(buf, kind="svg", scale=4, border=2, dark="#111418", light="#ffffff",
                                     xmldecl=False)
    return {"url": url, "qr": buf.getvalue().decode(), "minutes": LINK_MINUTES}


# ---------------------------------------------------------------- chat history
# Phones from 0.9.0 keep each conversation themselves (for the hours the rider
# set per app) and send all of it ("history": true). Older phones only send what
# a notification carries, so for them the server merges in what it has seen.
# Either way the server's copy is deleted after the app's keep time.

HISTORY_LINES = 60     # most lines of a conversation the AI is given
HISTORY_CHARS = 6000   # and most characters (the small models have 8K tokens)


def _when(ts: int) -> str | None:
    return time.strftime("%a %H:%M", time.localtime(ts / 1000)) if ts else None


def prune_messages(prof: dict, c: sqlite3.Connection) -> None:
    """Delete this rider's stored messages older than each app's keep time."""
    now_ms = int(time.time() * 1000)
    names = {m["name"]: k for k, m in config.APP_CATALOG.items()}
    for (prefix,) in c.execute("SELECT DISTINCT substr(thread, 1, instr(thread, '|')) FROM msg WHERE profile=?",
                               (prof["id"],)).fetchall():
        key = names.get(prefix.rstrip("|"))
        hours = config.keep_hours(prof, key) if key else config.APP_RULE_DEFAULTS["keep_hours"]
        c.execute("DELETE FROM msg WHERE profile=? AND substr(thread, 1, length(?))=? AND ts<?",
                  (prof["id"], prefix, prefix, now_ms - hours * 3600_000))


@app.on_event("startup")
async def _prune_hourly() -> None:
    """Also delete old messages for riders who aren't riding."""
    async def loop():
        while True:
            try:
                cfg = config.load()
                with _db() as c:
                    for p in cfg["profiles"]:
                        prune_messages(p, c)
                    # Riders that no longer exist.
                    ids = [p["id"] for p in cfg["profiles"]]
                    c.execute(f"DELETE FROM msg WHERE profile NOT IN ({','.join('?' * len(ids)) or 'NULL'})", ids)
            except Exception as e:
                log.warning("pruning messages failed: %r", e)
            await asyncio.sleep(3600)
    asyncio.create_task(loop())


def _fit(lines: list[dict]) -> list[dict]:
    """The newest lines that fit the AI's budget."""
    out, size = [], 0
    for m in reversed(lines[-HISTORY_LINES:]):
        size += len(m.get("text") or "")
        if out and size > HISTORY_CHARS:
            break
        out.append(m)
    return out[::-1]


def remember_and_merge(prof: dict, req: dict) -> list[dict]:
    thread = f"{req.get('app')}|{req.get('conversation') or req.get('sender')}"
    key = config.app_key(req.get("app") or "")
    keep = config.keep_hours(prof, key) if key else config.APP_RULE_DEFAULTS["keep_hours"]
    sent = [m for m in req.get("messages", []) if isinstance(m, dict)]
    with _db() as c:
        # Only for older phones: newer ones keep the conversation themselves.
        if keep and not req.get("history"):
            for m in sent:
                if m.get("gap"):
                    continue
                c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?,?)",
                          (prof["id"], thread, m.get("sender", ""), 1 if m.get("me") else 0, m.get("text", ""),
                           int(m.get("ts") or 0)))
        prune_messages(prof, c)
        if req.get("history"):
            rows = None  # the phone sent the whole conversation
        else:
            rows = c.execute("SELECT sender, me, text, ts FROM msg WHERE profile=? AND thread=? "
                             "ORDER BY ts DESC LIMIT ?", (prof["id"], thread, HISTORY_LINES)).fetchall()
    if rows is None or not rows:
        lines = [{"sender": m.get("sender", ""), "me": bool(m.get("me")), "text": m.get("text", ""),
                  "ts": int(m.get("ts") or 0), "gap": bool(m.get("gap"))} for m in sent]
    else:
        lines = [{"sender": s, "me": bool(me), "text": t, "ts": ts} for s, me, t, ts in reversed(rows)]
    for m in lines:
        m["time"] = _when(m["ts"])
    return _fit(lines)


def record_sent(prof: dict, app_name: str, conversation: str, text: str) -> None:
    key = config.app_key(app_name)
    if key and not config.keep_hours(prof, key):
        return
    with _db() as c:
        c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?,?)",
                  (prof["id"], f"{app_name}|{conversation}", "me", 1, text, int(time.time() * 1000)))


# ---------------------------------------------------------------- devices
# Each phone sends a random id, its model, the app version and what it is
# doing (car / phone / testing / idle). While active it checks in every minute, so
# "seen in the last ONLINE_S seconds and not idle" means online.

ONLINE_S = 150


def _hdr(request: Request, name: str, limit: int = 80) -> str:
    v = request.headers.get(name, "")
    return "".join(ch for ch in v if ch.isprintable())[:limit].strip()


def _seen(profile_id: str, request: Request, ip: str) -> None:
    dev = _hdr(request, "x-pillion-device", 64) or "unknown"
    name = _hdr(request, "x-pillion-device-name") or ("Pillion app 0.1.0 or older" if dev == "unknown" else "Phone")
    now = int(time.time())
    try:
        with _db() as c:
            c.execute("""INSERT INTO device VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT(profile, id) DO UPDATE SET name=excluded.name, version=excluded.version,
                mode=excluded.mode, ip=excluded.ip, last_seen=excluded.last_seen""",
                      (profile_id, dev, name, _hdr(request, "x-pillion-version", 20),
                       _hdr(request, "x-pillion-mode", 10) or "?", ip, now, now))
    except Exception as e:  # never fail a phone request over bookkeeping
        log.warning("device record failed: %r", e)


def _device_rows(pid: str | None = None) -> dict[str, list[dict]]:
    now = int(time.time())
    with _db() as c:
        rows = c.execute("SELECT profile, id, name, version, mode, ip, first_seen, last_seen FROM device "
                         + ("WHERE profile=? " if pid else "") + "ORDER BY last_seen DESC",
                         (pid,) if pid else ()).fetchall()
    out: dict[str, list[dict]] = defaultdict(list)
    for prof, dev, name, ver, mode, ip, first, last in rows:
        out[prof].append({"id": dev, "name": name, "version": ver, "mode": mode, "ip": ip,
                          "first_seen": first, "last_seen": last, "ago": now - last,
                          "online": now - last < ONLINE_S and mode in ("car", "phone", "testing")})
    return out


# ---------------------------------------------------------------- shared

async def _context(cfg: dict, prof: dict, req: dict, tz) -> dict:
    """Ride context, calendar and the people in this chat, looked up side by side."""
    loc = req.get("location")

    async def safe(coro, what):
        try:
            return await coro
        except Exception as e:  # a broken calendar or address must never stop a reply
            log.warning("%s failed: %r", what, e)
            return []

    info, events, people = await asyncio.gather(
        ride.describe(cfg, prof, loc, tz),
        safe(agenda.context(cfg, prof, req.get("calendar"), loc, tz), "calendar"),
        safe(agenda.people(cfg, prof, req.get("sender") or "", req.get("conversation") or "", loc, tz), "people"))
    if events:
        info["calendar"] = events
    nav = ride.navigation(req.get("nav"), info, events, people, datetime.now(tz))
    if nav:
        info["navigation"] = nav
    req["_people"] = people
    return info


def _clean(result: dict) -> dict:
    """Drop what's kept for training before a result leaves the server."""
    result.pop("_system", None)
    result.pop("_prompt", None)
    return result


_styling: set[str] = set()


async def _update_style(cfg: dict, prof: dict, contact: str) -> None:
    """Rewrite the rider's style notes for this person (and overall) when
    enough new replies have been sent. Runs in the background after a send."""
    for who in learn.style_due(prof["id"], contact):
        key = f"{prof['id']}|{who}"
        if key in _styling:
            continue
        _styling.add(key)
        try:
            items, n = learn.style_material(prof["id"], who)
            notes = await ai.write_style(cfg, prof, who, items)
            learn.save_style(prof["id"], who, notes, n)
            log.info("style notes for %s / %s updated from %d replies", prof["name"], who, n)
        except Exception as e:
            log.warning("style notes for %s / %s failed: %r", prof["name"], who, e)
        finally:
            _styling.discard(key)


def _phone_tz(request: Request) -> str | None:
    return _hdr(request, "x-pillion-tz", 64) or None


def _rules(prof: dict) -> dict:
    """What the phone keeps for itself: which apps, when, and who's blocked."""
    return {"apps": config.app_rules(prof), "blocked": config.blocked_list(prof)}


async def _button_views(prof: dict) -> list[dict]:
    try:
        all_states = {s["entity_id"]: s for s in await ha.states(prof)} if prof["buttons"] else {}
    except Exception as e:
        log.warning("HA states failed for %s: %r", prof["name"], e)
        all_states = {}
    return [ha.button_view(b, all_states.get(b["entity_id"])) for b in prof["buttons"]]


async def _entities(prof: dict) -> list[dict]:
    try:
        out = [{"entity_id": s["entity_id"], "name": s["attributes"].get("friendly_name", s["entity_id"]),
                "state": s["state"]}
               for s in await ha.states(prof) if s["entity_id"].split(".")[0] in ha.DOMAINS]
    except Exception as e:
        raise HTTPException(502, f"Home Assistant: {e}")
    return sorted(out, key=lambda e: e["entity_id"])


async def _try(cfg: dict, prof: dict, body: dict, tz, use: str | None) -> JSONResponse | dict:
    """A made-up message, to see what the AI would offer."""
    sender = str(body.get("sender") or "Alex")[:60]
    req = {
        "app": "WhatsApp", "conversation": sender, "sender": sender,
        "messages": [{"sender": sender, "text": str(body.get("text") or "when will you be home?")[:2000]}],
        "location": body.get("location"),
    }
    ride_info = await _context(cfg, prof, req, tz)
    try:
        result = await ai.suggest(cfg, prof, req, ride_info, body.get("provider") or None, use=use)
    except ai.AIError as e:
        return JSONResponse({"error": str(e), "ride": ride_info}, status_code=502)
    result["ride"] = ride_info
    return _clean(result)


# ---------------------------------------------------------------- phone API

@app.get("/api/health")
async def health():
    return {"ok": True}


@app.get("/api/hello")
async def hello(auth: tuple = Depends(phone_auth)):
    """The phone checks its settings work."""
    cfg, prof = auth
    return {"ok": True, "profile": prof["name"], "buttons": len(prof["buttons"]), **_rules(prof)}


@app.post("/api/suggest")
async def suggest(body: dict, request: Request, auth: tuple = Depends(phone_auth)):
    """body: {app, conversation, sender, is_group, messages:[{sender,text,ts,me}],
    location:{lat,lon,speed_mps,bearing}, answers:[{question,answer}], calendar:[...]}"""
    cfg, prof = auth
    body = dict(body)
    if config.blocked(prof, body.get("sender") or "", body.get("conversation") or ""):
        return JSONResponse({"error": "blocked"}, status_code=403)  # the phone drops it quietly
    body["messages"] = remember_and_merge(prof, body)
    round_id = learn.start_or_update(prof["id"], body)
    # What the rider sent before, and how they write: the learning part.
    body["_examples"] = learn.examples(prof["id"], body)
    body["_style"] = learn.style_notes(prof["id"], body)
    ride_info = await _context(cfg, prof, body, ride.zone(cfg, prof, _phone_tz(request)))
    try:
        result = await ai.suggest(cfg, prof, body, ride_info)
    except ai.AIError as e:
        log.warning("suggest failed: %s", e)
        return JSONResponse({"error": str(e)}, status_code=502)
    learn.offered(round_id, result, result.get("_system", ""), result.get("_prompt", ""))
    result["ride"] = ride_info
    log.info("suggest for %s via %s in %ss (%d examples)", prof["name"], result.get("provider"),
             result.get("seconds"), len(body["_examples"]))
    return _clean(result)


@app.post("/api/ping")
async def ping(auth: tuple = Depends(phone_auth)):
    """Heartbeat while Android Auto is connected (or testing). Recording
    happens in phone_auth. The reply carries the rider's rules so changes made
    on the web page reach the phone within a minute."""
    return {"ok": True, **_rules(auth[1])}


@app.get("/api/apps")
async def apps(auth: tuple = Depends(phone_auth)):
    return _rules(auth[1])


@app.post("/api/apps/{key}")
async def set_app(key: str, body: dict, auth: tuple = Depends(phone_auth)):
    """Mute / unmute one app from the car or the phone: body {"on": bool}."""
    if key not in config.APP_CATALOG:
        raise HTTPException(404, "no such app")
    cfg = config.load()  # fresh copy: edit and save in one go
    prof = _prof(cfg, auth[1]["id"])
    prof.setdefault("apps", {}).setdefault(key, {})["on"] = bool(body.get("on"))
    config.save(cfg)
    log.info("%s turned %s %s", prof["name"], config.APP_CATALOG[key]["name"], "on" if body.get("on") else "off")
    return _rules(prof)


@app.post("/api/warm")
async def warm(auth: tuple = Depends(phone_auth)):
    """Android Auto just connected: load the Ollama model and download the
    calendars now so the first message doesn't wait for them."""
    asyncio.create_task(ai.warm(*auth))
    asyncio.create_task(agenda.prefetch(*auth))
    return {"ok": True}


@app.post("/api/login-link")
async def phone_login_link(request: Request, auth: tuple = Depends(phone_auth)):
    """'My settings' in the phone app: a one-time link that opens the rider's
    settings page already signed in."""
    return _make_link(auth[0], request, auth[1]["id"])


def _keeps_own_history(request: Request) -> bool:
    """Phones from 0.9.0 keep conversations themselves."""
    try:
        return tuple(int(x) for x in _hdr(request, "x-pillion-version").split(".")[:2]) >= (0, 9)
    except ValueError:
        return False


@app.post("/api/sent")
async def sent(body: dict, request: Request, auth: tuple = Depends(phone_auth)):
    cfg, prof = auth
    conv = body.get("conversation") or body.get("sender", "")
    if not _keeps_own_history(request):
        record_sent(prof, body.get("app", ""), conv, body.get("text", ""))
    contact = learn.sent(prof["id"], body.get("app", ""), conv, body.get("text", ""))
    if contact:
        asyncio.create_task(_update_style(cfg, prof, contact))
    return {"ok": True}


# ---------------------------------------------------------------- buddy groups

_quick_event = asyncio.Event()
QUICK_FRESH_MS = 30 * 60_000   # older quick messages aren't read out to a phone that was away
JOIN_TRIES = 8                 # wrong join codes allowed per user per 10 minutes


def _wake_quick() -> None:
    """A quick message was sent: wake every phone waiting on /api/groups/inbox."""
    global _quick_event
    ev, _quick_event = _quick_event, asyncio.Event()
    ev.set()


_join_tries: dict[str, deque] = defaultdict(deque)


def _group_call(f, *args):
    try:
        return f(*args)
    except groups.GroupError as e:
        raise HTTPException(409, str(e))


def _join(cfg: dict, prof: dict, code: str) -> dict:
    """Join with a code. A few wrong codes in a row and it waits, so codes
    can't be guessed."""
    q = _join_tries[prof["id"]]
    while q and q[0] < time.time() - 600:
        q.popleft()
    if len(q) >= JOIN_TRIES:
        raise HTTPException(429, "too many wrong codes, try again in a few minutes")
    try:
        g = groups.join(cfg, prof["id"], code)
    except groups.GroupError as e:
        q.append(time.time())
        raise HTTPException(409, str(e))
    log.info("%s joined buddy group %s", prof["name"], g["name"])
    return g


def _create(cfg: dict, prof: dict, body: dict) -> dict:
    g = _group_call(groups.create, cfg, prof["id"], body.get("name") or "", body.get("messages"),
                    body.get("first_ride"))
    log.info("%s started buddy group %s", prof["name"], g["name"])
    return g


def _end(prof: dict, gid: str) -> dict:
    name = _group_call(groups.end, prof["id"], gid)
    log.info("%s ended buddy group %s", prof["name"], name)
    return {"ok": True}


def _route_call(f, *args):
    try:
        return f(*args)
    except (groups.GroupError, routes.RouteError) as e:
        raise HTTPException(409, str(e))


async def _plan_route(cfg: dict, prof: dict, gid: str, body: dict) -> dict:
    """body: {name?, stops: [{name, lat, lon}], avoid?: [highways, tolls,
    ferries]} -> the roads from the router, saved as the group's route. Only
    the group's owner."""
    gname = _route_call(groups.check_owner, prof["id"], gid)
    stops = _route_call(routes.clean_stops, body.get("stops"))
    avoid = routes.clean_avoid(body.get("avoid"))
    try:
        way = await routes.plan(cfg, stops, avoid, prof["persona"].get("vehicle") or "")
    except routes.RouteError as e:
        raise HTTPException(409, str(e))
    name = " ".join(str(body.get("name") or "").split())[:80] or f"{stops[0]['name']} to {stops[-1]['name']}"
    g = _route_call(groups.set_route, cfg, prof["id"], gid, {"name": name, "stops": stops, "from_gpx": False, "avoid": avoid, **way})
    log.info("%s set a %d-stop route for buddy group %s", prof["name"], len(stops), gname)
    return g


def _gpx_route(cfg: dict, prof: dict, gid: str, body: dict) -> dict:
    """body: {gpx: the file's text, name?}. A track in the file is used as it
    is; otherwise its route points or waypoints are the stops."""
    gname = _route_call(groups.check_owner, prof["id"], gid)
    stops, trk = _route_call(routes.parse_gpx, str(body.get("gpx") or ""))
    return stops, trk, gname


async def _gpx_save(cfg: dict, prof: dict, gid: str, body: dict) -> dict:
    stops, trk, gname = _gpx_route(cfg, prof, gid, body)
    if len(trk) >= 2:
        way = routes.from_track(trk)
    else:
        try:
            way = await routes.plan(cfg, stops, [], prof["persona"].get("vehicle") or "")
        except routes.RouteError as e:
            raise HTTPException(409, str(e))
    name = " ".join(str(body.get("name") or "").split())[:80] or f"{stops[0]['name']} to {stops[-1]['name']}"
    g = _route_call(groups.set_route, cfg, prof["id"], gid, {"name": name, "stops": stops, "from_gpx": True, **way})
    log.info("%s loaded a GPX route for buddy group %s", prof["name"], gname)
    return g


async def _ai_route(cfg: dict, prof: dict, gid: str, body: dict) -> dict:
    """body: {ask: the trip in plain words, start?: {name, lat, lon}} -> a
    route to check and change (not saved). Only the group's owner."""
    _route_call(groups.check_owner, prof["id"], gid)
    start = _route_call(routes.clean_stops, [body["start"]] if isinstance(body.get("start"), dict) else [])
    try:
        # Phones wait 110 s and Cloudflare cuts answers off at 100 s.
        out = await asyncio.wait_for(trips.make(cfg, prof, str(body.get("ask") or ""), start[0] if start else None), 95)
    except trips.TripError as e:
        raise HTTPException(409, str(e))
    except asyncio.TimeoutError:
        raise HTTPException(409, "that took too long; try again (a model that's just been loaded is slow the first time)")
    out["line"] = [list(p) for p in out["line"]]
    return {"route": out}


async def _places(q: str, lat: float | None, lon: float | None) -> dict:
    try:
        found = await routes.search(q, (lat, lon) if lat is not None and lon is not None else None)
    except routes.RouteError as e:
        raise HTTPException(503, str(e))
    return {"places": found}


def join_qr(code: str) -> str:
    """The QR code for joining: pillion://join/1234 (the Pillion app scans it,
    or the phone's camera hands it to the app)."""
    buf = io.BytesIO()
    segno.make(f"pillion://join/{code}", error="m").save(buf, kind="svg", scale=6, border=2,
                                                          dark="#111418", light="#ffffff", xmldecl=False)
    return buf.getvalue().decode()


@app.on_event("startup")
async def _expire_groups() -> None:
    """Buddy groups end a day after their last trip together."""
    async def loop():
        while True:
            try:
                for name in groups.expire():
                    log.info("buddy group %s ended: no trip together for a day", name)
            except Exception as e:
                log.warning("ending old buddy groups failed: %r", e)
            await asyncio.sleep(300)
    asyncio.create_task(loop())


@app.get("/api/groups")
async def phone_groups(auth: tuple = Depends(phone_auth)):
    """The user's buddy groups, their quick messages and join codes."""
    cfg, prof = auth
    return {"groups": groups.mine(cfg, prof["id"])}


@app.post("/api/groups")
async def phone_group_create(body: dict, auth: tuple = Depends(phone_auth)):
    """body: {name, messages: [{text, position, sos}], first_ride} (messages left out: the
    usual ones; first_ride: the end of the first ride's day, unix seconds, or left out)."""
    return _create(*auth, body)


@app.post("/api/groups/join")
async def phone_group_join(body: dict, auth: tuple = Depends(phone_auth)):
    """body: {code}: the 4 digits, or what the QR code says."""
    return _join(*auth, str(body.get("code") or ""))


@app.post("/api/groups/here")
async def phone_group_here(body: dict, auth: tuple = Depends(phone_auth)):
    """A phone on the road, about once a minute (every 15 s when it's on a group
    map): {lat, lon, speed (m/s), heading (degrees, optional)}. Kept in memory for
    a few minutes to tell when buddies travel together and for the group maps of
    members who show theirs; never saved."""
    together = groups.here(auth[1]["id"], body.get("lat"), body.get("lon"), body.get("speed"), body.get("heading"))
    return {"together": together}


@app.delete("/api/groups/here")
async def phone_group_gone(auth: tuple = Depends(phone_auth)):
    """The phone left the road: off every group map straight away."""
    groups.gone(auth[1]["id"])
    return {"ok": True}


@app.get("/api/groups/{gid}/map")
async def phone_group_map(gid: str, auth: tuple = Depends(phone_auth)):
    """Where the group's members who show theirs are (only if the user shows theirs)."""
    cfg, prof = auth
    return _group_call(groups.positions, cfg, prof["id"], gid)


@app.put("/api/groups/{gid}/me")
async def phone_group_mine(gid: str, body: dict, auth: tuple = Depends(phone_auth)):
    """The user's own choices for a group: {share?, map_km?}."""
    cfg, prof = auth
    return _group_call(groups.set_mine, cfg, prof["id"], gid, body)


@app.get("/api/groups/{gid}/route")
async def phone_group_route(gid: str, auth: tuple = Depends(phone_auth)):
    """The group's shared route with its line, or {"route": null}."""
    return {"route": _route_call(groups.route, auth[1]["id"], gid)}


@app.put("/api/groups/{gid}/route")
async def phone_group_route_set(gid: str, body: dict, auth: tuple = Depends(phone_auth)):
    """body: {name?, stops: [{name, lat, lon}]}. Only the group's owner."""
    cfg, prof = auth
    return await _plan_route(cfg, prof, gid, body)


@app.delete("/api/groups/{gid}/route")
async def phone_group_route_clear(gid: str, auth: tuple = Depends(phone_auth)):
    cfg, prof = auth
    return _route_call(groups.set_route, cfg, prof["id"], gid, None)


@app.post("/api/groups/{gid}/route/ai")
async def phone_ai_route(gid: str, body: dict, auth: tuple = Depends(phone_auth)):
    cfg, prof = auth
    return await _ai_route(cfg, prof, gid, body)


@app.get("/api/places")
async def phone_places(q: str, lat: float | None = None, lon: float | None = None, auth: tuple = Depends(phone_auth)):
    """Place search for route stops (OpenStreetMap's Nominatim, asked from here)."""
    return await _places(q, lat, lon)


@app.put("/api/groups/{gid}")
async def phone_group_update(gid: str, body: dict, auth: tuple = Depends(phone_auth)):
    """body: {name?, messages?, first_ride? (0: none), new_code?}. Only the group's owner."""
    cfg, prof = auth
    return _group_call(groups.update, cfg, prof["id"], gid, body)


@app.delete("/api/groups/{gid}")
async def phone_group_end(gid: str, auth: tuple = Depends(phone_auth)):
    """The owner ends the group for everyone."""
    return _end(auth[1], gid)


@app.delete("/api/groups/{gid}/members/{who}")
async def phone_group_remove(gid: str, who: str, auth: tuple = Depends(phone_auth)):
    """Leave (who = your own id), or the owner removes someone."""
    cfg, prof = auth
    _group_call(groups.remove_member, cfg, prof["id"], gid, who)
    return {"ok": True}


@app.post("/api/groups/{gid}/send")
async def phone_group_send(gid: str, body: dict, auth: tuple = Depends(phone_auth)):
    """body: {message: id, lat, lon}. The position is only kept if the quick
    message says it goes with it."""
    cfg, prof = auth
    try:
        out = groups.send(cfg, prof["id"], gid, str(body.get("message") or ""), body.get("lat"), body.get("lon"))
    except groups.GroupError as e:
        raise HTTPException(409, str(e))
    log.info("%s sent a quick message to %s", prof["name"], out["group"])
    _wake_quick()
    return out


@app.get("/api/groups/inbox")
async def phone_group_inbox(after: int = -1, wait: float = 25, auth: tuple = Depends(phone_auth)):
    """Quick messages from the user's buddies after message id [after]. Waits up
    to [wait] seconds for one to arrive (long poll), so they reach a phone on
    the road within a second. after=-1: a phone starting fresh."""
    cfg, prof = auth
    wait = max(0.0, min(float(wait), 55.0))  # under Cloudflare's 100 s limit
    deadline = time.monotonic() + wait
    while True:
        ev = _quick_event
        last = groups.latest_id()
        msgs = [m for m in groups.inbox(prof["id"], max(after, 0), int(time.time() * 1000) - QUICK_FRESH_MS)
                if m["id"] <= last]
        left = deadline - time.monotonic()
        if msgs or left <= 0:
            return {"last": max(after, last), "messages": msgs}
        try:
            await asyncio.wait_for(ev.wait(), timeout=left)
        except asyncio.TimeoutError:
            pass


@app.get("/api/buttons")
async def buttons(auth: tuple = Depends(phone_auth)):
    return {"buttons": await _button_views(auth[1])}


@app.post("/api/buttons/{button_id}")
async def press(button_id: str, body: dict | None = None, auth: tuple = Depends(phone_auth)):
    """Do the button's current action (e.g. open the garage if it's closed).
    body may carry {"service": ...} so a stale screen can't do the opposite."""
    cfg, prof = auth
    btn = next((b for b in prof["buttons"] if b["id"] == button_id), None)
    if not btn:
        raise HTTPException(404, "no such button")
    st = await ha.state(prof, btn["entity_id"])
    view = ha.button_view(btn, st)
    if not view["action"]:
        raise HTTPException(409, f"nothing to do while it is {view['state']}")
    wanted = (body or {}).get("service")
    if wanted and wanted != view["action"]["service"]:
        raise HTTPException(409, f"it is already {view['state']}")
    log.info("%s pressed %s (%s)", prof["name"], btn["entity_id"], view["action"]["service"])
    await ha.call(prof, btn["entity_id"].split(".")[0], view["action"]["service"], btn["entity_id"])
    await asyncio.sleep(1.0)
    return {"button": ha.button_view(btn, await ha.state(prof, btn["entity_id"]))}


# ---------------------------------------------------------------- icons

@app.get("/favicon.svg", include_in_schema=False)
@app.get("/favicon.ico", include_in_schema=False)
@app.get("/rider/favicon.svg", include_in_schema=False)
async def favicon():
    # No sign-in needed: it's just the icon, and browsers fetch it without asking.
    return FileResponse(STATIC / "favicon.svg", media_type="image/svg+xml",
                        headers={"Cache-Control": "public, max-age=86400"})


# ---------------------------------------------------------------- rider page (public)

def _rider_rev(prof: dict) -> str:
    return hashlib.sha256(json.dumps({k: prof[k] for k in config.RIDER_KEYS}, sort_keys=True).encode()).hexdigest()[:16]


@app.get("/rider")
@app.get("/rider/")
async def rider_page():
    return FileResponse(STATIC / "rider.html")


@app.get("/rider/login")
async def rider_login(t: str, request: Request):
    ip = _client_ip(request)
    if _too_many_failures(ip):
        raise HTTPException(429, "too many attempts, try later")
    with _db() as c:
        row = c.execute("SELECT profile, expires FROM login WHERE hash=?", (_h(t),)).fetchone()
        c.execute("DELETE FROM login WHERE hash=?", (_h(t),))  # one use only
        if not row or row[1] < time.time():
            _failures[ip].append(time.time())
            return RedirectResponse("/rider?link=expired", status_code=303)
        sid = secrets.token_urlsafe(32)
        c.execute("INSERT INTO session VALUES (?,?,?,?,?)",
                  (_h(sid), row[0], int(time.time()), int(time.time()) + SESSION_DAYS * 86400,
                   _hdr(request, "user-agent", 120)))
    resp = RedirectResponse("/rider", status_code=303)
    resp.set_cookie(COOKIE, sid, max_age=SESSION_DAYS * 86400, path="/rider", httponly=True,
                    secure=_https(request), samesite="strict")
    log.info("rider %s signed in from %s", row[0], ip)
    return resp


@app.get("/rider/api/me")
async def rider_me(auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    sys_ai = cfg["ai"]
    primary = next((p for p in sys_ai["providers"] if p["id"] == sys_ai.get("primary")), None)
    return {
        "profile": config.rider_view(prof),
        "rev": _rider_rev(prof),
        "presets": config.PROVIDER_PRESETS,
        "apps": {k: {"name": v["name"], "tested": v["tested"]} for k, v in config.APP_CATALOG.items()},
        "system": {
            "ai_available": bool(prof["admin"].get("allow_system_ai", True) and primary),
            "ai_name": f"{primary['name']} ({primary['model']})" if primary else "",
            "timezone": cfg.get("timezone") or "UTC",
            "geocoder": cfg["calendar"].get("geocoder", "osm"),
        },
        "devices": _device_rows(prof["id"]).get(prof["id"], []),
    }


@app.put("/rider/api/me")
async def rider_save(body: dict, auth: tuple = Depends(rider_auth)):
    _, prof, _ = auth
    if body.get("_rev") != _rider_rev(prof):
        raise HTTPException(409, "Your settings were changed somewhere else (the phone, the car or another "
                                 "browser) since this page was opened. Reload to see them; edits here will be lost.")
    cfg = config.load()  # fresh copy: edit and save in one go
    i = next(i for i, p in enumerate(cfg["profiles"]) if p["id"] == prof["id"])
    cfg["profiles"][i] = config.apply_rider_update(cfg["profiles"][i], body.get("profile") or {})
    config.save(cfg)
    ride.forget_zones(cfg["profiles"][i])
    log.info("rider %s saved their settings", cfg["profiles"][i]["name"])
    return {"ok": True, "rev": _rider_rev(cfg["profiles"][i])}


@app.post("/rider/api/test")
async def rider_test(body: dict, auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    return await _try(cfg, prof, body, ride.zone(cfg, prof, body.get("timezone")), None)


@app.get("/rider/api/entities")
async def rider_entities(auth: tuple = Depends(rider_auth)):
    return {"entities": await _entities(auth[1])}


@app.get("/rider/api/calendar")
async def rider_calendar(request: Request, auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    tz = ride.zone(cfg, prof, request.query_params.get("tz"))
    return {"events": await agenda.preview(cfg, prof, tz)}


@app.post("/rider/api/link")
async def rider_link(request: Request, auth: tuple = Depends(rider_auth)):
    """Sign in on another device (QR code)."""
    return _make_link(auth[0], request, auth[1]["id"])


@app.delete("/rider/api/devices/{device_id}")
async def rider_forget_device(device_id: str, auth: tuple = Depends(rider_auth)):
    with _db() as c:
        c.execute("DELETE FROM device WHERE profile=? AND id=?", (auth[1]["id"], device_id))
    return {"ok": True}


def _with_qr(g: dict) -> dict:
    return {**g, "qr": join_qr(g["code"])}


@app.get("/rider/api/groups")
async def rider_groups(auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    return {"groups": [_with_qr(g) for g in groups.mine(cfg, prof["id"])],
            "defaults": groups.DEFAULT_MESSAGES, "max_messages": groups.MAX_MESSAGES}


@app.post("/rider/api/groups")
async def rider_group_create(body: dict, auth: tuple = Depends(rider_auth)):
    """body: {name, messages}."""
    cfg, prof, _ = auth
    return _with_qr(_create(cfg, prof, body))


@app.post("/rider/api/groups/join")
async def rider_group_join(body: dict, auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    return _with_qr(_join(cfg, prof, str(body.get("code") or "")))


@app.put("/rider/api/groups/{gid}")
async def rider_group_update(gid: str, body: dict, auth: tuple = Depends(rider_auth)):
    """body: {name?, messages?, first_ride? (0: none), new_code?}. Only the group's owner."""
    cfg, prof, _ = auth
    return _with_qr(_group_call(groups.update, cfg, prof["id"], gid, body))


@app.put("/rider/api/groups/{gid}/me")
async def rider_group_mine(gid: str, body: dict, auth: tuple = Depends(rider_auth)):
    """The rider's own choices for a group: {share?, map_km?}."""
    cfg, prof, _ = auth
    return _with_qr(_group_call(groups.set_mine, cfg, prof["id"], gid, body))


@app.get("/rider/api/groups/{gid}/route")
async def rider_group_route(gid: str, auth: tuple = Depends(rider_auth)):
    return {"route": _route_call(groups.route, auth[1]["id"], gid)}


@app.put("/rider/api/groups/{gid}/route")
async def rider_group_route_set(gid: str, body: dict, auth: tuple = Depends(rider_auth)):
    """body: {name?, stops: [{name, lat, lon}]}. Only the group's owner."""
    cfg, prof, _ = auth
    return _with_qr(await _plan_route(cfg, prof, gid, body))


@app.post("/rider/api/groups/{gid}/route/gpx")
async def rider_group_route_gpx(gid: str, body: dict, auth: tuple = Depends(rider_auth)):
    """body: {gpx: the GPX file's text, name?}. Only the group's owner."""
    cfg, prof, _ = auth
    return _with_qr(await _gpx_save(cfg, prof, gid, body))


@app.delete("/rider/api/groups/{gid}/route")
async def rider_group_route_clear(gid: str, auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    return _with_qr(_route_call(groups.set_route, cfg, prof["id"], gid, None))


@app.get("/rider/api/groups/{gid}/route.gpx")
async def rider_group_route_file(gid: str, auth: tuple = Depends(rider_auth)):
    r = _route_call(groups.route, auth[1]["id"], gid)
    if not r:
        raise HTTPException(404, "this group has no route")
    from fastapi.responses import Response
    safe = "".join(ch if ch.isalnum() or ch in " -_" else "_" for ch in r["name"] or "route").strip()[:60] or "route"
    return Response(routes.to_gpx(r["name"] or "Route", r["stops"], r["line"]), media_type="application/gpx+xml",
                    headers={"Content-Disposition": f'attachment; filename="{safe}.gpx"'})


@app.post("/rider/api/groups/{gid}/route/ai")
async def rider_ai_route(gid: str, body: dict, auth: tuple = Depends(rider_auth)):
    cfg, prof, _ = auth
    return await _ai_route(cfg, prof, gid, body)


@app.get("/rider/api/places")
async def rider_places(q: str, auth: tuple = Depends(rider_auth)):
    return await _places(q, None, None)


@app.delete("/rider/api/groups/{gid}")
async def rider_group_end(gid: str, auth: tuple = Depends(rider_auth)):
    """The owner ends the group for everyone."""
    return _end(auth[1], gid)


@app.delete("/rider/api/groups/{gid}/members/{who}")
async def rider_group_remove(gid: str, who: str, auth: tuple = Depends(rider_auth)):
    """Leave (who = your own id), or the owner removes someone."""
    cfg, prof, _ = auth
    _group_call(groups.remove_member, cfg, prof["id"], gid, who)
    return {"ok": True}


@app.get("/rider/api/learning")
async def rider_learning(auth: tuple = Depends(rider_auth)):
    """How the replies are landing, the learned style notes, and people the
    rider has chatted with who aren't in their People list yet."""
    _, prof, _ = auth
    known = [c["match"].lower() for c in prof["persona"].get("contacts", []) if c.get("match")]
    with learn._db() as c:
        # From the learning rounds: the stored messages are deleted after hours.
        threads = c.execute("SELECT thread, MAX(started) FROM round WHERE profile=? GROUP BY thread "
                            "ORDER BY 2 DESC LIMIT 60", (prof["id"],)).fetchall()
    seen = []
    for t, _ts in threads:
        app_name, _, who = t.partition("|")
        if who and not any(k in who.lower() for k in known) and who not in [s["name"] for s in seen]:
            seen.append({"name": who, "app": app_name})
    return {**learn.summary(prof["id"]), "new_people": seen[:20]}


@app.delete("/rider/api/learning")
async def rider_forget_learning(auth: tuple = Depends(rider_auth)):
    learn.forget(auth[1]["id"])
    return {"ok": True}


@app.delete("/rider/api/learning/style/{contact}")
async def rider_forget_style(contact: str, auth: tuple = Depends(rider_auth)):
    learn.forget(auth[1]["id"], contact)
    return {"ok": True}


def _jsonl(rows: list[dict], name: str) -> Response:
    return Response("\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + ("\n" if rows else ""),
                    media_type="application/x-ndjson",
                    headers={"Content-Disposition": f'attachment; filename="{name}"'})


@app.get("/rider/api/export")
async def rider_export(auth: tuple = Depends(rider_auth)):
    """The rider's own training data (JSONL)."""
    return _jsonl(learn.export(auth[1]["id"]), "pillion-training.jsonl")


@app.post("/rider/api/logout")
async def rider_logout(auth: tuple = Depends(rider_auth)):
    with _db() as c:
        c.execute("DELETE FROM session WHERE hash=?", (auth[2],))
    resp = JSONResponse({"ok": True})
    resp.delete_cookie(COOKIE, path="/rider")
    return resp


@app.post("/rider/api/logout-all")
async def rider_logout_all(auth: tuple = Depends(rider_auth)):
    with _db() as c:
        c.execute("DELETE FROM session WHERE profile=?", (auth[1]["id"],))
    resp = JSONResponse({"ok": True})
    resp.delete_cookie(COOKIE, path="/rider")
    return resp


# ---------------------------------------------------------------- admin page (home network)

SYSTEM_KEYS = ("public_url", "ai", "eta", "calendar", "timezone")


def _system_rev(cfg: dict) -> str:
    return hashlib.sha256(json.dumps({k: cfg[k] for k in SYSTEM_KEYS}, sort_keys=True).encode()).hexdigest()[:16]


@app.get("/")
async def index(_: dict = Depends(admin_auth)):
    return FileResponse(STATIC / "index.html")


@app.get("/admin/state")
async def admin_state(cfg: dict = Depends(admin_auth)):
    devs = _device_rows()
    with _db() as c:
        signed_in = dict(c.execute("SELECT profile, COUNT(*) FROM session WHERE expires > ? GROUP BY profile",
                                   (int(time.time()),)).fetchall())
    return {
        "system": config.masked({k: cfg[k] for k in SYSTEM_KEYS}),
        "rev": _system_rev(cfg),
        "presets": config.PROVIDER_PRESETS,
        "riders": [{
            "id": p["id"], "name": p["name"], "api_token": p["api_token"], "admin": p["admin"],
            "ai_mode": p["ai"].get("mode", "system"), "ha": bool(p["ha"].get("url")),
            "timezone": p.get("timezone") or "", "devices": devs.get(p["id"], []),
            "browsers": signed_in.get(p["id"], 0),
        } for p in cfg["profiles"]],
    }


@app.put("/admin/system")
async def admin_system(body: dict, cfg: dict = Depends(admin_auth)):
    if body.get("_rev") != _system_rev(cfg):
        raise HTTPException(409, "System settings were changed in another tab. Reload the page.")
    new = config.unmask({k: body["system"][k] for k in SYSTEM_KEYS if k in (body.get("system") or {})},
                        {k: cfg[k] for k in SYSTEM_KEYS})
    for k, v in new.items():
        cfg[k] = config._merge(config.DEFAULTS[k], v) if isinstance(v, dict) else v
    config.save(cfg)
    return {"ok": True}


@app.post("/admin/riders")
async def admin_add_rider(body: dict, cfg: dict = Depends(admin_auth)):
    p = config.new_profile(str(body.get("name") or "User")[:60])
    cfg["profiles"].append(config._merge(config.PROFILE_DEFAULTS, p))
    config.save(cfg)
    return {"id": p["id"]}


@app.patch("/admin/riders/{pid}")
async def admin_update_rider(pid: str, body: dict, cfg: dict = Depends(admin_auth)):
    prof = _prof(cfg, pid)
    if not prof:
        raise HTTPException(404, "no such user")
    if "name" in body:
        prof["name"] = str(body["name"] or "User")[:60]
    for k in ("allow_system_ai", "allow_lan"):
        if k in (body.get("admin") or {}):
            prof["admin"][k] = bool(body["admin"][k])
    config.save(cfg)
    ride.forget_zones(prof)
    return {"ok": True}


@app.delete("/admin/riders/{pid}")
async def admin_remove_rider(pid: str, cfg: dict = Depends(admin_auth)):
    if not _prof(cfg, pid):
        raise HTTPException(404, "no such user")
    cfg["profiles"] = [p for p in cfg["profiles"] if p["id"] != pid]
    config.save(cfg)
    with _db() as c:
        c.execute("DELETE FROM session WHERE profile=?", (pid,))
        c.execute("DELETE FROM login WHERE profile=?", (pid,))
        c.execute("DELETE FROM device WHERE profile=?", (pid,))
        c.execute("DELETE FROM msg WHERE profile=?", (pid,))
    learn.forget(pid)
    groups.forget_profile(pid)
    return {"ok": True}


@app.post("/admin/riders/{pid}/new-key")
async def admin_new_key(pid: str, cfg: dict = Depends(admin_auth)):
    prof = _prof(cfg, pid)
    if not prof:
        raise HTTPException(404, "no such user")
    prof["api_token"] = secrets.token_urlsafe(32)
    config.save(cfg)
    return {"api_token": prof["api_token"]}


@app.post("/admin/riders/{pid}/link")
async def admin_link(pid: str, request: Request, cfg: dict = Depends(admin_auth)):
    """A sign-in link for a rider's settings page (to send them, or to open
    their page yourself)."""
    if not _prof(cfg, pid):
        raise HTTPException(404, "no such user")
    return _make_link(cfg, request, pid)


@app.delete("/admin/devices/{pid}/{device_id}")
async def admin_forget_device(pid: str, device_id: str, _: dict = Depends(admin_auth)):
    with _db() as c:
        c.execute("DELETE FROM device WHERE profile=? AND id=?", (pid, device_id))
    return {"ok": True}


@app.get("/admin/export")
async def admin_export(_: dict = Depends(admin_auth)):
    """Every rider's training data (JSONL), for fine-tuning a model."""
    return _jsonl(learn.export(), "pillion-training-all.jsonl")


@app.post("/admin/test")
async def admin_test(body: dict, cfg: dict = Depends(admin_auth)):
    """Try the system's AI connections with a made-up message (as one rider)."""
    prof = _prof(cfg, body.get("rider") or "") or cfg["profiles"][0]
    return await _try(cfg, prof, body, ride.zone(cfg, prof), "system")
