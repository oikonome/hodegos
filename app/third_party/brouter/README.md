# BRouter (vendored)

Offline routing engine used by `dev.hodegos.route.BRouterRouter`.

- Version: 1.7.11
- Source: https://github.com/abrensch/brouter, tag `v1.7.11`
- Licence: MIT, see `LICENSE` in this folder (copyright Arndt Brenschede and contributors). Two files contain code from
  elsewhere under notices of their own (`CheapRuler.java`, ISC; `OsmNogoPolygon.java`): see `NOTICE` in this folder.
- What is here: the `src/main/java` trees of the five library modules `brouter-codec`, `brouter-core`,
  `brouter-expressions`, `brouter-mapaccess`, `brouter-util` (package `btools.*`, 102 files, about 19,800 lines,
  no dependency beyond `java.*`). Not here: the map creator, the server, BRouter's own Android app.
- **Unmodified.** Every Java file is byte-for-byte the upstream one. To update: replace the five folders with
  the same trees of a newer tag and run `tools/selftest.sh`.

## Android compatibility (min API 26)

Nothing had to be changed. How it was checked:

- Every `java.*` / `javax.*` class, method and field the compiled classes refer to (1,816 references in 118
  class files, read from the constant pools with `javap`) was looked up in the Android SDK's
  `platforms/android-36/data/api-versions.xml`: all exist at API 26 or earlier. (String concatenation
  compiles to `invokedynamic`, which d8 rewrites, as it does for the rest of the app.)
- Imports are only `java.io`, `java.util`, `java.util.concurrent.atomic`, `java.text`, `java.security`,
  `java.net`: no `java.awt`, `java.nio.file`, `java.lang.management`, `java.time`.
  `javax.net.ssl.SSLHandshakeException` is named in `Rd5Download` (exists on Android; that class is not
  used by Hodegos, which gets its maps another way).
- Upstream builds these same modules into its Android app with `minSdkVersion 24`.
- Reflection: `RoutingContext.setModel` creates the cost model named in the profile with
  `Class.forName` (`---model:btools.router.KinematicModel` in `hodegos-moto.brf`). Hodegos is built without
  a shrinker, so the class is always there; if R8/ProGuard is ever added, keep `btools.router.*Model`.
- The engine reads `debug.txt` / `stacks.txt` from the parent of the profile's folder if they exist
  (debug aids); Hodegos never creates them. With `outfileBase == null` and `quite = true` it writes no
  files and prints nothing.

## Hodegos code around it (not in this folder)

- `app/src/btools/router/HodegosTrackAccess.java`: reads the package-private turn-hint fields.
- `app/assets/routing/hodegos-moto.brf`: profile derived from `misc/profiles2/car-vario.brf` (changes listed
  in its header); `app/assets/routing/lookups.dat`: `misc/profiles2/lookups.dat` unchanged.
