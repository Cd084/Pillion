"""Make sim/data: the local Pillion server's settings for the PC test rig.

One made-up rider whose Home Assistant and AI are the hub's fakes. Safe to re-run:
--reset starts over, otherwise an existing rider (and its phone key) is kept.

    server/.venv/Scripts/python sim/setup_data.py [--reset]
"""
import json
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "server"))
DATA = HERE / "data"

import os  # noqa: E402
os.environ["PILLION_DATA"] = str(DATA)
os.environ["PILLION_SIM"] = "1"
from pillion import config as C  # noqa: E402

HUB = "http://127.0.0.1:8790"

if "--reset" in sys.argv:
    shutil.rmtree(DATA, ignore_errors=True)

if (DATA / "config.json").exists():
    cfg = json.loads((DATA / "config.json").read_text())
    rider = cfg["profiles"][0]
    print("kept existing sim data")
else:
    rider = C.new_profile("Sim Rider")
    rider["admin"] = {"allow_system_ai": True, "allow_lan": True}
    rider["persona"].update(
        about="I ride a motorbike to work most days. I can't type while riding.",
        contacts=[
            {"id": "c1", "match": "Sarah", "notes": "My partner.", "address": "", "blocked": False},
            {"id": "c2", "match": "Jordan", "notes": "Riding buddy, plans weekend rides.", "address": "", "blocked": False},
            {"id": "c3", "match": "Pat", "notes": "My manager at work.", "address": "", "blocked": False},
            {"id": "c4", "match": "Unknown Promo", "notes": "Spam.", "address": "", "blocked": True},
        ])
    rider["home"] = {"source": "manual", "lat": 49.2827, "lon": -123.1207, "address": ""}
    rider["ha"] = {"url": HUB, "token": "sim-token"}
    rider["buttons"] = [
        {"id": "b1", "label": "Garage", "entity_id": "cover.garage_door", "confirm": True},
        {"id": "b2", "label": "Front door", "entity_id": "lock.front_door", "confirm": True},
        {"id": "b3", "label": "Porch light", "entity_id": "light.porch", "confirm": False},
        {"id": "b4", "label": "Heater", "entity_id": "switch.heater", "confirm": False},
        {"id": "b5", "label": "Arrive home", "entity_id": "script.arrive_home", "confirm": False},
        {"id": "b6", "label": "Evening", "entity_id": "scene.evening", "confirm": False},
        {"id": "b7", "label": "Gate", "entity_id": "cover.gate", "confirm": True},
        {"id": "b8", "label": "Away mode", "entity_id": "input_boolean.away_mode", "confirm": False},
    ]
    rider["apps"]["sim"] = {**C.APP_RULE_DEFAULTS, "on": True}
    rider["calendar"]["phone"] = False

    cfg = json.loads(json.dumps(C.DEFAULTS))
    # The emulator reaches this PC as 10.0.2.2.
    cfg.update(public_url="http://10.0.2.2:8699", timezone="America/Vancouver", profiles=[rider])
    rider["timezone"] = "America/Vancouver"
    cfg["ai"].update(providers=[
        {"id": "sim", "name": "Sim AI (hub)", "preset": "ollama", "type": "ollama",
         "base_url": HUB, "model": "sim", "api_key": "", "effort": ""},
    ], primary="sim", fallback="")
    DATA.mkdir(parents=True, exist_ok=True)
    (DATA / "config.json").write_text(json.dumps(cfg, indent=2))
    print("made sim/data")

(DATA / "rider.json").write_text(json.dumps({"token": rider["api_token"], "name": rider["name"]}))
print("rider:", rider["name"])
