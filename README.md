# Pillion

**Answer messages and run your smart home without a microphone or a keyboard.**
For any vehicle where reading and replying to messages is hard: because of
noise, because there's no mic or keyboard to hand, or just because your hands
and eyes are busy. Cars, vans, trucks, tractors, boats, motorcycles and
bicycles. Pillion started on a motorcycle, where you wear earbuds but have no
mic and can't type.

It works on an Android Auto screen, or on the phone itself in a mount.

Everything is a **YES / NO** question, spoken through your earbuds or speakers and shown as big
buttons. An AI writes the replies to fit what you're doing: where you are,
whether you're heading home, your ETA, your calendar, who the person is, and how
you usually write to them. Nothing is sent until you say YES, and it goes out
through the app the message came from. With a mic, you can also just say "yes"
or "no" (optional).

```
"New message from Alex on WhatsApp. Would you like to listen to it?"   YES
"Alex says: when will you be home? I have 2 replies. Hear them?"       YES
"Reply one: On my way, home about 5:45 x. Send it?"                     NO
"Reply two: Stopping for fuel, home by 6. Send it?"                     NO
"Was either close?"                                                     YES
"Was the first one closer?"                                             YES
"Should I say when you'll be there?"                                    YES
"Reply one: Leaving now, home about 5:50 x. Send it?"                   YES
"Sent."
```

## Screenshots

### On the phone

Pillion opens on your messages, like its car screen; settings are behind the
gear. No Android Auto screen? Tap **Start** and the phone becomes the road
screen. When a message arrives it comes up by itself, over maps or the lock
screen. The buttons are huge, one word each, and every tap buzzes.

| A new message | The message, read aloud | A reply to send | Done, plus Home buttons |
|---|---|---|---|
| ![Listen to it?](docs/screenshots/phone-listen.png) | ![Hear the replies?](docs/screenshots/phone-replies.png) | ![Send reply 1?](docs/screenshots/phone-send.png) | ![Home buttons](docs/screenshots/phone-home.png) |

Mounted sideways, the question sits beside the buttons:

![Landscape](docs/screenshots/phone-landscape.png)

### In the car (Android Auto)

The same questions, as big coloured tiles. Home Assistant buttons sit under
every question, so they're always one tap away.

| A new message | The message, read aloud |
|---|---|
| ![Listen to it?](docs/screenshots/car-listen.png) | ![Hear the replies?](docs/screenshots/car-replies.png) |
| **A reply to send** | **Sent: back to Home** |
| ![Send reply 1?](docs/screenshots/car-send.png) | ![Home after sending](docs/screenshots/car-sent.png) |
| **Home tab** | **Apps tab** |
| ![Home](docs/screenshots/car-home.png) | ![Apps](docs/screenshots/car-apps.png) |

Tapping an app asks before it changes anything:

![Turn Sim Chat off?](docs/screenshots/car-app-question.png)

### Settings

Each user sets up their own profile, people, apps, calendars, AI and Home
Assistant on their settings page. The admin manages users and the server.

| About you | People: who they are and how you write to them |
|---|---|
| ![You](docs/screenshots/rider-you.png) | ![People](docs/screenshots/rider-people.png) |
| **Learning from your replies** | **Apps: quiet hours and how long to keep chats** |
| ![Learning](docs/screenshots/rider-learning.png) | ![Apps](docs/screenshots/rider-apps.png) |
| **Home Assistant buttons** | **Admin: users, permissions and phones** |
| ![Home Assistant](docs/screenshots/rider-home-assistant.png) | ![Admin](docs/screenshots/admin-riders.png) |

The screenshots show made-up people.

## What it does

- **Reads incoming messages** from WhatsApp, Google/Samsung Messages and Slack.
  Teams, Signal, Telegram, Messenger and Discord are listed but not yet tested.
- **Announces before reading.** You hear "New message from Alex on WhatsApp.
  Would you like to listen to it?" and answer YES or NO. Long messages offer a
  **summary** first.
- **Group chats are clear.** "New message from Alex in the group Family", and
  every reply asks "Send reply 1 to the group?", so you know everyone will see
  it.
- **Remembers the whole conversation.** The phone keeps each chat for as long as
  you choose per app (1 to 72 hours, 24 by default), even when you aren't
  on the road. The AI sees what was said in between, not just the newest message, so
  its replies don't drag up old questions. If you read a chat on the phone
  itself, Pillion notes that you may have replied there.
- **Nothing old left waiting.** A message you read, answer or clear outside
  Pillion leaves its list a few seconds later. One you never answer counts as
  read after 30 minutes; change that under **Options** in the settings (5
  minutes to 2 hours, or no limit). The messaging app itself still shows it as
  unread.
- **Two screens, same questions:** Android Auto (Messages, Home, Apps and
  Group tabs), or the phone's own road screen for when there's no Android
  Auto. The road screen pops up over other apps and the lock screen when a
  message arrives, and works in portrait and landscape. In the Google Play
  build, a new message also pops up on the car screen, like Google Messages
  does; tap it to open Pillion.
- **Voice answers (optional, for anyone with a mic):** turn on **Answer by
  saying yes or no** in the app. After each question Pillion listens for about
  6 seconds: "yes" (yeah, yep, okay), "no" (nope, skip, not now) or "again".
  Anything unclear gets one "Say yes or no", then the buttons wait as usual.
  Speech is recognised on the phone by Android's offline recognizer (the app
  offers to download its language pack). On the phone it hears a connected
  Bluetooth headset or helmet intercom, otherwise the phone's own mic. In the
  car (Google Play build) it uses the car's microphone, but only while Pillion
  is on the car screen: Android Auto gives the mic to the app on screen, so
  with Maps showing, tap the new-message pop-up first. The GitHub build doesn't
  listen in the car.
- **Suggests replies** using the chat history and what it knows about the trip:
  - whether you're moving and which way you're heading
  - your time by road to home or to an appointment
  - the route in **Google Maps or Waze**, if you've set one: time left and ETA.
    Maps apps don't share the destination, so Pillion guesses it from places it
    knows (home, people's addresses, calendar places) whose road time matches.
  - your Home Assistant zones
  - your calendar ("on my way to the dentist")
  - who the person is (partner, family, friend, work colleague...), the tone you
    use with them, and where they live ("on my way to you")
  - about you: what you travel in (so it says "driving" or "riding"), your work,
    your usual week, emoji, how you sign off, words you never use

  If you say NO to the replies, it asks whether either was close and a yes/no
  question or two ("Should I say when you'll be there?"), then writes new ones.
- **Learns from you.** Every reply you send, and every one you turn down, is
  remembered. Your past replies to that person (and to similar messages) go to
  the AI with each new message, and the AI keeps short notes on how you write to
  each person. Your settings page shows how often the first reply was the one
  you sent.
- **Sends replies** through the messaging app's own notification reply, the same
  way a smartwatch does. Nothing is sent without a YES.
- **Buddy groups** for travelling together. Start a group in the Pillion app
  (**Buddy groups**) or on your settings page: name it and set its messages,
  then send buddies its 4-digit code (by text, email, anything) or let them scan
  its QR code with Pillion. Buddies need to be users on the same Pillion server;
  up to 20 per group, joining any time while the group lasts, leaving whenever
  they like. A group ends 24 hours after its last trip together (two members
  within 2 km of each other and moving); a new group has 24 hours for its first,
  or, made ahead of time with a **first ride date**, lasts until the end of that day.
  Each group sets its own **quick messages** ("Stopping for fuel", "Object on
  the road", "S.O.S.") and which ones send your position. On the road, the
  **Group** tab sends one with a tap and a YES (S.O.S. asks twice), and it's read
  out to everyone else: "Sam in Sunday Ride: Object on the road. Sam is 400
  metres north of you." Off the road it arrives as a phone notification that
  opens their position on a map.
- **Group map**: each member chooses whether to show where they are to the
  group while they're on the road (off until they turn it on), and how far away
  buddies may be and still show. Members who show theirs see the others on an
  OpenStreetMap map in the app (**Buddy groups → Map**, or **Map** in the road
  screen's Group tab). In the car (Google Play build), the Group tab's
  **Group map** shows Android Auto's own map with a coloured pin per buddy
  and a list beside it: "Sam · 2.4 km behind on the route", plus the route's
  next stop (tap to navigate there). Someone who stops showing theirs stays
  greyed out as "last seen here" until you close the map. The GitHub build
  shows the same list without the map.
- **Shared routes**: whoever started a group can give it one route: stops
  planned in the app (search a place, add where you are, or long-press the
  map) or on the settings page, where a GPX file can be loaded too. The roads
  between the stops come from a Valhalla router (FOSSGIS's public one by
  default, OSRM if it's down), set for your vehicle type, with **No highways**,
  **No tolls** and **No ferries** choices. If the router can't avoid one, the
  route page says so.
  Everyone in the group sees it on the group map and opens it in their own maps
  app: **Google Maps from here** (the stops still to go), or **Other maps app**
  (a GPX file for OsmAnd, Organic Maps and others). Buddies then show as "3 km
  ahead on the route" or "off the route", and the car's Group tab gets a
  **Next stop** tile that hands the next stop to the car's navigation app
  (it's on the car's group map too).
- **AI routes**: instead of placing stops yourself, type the trip into
  **Describe a trip for the AI** on the Plan route page (or the settings page)
  and tap **Make a route**: "a twisty half-day loop with a coffee stop", "back
  roads to Kingston via Perth, lunch on the way". Your AI picks towns from a
  list of real ones in the area (from OpenStreetMap), with real cafés, fuel and
  restaurants near the right point, and ticks **No highways** if you asked for
  back roads. The server checks the time against what you asked and trims or
  asks again. It starts from your first stop, or where you are, or home. You
  check and change the stops before saving, and the summary lists any place it
  couldn't find. Takes about 20 to 40 seconds.
- **Home Assistant buttons**: garage door, lights, scripts, scenes. Each tap
  does the sensible thing, such as opening the garage if it's closed. A button
  can be set to ask YES/NO first.
- **Per-app rules:** turn an app off, or limit it to hours such as Teams only
  Monday to Friday, 8 to 5. There's a quick on/off switch in the car, which
  asks YES/NO before it changes anything.
- **Blocked people:** their messages are never read, never answered and never
  leave the phone.
- **Voices:** pick any text-to-speech voice installed on the phone, and its speed.

## How it fits together

```
 Android Auto screen ─┐
   big YES/NO tiles   ├─ Pillion app (phone) ─── HTTPS ─── Pillion server ─── AI (Ollama, Claude, OpenAI, ...)
 or the phone's own  ─┘   reads notifications                settings            Home Assistant (per user)
   road screen            speaks via earbuds                 history, learning   calendars, maps, routes
                          GPS, calendars, maps route
```

- **The phone app** (`app/`, Kotlin): reads message notifications, speaks
  through your earbuds, and shows the YES / NO questions on the Android Auto
  screen or on its own road screen. One engine drives both. The Google Play
  build draws real Android Auto screens (Car App Library); the GitHub APK shows
  them as a media app, because Android Auto hides sideloaded Car App Library
  apps.
  It sends a message's text, your GPS fix, any maps route and upcoming calendar
  events to the server only when a message arrives.
- **The server** (`server/`, Python/FastAPI, Docker): holds the settings, chat
  history and what it has learned, works out the trip context, asks the AI, and
  talks to Home Assistant. One server serves many users, wherever they live.

## Users and pages

Pillion is multi-user. The person running the server is the admin.

- **Admin page** (`/`): home network only, password protected.
  - Add users and manage each user's phone key.
  - See which phones are online.
  - Set up the system's AI connections.
  - Set system defaults: routing, place lookup, the public address.
  - Per user, choose whether they may use the system AI and whether they may
    use home-network addresses.
- **Settings page** (`/rider`): each user's own settings, reachable from anywhere.
  - **You**: name, time zone, reply language, about you, work, usual week, how
    you write, emoji, sign-off, words never to use
  - **People**: who they are (partner, family, friend, work...), how you write
    to them, notes, address, blocked. People who've messaged you but aren't
    listed yet can be added with one tap.
  - **Learning**: how often the first reply offered was the one you sent, the
    notes the AI keeps on how you write (each can be forgotten), and a download
    of your training data
  - **Apps**: their hours, and how long the phone keeps their conversations
  - **Calendars**
  - **AI**: the system's, or their own Ollama, Claude, GitHub Models, OpenAI,
    Gemini, Groq, OpenRouter or any OpenAI-compatible service
  - **Their own Home Assistant**, buttons and home location
  - **Try it**: a test box that shows the reply options for a made-up message
  - Their phones
  - Signing in on another device

  Users sign in without passwords: tap **Open my settings** in the phone app.
  The link signs you in once and expires after 10 minutes. On a computer, sign in
  on the phone first, then scan the QR code from "Sign in on another device".

## AI connections

| Kind | Notes |
|---|---|
| **Ollama** (your own) | Small models (4–9B) answer in about 5–10 s when warm. The phone asks the server to load the model as soon as Android Auto connects. |
| **Claude** (Anthropic API key) | Default `claude-opus-5-5` at low effort. |
| **GitHub Models** | A GitHub token with `models:read`. GitHub Copilot has no public chat API; this is the closest equivalent. |
| **OpenAI-compatible** | OpenAI, Gemini, Groq, OpenRouter, LM Studio, LiteLLM, … |

Each user or the admin picks one connection to use first and one to fall back
on. A guard drops replies that invent times when there's no real route time or
calendar time to back them up.

### Learning and training data

Pillion learns in the prompt, so it works with any AI and gets better from the
first trip:

- **Every message is a round:** the replies offered, the ones you turned down,
  the one you said was close, your answers to its questions, and what you sent.
  The server works this out from the calls the phone already makes.
- **Examples:** your last few sent replies to the same person, and to similar
  messages from others, go to the AI with each new message.
- **Style notes:** after 3 sent replies to a person (then every 5), the AI
  writes short notes on how you write to them, and to everyone overall.

The same rounds can be exported as JSONL for fine-tuning a model later: from
the settings page (**Download training data**), or for every user from the admin
page's `/admin/export`. Each line is either
`{"type": "sft", "messages": [system, user, assistant]}` (the prompt the model
saw and the reply you sent) or
`{"type": "pair", "prompt": [...], "chosen": ..., "rejected": ...}` (what you
sent against a reply you turned down, for preference training such as DPO).

## Running the server

```sh
cd server
PILLION_ADMIN_PASSWORD=change-me docker compose up -d --build     # http://<host>:8686
```

Settings and history live in `server/data/` (mounted at `/data`). Open
`http://<host>:8686` on your home network to reach the admin page.

The first user is created automatically. Copy its phone key into the app.

`server/stack.yml` is an example Portainer stack. `server/deploy_portainer.py`
builds the image on a Portainer host and redeploys the stack, with no registry
needed. Put your Portainer address and API key file in `server/.deploy.env`
(see the script).

### Reaching it from the road

The phone and the settings page need to reach the server from the internet. The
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
3. **The settings page:** add a second self-hosted app for
   `pillion.example.com/rider` with a **Bypass** policy (Everyone), so browsers
   can reach the settings page. The page has its own sign-in.
4. **Public address:** on the admin page, set the public address to
   `https://pillion.example.com` so sign-in links point there.

## Security

- **Phones:**
  - Each user's phone sends its own key over HTTPS.
  - Ten bad keys from one IP lock that IP out for 10 minutes.
  - The app refuses plain `http://` for anything except home-network addresses.
    The Google Play build refuses it everywhere, so it needs an `https://` address
    even at home.
  - Its settings are excluded from Android backups.
- **Settings page:**
  - Sign-in uses a one-time link that lasts 10 minutes. The server stores only
    hashes of links and sessions.
  - The session cookie is `HttpOnly`, `Secure` and `SameSite=Strict`, lasts 30
    days, and the user can sign out everywhere.
  - Every change also needs a custom request header, which blocks cross-site
    requests.
  - Secrets (API keys, Home Assistant token, calendar links) are never sent back
    to the browser.
  - Users can't change their own permissions or phone key.
- **Users' own addresses:** a public page could otherwise be used to make the
  server probe its own network. So addresses a user enters (Home Assistant,
  their own AI, calendar links) must resolve to public internet addresses, and
  redirects are checked too. The admin can let trusted users use home-network
  addresses; the first user, normally the admin, can by default.
- **Admin page:** home network only, with an optional password
  (`PILLION_ADMIN_PASSWORD`).

## Privacy

The app's privacy policy is in [PRIVACY.md](PRIVACY.md).

- Message text goes to the AI you choose. To keep everything at home, use
  Ollama.
- Blocked people and switched-off apps are filtered on the phone, so their
  messages are never sent anywhere.
- Calendar events go to the server only with a message. Events marked private
  reach the AI only as "Private appointment".
- Conversations are kept **on the phone** only, for each app's keep time
  (Apps section of the settings page; "nothing" keeps none), then deleted. Only
  the conversation being answered is sent to the server, with the request. The
  server keeps a copy only for phones older than 0.9.0, for the same time.
- The server keeps each user's rounds (the replies offered, turned down and
  sent, and the conversation as the AI saw it) to learn from. Users can see what it learned, forget a person's notes,
  or forget everything from their settings page. Removing a user removes it all.
- Buddy groups: a quick message's position is sent only if that message is
  marked "with position", only to the group, and the server deletes sent quick
  messages (and positions) after a day.
- To tell when a group travels together, phones on the road in a buddy group
  send their position to your server about once a minute. It's kept in memory
  only, for 5 minutes, and never saved. It's shown only on the map of a group
  where that member turned on "Show where I am", only to members who show
  theirs too; then the phone sends it every 15 seconds, and leaving the road
  takes them off the map straight away.
- Voice answers (off unless turned on): the microphone is used only for a few
  seconds after each question, and the speech is recognised on the phone. No
  audio or words are saved or sent to your server or anyone else.
- The map's tiles come from OpenFreeMap (OpenStreetMap data), with no key or
  account. They don't carry buddies' positions: those are drawn on the phone.
  In the car (Google Play build), Android Auto, Google's app on your phone,
  draws the group map, so Pillion hands it the buddies' names and positions.
- Shared routes: your server asks the Valhalla router (set on the admin page;
  FOSSGIS's valhalla1.openstreetmap.de by default, or the OSRM router if it's
  down) for the roads between a route's stops, and OpenStreetMap's Nominatim
  when you search for a place. They get the stops' coordinates or the search
  words, from your server, not your phone.
- AI routes: your words go to your AI with the start's town and rough position,
  and a list of nearby towns. The start (where you are, your first stop, or
  home) goes to Nominatim to look up the town and nearby places, and is the
  route's first stop for the router.
- The maps route sent with a message is only time, distance and ETA; the maps
  app doesn't share the destination.
- Event, home and contact addresses are turned into map points with
  OpenStreetMap (the address is sent to openstreetmap.org) or Google, or this
  can be switched off.

## Installing the app

There are two ways to get it. Both are signed with the same key, so either one
can replace the other without losing your settings or history.

- **Google Play (invite only, for now):** Pillion is in Google Play internal
  testing. Ask the developer to add your Google account as a tester, open the
  invite link, then install it from Play. This build has real Android Auto
  screens and needs no developer settings in Android Auto.
- **APK from GitHub:** signed APKs are attached to each
  [release](../../releases). Android Auto shows this build as a media app, and
  only after step 2 below.

1. Install Pillion from Play, or install the APK.
2. APK only: in the Android Auto app settings, tap **Version** 10 times to
   unlock developer settings. Then go to ⋮ → Developer settings and turn on
   **Unknown sources**.
3. Open Pillion (it starts on the settings until it's connected; after that
   they're behind the gear) and enter:
   - the server address
   - your phone key
   - if you use Cloudflare Access, the service token's Client ID and Secret

   Then grant notification access, alerts, calendars, and location ("Allow all
   the time").
4. Optional: in Android Auto's settings, turn off its own message notifications
   so you don't get two alerts for each message.
5. Optional, if you have a mic: in the **Voice answers** card, turn on **Answer
   by saying yes or no**, allow the microphone, tap **Download** if it says the
   offline speech pack is needed, then **Try it**.

**Without Android Auto** (phone on the handlebars): skip step 2 and tap
**Start** on the main screen (or **Start road mode** in the settings). Then, in
the settings:

- turn on **Bring the road screen up over other apps** ("Display over other
  apps"), so it can come up over Google Maps or Waze;
- on Android 14 and later, also turn on **Bring the road screen up on a
  locked phone**.

The phone's own screen timeout can stay as it is; the road screen keeps the
screen on while it's showing. **Stop** is on the screen, and **Stop road
mode** is in the "Road mode" notification.

To test at home, turn on "Work without Android Auto" and use "Try a pretend
message".

### Pillion doesn't show up in Android Auto

Android Auto only lists sideloaded apps when it's been told to, and it caches
its app list.

1. APK only: check that **Unknown sources** is still on in Android Auto's
   developer settings. Android Auto updates sometimes turn it off.
2. Force-stop Android Auto (Android settings → Apps → Android Auto → Force stop),
   or restart the phone, then reconnect.
3. Look in Android Auto settings → **Customize launcher** and make sure Pillion
   is ticked.
4. Pillion must be installed in the phone's main profile, not a work profile or
   Samsung Secure Folder.
5. Android Auto 17.x and later hide sideloaded Car App Library apps
   (`CAR.VALIDATOR: Package DENIED` in its log). That's why the GitHub APK is a
   media app, and why the real Android Auto screens come only from Google Play.
   Don't install a Play-build bundle by hand; install it from Play.

### No sound in the car

Pillion pauses your music or audiobook and speaks like a navigation voice. If
the car stays silent while the screen still reacts:

1. Update to 0.13.1 or later, which fixed silent speech over Android Auto.
2. Only if it's still silent: in Pillion's settings (the gear), scroll to the **Voice**
   card and, under **Car audio** (below **Test voice**), pick **Like music (try
   this if the car stays silent)**. The default, **Like a navigation voice**,
   works in most cars.
3. Still silent? With the phone on USB, `adb logcat -s Pillion.Audio` shows
   whether the car granted audio focus each time Pillion tried to speak.

### Voice answers don't hear me

1. In the car, Pillion must be on the car screen: Android Auto only gives the
   car's microphone to the app showing. With Maps up, tap the new-message
   pop-up (or Pillion's icon), then **Say it again**. The **Say it again** row
   shows "Listening… say yes or no" while it listens.
2. Voice answers in the car need the Google Play build; the GitHub APK only
   listens on the phone's road screen.
3. Check the **Voice answers** card says "Offline speech recognition ready",
   and use **Try it** to see what it heard. One clear word works best: "yes",
   "no", "again".
4. On the phone, a helmet intercom or earbuds must be connected as a Bluetooth
   headset (calls), not only for music, or the phone's own mic is used.
5. With the phone on USB, `adb logcat -s Pillion.Voice` shows how much sound
   arrived and whether it heard yes, no, nothing or something else.

The app's version is shown at the top of its settings.

## Building

- **App:** two builds of the same app, signed with the same key, so either
  can replace the other:
  - **GitHub** (`./gradlew :app:assembleGithubRelease`): the APK on GitHub
    releases. Android Auto shows it as a media app, because Android Auto hides
    sideloaded Car App Library apps.
  - **Google Play** (`./gradlew :app:bundlePlayRelease`): real Android Auto
    screens (Car App Library), which Android Auto shows for apps installed from
    Play. It's a points-of-interest (POI) app, the category whose apps get a
    map in the car, for the group map.

  Signing comes from `key.properties`, which isn't in git. Pushing a `v*` tag
  builds both on GitHub Actions (the APK goes on the release, the Play bundle is
  a workflow artifact); this needs the `ANDROID_KEYSTORE_BASE64` and related
  secrets.
- **Server:** `pip install -r server/requirements.txt`, then
  `uvicorn pillion.main:app --port 8686` from `server/`.

## Roadmap

- Fine-tune a model on the exported training data once there's enough of it,
  and load it into Ollama.
- Test Teams, Signal, Telegram, Messenger and Discord. Adding an app is one line
  in `APP_CATALOG` in `server/pillion/config.py`, with no app update.
- Test Waze's navigation notification (Google Maps is tested).
- Per-user usage limits for the system AI.

Bigger ideas for later go in [docs/IDEAS.md](docs/IDEAS.md).

## Licence

Copyright © 2026 Cd084. No licence has been chosen yet, so all rights are
reserved for now.
