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

## Group map in the car

The phone has the group map (0.13.0); the car shows a list ("Sam, 2.4 km
behind"), because Android Auto only lets navigation and points-of-interest
(POI) apps draw maps. Pillion is in the IOT category.

- Try adding the POI category, whose map template (drawn by Android Auto) can
  show buddies as places. Google's car-app review has to accept it, and may not.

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

## More

More ideas still to come.

## Done

- Full message history, kept on the phone per app (0.9.0).
- Any vehicle, not just motorbikes: neutral wording everywhere and a vehicle
  type in About you (0.10.0).
- Buddy groups (0.11.0): made in the app or on the web with a name and
  per-group quick messages (optionally with the sender's position), joined with
  a 4-digit code or QR code, up to 20 people, ending 24 hours after the last trip
  together (or after the end of its first ride date). Shared routes will be set
  by the group's creator in the same place. The map and shared routes build on these.
- Group map (0.13.0): opt in per group, shown only while on the road and only
  to members who show theirs; each person sets a distance limit. OpenStreetMap
  map on the phone (MapLibre, OpenFreeMap tiles, no key); a "Where everyone is"
  list in the car.
