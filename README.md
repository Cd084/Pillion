# Pillion

Answer messages and control your home from an Android Auto screen without a
microphone. Built for motorcycles, and works in a car too.

When a message arrives in one of the rider's switched-on apps while Android Auto
is connected:

1. You hear **"New WhatsApp message from Sarah"** in your earbuds, and the car
   screen shows big **Read it** / **Reply** buttons. For a long message you get
   **Summary** / **Read all**; after the summary you're asked if you want it all.
2. Meanwhile the phone sends the chat thread, your GPS fix and what's in your
   calendar to your **Pillion server** at home. The server adds ride context
   (moving? heading home? ETA by road? heading towards an upcoming appointment?)
   and asks an AI for a few reply options, plus a summary if the message is long.
   Some options can be questions back to you, like "Are you going to Sarah's first?".
3. After the message is read, the options are read out.
4. You tap an option, then **YES** or **NO**. The reply is sent through the
   messaging app's own notification reply, the same way a smartwatch replies.

The phone app can switch to the old "read everything straight away" or to
silent, and has a choice of voice and speed.

### Calendars

Replies can use what the rider has on: "On my way to the dentist, there about
5:45" when they're riding towards an appointment's address. The AI offers it as
one option, never as fact, and keeps details to people it suits (work chats get
"at an appointment"); events marked private are never described.

- **The phone's calendars**: anything syncing to the phone (Google, Outlook
  app, shared calendars). Untick ones you don't want in the phone app.
- **Calendar links (ICS)** on the server's web page for anything not on the
  phone: a Google calendar's secret iCal address, a published Outlook calendar.
- Event addresses are turned into map points with OpenStreetMap (free; the
  address is sent to openstreetmap.org) or Google, or this can be turned off.

### Which apps, and when

Each rider chooses on the server's web page which apps are read: WhatsApp,
Messages (Google or Samsung), Slack, and, not yet tried, Teams, Signal, Telegram,
Facebook Messenger and Discord. Each app can be limited to certain days and hours,
e.g. Teams only Mon-Fri 08:00-17:00 (overnight ranges like 22:00-06:00 work too).
Messages outside those hours stay on the phone as normal and are never sent to the
AI. The **Apps** tile in the car, and the phone app, have a quick on/off switch
for each app.

The home screen in Android Auto also has **Home Assistant buttons** (garage
door, lights, ...). Each tap does the sensible thing, for example opening the
garage if it's closed. Buttons can ask YES/NO first.

## Parts

| Folder | What |
|---|---|
| `server/` | Python/FastAPI. Web settings page, AI connections, Home Assistant, chat history. Runs in Docker. |
| `app/` | Android app (Kotlin). Notification listener, text-to-speech, GPS, Android Auto screens (Car App Library, IoT category). |

## AI connections

Set them up in the server's web page. Pick one to use first and one as a fallback.

- **Ollama**: your own server. Warm 4–9B models answer in about 5 s on 2× P40. The phone
  asks the server to load the model as soon as Android Auto connects.
- **Claude** (Anthropic API key). Default model `claude-opus-5-5` at low effort,
  with Anthropic's server-side refusal fallback turned on.
- **GitHub Models**: uses a GitHub token with `models:read`. GitHub Copilot has
  no public chat API, so this is the closest equivalent.
- **Any OpenAI-compatible service**: OpenAI, Gemini, Groq, OpenRouter, LM Studio, LiteLLM.

The "Try it" box on the web page sends a made-up message and shows the options
and timing, so you can compare connections.

## Running the server

```sh
cd server
docker compose up -d --build      # http://<host>:8686
```

Set `PILLION_ADMIN_PASSWORD` to protect the settings page (HTTP basic auth, any
user name). Settings and chat history live in `server/data/`.

### Deploying (Portainer, no registry)

`server/stack.yml` is the Portainer stack (fixed address on `lan-vlan1`, data
in `/raid_storage/r6-ssd/Docker/volumes/pillion`). To update after a change:

```sh
cd server && .venv/Scripts/python deploy_portainer.py
```

The script builds the image on the Docker host from `server/` and redeploys
the stack.

### Reaching it from the road: Cloudflare Tunnel + Access

1. In the existing tunnel, add a public hostname, e.g. `pillion.example.com`, with
   service `http://192.168.129.63:8686` and **path `^/api/`**. Only the phone
   API goes out; the settings page stays on the LAN. The server also refuses
   any settings request that comes through Cloudflare.
2. Zero Trust → Access → **Service Auth** → create a service token. Copy the
   Client ID and Client Secret (the secret is shown only once).
3. Zero Trust → Access → Applications → add a self-hosted app for that
   hostname. Add a policy with action **Service Auth** that includes the token
   from step 2. Requests without the token are stopped at Cloudflare.
4. In the phone app, enter `https://pillion.example.com`, the rider's phone
   key, and the Client ID and Secret.

The result is three layers: Cloudflare Access (service token), HTTPS end to end
to Cloudflare, and the rider's phone key. Ten bad keys from one IP lock that
IP out for 10 minutes. The app refuses plain `http://` for anything except LAN
addresses, and its keys are excluded from Android backups.

Local development:

```sh
cd server
python -m venv .venv && .venv/Scripts/pip install -r requirements.txt
.venv/Scripts/python -m uvicorn pillion.main:app --port 8686
```

## Installing the app

Pillion isn't on the Play Store, so it has to be sideloaded:

1. Install the APK.
2. In the Android Auto app settings, tap **Version** 10 times to unlock
   developer settings. Then, in the ⋮ menu → Developer settings, turn on
   **Unknown sources**.
3. Open Pillion on the phone. Enter the server address and phone key, then
   grant notification access, alerts and location ("Allow all the time").
4. Optional: in Android Auto settings, turn off its own message notifications
   so you don't get two alerts for each message.

"Work without Android Auto" plus "Try a pretend message" lets you test
everything on the phone at home.

## Roadmap

- Contact profiles: the server already stores every thread. The plan is to
  summarise each contact (relationship, tone, usual topics) and feed that to the AI.
- Try Teams, Signal, Telegram, Messenger and Discord for real. Adding another app
  is one line in `APP_CATALOG` in `server/pillion/config.py`, with no app update needed.
- Calendar context ("in a meeting until 3").
