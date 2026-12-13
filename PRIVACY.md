# Pillion privacy policy

Effective 12 December 2026 (AI routes, a new route service, the car's group map, and voice answers added). Applies to the Pillion Android app (package
`ca.pillion`), from Google Play or from GitHub, published by cd084.

## The short version

- Pillion works with **a Pillion server that you, or the person who invited
  you, runs**. Your data goes to that server, not to the developer. The
  developer never receives your messages, location or anything else.
- No ads, no analytics, no tracking, and nothing is sold or shared for
  marketing.
- Nothing is sent as a reply without you saying YES.

## What the app uses, and why

**Message notifications.** With your permission (Android's notification
access), Pillion reads notifications from the messaging apps you turn on:
who a message is from, the conversation name and the text. It uses them to read
messages aloud and to suggest replies. Messages from apps you've turned off, or
people you've blocked, are skipped on the phone and never sent anywhere. Replies
are sent through the messaging app's own notification reply, the same way a
smartwatch does, and only after you say YES.

**Conversation history.** Recent messages are kept **on your phone only**, for
the time you choose per app (from 1 to 72 hours, or none), then deleted.

**Suggested replies.** When you ask for replies, the conversation being
answered is sent to your Pillion server, which asks an AI model chosen by the
server's owner. That may be a model running on the server itself or an online
AI service; the server owner decides, and their choice decides where the text
goes next. The server keeps the replies offered, turned down and sent, with the
conversation as the AI saw it, so replies can learn how you write. You can see
what it learned and delete it, per person or all of it, on your settings page.

**Calendar.** With your permission, events from the calendars you tick are
sent to your server with a message, so replies can fit what you have on. Events
marked private reach the AI only as "Private appointment".

**Location.** With your permission, only while you're on the road (Android
Auto connected, or road mode on):
- Time, distance and arrival time from your maps app can go with a message, so
  replies can say when you'll arrive. The destination isn't shared.
- In a buddy group, the phone sends its position to your server about once a
  minute, to tell when members are travelling together. The server keeps only
  the latest position, in memory, for 5 minutes. It's never saved.
- Group map: only if you turn on "Show where I am" for a group, your latest
  position is shown on that group's map to its members who show theirs too,
  while you're on the road. The phone then sends it every 15 seconds. Leaving
  the road takes you off the map straight away; turning the switch off stops it.
  The map itself comes from OpenFreeMap (OpenStreetMap data): the phone fetches
  map tiles for the area on screen, which tells OpenFreeMap that area, but not
  anyone's position. In the car (Google Play build), Android Auto draws the
  map: Pillion hands it the buddies' names and positions, and the next route
  stop, to show on the car screen. Android Auto is Google's app on your phone
  and works under Google's privacy policy.
- Shared group routes: the stops of a route the group's creator plans are
  kept with the group until it ends or the route is removed, and every member
  sees them. To work out the roads, your server sends the stops' coordinates to
  a Valhalla routing service (FOSSGIS's valhalla1.openstreetmap.de unless your
  server's admin chose another), or to an OSRM service
  (router.project-osrm.org) if that one doesn't answer. Place searches for stops
  go from your server to OpenStreetMap's Nominatim. On the phone, "Google Maps
  from here" and "Other maps app" hand the route to the maps app you pick.
- AI routes: when you describe a trip, your words, the start's town and its
  rough position go to the AI model your server uses (the same one that
  suggests replies). The start is where you are if you haven't added a stop
  yet, otherwise your first stop, or your home. Your server sends it to
  Nominatim to look up the town and nearby towns, cafés and so on, and to the
  routing service as the route's first stop. Nothing is saved until you save
  the route.
- A buddy group quick message marked "with position" sends your position to
  that group only. Sent quick messages and their positions are deleted after a
  day.

**Home Assistant.** If you set up Home Assistant buttons, your server presses
them and reads their state for you.

**Addresses.** Your server can turn event, home and contact addresses into map
points using OpenStreetMap or Google, which then receive the address. The
server owner can switch this off.

**Microphone (voice answers).** Only if you turn on "Answer by saying yes or
no" and allow the microphone. Pillion then listens for a few seconds after each
YES / NO question, through a connected Bluetooth headset, the phone's microphone,
or in the car (Google Play build) the car's microphone while Pillion is on the
car screen. The speech is turned into words on the phone by Android's offline
speech recognizer, and only "yes", "no" or "again" is acted on. No audio or words
are saved, or sent to your server, the developer or anyone else.

**Other permissions.** Showing the road screen over other apps and on a locked
phone, so a message can be answered without unlocking the phone. Pillion has no
camera access; it speaks using the phone's text-to-speech. The QR
code scanner for joining buddy groups is Google Play services' scanner; Pillion
only receives the code that was scanned.

## Security

The phone talks to your server with its own key. The Google Play version only
connects over HTTPS, so everything it sends is encrypted in transit. The GitHub
version also allows plain HTTP to a server on your home network, and refuses to
send the key unencrypted over the internet.

## Deleting your data

Pillion's developer holds no data about you, so there is nothing to ask the
developer to delete. Everything lives on your phone and on the Pillion server
you use. To delete it:

1. **What the server learned about you** (the replies offered, turned down and
   sent, and the conversations they came from): open your settings page on
   your Pillion server, go to **Learning**, and delete it per person or all at
   once. It's deleted straight away.
2. **Everything else on the server** (your settings, Home Assistant buttons,
   buddy groups and your user): ask the server's owner to remove you as a user.
   That deletes all of your data on that server.
3. **Everything on the phone** (message history and settings): uninstall
   Pillion.

Some data is deleted automatically, with nothing to do:
- message history on the phone, after each app's keep time (1 to 72 hours);
- buddy group positions, after 5 minutes;
- quick messages sent to a buddy group, after a day;
- buddy groups, 24 hours after members last rode together.

## Children

Pillion is not meant for children under 13.

## Changes

Changes to this policy are published here, with a new date at the top.

## Contact

Questions: open an issue at https://github.com/Cd084/Pillion/issues
