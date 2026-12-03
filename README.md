# Pillion

Answer messages and control your home from an Android Auto screen without a
microphone. Built for motorcycles, and works in a car too.

When a WhatsApp, Google Messages or Slack message arrives while Android Auto is
connected:

1. The phone sends the chat thread and your GPS fix to your **Pillion server** at home.
2. The server adds ride context (moving? heading home? ETA by road? at a Home
   Assistant zone?) and asks an AI for a few reply options. Some options can be
   questions back to you, like "Are you going to Sarah's first?".
3. The phone **reads the message and the options aloud** through your earbuds
   and puts an alert on the Android Auto screen.
4. You tap an option, then **YES** or **NO**. The reply is sent through the
   messaging app's own notification reply, the same way a smartwatch replies.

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

The phone must reach the server from mobile data, for example through Tailscale
or a reverse proxy with HTTPS.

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
- Teams, Signal, Telegram (adding them is mostly a package name in `MessageListener.APPS`).
- Calendar context ("in a meeting until 3").
