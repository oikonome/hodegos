# Hodegos

An Android app that puts your own clock, speedometer, weather, photo and turn-by-turn directions on a
scooter dash that pairs with a phone over Bluetooth. No account, no server of ours, no advertising, no tracking.

Homepage, with screenshots: https://hodegos.oikonome.com/

Hodegos works with KYMCO Noodoe dashes. It is an independent project: not affiliated with, endorsed by or
supported by KYMCO. The names KYMCO and Noodoe belong to their owners and are used here only to say what the
app works with. It has been tested on one vehicle only; reports from other models are welcome.

## What it does

- **Dash faces**: clock, speedometer, weather and a photo, in designs you can change and share.
- **Directions on the dash**: start a route in Google Maps as usual; Hodegos reads the directions from its
  notification and shows them on the dash.
- **Offline navigation**: or let Hodegos navigate itself. Routes are computed on the phone from offline maps
  (OpenStreetMap data), work without a signal, and reroute when you leave them. The map on the screen is drawn
  on the phone from the same maps.
- **Calls and messages**: who is calling and the notifications you choose, on the dash.
- **Parked spot**: remembers where the key was turned off (or the dash disconnected), and shows it on the map with
  how far and which way it is.

## Privacy

The app talks to your dash. What it contacts on the internet, and only when you use the feature:

- Open-Meteo, for the weather and its city search, while weather is switched on.
- Android's own location service (on most phones, Google's), for the name of the town for weather at your
  place and for the place search of offline navigation.
- The store the app came from, when you download offline maps (the build from Google Play gets them as Play
  asset packs). A build made from this repository downloads no maps at all: you add map files you have.

Routes are computed on the phone, and no map picture is fetched from anywhere. What each service learns is
listed in the app under Settings > About > Privacy. Nothing is sent to the authors. A problem report is an
e-mail you send yourself, and the app can show you every line first.

## Build

You need the Android SDK (build-tools and one platform), a JDK of version 17 or newer (for `javac` and
`keytool`), `zip`, and `adb` to install. There is no Gradle. The only code that is not ours is the routing
engine BRouter, which is in this repository as source (`app/third_party/brouter`, MIT license), and it needs
nothing beyond `java.*`.

```
app/build.sh            # writes app/build/hodegos.apk
tools/install_app.sh    # builds and installs on the phone connected over adb
```

Without a signing key of your own, `app/build.sh` makes a debug key in `app/build-key/` and reuses it. For a
build you give to others, set `HODEGOS_KEYSTORE`, `HODEGOS_KEYSTORE_PASS_FILE` and `HODEGOS_KEY_ALIAS`.

### Offline maps in a build of your own

A build made here has no store behind it and fetches no maps. On the Offline maps screen, "Add map files"
takes files you have: routing tiles of the BRouter project (`<tile>.rd5`, 5 by 5 degrees, named after their
south-west corner, such as `E5_N45.rd5`) and, for street names and the map on screen, the matching street-name
files (`<tile>.names`) in the format `app/src/dev/hodegos/route/Names.java` reads. No names files are
published for download and the tool that makes them is not in this repository, so unless you write files in that
format yourself, street names stay empty. A tile without a names file still routes; directions then have no
street names and the map shows only the route.

### The build for Google Play

`app/play/src` holds the one class that fetches maps as Google Play asset packs. It needs Google's asset
delivery library, which is not in this repository (it is under Google's terms, not the GPL) and is added only
to the build that goes to Google Play. `app/build.sh` does not compile it.

## Test

```
tools/selftest.sh
```

It runs on a desktop JVM: no phone, no dash and no map files. It ends with `ALL PASS`. The tests hold
no real vehicle or personal data; coordinates and place names in them are well-known public places or invented.

## Layout

| Path | What |
|---|---|
| `app/src/dev/hodegos/` | the app |
| `app/src/dev/hodegos/proto/` | the link to the dash: frames, commands, file transfer |
| `app/src/dev/hodegos/nav/` | directions: from a navigation app's notification to the dash's navigation screen |
| `app/src/dev/hodegos/theme/` | dash faces: designs and the files the dash takes |
| `app/src/dev/hodegos/route/` | offline navigation: routing, following a route, street names, the map catalogue |
| `app/src/btools/`, `app/third_party/brouter/` | the routing engine (BRouter, unmodified) and the one class that reads its result |
| `app/assets/routing/` | the routing profile and the tables of regions, map tiles and packs |
| `app/play/src/` | map delivery by Google Play asset packs (only in the build for Google Play) |
| `app/src/dev/hodegos/weather/`, `notify/`, `report/`, `geo/` | weather, notification rules, the problem report, units, distances and the parked spot |
| `app/res/` | icons, colours and other Android resources |
| `app/test/` | the self-tests |
| `tools/` | scripts to install the app and run the self-tests |

## Donate

Hodegos is free. If it is useful to you, a donation is welcome and entirely optional:
https://hodegos.oikonome.com/donate/

## Licence and credits

Copyright (C) 2026 Theron Pappas.

Hodegos is free software: you can redistribute it and/or modify it under the terms of the GNU General Public
License, version 3, as published by the Free Software Foundation (see `LICENSE`). It is distributed in the hope
that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
FOR A PARTICULAR PURPOSE.

- Map data: © OpenStreetMap contributors, Open Database License (https://www.openstreetmap.org/copyright).
- Routing: BRouter by Arndt Brenschede and contributors (MIT license), with its lookup table and a routing
  profile derived from its car profile. It contains code derived from mapbox/cheap-ruler (ISC license) and code
  by softSurfer / Dan Sunday; their notices are in `app/third_party/brouter/NOTICE`.
- Region outlines and where traffic keeps left: Natural Earth (public domain).
- Weather and city search: Open-Meteo (CC BY 4.0), GeoNames.

Contact: hodegos@oikonome.com
