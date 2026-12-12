"""Settings, stored as one JSON file in the data folder.

Everything the rider would otherwise have to type on a phone lives here and is
edited in the web page the server serves.
"""
from __future__ import annotations

import json
import os
import secrets
import threading
from pathlib import Path
from typing import Any

DATA_DIR = Path(os.environ.get("PILLION_DATA", "data"))
CONFIG_FILE = DATA_DIR / "config.json"

# Ready-made AI connections. Every OpenAI-compatible service uses the same code;
# only the address and the key differ.
PROVIDER_PRESETS: dict[str, dict[str, str]] = {
    "ollama": {"type": "ollama", "base_url": "http://192.168.1.10:11434", "model": "qwen3.5:9b"},
    "anthropic": {"type": "anthropic", "base_url": "", "model": "claude-opus-5-5"},
    "github": {"type": "openai", "base_url": "https://models.github.ai/inference", "model": "openai/gpt-4.1-mini"},
    "openai": {"type": "openai", "base_url": "https://api.openai.com/v1", "model": "gpt-4.1-mini"},
    "gemini": {"type": "openai", "base_url": "https://generativelanguage.googleapis.com/v1beta/openai", "model": "gemini-2.5-flash"},
    "groq": {"type": "openai", "base_url": "https://api.groq.com/openai/v1", "model": "llama-3.3-70b-versatile"},
    "openrouter": {"type": "openai", "base_url": "https://openrouter.ai/api/v1", "model": "openai/gpt-4.1-mini"},
    "custom": {"type": "openai", "base_url": "http://localhost:1234/v1", "model": ""},
}

# Settings shared by everyone on this server.
SCHEMA = 2  # bump with a migration in load()

DEFAULTS: dict[str, Any] = {
    "schema": SCHEMA,
    # The address riders reach this server at from the internet, used in
    # sign-in links, e.g. https://pillion.example.com. Blank: the address the
    # request came in on.
    "public_url": "",
    # The system's own AI connections. Riders use these unless they set up
    # their own (and the admin allows them to use the system's).
    "ai": {
        "providers": [],  # [{id, name, preset, type, base_url, model, api_key, effort}]
        "primary": "",
        "fallback": "",
        "timeout_s": 15,
    },
    # osrm_url: arrival times, and shared routes if Valhalla doesn't answer.
    # valhalla_url: shared routes (vehicle types, avoid highways/tolls/ferries).
    "eta": {"provider": "osrm", "osrm_url": "https://router.project-osrm.org", "google_key": "",
            "valhalla_url": "https://valhalla1.openstreetmap.de"},
    # How event places become map points: "osm" (OpenStreetMap Nominatim, free),
    # "google" (uses the Google key above) or "off".
    "calendar": {"geocoder": "osm"},
    "timezone": "UTC",  # default for riders whose phone hasn't said yet
    "profiles": [],  # one per rider; each phone key belongs to one profile
}

# Settings that belong to one rider.
# Messaging apps the phone can read. Packages live here, not in the app, so a
# new one only needs a server update. Apps marked "tested": False haven't been
# tried yet and start switched off.
APP_CATALOG: dict[str, dict[str, Any]] = {
    "whatsapp": {"name": "WhatsApp", "packages": ["com.whatsapp", "com.whatsapp.w4b"], "tested": True},
    "messages": {"name": "Messages", "packages": ["com.google.android.apps.messaging",
                                                  "com.samsung.android.messaging"], "tested": True},
    "slack": {"name": "Slack", "packages": ["com.Slack"], "tested": True},
    "teams": {"name": "Microsoft Teams", "packages": ["com.microsoft.teams"], "tested": False},
    "signal": {"name": "Signal", "packages": ["org.thoughtcrime.securesms"], "tested": False},
    "telegram": {"name": "Telegram", "packages": ["org.telegram.messenger"], "tested": False},
    "messenger": {"name": "Facebook Messenger", "packages": ["com.facebook.orca"], "tested": False},
    "discord": {"name": "Discord", "packages": ["com.discord"], "tested": False},
}
# The PC test rig's fake messenger (sim/simchat). Only listed when the server runs in sim mode.
if os.environ.get("PILLION_SIM"):
    APP_CATALOG["sim"] = {"name": "Sim Chat", "packages": ["ca.pillion.sim"], "tested": True}

# Per rider and app: on/off, and optionally "only during these hours".
# days: 0 = Monday ... 6 = Sunday. start > end means overnight (22:00-06:00).
# keep_hours: how long the phone keeps the app's messages so the AI sees the
# whole conversation (0 = keep nothing). The server keeps its copy as long.
KEEP_HOURS = (0, 1, 3, 12, 24, 48, 72)
APP_RULE_DEFAULTS = {"on": True, "hours_only": False, "days": [0, 1, 2, 3, 4], "start": "08:00", "end": "17:00",
                     "keep_hours": 24}


def keep_hours(prof: dict, key: str) -> int:
    """How long to keep messages from app [key] for this rider."""
    v = {**APP_RULE_DEFAULTS, **(prof.get("apps") or {}).get(key, {})}.get("keep_hours")
    try:
        v = int(v)
    except (TypeError, ValueError):
        return APP_RULE_DEFAULTS["keep_hours"]
    return min(max(v, 0), max(KEEP_HOURS))


def app_key(name: str) -> str | None:
    """"WhatsApp" -> "whatsapp" (the phone names apps by display name)."""
    return next((k for k, m in APP_CATALOG.items() if m["name"] == name), None)

PROFILE_DEFAULTS: dict[str, Any] = {
    "id": "",
    "name": "",
    "api_token": "",
    # Set by the admin only; riders see these but can't change them.
    "admin": {
        "allow_system_ai": True,  # may use the system's AI connections
        "allow_lan": False,       # may point HA / AI / calendars at the server's home network
    },
    "timezone": "",  # blank: the phone's own time zone
    "persona": {
        "about": "I'm on the road and can't type. Keep replies short and natural.",
        "vehicle": "",   # motorcycle, scooter, bicycle, car, van, truck, bus, tractor, machine, boat, other
        "style": "Casual, friendly, short. No emojis unless the other person uses them.",
        "work": "",      # what they do, e.g. "site manager at a builder, start 7am"
        "routine": "",   # their usual week, e.g. "to work Mon-Fri, gym Tue/Thu evenings"
        "emoji": "",     # "", never, match, some, lots
        "signoff": "",   # e.g. "x" with family, "Cheers" at work
        "avoid": "",     # words or topics never to use
        # [{id, match, relationship, tone, notes, address, blocked}]
        # relationship: partner, family, close_friend, friend, work, client, other
        # tone: "" (match the chat), casual, friendly, professional, formal
        # "blocked": never read or answer them
        "contacts": [],
    },
    "replies": {"count": 4, "language": "English"},
    # source: "ha" (Home Assistant home zone), "address", or "manual" (lat/lon)
    "home": {"source": "ha", "lat": None, "lon": None, "address": ""},
    "ha": {"url": "", "token": ""},  # the rider's own Home Assistant
    # "system": the server's AI connections; "own": the rider's below.
    "ai": {"mode": "system", "providers": [], "primary": "", "fallback": "", "timeout_s": 20},
    "buttons": [],  # [{id, label, entity_id, confirm}]
    "apps": {k: {**APP_RULE_DEFAULTS, "on": v["tested"]} for k, v in APP_CATALOG.items()},
    # Calendar context: the phone's own calendars plus private ICS links.
    "calendar": {"on": True, "phone": True, "hours_before": 3, "hours_after": 10,
                 "feeds": []},  # [{id, name, ics_url, on}]
}


def app_rules(prof: dict) -> list[dict]:
    """What the phone needs: which packages to read and when."""
    out = []
    for key, meta in APP_CATALOG.items():
        r = {**APP_RULE_DEFAULTS, **(prof.get("apps") or {}).get(key, {})}
        out.append({"key": key, "name": meta["name"], "packages": meta["packages"], "on": bool(r["on"]),
                    "keep_hours": keep_hours(prof, key),
                    "hours": {"days": r["days"], "start": r["start"], "end": r["end"]} if r["hours_only"] else None})
    return out

LEGACY_PROFILE_KEYS = ("api_token", "persona", "replies", "home", "buttons")

# What a rider may change on their own settings page. Everything else (id,
# phone key, admin permissions) is the admin's.
RIDER_KEYS = ("name", "timezone", "persona", "replies", "home", "ha", "ai", "buttons", "apps", "calendar")


def blocked(prof: dict, sender: str, conversation: str = "") -> bool:
    hay = f"{sender} {conversation}".lower()
    return any(c.get("blocked") and c.get("match") and c["match"].lower() in hay
               for c in prof["persona"].get("contacts", []))


def blocked_list(prof: dict) -> list[str]:
    return [c["match"] for c in prof["persona"].get("contacts", []) if c.get("blocked") and c.get("match")]


def rider_view(prof: dict) -> dict:
    """A rider's own settings, safe to send to their browser."""
    v = {k: prof[k] for k in RIDER_KEYS}
    v = masked(v)
    v["id"] = prof["id"]
    v["admin"] = dict(prof["admin"])
    return v


def apply_rider_update(prof: dict, body: dict) -> dict:
    """The rider's edits on top of their profile: only rider keys, secrets the
    browser sent back masked keep their stored value."""
    # Only known keys, each the same kind of value as the default (a dict
    # stays a dict ...), so a hand-made request can't break the profile.
    ok = {k: body[k] for k in RIDER_KEYS
          if k in body and isinstance(body[k], type(PROFILE_DEFAULTS[k]) if k != "timezone" else str)}
    new = unmask(ok, {k: prof[k] for k in RIDER_KEYS})
    merged = _merge(prof, new)
    merged["name"] = str(merged.get("name") or "User")[:60]
    for c in merged["persona"].get("contacts", []):
        c.setdefault("id", secrets.token_hex(4))
    return merged


def new_profile(name: str = "User") -> dict:
    p = json.loads(json.dumps(PROFILE_DEFAULTS))
    p.update(id=secrets.token_hex(4), name=name, api_token=secrets.token_urlsafe(32))
    return p


_lock = threading.Lock()


def _merge(defaults: dict, saved: dict) -> dict:
    out = dict(defaults)
    for k, v in saved.items():
        if isinstance(v, dict) and isinstance(defaults.get(k), dict):
            out[k] = _merge(defaults[k], v)
        else:
            out[k] = v
    return out


def load() -> dict:
    with _lock:
        saved = {}
        if CONFIG_FILE.exists():
            saved = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
        changed = False
        if not saved.get("profiles"):
            # First start, or a config from before profiles existed.
            first = new_profile(saved.get("persona", {}).get("name") or "User")
            for k in LEGACY_PROFILE_KEYS:
                if k in saved:
                    first[k] = saved[k] if k != "persona" else _merge(first["persona"], saved[k])
            first["persona"].pop("name", None)
            if not first["api_token"]:
                first["api_token"] = secrets.token_urlsafe(32)
            saved["profiles"] = [first]
            changed = True
        for k in LEGACY_PROFILE_KEYS:
            if k in saved:
                saved.pop(k)
                changed = True
        if saved.get("schema", 1) < 2:
            old_ha = saved.pop("ha", None) or {}
            for p in saved["profiles"]:
                if old_ha.get("url") and not (p.get("ha") or {}).get("url"):
                    p["ha"] = {"url": old_ha["url"], "token": old_ha.get("token", "")}
                p.setdefault("admin", {})["allow_lan"] = True
            saved["schema"] = 2
            changed = True
        cfg = _merge(DEFAULTS, saved)
        cfg["profiles"] = [_merge(PROFILE_DEFAULTS, p) for p in cfg["profiles"]]
        for p in cfg["profiles"]:
            if not p["api_token"]:
                p["api_token"] = secrets.token_urlsafe(32)
                changed = True
        if changed:
            _write(cfg)
        return cfg


def profile_for_token(cfg: dict, token: str) -> dict | None:
    for p in cfg["profiles"]:
        if token and secrets.compare_digest(token, p["api_token"]):
            return p
    return None


def revision() -> str:
    """Changes whenever the settings file is written (web page, car or phone)."""
    try:
        return str(CONFIG_FILE.stat().st_mtime_ns)  # text: too big for a JS number
    except OSError:
        return "0"


def save(cfg: dict) -> None:
    with _lock:
        _write(cfg)


def _write(cfg: dict) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    tmp = CONFIG_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    tmp.replace(CONFIG_FILE)


SECRET_FIELDS = ("api_key", "token", "google_key", "ics_url")
MASK = "••••••"


def masked(cfg: dict) -> dict:
    """A copy safe to send to the browser: secrets replaced by a mask."""
    def walk(o):
        if isinstance(o, dict):
            return {k: (MASK if k in SECRET_FIELDS and v else walk(v)) for k, v in o.items()}
        if isinstance(o, list):
            return [walk(x) for x in o]
        return o
    return walk(cfg)


def unmask(new: dict, old: dict) -> dict:
    """Put back secrets the browser sent as the mask (i.e. left unchanged)."""
    def walk(n, o):
        if isinstance(n, dict):
            res = {}
            for k, v in n.items():
                ov = o.get(k) if isinstance(o, dict) else None
                if k in SECRET_FIELDS and v == MASK:
                    res[k] = ov or ""
                else:
                    res[k] = walk(v, ov)
            return res
        if isinstance(n, list):
            # Providers are matched by id so reordering keeps their keys.
            olist = o if isinstance(o, list) else []
            byid = {x.get("id"): x for x in olist if isinstance(x, dict)}
            return [walk(x, byid.get(x.get("id")) if isinstance(x, dict) else None) for x in n]
        return n
    return walk(new, old)
