# Pillion test rig (PC)

This folder lets you test Pillion end to end on a Windows PC, with no car, no
real messages and no real Home Assistant. Everything it needs is faked, and you
drive it all from one web page.

```
 console (browser) ── hub.py ──┬── fake Home Assistant  (/api/states, /api/services)
   http://localhost:8790       ├── fake AI, Ollama API  (/api/chat)
                               ├── Pillion server, sim mode, data in sim/data   :8699
                               └── chat relay + car commands ──┐
                                                               │ long poll
 emulator / phone:  Sim Chat ──────────────────────────────────┘
                     ├─ posts chat notifications the way WhatsApp does ──► Pillion reads them
                     ├─ gets Pillion's replies through the notification's Reply button
                     └─ pretend head unit: browses Pillion's media service like Android Auto
 optional: Desktop Head Unit (Google's real Android Auto screen) ◄── adb forward 5277
```

## Start

```powershell
sim\run.ps1            # emulator, hub + server, both apps, console in the browser
sim\run.ps1 -Build     # rebuild the APKs first
sim\run.ps1 -Dhu       # also the Desktop Head Unit
sim\run.ps1 -Device <serial>   # a USB phone instead of the emulator
sim\run.ps1 -Play -Dhu -Device <serial>   # the Google Play build (Car App Library screens, car group map)
```

The first run creates `sim/data` (made-up rider "Sim Rider"). Use `-Reset` to start
it over. `run.ps1` points Pillion at the local server and key, switches on
notification access, and starts Sim Chat.

## The console

- **Car screen:** Pillion's real Messages, Home and Apps screens, as Android Auto
  would get them: same items, icons, grid or list, and group titles. Tap items, press
  ▶ on the now-playing bar (Pillion keeps that bar empty in Android Auto), and go back. Lists refresh when Pillion says they
  changed, as in the car. **Pillion said** under the screen shows each line Pillion
  speaks (debug builds log it), so you can follow the spoken side without the audio.
- **Messages:** send a message from Alex, Mum, Jordan, Pat, the Family group or a
  blocked spammer, or type your own. `@long` sends a long one, to test the summary.
  The scenarios cover one message, a burst, a follow-up, long, group and blocked.
  **They answer back:** after Pillion sends a reply, the contact answers a few
  seconds later.
- **Home Assistant (fake):**
  - The garage door takes 12 s to open or close (adjustable).
  - The lock takes 2 s, scripts run for 3 s, and the gate is unavailable.
  - Click a tile to change it, as if someone at home did it.
  - "Fail next request" and "slow" test the error paths.
- **AI (fake):** quick canned replies by default. "slow" goes past Pillion's
  time-out, "error" returns a 500, "garbage" returns a reply with no JSON, and
  "ollama" passes requests to a real Ollama. You can see the last prompt Pillion
  sent and the options that came back.
- **Ride (emulator only):** park at home, the office or Alex's, or drive between
  them at a set speed. The server works out the ETA from this position.
- **Log:** Pillion's lines from the phone, the server's lines, and the hub's own
  lines, with filters.

Every console button is also a plain HTTP call (`/chat/send`, `/car/tap`,
`/ha/set`, ...), so test scripts can drive the rig too.

## Desktop Head Unit (real Android Auto screens)

The pretend head unit shows what Pillion sends. To see how Android Auto itself lays
it out, use Google's DHU. The Play Store won't install Android Auto on the
emulator ("not compatible"), so use a real phone over USB:

1. On the phone, turn on USB debugging (Developer options) and plug it in.
2. On the phone, open Android Auto's settings (Settings → Connected devices →
   Connection preferences → Android Auto). Tap **Version** 10 times, then go to
   ⋮ → Developer settings and turn on **Unknown sources**.
3. Each time: in Android Auto, go to ⋮ → **Start head unit server**, then run
   `sim\run.ps1 -Device <serial> -Dhu` (`adb devices` shows the serial).

The phone reaches the hub and server through `adb reverse`, so there's nothing
to change in the firewall. Pillion's debug build (`ca.pillion.debug`) installs
next to the normal app, and Sim Chat posts only its own fake chats.

With the DHU, Pillion sees a real Android Auto connection, so "Work without
Android Auto" is left off. The head unit's size is set in `dhu.ini` (800x480 by
default); `-DhuSize 1280x720` changes it.

## Notes

- Only one device may run Sim Chat at a time: every copy polls the hub, and whichever
  answers first drives the console's car screen. Before switching from the emulator
  to a phone, force-stop Sim Chat on the emulator (or close the emulator).
- The fake AI follows the YES / NO steps: two replies first, then (after "none were
  close") up to two yes/no questions, then two replies the rider hasn't turned down.

- Sim Chat (`ca.pillion.sim`) only appears in Pillion's app list when the server
  runs in sim mode (`PILLION_SIM=1`).
- The debug build of Pillion accepts its server address and key from adb
  (`SimConfigReceiver`, guarded by the DUMP permission). Release builds don't have
  this.
- Nothing here contacts a real Home Assistant or a real messaging app. The only
  outside service is OSRM, for road ETAs, which gets the made-up positions.
