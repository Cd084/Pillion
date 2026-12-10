"""Pillion PC test rig: everything around the app, faked on this PC.

    server/.venv/Scripts/python sim/hub.py          ->  console on http://localhost:8790

One process that provides:
  * a chat relay for Sim Chat (sim/simchat), the fake messenger on the phone or
    emulator: messages typed in the console arrive there as real chat
    notifications, and replies Pillion sends come back here
  * scripted contacts that answer back ("bounce") after you reply
  * a fake Home Assistant (/api/states, /api/services) with a garage door that
    takes a while to move, a lock, lights, a script and an unavailable gate
  * a fake AI that speaks Ollama's /api/chat, fast and repeatable, with switches
    for slow, failing and broken replies (or a pass-through to a real Ollama)
  * GPS for the emulator (fixes and drives along a route)
  * the local Pillion server (sim mode, data in sim/data), with its log
  * the phone's Pillion log (adb logcat)

Nothing here talks to a real Home Assistant or a real messaging app.
"""
from __future__ import annotations

import asyncio
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import time
from collections import deque
from pathlib import Path

import httpx
import uvicorn
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
PORT = int(os.environ.get("SIM_PORT", "8790"))
SERVER_PORT = int(os.environ.get("SIM_SERVER_PORT", "8699"))
HA_TOKEN = "sim-token"
ADB = os.environ.get("ADB") or shutil.which("adb") or str(Path.home() / "Android/Sdk/platform-tools/adb.exe")

app = FastAPI(title="Pillion sim hub")

# --------------------------------------------------------------------------- live feed

LOG: deque[dict] = deque(maxlen=600)
SUBSCRIBERS: set[asyncio.Queue] = set()


def emit(kind: str, **data) -> None:
    """Send an event to every open console."""
    ev = {"kind": kind, "t": time.time(), **data}
    if kind == "log":
        LOG.append(ev)
    for q in list(SUBSCRIBERS):
        try:
            q.put_nowait(ev)
        except asyncio.QueueFull:
            pass


def log(source: str, text: str, level: str = "I") -> None:
    emit("log", source=source, text=text, level=level)


# --------------------------------------------------------------------------- contacts & chats

# Made-up people. "replies" are what they say back, in turn, after the rider answers.
CONTACTS = {
    "sarah": {"title": "Sarah", "opener": "Hey, when will you be home?",
              "replies": ["Ok great, see you then", "Can you grab milk on the way?", "👍"]},
    "mum": {"title": "Mum", "opener": "Are you coming for dinner on Sunday? Dad's doing a roast.",
            "replies": ["Lovely! 6 o'clock then", "Ride safe x"]},
    "jordan": {"title": "Jordan", "opener": "Ride this weekend? Thinking the coast road Saturday morning",
               "replies": ["Sweet, meet at the usual gas station?", "I'll bring coffee"]},
    "boss": {"title": "Pat (work)", "opener": "Quick one - can you join the 3pm call?",
             "replies": ["Thanks, I'll send the invite", "No worries"]},
    "family": {"title": "Family", "group": True, "from": "Sarah",
               "opener": "Who's picking the kids up today?",
               "replies": ["Thanks!", "Mum: I can do Thursday"]},
    "promo": {"title": "Unknown Promo", "opener": "WIN a FREE cruise!!! Reply YES now",
              "replies": []},
}

LONG_TEXT = ("So I was talking to the landlord this morning and he says the plumber can't come until "
             "Thursday now, which is annoying because the kitchen tap is still dripping and I had to put "
             "a bowl under it. He also asked whether we want to renew the lease for another year or go "
             "month to month, and he needs to know by Friday. I said I'd ask you. Also the neighbours are "
             "having a barbecue on Saturday afternoon and invited us, I said probably yes but wanted to "
             "check you haven't got a ride planned. Let me know what you think about all of it when you can.")


class ChatState:
    def __init__(self) -> None:
        self.seq = 0
        self.events: deque[dict] = deque(maxlen=200)   # what Sim Chat should "receive"
        self.convs: dict[str, dict] = {}                # conv id -> {title, group, lines}
        self.cond = asyncio.Condition()
        self.bounce = True
        self.bounce_delay = 6.0
        self.reply_turn: dict[str, int] = {}
        self.last_poll = 0.0

    def conv(self, cid: str) -> dict:
        c = CONTACTS.get(cid, {})
        return self.convs.setdefault(cid, {"id": cid, "title": c.get("title", cid),
                                           "group": bool(c.get("group")), "lines": []})

    async def push(self, ev: dict) -> None:
        async with self.cond:
            self.seq += 1
            ev["seq"] = self.seq
            self.events.append(ev)
            self.cond.notify_all()

    async def incoming(self, cid: str, text: str, sender: str | None = None) -> None:
        """A contact sends the rider a message."""
        c = self.conv(cid)
        who = sender or CONTACTS.get(cid, {}).get("from") or c["title"]
        line = {"from": who, "text": text, "ts": int(time.time() * 1000), "me": False}
        c["lines"].append(line)
        await self.push({"type": "message", "conv": cid, "title": c["title"], "group": c["group"],
                         "from": who, "text": text, "ts": line["ts"]})
        emit("chat", conv=c)
        if time.time() - self.last_poll > 40:
            log("hub", "Sim Chat isn't connected: the message will arrive when it is", "W")

    async def replied(self, cid: str, text: str) -> None:
        """Pillion (via Sim Chat's reply button) answered."""
        c = self.conv(cid)
        c["lines"].append({"from": "me", "text": text, "ts": int(time.time() * 1000), "me": True})
        emit("chat", conv=c)
        log("chat", f"Reply sent to {c['title']}: {text}")
        replies = CONTACTS.get(cid, {}).get("replies") or []
        if self.bounce and replies:
            n = self.reply_turn.get(cid, 0)
            if n < len(replies):
                self.reply_turn[cid] = n + 1
                asyncio.get_running_loop().call_later(
                    self.bounce_delay, lambda: asyncio.ensure_future(self.incoming(cid, replies[n])))

    async def clear(self, cid: str | None) -> None:
        for k in ([cid] if cid else list(self.convs)):
            self.convs.pop(k, None)
            self.reply_turn.pop(k, None)
            await self.push({"type": "clear", "conv": k})
        emit("chats", convs=list(self.convs.values()))


CHAT = ChatState()


@app.get("/chat/poll")
async def chat_poll(since: int = -1, wait: float = 25):
    """Sim Chat long-polls this. since=-1: just tell me where we are (no replays)."""
    CHAT.last_poll = time.time()
    if since < 0:
        log("chat", "Sim Chat connected")
        emit("simchat", connected=True)
        # Plug the pretend head unit back in once Sim Chat is polling again.
        asyncio.get_running_loop().call_later(2, lambda: asyncio.ensure_future(car_connect({})))
        return {"seq": CHAT.seq, "events": []}
    async with CHAT.cond:
        if CHAT.seq <= since:
            try:
                await asyncio.wait_for(CHAT.cond.wait_for(lambda: CHAT.seq > since), timeout=min(wait, 30))
            except asyncio.TimeoutError:
                pass
    CHAT.last_poll = time.time()
    return {"seq": CHAT.seq, "events": [e for e in CHAT.events if e["seq"] > since]}


@app.post("/chat/reply")
async def chat_reply(body: dict):
    cid = str(body.get("conv", ""))
    if body.get("read"):
        log("chat", f"Marked as read: {cid}")
        return {}
    await CHAT.replied(cid, str(body.get("text", "")))
    return {}


@app.post("/chat/send")
async def chat_send(body: dict):
    cid = (body.get("conv") or "sarah").strip().lower()
    text = (body.get("text") or "").strip() or CONTACTS.get(cid, {}).get("opener", "Hello")
    if text == "@long":
        text = LONG_TEXT
    if body.get("title") and cid not in CONTACTS:
        CHAT.conv(cid)["title"] = body["title"]
    await CHAT.incoming(cid, text, body.get("from"))
    return {}


@app.post("/chat/clear")
async def chat_clear(body: dict):
    await CHAT.clear(body.get("conv"))
    return {}


@app.post("/chat/bounce")
async def chat_bounce(body: dict):
    CHAT.bounce = bool(body.get("on", CHAT.bounce))
    CHAT.bounce_delay = float(body.get("delay", CHAT.bounce_delay))
    emit("settings", **settings())
    return settings()


SCENARIOS = {
    "one": [(0, "sarah", None)],
    "burst": [(0, "sarah", None), (3, "jordan", None), (6, "boss", None)],
    "followup": [(0, "sarah", "Hey, when will you be home?"), (4, "sarah", "Also did you see my text about the car?")],
    "long": [(0, "sarah", "@long")],
    "group": [(0, "family", None)],
    "blocked": [(0, "promo", None)],
}


@app.post("/chat/scenario")
async def chat_scenario(body: dict):
    steps = SCENARIOS.get(body.get("name", ""), [])
    loop = asyncio.get_running_loop()
    for delay, cid, text in steps:
        t = LONG_TEXT if text == "@long" else text or CONTACTS[cid]["opener"]
        loop.call_later(delay, lambda c=cid, t=t: asyncio.ensure_future(CHAT.incoming(c, t)))
    log("hub", f"Scenario '{body.get('name')}' started")
    return {}


# --------------------------------------------------------------------------- fake Home Assistant

class HA:
    TRAVEL = 12.0  # seconds for the garage door

    def __init__(self) -> None:
        self.fail_next = False
        self.slow = 0.0
        self.entities: dict[str, dict] = {}
        for eid, state, name in [
            ("cover.garage_door", "closed", "Garage door"),
            ("cover.gate", "unavailable", "Driveway gate"),
            ("light.porch", "off", "Porch light"),
            ("light.hallway", "on", "Hallway"),
            ("lock.front_door", "locked", "Front door"),
            ("switch.heater", "off", "Garage heater"),
            ("script.arrive_home", "off", "Arrive home"),
            ("scene.evening", "unknown", "Evening"),
            ("input_boolean.away_mode", "on", "Away mode"),
            ("zone.home", "zoning", "Home"),
        ]:
            self.set(eid, state, name, quiet=True)
        self.entities["zone.home"]["attributes"].update(latitude=HOME[0], longitude=HOME[1], radius=100)
        self.tasks: dict[str, asyncio.Task] = {}

    def set(self, eid: str, state: str, name: str | None = None, quiet: bool = False) -> None:
        e = self.entities.get(eid) or {"entity_id": eid, "attributes": {"friendly_name": name or eid}}
        e["state"] = state
        e["last_changed"] = time.strftime("%Y-%m-%dT%H:%M:%S+00:00", time.gmtime())
        self.entities[eid] = e
        if not quiet:
            log("ha", f"{e['attributes']['friendly_name']}: {state}")
            emit("ha", entities=self.view())

    def view(self) -> list[dict]:
        return [{"id": k, "name": v["attributes"]["friendly_name"], "state": v["state"]}
                for k, v in self.entities.items() if not k.startswith("zone.")]

    def later(self, eid: str, delay: float, state: str) -> None:
        if (t := self.tasks.pop(eid, None)):
            t.cancel()

        async def run():
            await asyncio.sleep(delay)
            self.set(eid, state)
        self.tasks[eid] = asyncio.ensure_future(run())

    def call(self, domain: str, service: str, eid: str) -> None:
        e = self.entities.get(eid)
        if not e:
            raise HTTPException(404, f"Entity not found: {eid}")
        if e["state"] == "unavailable":
            raise HTTPException(500, f"{eid} is unavailable")
        name = e["attributes"]["friendly_name"]
        log("ha", f"Service {domain}.{service} on {name} (was {e['state']})")
        s = e["state"]
        if domain == "cover":
            if service == "open_cover" and s not in ("open", "opening"):
                self.set(eid, "opening"); self.later(eid, self.TRAVEL, "open")
            elif service == "close_cover" and s not in ("closed", "closing"):
                self.set(eid, "closing"); self.later(eid, self.TRAVEL, "closed")
            elif service == "stop_cover":
                if (t := self.tasks.pop(eid, None)):
                    t.cancel()
                self.set(eid, "open")
        elif domain == "lock":
            if service == "unlock":
                self.set(eid, "unlocking"); self.later(eid, 2, "unlocked")
            elif service == "lock":
                self.set(eid, "locking"); self.later(eid, 2, "locked")
        elif domain in ("light", "switch", "fan", "input_boolean"):
            self.set(eid, {"turn_on": "on", "turn_off": "off"}.get(service, "off" if s == "on" else "on"))
        elif domain == "script":
            self.set(eid, "on"); self.later(eid, 3, "off")
        elif domain in ("scene", "button"):
            self.set(eid, time.strftime("%Y-%m-%dT%H:%M:%S+00:00", time.gmtime()))
        else:
            raise HTTPException(400, f"Service {domain}.{service} not found")


HOME = (49.2827, -123.1207)   # made-up home: downtown Vancouver
OFFICE = (49.2488, -123.0016)  # made-up office: Burnaby
FRIEND = (49.3200, -123.0724)  # made-up "Sarah's place": North Vancouver
HASS = HA()


def ha_auth(request: Request) -> None:
    if request.headers.get("authorization") != f"Bearer {HA_TOKEN}":
        raise HTTPException(401, "401: Unauthorized")


async def ha_gate() -> None:
    if HASS.slow:
        await asyncio.sleep(HASS.slow)
    if HASS.fail_next:
        HASS.fail_next = False
        log("ha", "Failing this request on purpose", "W")
        raise HTTPException(500, "Simulated Home Assistant failure")


@app.get("/api/")
async def ha_root(request: Request):
    ha_auth(request)
    return {"message": "API running."}


@app.get("/api/states")
async def ha_states(request: Request):
    ha_auth(request)
    await ha_gate()
    return list(HASS.entities.values())


@app.get("/api/states/{eid}")
async def ha_state(eid: str, request: Request):
    ha_auth(request)
    await ha_gate()
    if eid not in HASS.entities:
        raise HTTPException(404, "Entity not found.")
    return HASS.entities[eid]


@app.post("/api/services/{domain}/{service}")
async def ha_service(domain: str, service: str, request: Request):
    ha_auth(request)
    await ha_gate()
    body = await request.json()
    eid = body.get("entity_id", "")
    HASS.call(domain, service, eid)
    return [HASS.entities[eid]]


@app.post("/ha/set")
async def ha_set(body: dict):
    """Console: change an entity by hand (someone opened the garage from inside)."""
    HASS.set(body["id"], body["state"])
    return {}


@app.post("/ha/settings")
async def ha_settings(body: dict):
    if "fail_next" in body:
        HASS.fail_next = bool(body["fail_next"])
    if "slow" in body:
        HASS.slow = float(body["slow"])
    if "travel" in body:
        HA.TRAVEL = float(body["travel"])
    emit("settings", **settings())
    return settings()


# --------------------------------------------------------------------------- fake AI (Ollama API)

class AI:
    mode = "canned"     # canned | slow | error | garbage | ollama
    delay = 1.0         # seconds, canned
    slow_delay = 25.0   # seconds, slow (Pillion's default timeout is 20 s)
    ollama_url = os.environ.get("SIM_OLLAMA", "")
    ollama_model = os.environ.get("SIM_OLLAMA_MODEL", "qwen3.5:9b")


TOPICS = [
    (("when", "home", "eta", "where are you"), [
        ("On my way home", "On my way home now, see you soon"),
        ("Running late", "Running a bit late, I'll text when I stop"),
        ("Home in a bit", "Riding home now, won't be long"),
        ("Stopping first", "I've got a stop to make first, then home"),
        ("Not sure yet", "Not sure yet, I'll let you know when I stop"),
        ("Home for dinner", "I'll be home in time for dinner"),
    ]),
    (("ride", "weekend", "saturday"), [
        ("I'm in", "I'm in! Let's do it"),
        ("Can't this time", "Can't make it this time, next one for sure"),
        ("Maybe, will check", "Maybe, let me check and get back to you"),
        ("Yes, what time?", "Yes! What time are we leaving?"),
        ("Sunday instead?", "Saturday's tough, could we do Sunday?"),
        ("Count me out", "I'll sit this one out, have fun"),
    ]),
    (("call", "meeting", "join"), [
        ("Yes, I'll join", "Yes, I'll be on the call"),
        ("Riding, can't", "I'm riding at the moment, can we do later?"),
        ("Join late", "I'll join a bit late, riding right now"),
        ("Send notes", "Can't make it, can you send me notes?"),
        ("Call me after", "Can you call me after? I'm on the bike"),
        ("Tomorrow?", "Can we move it to tomorrow?"),
    ]),
    ((), [
        ("Sounds good", "Sounds good 👍"),
        ("Riding, later", "I'm riding, I'll reply properly when I stop"),
        ("Thanks!", "Thanks, got it"),
        ("Call you soon", "Can't text, I'll call you soon"),
        ("Not sure", "Not sure, let me think about it"),
        ("No thanks", "No thanks"),
    ]),
]

CLOSE_QUESTIONS = ["Should I say when you'll be there?", "Should it be shorter?"]
NEW_QUESTIONS = ["Do you want to say yes?", "Is it about the time?"]


def canned(payload: dict) -> dict:
    """Quick, repeatable answers that follow the phone's YES / NO steps:
    stage first = two replies; stage next = a yes/no question (up to two), then
    two replies the rider hasn't turned down yet."""
    chat = payload.get("chat", {})
    msgs = chat.get("messages_oldest_first", [])
    last = next((m["text"] for m in reversed(msgs) if m.get("from") not in ("User (me)", "Rider (me)")), "")
    who = (chat.get("from") or "them").split()[0]
    low = last.lower()
    pool = next(p for words, p in TOPICS if not words or any(w in low for w in words))
    task = payload.get("task", "")
    rejected = {t.strip().lower() for t in payload.get("rejected_replies") or []}
    asked = {a.get("question") for a in (payload.get("user_answered") or payload.get("rider_answered") or [])}
    summary = f"{who} sent a long message: " + " ".join(last.split()[:18]) + "…" if payload.get("write_a_summary") else ""

    def reply(label, text):
        return {"kind": "reply", "label": label, "text": text, "answers": []}

    if "kind \"question\"" in task and "Either give exactly 1" in task:
        qs = CLOSE_QUESTIONS if "was close" in task else NEW_QUESTIONS
        q = next((q for q in qs if q not in asked), None)
        if q:
            return {"summary": summary, "options": [{"kind": "question", "label": q[:40], "text": q, "answers": ["Yes", "No"]}]}
    fresh = [reply(l, t) for l, t in pool if t.lower() not in rejected]
    if not fresh:
        fresh = [reply("Call you later", f"Can't talk now {who}, I'll call you later")]
    return {"summary": summary, "options": fresh[:2]}


@app.post("/api/chat")
async def ai_chat(body: dict):
    user = next((m["content"] for m in body.get("messages", []) if m.get("role") == "user"), "")
    try:
        payload = json.loads(user[user.find("{"):])
    except ValueError:
        payload = {}
    if "replies" in payload and AI.mode != "ollama":
        # The server learning how the rider writes (style notes).
        sent = [r.get("user_sent", r.get("rider_sent", "")) for r in payload["replies"]]
        notes = (f"Sim notes from {len(sent)} replies to {payload.get('chat')}: short, "
                 + ("signs off with x. " if any(s.rstrip().endswith("x") for s in sent) else "no sign-off. ")
                 + ("Uses emoji." if any(ord(ch) > 0x2000 for s in sent for ch in s) else "No emoji."))
        log("ai", f"Style notes asked for ({payload.get('chat')})")
        return {"model": "sim", "message": {"role": "assistant", "content": json.dumps({"notes": notes})}, "done": True}
    who = payload.get("chat", {}).get("from", "?")
    log("ai", f"Reply options asked for ({AI.mode}) - message from {who}")
    emit("ai_prompt", prompt=payload)
    if AI.mode == "error":
        raise HTTPException(500, "Simulated AI failure")
    if AI.mode == "slow":
        await asyncio.sleep(AI.slow_delay)
    if AI.mode == "garbage":
        await asyncio.sleep(AI.delay)
        return {"model": "sim", "message": {"role": "assistant", "content": "Sorry, I can't help with that."}, "done": True}
    if AI.mode == "ollama" and AI.ollama_url:
        body["model"] = AI.ollama_model
        async with httpx.AsyncClient(timeout=120) as c:
            r = await c.post(AI.ollama_url.rstrip("/") + "/api/chat", json=body)
            log("ai", f"Real Ollama answered ({r.status_code})")
            return JSONResponse(r.json(), status_code=r.status_code)
    await asyncio.sleep(AI.delay)
    out = canned(payload)
    emit("ai_reply", reply=out)
    return {"model": "sim", "message": {"role": "assistant", "content": json.dumps(out)}, "done": True}


@app.post("/api/generate")
async def ai_generate(body: dict):
    log("ai", "Warm-up request (model load)")
    return {"model": "sim", "response": "", "done": True}


@app.get("/api/tags")
async def ai_tags():
    return {"models": [{"name": "sim"}]}


@app.post("/ai/settings")
async def ai_settings(body: dict):
    for k in ("mode", "ollama_url", "ollama_model"):
        if k in body:
            setattr(AI, k, str(body[k]))
    for k in ("delay", "slow_delay"):
        if k in body:
            setattr(AI, k, float(body[k]))
    emit("settings", **settings())
    return settings()


# --------------------------------------------------------------------------- device: adb, GPS, logcat

class Device:
    serial = os.environ.get("SIM_DEVICE", "")
    gps_task: asyncio.Task | None = None
    pos = HOME
    speed = 0.0


def adb(*args: str, timeout: float = 15) -> str:
    cmd = [ADB] + (["-s", Device.serial] if Device.serial else []) + list(args)
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return (r.stdout + r.stderr).strip()
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"adb failed: {e}"


def pick_device() -> str:
    """First emulator, else first phone."""
    out = subprocess.run([ADB, "devices"], capture_output=True, text=True).stdout
    devs = [l.split()[0] for l in out.splitlines()[1:] if l.strip().endswith("device")]
    devs.sort(key=lambda d: not d.startswith("emulator"))
    return devs[0] if devs else ""


def geo(lat: float, lon: float, knots: float = 0.0) -> None:
    Device.pos, Device.speed = (lat, lon), knots
    if Device.serial.startswith("emulator"):
        adb("emu", "geo", "fix", f"{lon:.6f}", f"{lat:.6f}", "10", "8", f"{knots:.1f}")
    emit("gps", lat=lat, lon=lon, kmh=round(knots * 1.852))


def route(a: tuple, b: tuple, kmh: float) -> list[tuple]:
    """Points one second apart along a gently curving line from a to b."""
    dist = math.dist(a, b) * 111_000
    n = max(2, int(dist / (kmh / 3.6)))
    pts = []
    for i in range(n + 1):
        f = i / n
        bend = math.sin(f * math.pi) * 0.004
        pts.append((a[0] + (b[0] - a[0]) * f + bend, a[1] + (b[1] - a[1]) * f - bend))
    return pts


PLACES = {"home": HOME, "office": OFFICE, "sarah": FRIEND}


@app.post("/gps")
async def gps(body: dict):
    if Device.gps_task:
        Device.gps_task.cancel()
        Device.gps_task = None
    if "to" in body:  # drive there
        dest = PLACES[body["to"]]
        kmh = float(body.get("kmh", 60)) * float(body.get("fast", 1))
        pts = route(Device.pos, dest, kmh)
        knots = float(body.get("kmh", 60)) / 1.852

        async def drive():
            log("gps", f"Driving to {body['to']} at {body.get('kmh', 60)} km/h ({len(pts)} s)")
            for lat, lon in pts:
                geo(lat, lon, knots)
                await asyncio.sleep(1)
            geo(*dest, 0)
            log("gps", f"Arrived at {body['to']}")
        Device.gps_task = asyncio.ensure_future(drive())
    else:
        p = PLACES.get(body.get("place", ""), (body.get("lat"), body.get("lon")))
        geo(float(p[0]), float(p[1]), 0)
        log("gps", f"Parked at {body.get('place') or p}")
    return {}


async def logcat() -> None:
    """Pillion's own log lines from the phone, plus crashes and Android Auto's verdicts."""
    # By log tag, so a real phone's chatter that merely mentions ca.pillion stays out.
    keep = re.compile(r"^\S+ \S+ [VDIWEF]/(Pillion|AndroidRuntime|CAR\.VALIDATOR|DEBUG\b)|FATAL EXCEPTION")
    said = re.compile(r"^\S+ \S+ I/Pillion\.Say\(\s*\d+\): (.*)$")
    while True:
        if not Device.serial:
            Device.serial = pick_device()
            if not Device.serial:
                emit("device", serial="")
                await asyncio.sleep(5)
                continue
            log("hub", f"Using device {Device.serial}")
            emit("device", serial=Device.serial)
        proc = await asyncio.create_subprocess_exec(ADB, "-s", Device.serial, "logcat", "-v", "time", "-T", "1",
                                                    stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
        async for raw in proc.stdout:
            line = raw.decode("utf-8", "replace").rstrip()
            s = said.match(line)
            if s:
                emit("say", text=s.group(1))   # what Pillion just said out loud
            if keep.search(line):
                m = re.match(r"\S+ \S+ ([VDIWEF])/", line)
                log("phone", line[19:] if m else line, m.group(1) if m else "I")
        await proc.wait()
        log("hub", f"Lost the device {Device.serial}", "W")
        Device.serial = ""
        await asyncio.sleep(3)


@app.post("/device/car")
async def device_car(body: dict):
    """Pretend the car is (dis)connected, using Pillion's 'Work without Android Auto' switch."""
    on = bool(body.get("on"))
    out = adb("shell", "am", "broadcast", "-n", "ca.pillion.debug/ca.pillion.SimConfigReceiver",
              "--ez", "always_on", "true" if on else "false")
    log("hub", f"Pillion 'work without Android Auto' {'on' if on else 'off'}: {out.splitlines()[-1] if out else ''}")
    return {}


@app.post("/device/screenshot")
async def device_shot():
    out = HERE / "shots"
    out.mkdir(exist_ok=True)
    path = out / time.strftime("phone-%Y%m%d-%H%M%S.png")
    data = subprocess.run([ADB, "-s", Device.serial, "exec-out", "screencap", "-p"], capture_output=True).stdout
    path.write_bytes(data)
    log("hub", f"Saved {path}")
    return {"path": str(path)}


# --------------------------------------------------------------------------- pretend head unit

class Car:
    """What the pretend head unit (Sim Chat's CarBridge) shows: the tabs, the folder
    the rider has open, and the now-playing card. Commands go to the phone through
    the chat poll; answers come back on /car/result."""
    pkg = os.environ.get("SIM_PILLION_PKG", "ca.pillion.debug")
    req = 0
    pending: dict[int, asyncio.Future] = {}
    art: dict[str, bytes] = {}
    connected = False
    root = ""
    root_style: dict = {}
    tabs: list[dict] = []
    path: list[dict] = []          # open folders, [0] is the tab
    lists: dict[str, list] = {}    # folder id -> items
    player: dict = {}
    error = ""


async def car_cmd(op: str, timeout: float = 15, **kw) -> dict:
    Car.req += 1
    n = Car.req
    fut = asyncio.get_running_loop().create_future()
    Car.pending[n] = fut
    await CHAT.push({"type": "car", "conv": "", "op": op, "req": n, **kw})
    try:
        r = await asyncio.wait_for(fut, timeout)
    except asyncio.TimeoutError:
        r = {"error": f"no answer from the phone to '{op}' (is Sim Chat running?)"}
    finally:
        Car.pending.pop(n, None)
    if r.get("error"):
        log("car", f"{op}: {r['error']}", "E")
    return r


def car_view() -> dict:
    top = Car.path[-1] if Car.path else None
    items = Car.lists.get(top["id"], []) if top else []
    style = (top or {}).get("childStyle") or Car.root_style
    return {"connected": Car.connected, "tabs": Car.tabs, "path": Car.path, "items": items,
            "grid": style.get("playable") == 2 or style.get("browsable") == 2,
            "player": Car.player, "error": Car.error, "pkg": Car.pkg}


def car_emit() -> None:
    emit("car", **car_view())


async def car_load(fid: str) -> bool:
    r = await car_cmd("children", id=fid)
    if r.get("error"):
        Car.error = r["error"]
        return False
    Car.lists[fid] = r.get("items", [])
    return True


@app.post("/car/connect")
async def car_connect(body: dict = {}):
    Car.pkg = body.get("pkg") or Car.pkg
    Car.error, Car.lists, Car.path = "", {}, []
    r = await car_cmd("connect", pkg=Car.pkg)
    Car.connected = not r.get("error")
    Car.error = r.get("error", "")
    if Car.connected:
        Car.root, Car.root_style = r["root"], r.get("style") or {}
        log("car", f"Head unit connected to {Car.pkg} (player commands {r.get('commands')})")
        if await car_load(Car.root):
            Car.tabs = Car.lists[Car.root]
            if Car.tabs:
                await car_open_tab({"id": Car.tabs[0]["id"]})
                return car_view()
    car_emit()
    return car_view()


@app.post("/car/tab")
async def car_open_tab(body: dict):
    tab = next((t for t in Car.tabs if t["id"] == body["id"]), {"id": body["id"], "title": body["id"]})
    Car.path = [tab]
    await car_load(tab["id"])
    car_emit()
    return car_view()


@app.post("/car/tap")
async def car_tap(body: dict):
    """Tap an item on screen: open a folder, or 'play' an action."""
    top = Car.lists.get(Car.path[-1]["id"], []) if Car.path else Car.tabs
    item = next((i for i in top if i["id"] == body["id"]), None) or {"id": body["id"], "browsable": body.get("browsable", False)}
    log("car", f"Tap: {item.get('title') or item['id']}")
    if item.get("browsable"):
        Car.path.append(item)
        await car_load(item["id"])
    else:
        await car_cmd("play", id=item["id"])
    car_emit()
    return car_view()


@app.post("/car/back")
async def car_back():
    if len(Car.path) > 1:
        Car.path.pop()
        await car_load(Car.path[-1]["id"])
    car_emit()
    return car_view()


@app.post("/car/toggle")
async def car_toggle():
    log("car", "Tap: ▶/⏸ on the now-playing card")
    await car_cmd("toggle")
    return car_view()


@app.post("/car/press")
async def car_press(body: dict):
    """A button beside ▶ on the now-playing card (Pillion's ✗ / ✓), by its
    custom action, or by yes: true / false."""
    action = body.get("action") or ("ca.pillion.YES" if body.get("yes") else "ca.pillion.NO")
    name = next((b.get("name") for b in Car.player.get("buttons", []) if b.get("action") == action), action)
    log("car", f"Tap: {name} on the now-playing card")
    await car_cmd("custom", action=action)
    return car_view()


@app.get("/car/state")
async def car_state():
    return car_view()


@app.post("/car/result")
async def car_result(body: dict):
    fut = Car.pending.get(int(body.get("req", 0)))
    if fut and not fut.done():
        fut.set_result(body)
    return {}


@app.post("/car/art")
async def car_art_in(body: dict):
    import base64
    Car.art[body["sha"]] = base64.b64decode(body["png"])
    return {}


@app.get("/car/art/{sha}.png")
async def car_art(sha: str):
    from fastapi.responses import Response
    if sha not in Car.art:
        raise HTTPException(404)
    return Response(Car.art[sha], media_type="image/png", headers={"Cache-Control": "max-age=86400"})


@app.post("/car/event")
async def car_event(body: dict):
    t = body.get("type")
    if t == "changed":
        parent = body.get("parent", "")
        showing = [p["id"] for p in Car.path]
        log("car", f"Pillion says '{parent}' changed" + ("" if parent in showing or parent == Car.root else " (not on screen)"))
        if parent == Car.root and await car_load(Car.root):
            Car.tabs = Car.lists[Car.root]
        if Car.path and parent == Car.path[-1]["id"]:
            await car_load(parent)
        car_emit()
    elif t == "player":
        changed = (body.get("title"), body.get("subtitle"), body.get("playing"), body.get("buttons")) != \
                  (Car.player.get("title"), Car.player.get("subtitle"), Car.player.get("playing"), Car.player.get("buttons"))
        Car.player = body
        if changed:
            log("car", f"Now playing: {body.get('title')} - {body.get('subtitle')}"
                       f" [{'speaking' if body.get('playing') else 'paused'}]")
        car_emit()
    elif t == "disconnected":
        Car.connected = False
        log("car", "Pillion closed the connection", "W")
        car_emit()
    return {}


# --------------------------------------------------------------------------- local Pillion server

SERVER: subprocess.Popen | None = None


async def run_server() -> None:
    """The real Pillion server in sim mode, data in sim/data, log into the console."""
    global SERVER
    data = HERE / "data"
    if not (data / "config.json").exists():
        log("hub", "No sim/data yet: run sim/setup_data.py first", "E")
        return
    py = ROOT / "server" / ".venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    env = {**os.environ, "PILLION_DATA": str(data), "PILLION_SIM": "1", "PYTHONUNBUFFERED": "1"}
    proc = await asyncio.create_subprocess_exec(
        str(py if py.exists() else sys.executable), "-m", "uvicorn", "pillion.main:app",
        "--host", "0.0.0.0", "--port", str(SERVER_PORT), cwd=str(ROOT / "server"), env=env,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
    SERVER = proc
    log("hub", f"Pillion server starting on port {SERVER_PORT}")
    async for raw in proc.stdout:
        line = raw.decode("utf-8", "replace").rstrip()
        lvl = "E" if "ERROR" in line or "Traceback" in line else "W" if "WARNING" in line else "I"
        log("server", line, lvl)
    log("hub", f"Pillion server stopped ({await proc.wait()})", "E")


# --------------------------------------------------------------------------- console

def settings() -> dict:
    return {"bounce": CHAT.bounce, "bounce_delay": CHAT.bounce_delay,
            "ai": {"mode": AI.mode, "delay": AI.delay, "slow_delay": AI.slow_delay,
                   "ollama_url": AI.ollama_url, "ollama_model": AI.ollama_model},
            "ha": {"fail_next": HASS.fail_next, "slow": HASS.slow, "travel": HA.TRAVEL}}


@app.get("/")
async def console():
    return FileResponse(HERE / "console.html", headers={"Cache-Control": "no-store"})


@app.get("/state")
async def state():
    return {"contacts": {k: {"title": v["title"], "opener": v["opener"]} for k, v in CONTACTS.items()},
            "scenarios": list(SCENARIOS), "places": list(PLACES), "convs": list(CHAT.convs.values()),
            "ha": HASS.view(), "settings": settings(), "device": Device.serial,
            "simchat": time.time() - CHAT.last_poll < 40, "gps": {"lat": Device.pos[0], "lon": Device.pos[1]},
            "car": car_view(),
            "log": list(LOG)[-300:]}


@app.get("/events")
async def events(request: Request):
    q: asyncio.Queue = asyncio.Queue(maxsize=1000)
    SUBSCRIBERS.add(q)

    async def stream():
        try:
            yield "retry: 2000\n\n"
            while not await request.is_disconnected():
                try:
                    ev = await asyncio.wait_for(q.get(), timeout=15)
                    yield f"data: {json.dumps(ev, ensure_ascii=False)}\n\n"
                except asyncio.TimeoutError:
                    yield ": ping\n\n"
        finally:
            SUBSCRIBERS.discard(q)
    return StreamingResponse(stream(), media_type="text/event-stream")


@app.on_event("startup")
async def startup():
    asyncio.ensure_future(logcat())
    if "--no-server" not in sys.argv:
        asyncio.ensure_future(run_server())

    async def simchat_watch():
        was = None
        while True:
            now = time.time() - CHAT.last_poll < 40
            if now != was:
                emit("simchat", connected=now)
                was = now
            await asyncio.sleep(5)
    asyncio.ensure_future(simchat_watch())


@app.on_event("shutdown")
async def shutdown():
    if SERVER and SERVER.returncode is None:
        SERVER.terminate()


if __name__ == "__main__":
    print(f"Pillion sim hub: http://localhost:{PORT}")
    uvicorn.run(app, host="0.0.0.0", port=PORT, log_level="warning")
