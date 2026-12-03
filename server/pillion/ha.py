"""Each rider's own Home Assistant, over its REST API. The phone never sees the HA token."""
from __future__ import annotations

from . import netguard


class HAError(Exception):
    pass


def _client(prof: dict):
    """The rider's own Home Assistant. Riders without home-network rights must
    use a public address (Nabu Casa, Cloudflare Tunnel, ...)."""
    h = prof["ha"]
    if not h.get("url") or not h.get("token"):
        raise HAError("Home Assistant is not set up")
    return netguard.client(prof["admin"]["allow_lan"], base_url=h["url"].rstrip("/"), timeout=8,
                           headers={"Authorization": f"Bearer {h['token']}"})


async def states(prof: dict) -> list[dict]:
    async with _client(prof) as c:
        r = await c.get("/api/states")
        r.raise_for_status()
        return r.json()


async def state(prof: dict, entity_id: str) -> dict:
    async with _client(prof) as c:
        r = await c.get(f"/api/states/{entity_id}")
        r.raise_for_status()
        return r.json()


async def call(prof: dict, domain: str, service: str, entity_id: str) -> None:
    async with _client(prof) as c:
        r = await c.post(f"/api/services/{domain}/{service}", json={"entity_id": entity_id})
        if r.status_code >= 400:
            raise HAError(f"{r.status_code}: {r.text[:200]}")


# What each kind of entity can do: (state that means "on/open", actions).
# Each action: (label, service, show when state is ...). None = always.
DOMAINS = {
    "cover": [("Open", "open_cover", "closed"), ("Close", "close_cover", "open")],
    "lock": [("Unlock", "unlock", "locked"), ("Lock", "lock", "unlocked")],
    "switch": [("Turn on", "turn_on", "off"), ("Turn off", "turn_off", "on")],
    "light": [("Turn on", "turn_on", "off"), ("Turn off", "turn_off", "on")],
    "fan": [("Turn on", "turn_on", "off"), ("Turn off", "turn_off", "on")],
    "input_boolean": [("Turn on", "turn_on", "off"), ("Turn off", "turn_off", "on")],
    "script": [("Run", "turn_on", None)],
    "scene": [("Activate", "turn_on", None)],
    "button": [("Press", "press", None)],
}


def button_view(btn: dict, st: dict | None) -> dict:
    """What the car shows for one button, and the one action a tap does."""
    entity = btn["entity_id"]
    domain = entity.split(".")[0]
    s = (st or {}).get("state", "unavailable")
    actions = DOMAINS.get(domain, [])
    action = None
    for label, service, when in actions:
        if when is None or when == s:
            action = {"label": label, "service": service}
            break
    if action is None and actions and s not in ("unavailable", "unknown"):
        # Moving states (opening, closing, ...): offer the first action that isn't a no-op.
        label, service, _ = actions[-1] if s in ("opening",) else actions[0]
        action = {"label": label, "service": service}
    return {
        "id": btn["id"],
        "label": btn.get("label") or (st or {}).get("attributes", {}).get("friendly_name", entity),
        "entity_id": entity,
        "state": s,
        "action": action,
        "confirm": bool(btn.get("confirm")),
    }
