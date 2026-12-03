"""Pillion server: settings, AI replies and Home Assistant buttons for the bike."""
from __future__ import annotations

import asyncio
import base64
import logging
import os
import secrets
import sqlite3
import time
from pathlib import Path

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse

from . import ai, config, ha, ride

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("pillion")

app = FastAPI(title="Pillion", docs_url=None, redoc_url=None)
STATIC = Path(__file__).parent / "static"
ADMIN_PASSWORD = os.environ.get("PILLION_ADMIN_PASSWORD", "")


# ---------------------------------------------------------------- auth

def phone_auth(request: Request) -> dict:
    cfg = config.load()
    got = request.headers.get("Authorization", "").removeprefix("Bearer ").strip()
    if not got or not secrets.compare_digest(got, cfg["api_token"]):
        raise HTTPException(401, "bad token")
    return cfg


def admin_auth(request: Request) -> dict:
    """The settings page. Open on the LAN unless PILLION_ADMIN_PASSWORD is set."""
    if ADMIN_PASSWORD:
        h = request.headers.get("Authorization", "")
        ok = False
        if h.startswith("Basic "):
            try:
                _, pw = base64.b64decode(h[6:]).decode().split(":", 1)
                ok = secrets.compare_digest(pw, ADMIN_PASSWORD)
            except Exception:
                ok = False
        if not ok:
            raise HTTPException(401, "login needed", headers={"WWW-Authenticate": 'Basic realm="Pillion"'})
    return config.load()


# ---------------------------------------------------------------- chat history
# The phone only sees the few messages a notification carries, so we keep our
# own record per conversation to give the AI more to go on.

DB = config.DATA_DIR / "history.db"


def _db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(DB)
    c.execute("""CREATE TABLE IF NOT EXISTS msg (
        thread TEXT, sender TEXT, me INTEGER, text TEXT, ts INTEGER,
        UNIQUE(thread, sender, text, ts))""")
    return c


def remember_and_merge(req: dict) -> list[dict]:
    thread = f"{req.get('app')}|{req.get('conversation') or req.get('sender')}"
    with _db() as c:
        for m in req.get("messages", []):
            c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?)",
                      (thread, m.get("sender", ""), 1 if m.get("me") else 0, m.get("text", ""), int(m.get("ts") or 0)))
        rows = c.execute("SELECT sender, me, text, ts FROM msg WHERE thread=? ORDER BY ts DESC LIMIT 20",
                         (thread,)).fetchall()
    return [{"sender": s, "me": bool(me), "text": t, "ts": ts,
             "time": time.strftime("%a %H:%M", time.localtime(ts / 1000)) if ts else None}
            for s, me, t, ts in reversed(rows)]


def record_sent(app_name: str, conversation: str, text: str) -> None:
    with _db() as c:
        c.execute("INSERT OR IGNORE INTO msg VALUES (?,?,?,?,?)",
                  (f"{app_name}|{conversation}", "me", 1, text, int(time.time() * 1000)))


# ---------------------------------------------------------------- phone API

@app.get("/api/health")
async def health():
    return {"ok": True}


@app.get("/api/hello")
async def hello(cfg: dict = Depends(phone_auth)):
    """The phone checks its settings work."""
    return {"ok": True, "buttons": len(cfg["buttons"]), "ai": cfg["ai"].get("primary") or None}


@app.post("/api/suggest")
async def suggest(body: dict, cfg: dict = Depends(phone_auth)):
    """body: {app, conversation, sender, is_group, messages:[{sender,text,ts,me}],
    location:{lat,lon,speed_mps,bearing}, answers:[{question,answer}]}"""
    body = dict(body)
    body["messages"] = remember_and_merge(body)
    ride_info = await ride.describe(cfg, body.get("location"))
    try:
        result = await ai.suggest(cfg, body, ride_info)
    except ai.AIError as e:
        log.warning("suggest failed: %s", e)
        return JSONResponse({"error": str(e)}, status_code=502)
    result["ride"] = ride_info
    log.info("suggest %s/%s via %s in %ss", body.get("app"), body.get("sender"), result.get("provider"),
             result.get("seconds"))
    return result


@app.post("/api/warm")
async def warm(cfg: dict = Depends(phone_auth)):
    """Android Auto just connected: load the Ollama model now so the first
    message doesn't wait for it."""
    asyncio.create_task(ai.warm(cfg))
    return {"ok": True}


@app.post("/api/sent")
async def sent(body: dict, cfg: dict = Depends(phone_auth)):
    record_sent(body.get("app", ""), body.get("conversation") or body.get("sender", ""), body.get("text", ""))
    return {"ok": True}


async def _button_views(cfg: dict) -> list[dict]:
    try:
        all_states = {s["entity_id"]: s for s in await ha.states(cfg)} if cfg["buttons"] else {}
    except Exception as e:
        log.warning("HA states failed: %r", e)
        all_states = {}
    return [ha.button_view(b, all_states.get(b["entity_id"])) for b in cfg["buttons"]]


@app.get("/api/buttons")
async def buttons(cfg: dict = Depends(phone_auth)):
    return {"buttons": await _button_views(cfg)}


@app.post("/api/buttons/{button_id}")
async def press(button_id: str, body: dict | None = None, cfg: dict = Depends(phone_auth)):
    """Do the button's current action (e.g. open the garage if it's closed).
    body may carry {"service": ...} so a stale screen can't do the opposite."""
    btn = next((b for b in cfg["buttons"] if b["id"] == button_id), None)
    if not btn:
        raise HTTPException(404, "no such button")
    st = await ha.state(cfg, btn["entity_id"])
    view = ha.button_view(btn, st)
    if not view["action"]:
        raise HTTPException(409, f"nothing to do while it is {view['state']}")
    wanted = (body or {}).get("service")
    if wanted and wanted != view["action"]["service"]:
        raise HTTPException(409, f"it is already {view['state']}")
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
    new["api_token"] = cfg["api_token"]  # changed only through the reset button
    config.save(config._merge(config.DEFAULTS, new))
    ride._zone_cache["at"] = 0
    return {"ok": True}


@app.post("/admin/new-token")
async def new_token(cfg: dict = Depends(admin_auth)):
    cfg["api_token"] = secrets.token_urlsafe(24)
    config.save(cfg)
    return {"api_token": cfg["api_token"]}


@app.get("/admin/entities")
async def entities(cfg: dict = Depends(admin_auth)):
    try:
        out = [{"entity_id": s["entity_id"], "name": s["attributes"].get("friendly_name", s["entity_id"]),
                "state": s["state"]}
               for s in await ha.states(cfg) if s["entity_id"].split(".")[0] in ha.DOMAINS]
    except Exception as e:
        raise HTTPException(502, f"Home Assistant: {e}")
    return {"entities": sorted(out, key=lambda e: e["entity_id"])}


@app.get("/admin/buttons")
async def admin_buttons(cfg: dict = Depends(admin_auth)):
    return {"buttons": await _button_views(cfg)}


@app.post("/admin/test")
async def test(body: dict, cfg: dict = Depends(admin_auth)):
    """Try a made-up message against one AI connection (or the usual chain)."""
    req = {
        "app": "WhatsApp", "conversation": body.get("sender") or "Sarah", "sender": body.get("sender") or "Sarah",
        "messages": [{"sender": body.get("sender") or "Sarah", "text": body.get("text") or "when will you be home?"}],
        "answers": body.get("answers", []),
    }
    loc = body.get("location")
    ride_info = await ride.describe(cfg, loc)
    try:
        result = await ai.suggest(cfg, req, ride_info, body.get("provider") or None)
    except ai.AIError as e:
        return JSONResponse({"error": str(e), "ride": ride_info}, status_code=502)
    result["ride"] = ride_info
    return result
