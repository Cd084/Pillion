# Pillion

**Answer messages and run your smart home from an Android Auto screen, without
a microphone.** Pillion was built for motorcycles with Android Auto displays,
where riders wear earbuds but have no mic and can't type. It works just as well
in a car.

When a message arrives, Pillion tells you who it's from. Tap **Read it** to hear
it. An AI then suggests a few replies that fit what you're doing: where you are,
whether you're heading home, your ETA, and what's in your calendar. Tap one and
confirm with a big **YES**, and the reply is sent through the app the message
came from.

```
"New WhatsApp message from Sarah."                         [ Read it ]  [ Reply ]
"Sarah says: when will you be home?"
"Option 1: On my way, home around 5:45.
 Option 2: Just leaving the dentist, home in about 30 min.
 Option 3, a question: Are you stopping for groceries first?"
                                                       [1] [2] [3] → [ YES ] [ NO ]
```

## Screenshots

Each rider sets up their own people, apps, calendars, AI and Home Assistant on
their settings page. The admin manages riders and the server.

| People (with addresses and blocking) | Apps and quiet hours |
|---|---|
| ![People](docs/screenshots/rider-people.png) | ![Apps](docs/screenshots/rider-apps.png) |
| **Home Assistant buttons for the car screen** | **Admin: riders, permissions and phones** |
| ![Home Assistant](docs/screenshots/rider-home-assistant.png) | ![Admin](docs/screenshots/admin-riders.png) |

The screenshots show made-up riders.

## What it does

- **Reads incoming messages** from WhatsApp, Google/Samsung Messages and Slack.
  Teams, Signal, Telegram, Messenger and Discord are listed but not yet tested.
- **Announces before reading.** You hear "New message from Sarah" and decide
  whether to listen. Long messages offer a **summary** first.
- **Suggests replies** using the chat history and what it knows about the ride:
  - whether you're moving and which way you're heading
  - your time by road to home or to an appointment
  - your Home Assistant zones
  - your calendar ("on my way to the dentist")
  - your notes about the person, including where they live ("on my way to you")

  Some suggestions are questions back to you ("Are you heading to Sarah's
  first?"). Your answer gives better replies.
- **Sends replies** through the messaging app's own notification reply, the same
  way a smartwatch does. Nothing is sent without your tap and a YES.
- **Home Assistant buttons** on the car screen: garage door, lights, scripts,
  scenes. Each tap does the sensible thing, such as opening the garage if it's
  closed. A button can be set to ask YES/NO first.
- **Per-app rules:** turn an app off, or limit it to hours such as Teams only
  Monday to Friday, 8 to 5. There's a quick on/off switch in the car.
- **Blocked people:** their messages are never read, never answered and never
  leave the phone.
- **Voices:** pick any text-to-speech voice installed on the phone, and its speed.

## How it fits together

```
 Android Auto screen ─── Pillion app (phone) ─── HTTPS ─── Pillion server ─── AI (Ollama, Claude, OpenAI, ...)
   big buttons            reads notifications                 settings            Home Assistant (per rider)
                          speaks via earbuds                   history             calendars, maps, routes
                          GPS, calendars
```

- **The phone app** (`app/`, Kotlin): reads message notifications, speaks
  through your earbuds, and shows the Android Auto screens (Car App Library).
  It sends a message's text, your GPS fix and upcoming calendar events to the
  server only when a message arrives.
- **The server** (`server/`, Python/FastAPI, Docker): holds the settings and
  chat history, works out the ride context, asks the AI, and talks to Home
  Assistant. One server serves many riders, wherever they live.

## Riders and pages

Pillion is multi-rider. The person running the server is the admin.

- **Admin page** (`/`): home network only, password protected.
  - Add riders and manage each rider's phone key.
  - See which phones are online.
  - Set up the system's AI connections.
  - Set system defaults: routing, place lookup, the public address.
  - Per rider, choose whether they may use the system AI and whether they may
    use home-network addresses.
- **Rider page** (`/rider`): each rider's own settings, reachable from anywhere.
  - Name, time zone, reply language and style
  - **People**: notes, address, blocked
  - **Apps** and their hours
  - **Calendars**
  - **AI**: the system's, or their own Ollama, Claude, GitHub Models, OpenAI,
    Gemini, Groq, OpenRouter or any OpenAI-compatible service
  - **Their own Home Assistant**, buttons and home location
  - **Try it**: a test box that shows the reply options for a made-up message
  - Their phones
  - Signing in on another device

  Riders sign in without passwords: tap **Open my settings** in the phone app.
  The link signs you in once and expires after 10 minutes. On a computer, sign in
  on the phone first, then scan the QR code from "Sign in on another device".

## AI connections

| Kind | Notes |
|---|---|
| **Ollama** (your own) | Small models (4–9B) answer in about 5–10 s when warm. The phone asks the server to load the model as soon as Android Auto connects. |
| **Claude** (Anthropic API key) | Default `claude-opus-5-5` at low effort. |
| **GitHub Models** | A GitHub token with `models:read`. GitHub Copilot has no public chat API; this is the closest equivalent. |
| **OpenAI-compatible** | OpenAI, Gemini, Groq, OpenRouter, LM Studio, LiteLLM, … |

Each rider or the admin picks one connection to use first and one to fall back
on. A guard drops replies that invent times when there's no real route time or
calendar time to back them up.

## Running the server

```sh
cd server
PILLION_ADMIN_PASSWORD=change-me docker compose up -d --build     # http://<host>:8686
```

Settings and history live in `server/data/` (mounted at `/data`). Open
`http://<host>:8686` on your home network to reach the admin page.

The first rider is created automatically. Copy its phone key into the app.

`server/stack.yml` is an example Portainer stack. `server/deploy_portainer.py`
builds the image on a Portainer host and redeploys the stack, with no registry
needed. Put your Portainer address and API key file in `server/.deploy.env`
(see the script).

### Reaching it from the road

The phone and the rider page need to reach the server from the internet. The
setup below uses Cloudflare Tunnel and Access. Any HTTPS reverse proxy works, but
keep the admin page off the internet.

1. **Tunnel route:** add a public hostname, e.g. `pillion.example.com`, pointing
   to `http://<server>:8686`, with path `^/(api|rider)(/|$)`. The admin page is
   never routed. The server also refuses admin requests that arrive through
   Cloudflare.
2. **Service token for the phones:**
   1. Zero Trust → Access → Service Auth: create a service token.
   2. Zero Trust → Access → Applications: add a self-hosted app for
      `pillion.example.com` with a **Service Auth** policy that includes that
      token.

   Requests without the token are stopped at Cloudflare. Enter the Client ID
   and Secret in the phone app.
3. **The rider page:** add a second self-hosted app for
   `pillion.example.com/rider` with a **Bypass** policy (Everyone), so browsers
   can reach the rider page. The page has its own sign-in.
4. **Public address:** on the admin page, set the public address to
   `https://pillion.example.com` so sign-in links point there.

## Security

- **Phones:**
  - Each rider's phone sends its own key over HTTPS.
  - Ten bad keys from one IP lock that IP out for 10 minutes.
  - The app refuses plain `http://` for anything except home-network addresses.
  - Its settings are excluded from Android backups.
- **Rider page:**
  - Sign-in uses a one-time link that lasts 10 minutes. The server stores only
    hashes of links and sessions.
  - The session cookie is `HttpOnly`, `Secure` and `SameSite=Strict`, lasts 30
    days, and the rider can sign out everywhere.
  - Every change also needs a custom request header, which blocks cross-site
    requests.
  - Secrets (API keys, Home Assistant token, calendar links) are never sent back
    to the browser.
  - Riders can't change their own permissions or phone key.
- **Riders' own addresses:** a public page could otherwise be used to make the
  server probe its own network. So addresses a rider enters (Home Assistant,
  their own AI, calendar links) must resolve to public internet addresses, and
  redirects are checked too. The admin can let trusted riders use home-network
  addresses; the first rider, normally the admin, can by default.
- **Admin page:** home network only, with an optional password
  (`PILLION_ADMIN_PASSWORD`).

## Privacy

- Message text goes to the AI you choose. To keep everything at home, use
  Ollama.
- Blocked people and switched-off apps are filtered on the phone, so their
  messages are never sent anywhere.
- Calendar events go to the server only with a message. Events marked private
  reach the AI only as "Private appointment".
- Event, home and contact addresses are turned into map points with
  OpenStreetMap (the address is sent to openstreetmap.org) or Google, or this
  can be switched off.

## Installing the app

Pillion isn't on the Play Store, so it has to be sideloaded. Signed APKs are
attached to each [release](../../releases).

1. Install the APK.
2. In the Android Auto app settings, tap **Version** 10 times to unlock
   developer settings. Then go to ⋮ → Developer settings and turn on **Unknown
   sources**.
3. Open Pillion and enter:
   - the server address
   - your phone key
   - if you use Cloudflare Access, the service token's Client ID and Secret

   Then grant notification access, alerts, calendars, and location ("Allow all
   the time").
4. Optional: in Android Auto's settings, turn off its own message notifications
   so you don't get two alerts for each message.

To test at home, turn on "Work without Android Auto" and use "Try a pretend
message".

### Pillion doesn't show up in Android Auto

Android Auto only lists sideloaded apps when it's been told to, and it caches
its app list.

1. Check that **Unknown sources** is still on in Android Auto's developer
   settings. Android Auto updates sometimes turn it off.
2. Force-stop Android Auto (Android settings → Apps → Android Auto → Force stop),
   or restart the phone, then reconnect.
3. Look in Android Auto settings → **Customize launcher** and make sure Pillion
   is ticked.
4. Pillion must be installed in the phone's main profile, not a work profile or
   Samsung Secure Folder.
5. **Known problem:** Android Auto 17.x and later hide every sideloaded app built
   with the Car App Library, even with Unknown sources on. Android Auto's log
   shows `CAR.VALIDATOR: Package DENIED; failed all other checks [ca.pillion]`.
   Unknown sources now only covers media and messaging-notification apps.
   Setting the Play Store as the installer doesn't help, because Android Auto
   checks with the Play Store itself. A fix is being worked on.

## Building

- **App:** `./gradlew :app:assembleRelease`. Signing comes from
  `key.properties`, which isn't in git. Pushing a `v*` tag builds a signed APK
  on GitHub Actions; this needs the `ANDROID_KEYSTORE_BASE64` and related
  secrets.
- **Server:** `pip install -r server/requirements.txt`, then
  `uvicorn pillion.main:app --port 8686` from `server/`.

## Roadmap

- Contact profiles learned from the chat history: relationship, tone and usual
  topics, summarised per person.
- Test Teams, Signal, Telegram, Messenger and Discord. Adding an app is one line
  in `APP_CATALOG` in `server/pillion/config.py`, with no app update.
- Per-rider usage limits for the system AI.
- Screenshots of the car screens.

## Licence

Copyright © 2026 Cd084. No licence has been chosen yet, so all rights are
reserved for now.
