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

from . import ai, config, ha, ride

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
    resp.headers["Cache-Control"] = "no-store"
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


# ---------------------------------------------------------------- phone API

@app.get("/api/health")
async def health():
    return {"ok": True}


@app.get("/api/hello")
async def hello(auth: tuple = Depends(phone_auth)):
    """The phone checks its settings work."""
    cfg, prof = auth
    return {"ok": True, "profile": prof["name"], "buttons": len(prof["buttons"])}


@app.post("/api/suggest")
async def suggest(body: dict, auth: tuple = Depends(phone_auth)):
    """body: {app, conversation, sender, is_group, messages:[{sender,text,ts,me}],
    location:{lat,lon,speed_mps,bearing}, answers:[{question,answer}]}"""
    cfg, prof = auth
    body = dict(body)
    body["messages"] = remember_and_merge(prof["id"], body)
    ride_info = await ride.describe(cfg, prof, body.get("location"))
    try:
        result = await ai.suggest(cfg, prof, body, ride_info)
    except ai.AIError as e:
        log.warning("suggest failed: %s", e)
        return JSONResponse({"error": str(e)}, status_code=502)
    result["ride"] = ride_info
    log.info("suggest for %s via %s in %ss", prof["name"], result.get("provider"), result.get("seconds"))
    return result


@app.post("/api/warm")
async def warm(auth: tuple = Depends(phone_auth)):
    """Android Auto just connected: load the Ollama model now so the first
    message doesn't wait for it."""
    asyncio.create_task(ai.warm(auth[0]))
    return {"ok": True}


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


@app.get("/admin/config")
async def get_config(cfg: dict = Depends(admin_auth)):
    return {"config": config.masked(cfg), "presets": config.PROVIDER_PRESETS}


@app.put("/admin/config")
async def put_config(body: dict, cfg: dict = Depends(admin_auth)):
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
    return {"ok": True}


@app.post("/admin/profiles/{profile_id}/new-key")
async def new_key(profile_id: str, cfg: dict = Depends(admin_auth)):
    prof = next((p for p in cfg["profiles"] if p["id"] == profile_id), None)
    if not prof:
        raise HTTPException(404, "no such rider")
    prof["api_token"] = secrets.token_urlsafe(32)
    config.save(cfg)
    return {"api_token": prof["api_token"]}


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
    ride_info = await ride.describe(cfg, prof, body.get("location"))
    try:
        result = await ai.suggest(cfg, prof, req, ride_info, body.get("provider") or None)
    except ai.AIError as e:
        return JSONResponse({"error": str(e), "ride": ride_info}, status_code=502)
    result["ride"] = ride_info
    return result
