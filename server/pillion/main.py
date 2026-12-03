"""Pillion server: settings, AI replies and Home Assistant buttons for the bike."""
from __future__ import annotations

import asyncio
import base64
import logging
import os
import secrets
import sqlite3
import time
from collections import defaultdict, deque
from pathlib import Path

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse

from . import agenda, ai, config, ha, ride

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("pillion")

app = FastAPI(title="Pillion", docs_url=None, redoc_url=None, openapi_url=None)
STATIC = Path(__file__).parent / "static"
ADMIN_PASSWORD = os.environ.get("PILLION_ADMIN_PASSWORD", "")
# The settings page is LAN-only: requests that came in through a Cloudflare
# tunnel carry Cf-Ray / Cf-Connecting-Ip headers and are turned away.
ADMIN_VIA_TUNNEL = os.environ.get("PILLION_ADMIN_VIA_TUNNEL", "").lower() in ("1", "true", "yes")


# ---------------------------------------------------------------- auth

def _client_ip(request: Request) -> str:
    return request.headers.get("cf-connecting-ip") or (request.client.host if request.client else "?")


def _via_tunnel(request: Request) -> bool:
    return "cf-ray" in request.headers or "cf-connecting-ip" in request.headers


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
    """The settings page: LAN only, plus a password if PILLION_ADMIN_PASSWORD is set."""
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


@app.middleware("http")
async def security_headers(request: Request, call_next):
    resp = await call_next(request)
    resp.headers["X-Content-Type-Options"] = "nosniff"
    resp.headers["X-Frame-Options"] = "DENY"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.headers.setdefault("Cache-Control", "no-store")  # the favicon sets its own
    return resp


# ---------------------------------------------------------------- chat history
# The phone only sees the few messages a notification carries, so we keep our
# own record per rider and conversation to give the AI more to go on.

DB = config.DATA_DIR / "history.db"


def _db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(DB)
    c.execute("""CREATE TABLE IF NOT EXISTS msg (
        profile TEXT, thread TEXT, sender TEXT, me INTEGER, text TEXT, ts INTEGER,
        UNIQUE(profile, thread, sender, text, ts))""")
    return c


def remember_and_merge(profile_id: str, req: dict) -> list[dict]:
    thread = f"{req.get('app')}|{req.get('conversation') or req.get('sender')}"
    with _db() as c:
        for m in req.get("messages", []):
            c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?,?)",
                      (profile_id, thread, m.get("sender", ""), 1 if m.get("me") else 0, m.get("text", ""),
                       int(m.get("ts") or 0)))
        rows = c.execute("SELECT sender, me, text, ts FROM msg WHERE profile=? AND thread=? ORDER BY ts DESC LIMIT 20",
                         (profile_id, thread)).fetchall()
    return [{"sender": s, "me": bool(me), "text": t, "ts": ts,
             "time": time.strftime("%a %H:%M", time.localtime(ts / 1000)) if ts else None}
            for s, me, t, ts in reversed(rows)]


def record_sent(profile_id: str, app_name: str, conversation: str, text: str) -> None:
    with _db() as c:
        c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?,?)",
                  (profile_id, f"{app_name}|{conversation}", "me", 1, text, int(time.time() * 1000)))


# ---------------------------------------------------------------- devices
# Each phone sends a random id, its model, the app version and what it is
# doing (car / testing / idle). While active it checks in every minute, so
# "seen in the last ONLINE_S seconds and not idle" means online.

ONLINE_S = 150


def _hdr(request: Request, name: str, limit: int = 80) -> str:
    v = request.headers.get(name, "")
    return "".join(ch for ch in v if ch.isprintable())[:limit].strip()


def _devices_db() -> sqlite3.Connection:
    c = _db()
    c.execute("""CREATE TABLE IF NOT EXISTS device (
        profile TEXT, id TEXT, name TEXT, version TEXT, mode TEXT, ip TEXT,
        first_seen INTEGER, last_seen INTEGER, PRIMARY KEY (profile, id))""")
    return c


def _seen(profile_id: str, request: Request, ip: str) -> None:
    dev = _hdr(request, "x-pillion-device", 64) or "unknown"
    name = _hdr(request, "x-pillion-device-name") or ("Pillion app 0.1.0 or older" if dev == "unknown" else "Phone")
    now = int(time.time())
    try:
        with _devices_db() as c:
            c.execute("""INSERT INTO device VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT(profile, id) DO UPDATE SET name=excluded.name, version=excluded.version,
                mode=excluded.mode, ip=excluded.ip, last_seen=excluded.last_seen""",
                      (profile_id, dev, name, _hdr(request, "x-pillion-version", 20),
                       _hdr(request, "x-pillion-mode", 10) or "?", ip, now, now))
    except Exception as e:  # never fail a phone request over bookkeeping
        log.warning("device record failed: %r", e)


def _device_rows() -> dict[str, list[dict]]:
    now = int(time.time())
    with _devices_db() as c:
        rows = c.execute("SELECT profile, id, name, version, mode, ip, first_seen, last_seen FROM device "
                         "ORDER BY last_seen DESC").fetchall()
    out: dict[str, list[dict]] = defaultdict(list)
    for prof, dev, name, ver, mode, ip, first, last in rows:
        out[prof].append({"id": dev, "name": name, "version": ver, "mode": mode, "ip": ip,
                          "first_seen": first, "last_seen": last, "ago": now - last,
                          "online": now - last < ONLINE_S and mode in ("car", "testing")})
    return out


# ---------------------------------------------------------------- phone API

@app.get("/api/health")
async def health():
    return {"ok": True}


@app.get("/api/hello")
async def hello(auth: tuple = Depends(phone_auth)):
    """The phone checks its settings work."""
    cfg, prof = auth
    return {"ok": True, "profile": prof["name"], "buttons": len(prof["buttons"]), "apps": config.app_rules(prof)}


@app.post("/api/suggest")
async def suggest(body: dict, auth: tuple = Depends(phone_auth)):
    """body: {app, conversation, sender, is_group, messages:[{sender,text,ts,me}],
    location:{lat,lon,speed_mps,bearing}, answers:[{question,answer}]}"""
    cfg, prof = auth
    body = dict(body)
    body["messages"] = remember_and_merge(prof["id"], body)
    ride_info = await _context(cfg, prof, body.get("location"), body.get("calendar"))
    try:
        result = await ai.suggest(cfg, prof, body, ride_info)
    except ai.AIError as e:
        log.warning("suggest failed: %s", e)
        return JSONResponse({"error": str(e)}, status_code=502)
    result["ride"] = ride_info
    log.info("suggest for %s via %s in %ss", prof["name"], result.get("provider"), result.get("seconds"))
    return result


@app.post("/api/ping")
async def ping(auth: tuple = Depends(phone_auth)):
    """Heartbeat while Android Auto is connected (or testing). Recording
    happens in phone_auth. The reply carries the app rules so changes made on
    the web page reach the phone within a minute."""
    return {"ok": True, "apps": config.app_rules(auth[1])}


@app.get("/api/apps")
async def apps(auth: tuple = Depends(phone_auth)):
    return {"apps": config.app_rules(auth[1])}


@app.post("/api/apps/{key}")
async def set_app(key: str, body: dict, auth: tuple = Depends(phone_auth)):
    """Mute / unmute one app from the car or the phone: body {"on": bool}."""
    if key not in config.APP_CATALOG:
        raise HTTPException(404, "no such app")
    pid = auth[1]["id"]
    cfg = config.load()  # fresh copy: edit and save in one go
    prof = next(p for p in cfg["profiles"] if p["id"] == pid)
    prof.setdefault("apps", {}).setdefault(key, {})["on"] = bool(body.get("on"))
    config.save(cfg)
    log.info("%s turned %s %s", prof["name"], config.APP_CATALOG[key]["name"], "on" if body.get("on") else "off")
    return {"apps": config.app_rules(prof)}


@app.post("/api/warm")
async def warm(auth: tuple = Depends(phone_auth)):
    """Android Auto just connected: load the Ollama model now so the first
    message doesn't wait for it."""
    asyncio.create_task(ai.warm(auth[0]))
    asyncio.create_task(agenda.prefetch(auth[0]))  # calendars too
    return {"ok": True}


async def _context(cfg: dict, prof: dict, loc: dict | None, phone_events: list | None) -> dict:
    """Ride context plus calendar, looked up side by side."""
    async def cal():
        try:
            return await agenda.context(cfg, prof, phone_events, loc, ride.zone(cfg))
        except Exception as e:  # a broken calendar must never stop a reply
            log.warning("calendar context failed: %r", e)
            return []
    info, events = await asyncio.gather(ride.describe(cfg, prof, loc), cal())
    if events:
        info["calendar"] = events
    return info


@app.post("/api/sent")
async def sent(body: dict, auth: tuple = Depends(phone_auth)):
    record_sent(auth[1]["id"], body.get("app", ""), body.get("conversation") or body.get("sender", ""),
                body.get("text", ""))
    return {"ok": True}


async def _button_views(cfg: dict, prof: dict) -> list[dict]:
    try:
        all_states = {s["entity_id"]: s for s in await ha.states(cfg)} if prof["buttons"] else {}
    except Exception as e:
        log.warning("HA states failed: %r", e)
        all_states = {}
    return [ha.button_view(b, all_states.get(b["entity_id"])) for b in prof["buttons"]]


@app.get("/api/buttons")
async def buttons(auth: tuple = Depends(phone_auth)):
    return {"buttons": await _button_views(*auth)}


@app.post("/api/buttons/{button_id}")
async def press(button_id: str, body: dict | None = None, auth: tuple = Depends(phone_auth)):
    """Do the button's current action (e.g. open the garage if it's closed).
    body may carry {"service": ...} so a stale screen can't do the opposite."""
    cfg, prof = auth
    btn = next((b for b in prof["buttons"] if b["id"] == button_id), None)
    if not btn:
        raise HTTPException(404, "no such button")
    st = await ha.state(cfg, btn["entity_id"])
    view = ha.button_view(btn, st)
    if not view["action"]:
        raise HTTPException(409, f"nothing to do while it is {view['state']}")
    wanted = (body or {}).get("service")
    if wanted and wanted != view["action"]["service"]:
        raise HTTPException(409, f"it is already {view['state']}")
    log.info("%s pressed %s (%s)", prof["name"], btn["entity_id"], view["action"]["service"])
    await ha.call(cfg, btn["entity_id"].split(".")[0], view["action"]["service"], btn["entity_id"])
    await asyncio.sleep(1.0)
    return {"button": ha.button_view(btn, await ha.state(cfg, btn["entity_id"]))}


# ---------------------------------------------------------------- settings page

@app.get("/")
async def index(_: dict = Depends(admin_auth)):
    return FileResponse(STATIC / "index.html")


@app.get("/favicon.svg", include_in_schema=False)
@app.get("/favicon.ico", include_in_schema=False)
async def favicon():
    # No login needed: it's just the icon, and browsers fetch it without asking.
    return FileResponse(STATIC / "favicon.svg", media_type="image/svg+xml",
                        headers={"Cache-Control": "public, max-age=86400"})


@app.get("/admin/config")
async def get_config(cfg: dict = Depends(admin_auth)):
    return {"config": config.masked(cfg), "presets": config.PROVIDER_PRESETS, "rev": config.revision(),
            "apps": {k: {"name": v["name"], "tested": v["tested"]} for k, v in config.APP_CATALOG.items()}}


@app.put("/admin/config")
async def put_config(body: dict, cfg: dict = Depends(admin_auth)):
    # A page opened before a change from the car/phone (e.g. muting an app)
    # must not quietly undo it.
    rev = body.pop("_rev", None)
    if rev is not None and rev != config.revision():
        raise HTTPException(409, "Settings were changed from a phone or the car since this page was opened. "
                                 "Reload the page (your unsaved edits here will be lost).")
    new = config.unmask(body, cfg)
    # Phone keys are made here, never taken from the browser.
    old_tokens = {p["id"]: p["api_token"] for p in cfg["profiles"]}
    profiles = []
    for p in new.get("profiles") or []:
        p = config._merge(config.PROFILE_DEFAULTS, p)
        if not p.get("id"):
            p["id"] = secrets.token_hex(4)
        p["api_token"] = old_tokens.get(p["id"]) or secrets.token_urlsafe(32)
        profiles.append(p)
    if not profiles:
        raise HTTPException(400, "keep at least one rider")
    new["profiles"] = profiles
    config.save(config._merge(config.DEFAULTS, new))
    ride._zone_cache["at"] = 0
    return {"ok": True, "rev": config.revision()}


@app.post("/admin/profiles/{profile_id}/new-key")
async def new_key(profile_id: str, cfg: dict = Depends(admin_auth)):
    prof = next((p for p in cfg["profiles"] if p["id"] == profile_id), None)
    if not prof:
        raise HTTPException(404, "no such rider")
    prof["api_token"] = secrets.token_urlsafe(32)
    config.save(cfg)
    return {"api_token": prof["api_token"], "rev": config.revision()}


@app.get("/admin/devices")
async def devices(cfg: dict = Depends(admin_auth)):
    rows = _device_rows()
    return {"devices": {p["id"]: rows.get(p["id"], []) for p in cfg["profiles"]}, "online_s": ONLINE_S}


@app.delete("/admin/devices/{profile_id}/{device_id}")
async def forget_device(profile_id: str, device_id: str, _: dict = Depends(admin_auth)):
    with _devices_db() as c:
        c.execute("DELETE FROM device WHERE profile=? AND id=?", (profile_id, device_id))
    return {"ok": True}


@app.get("/admin/calendar/{profile_id}")
async def calendar_preview(profile_id: str, cfg: dict = Depends(admin_auth)):
    """What the rider's calendar links show right now (phone calendars only
    arrive with real messages)."""
    prof = next((p for p in cfg["profiles"] if p["id"] == profile_id), None)
    if not prof:
        raise HTTPException(404, "no such rider")
    return {"events": await agenda.preview(cfg, prof)}


@app.get("/admin/entities")
async def entities(cfg: dict = Depends(admin_auth)):
    try:
        out = [{"entity_id": s["entity_id"], "name": s["attributes"].get("friendly_name", s["entity_id"]),
                "state": s["state"]}
               for s in await ha.states(cfg) if s["entity_id"].split(".")[0] in ha.DOMAINS]
    except Exception as e:
        raise HTTPException(502, f"Home Assistant: {e}")
    return {"entities": sorted(out, key=lambda e: e["entity_id"])}


@app.post("/admin/test")
async def test(body: dict, cfg: dict = Depends(admin_auth)):
    """Try a made-up message against one AI connection (or the usual chain)."""
    prof = next((p for p in cfg["profiles"] if p["id"] == body.get("profile")), cfg["profiles"][0])
    sender = body.get("sender") or "Sarah"
    req = {
        "app": "WhatsApp", "conversation": sender, "sender": sender,
        "messages": [{"sender": sender, "text": body.get("text") or "when will you be home?"}],
        "answers": body.get("answers", []),
    }
    ride_info = await _context(cfg, prof, body.get("location"), body.get("calendar"))
    try:
        result = await ai.suggest(cfg, prof, req, ride_info, body.get("provider") or None)
    except ai.AIError as e:
        return JSONResponse({"error": str(e), "ride": ride_info}, status_code=502)
    result["ride"] = ride_info
    return result
