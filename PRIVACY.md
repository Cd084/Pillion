# Pillion privacy policy

Effective 10 December 2026. Applies to the Pillion Android app (package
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
  the latest position, in memory, for 5 minutes. It's never saved or shown to
  anyone.
- A buddy group quick message marked "with position" sends your position to
  that group only. Sent quick messages and their positions are deleted after a
  day.

**Home Assistant.** If you set up Home Assistant buttons, your server presses
them and reads their state for you.

**Addresses.** Your server can turn event, home and contact addresses into map
points using OpenStreetMap or Google, which then receive the address. The
server owner can switch this off.

**Other permissions.** Showing the road screen over other apps and on a locked
phone, so a message can be answered without unlocking the phone. Pillion has no
microphone or camera access; it speaks using the phone's text-to-speech. The QR
code scanner for joining buddy groups is Google Play services' scanner; Pillion
only receives the code that was scanned.

## Security

The phone talks to your server with its own key, over HTTPS when the server is
outside your home network. The app refuses to send the key unencrypted over the
internet.

## Deleting your data

- **On the phone:** uninstalling Pillion deletes everything it keeps there.
  History is also deleted automatically after each app's keep time.
- **On your server:** your settings page can delete what Pillion learned about
  you. The server's owner can remove you as a user, which deletes your data on
  that server.

## Children

Pillion is not meant for children under 13.

## Changes

Changes to this policy are published here, with a new date at the top.

## Contact

Questions: open an issue at https://github.com/Cd084/Pillion/issues
