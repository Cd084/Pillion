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
- Shared routes (0.14.0): the group's creator plans one route (app or web:
  place search, where you are, long-press on the map, or a GPX file on the
  web); OSRM finds the roads. Members open it in Google Maps (the stops still to
  go, 9 at a time) or any GPX app; the group map shows the line, "ahead / behind
  on the route" and "off the route"; the car gets a Next stop tile.
- AI routes (0.15.0): describe a trip in the app or on the web; the AI reads
  it, then picks from real towns in the area (OpenStreetMap), the server adds
  real cafés/fuel/food, orders the stops, and trims or retries to fit the time
  asked. Routes moved to Valhalla (vehicle type; no highways/tolls/ferries),
  OSRM as the backup.
