# Ideas for later

Possible future features, written down so they aren't lost. Nothing here is
planned or promised yet. They'll be picked up one at a time.

## Voice answers for people with a mic

Say "yes" or "no" instead of tapping. The buttons stay, and voice is optional.

- Listen only for a few seconds after each question, and only for YES/NO words
  (yes, yeah, yep / no, nope, skip, again). Android's on-device speech
  recognition can do this without sending audio anywhere.
- Easy on the phone's riding screen. In Android Auto it needs research: a media
  app doesn't get the car's microphone directly.
- Decision: do this properly with Google's Android Auto developer route, at
  least for Pillion. That means a Car App Library app published through the
  Play Store in an approved category, since sideloaded ones are hidden. The
  same work unlocks the buddy map in the car.
- Wind noise: ignore anything that isn't a clear match, and ask again.

## Buddies: map with friends' positions

See where the others in your group are.

- Opt in per group, and share only while riding. Each person chooses a distance
  limit (only show buddies within X km).
- Positions go through the Pillion server; nothing is public.
- Phone: a map. Android Auto: media apps can't draw maps, so until Pillion is a
  proper Android Auto developer app (see Voice answers above) the car shows a
  list instead ("Sam, 2.4 km behind").

## Shared routes for group trips

One person plans the route and everyone in the group gets the same one. Made
for convoys of several vehicles.

- Use an open-source routing and map service rather than Google, for example
  OpenStreetMap maps with a router such as OSRM, GraphHopper or Valhalla.
  These can be self-hosted.
- Plan on the settings page (start, stops, end), or import a GPX file.
- Open it in Google Maps, Waze or OsmAnd on each phone. Google Maps links allow
  only about 9 stops, so long routes may need splitting.
- Combined with buddy positions: who's ahead, who's behind, who's off the route.

## Quick messages to the group

Predefined messages sent to the whole group in about one tap, read aloud to
everyone else. Each buddy group sets its own list for its trip and
surroundings, so everyone in the group knows what each message means before
it's ever used. Examples:

- "I've been pulled over by the police"
- "Object on the road, watch out"
- "Stopping for fuel"
- "S.O.S.!!!", which includes your position

Notes:

- An accidental S.O.S. would be bad, so it needs a confirm or a long press.
- S.O.S. could also text an emergency contact by SMS. It must be clear that
  this does not replace calling emergency services.

## Any vehicle, not just motorbikes

Next build session.

Pillion started for motorcycles, but it suits any vehicle where reading and
replying is hard because of noise, hardware or just ease of use: cars, trucks,
tractors, boats, bicycles.

- Change the wording from "rider" to something that fits everyone, on the app,
  the settings pages and in the README.
- Add a vehicle type to "About you" so the AI can write "driving" or "riding".
- Keep the motorcycle focus as one of the examples.

## More

More ideas still to come.

## Done

- Full message history, kept on the phone per app (0.9.0).
