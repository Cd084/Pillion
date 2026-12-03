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
DEFAULTS: dict[str, Any] = {
    "ai": {
        "providers": [],  # [{id, name, preset, type, base_url, model, api_key, effort}]
        "primary": "",
        "fallback": "",
        "timeout_s": 15,
    },
    "ha": {"url": "", "token": ""},
    "eta": {"provider": "osrm", "osrm_url": "https://router.project-osrm.org", "google_key": ""},
    "timezone": "America/Toronto",
    "profiles": [],  # one per rider; each phone key belongs to one profile
}

# Settings that belong to one rider.
PROFILE_DEFAULTS: dict[str, Any] = {
    "id": "",
    "name": "",
    "api_token": "",
    "persona": {
        "about": "I'm riding my motorcycle and can't type. Keep replies short and natural.",
        "style": "Casual, friendly, short. No emojis unless the other person uses them.",
        "contacts": [],  # [{match, notes}]
    },
    "replies": {"count": 4, "language": "English"},
    "home": {"source": "ha", "lat": None, "lon": None},
    "buttons": [],  # [{id, label, entity_id, confirm}]
}

LEGACY_PROFILE_KEYS = ("api_token", "persona", "replies", "home", "buttons")


def new_profile(name: str = "Rider") -> dict:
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
            first = new_profile(saved.get("persona", {}).get("name") or "Rider")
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


def save(cfg: dict) -> None:
    with _lock:
        _write(cfg)


def _write(cfg: dict) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    tmp = CONFIG_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    tmp.replace(CONFIG_FILE)


SECRET_FIELDS = ("api_key", "token", "google_key")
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
