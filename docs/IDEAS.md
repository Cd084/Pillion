# Ideas for later

Possible future features, written down so they aren't lost. Nothing here is
planned or promised yet. They'll be picked up one at a time.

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
- Group map in the car (0.16.0, Google Play build): Pillion moved from the IOT
  to the points-of-interest (POI) category, so Android Auto draws a map with a
  pin per buddy and the route's next stop beside the list. No route line (the
  POI map can't draw one). Google's car-app review still has to accept the
  category.
- Voice answers (0.17.0): optional "yes" / "no" / "again" for 6 seconds after
  each question, recognised on the phone (Android's offline recognizer). Phone:
  Bluetooth headset or the phone's mic. Car (Google Play build): the car's mic,
  only while Pillion is on the car screen (Android Auto gives the mic to the
  app on screen; with Maps showing it gets no sound). Unclear words get one
  "Say yes or no".
