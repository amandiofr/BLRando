# BLRando — technical notes

For developers. The user guide is the [README](../README.md).

## Build from the sources

Android 11 or later (minSdk 30). Install [Android Studio](https://developer.android.com/studio) (or the Android SDK
and a JDK 17), plug in the phone with USB debugging on, then from the project folder:

```
gradlew assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Release builds are signed with a key kept outside the repo: a git-ignored `keystore.path` file at the root holds the
path of a `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Without it, the release
build falls back to the debug key.

Tests on the PC, without a phone (`app/src/test/`: recorded track, GPX files, versions, zoom limits, sun and moon):
`gradlew testDebugUnitTest`.

## Releases and self-update

`gradlew assembleRelease`, then a GitHub release on this repo: tag `vX.Y.Z` (= `versionName`), asset `BLRando.apk`.
The README's download link points to `releases/latest/download/BLRando.apk`.

`AppUpdater` checks `releases/latest` at the first opening of the app each day, never while recording or with the
lifebuoy on, and only in release builds (a debug build is signed with another key). It offers the new version and
installs it through a `PackageInstaller` session; if that fails, it opens the release page. A recording or lifebuoy
started during the download goes first: the update is offered again at the next opening.

## Recording and alerts

- `RecordingFile` rewrites the GPX of Download/BLRando every 30 s and at the end. Rewriting empties a file first, so
  each version goes to a copy in the app's storage before (`files/recordings`). A copy left there (app killed, storage
  full) is put in the Download folder at the next opening. A stopped recording that could not be written stays in
  memory and the app offers to try again. Nothing is written during a break, when the track has no new point.
- `Trail` chooses the points of the track. A move faster than 30 km/h is a GPS jump or a car: it is not distance
  walked, and the track starts again after it. The speed is measured from the last position received, not only from
  the last point of the track, which is old after a break.
- Altitudes are above the sea: `Geoid` finds the height of the sea level above the GPS ellipsoid (Android 14+ table, or
  the GPS chip's GGA sentences before). Unknown: no `<ele>` at all.
- `TrackingService` vibrates as an alarm (the others may be muted in battery saver): three long pulses off track,
  repeated every minute; five short ones when the GPS is lost (no fix better than 100 m for 60 s, or GPS switched
  off, also when the lifebuoy is switched on with the GPS already lost), repeated every 5 min; one short pulse when it
  is over. Between 25 and 100 m, the accuracy is held against the
  alert: it only starts when the hiker is off track for sure. The phone is kept awake while the lifebuoy is on.
- Started by the watch with the app not on screen, the service needs the "allow all the time" location: this is
  checked before starting it, since a service that then cannot use the location crashes the app.

## Languages

English (default, `res/values`), French, German and Portuguese (`values-fr`, `values-de`, `values-pt`), following
the phone's language; Android's per-app language setting can override it (`res/xml/locales_config.xml`).
The phone sends its resolved language (`lang_code`) to the watch in every message, and `watch/i18n.js` holds
the watch page's texts. The watch home page (`watch/home.html`) is filled in by `WatchServer`.

## Map without network

`TilePrefetcher` downloads the map around the track, one tile at a time. After 5 failures in a row, or without
network, it waits 5 minutes between two tries, or until the app is opened again. A new track replaces the download
under way.

## Why a web page on the watch

Samsung no longer issues the developer certificates a Tizen watch trusts, so a real Tizen app can't be installed
on a Galaxy Watch 2018 any more. Instead, BLRando contains a small web server (`WatchServer`, port 8765).
The watch's Internet browser displays a page (`watch/`, bundled as `assets/watch/`) that polls the phone:

- `/frame`: a 720×720 map image drawn by the phone (`WatchRenderer`, `WatchFeed`), every 5 s while the watch
  screen is on (15 s when the phone battery is low), and at once after a change. Also carries the pixel
  positions of the track ends (car, checkered flag), placed by the watch so they stay upright. Missing tiles are
  downloaded on another thread (`WatchTiles`): the image waits 1 s for them at most, then comes again as they arrive;
- `/beat`: a small status every 10 s (recording, distance, off track, GPS lost, phone battery, sun and moon
  azimuth and altitude, moon phase, sunset time — `Sky`, SunCalc formulas);
- the page asks for both every second, but one request at a time for each, dropped after 3 s without any data: on a slow
  Wi-Fi, requests piled up and no image arrived in time. Each answer has a time (`at`), sent back with the next request
  (`seen=`): the phone answers 204 when there is nothing new, instead of the same image again;
- `/msg?b=<base64 JSON>`: watch to phone messages (zoom, pan, menu commands), handled by `WatchLink`. The watch sends
  them one at a time, again every 0.7 s until it gets the 204 answer, and gives up after 15 s (alarm and message on
  the watch). Each one has a growing number `n`, so the phone does it only once.

Several watches can share the phone (two hikers): each page picks a random id, sent with its polls
(`/frame?id=`, with its screen state `on=0|1` and battery `batt=`) and messages. The phone draws images while at least one page that still polls has its screen on,
and echoes each page's own last pan in `pans`. The view itself (zoom, pan, fit) is shared.

The phone's hotspot address changes at each restart of the phone (Android picks a random range), so the
bookmarked home page (`watch/home.html`) is kept by the watch browser in its AppCache (`/blrando.appcache`,
changed at each install and with the language). When opened, it calls `/ping` (CORS) on its own address; if
nothing answers, it reads the watch's IP through WebRTC and asks `/ping` on every address of that /24, 32 at a
time with a 1.5 s timeout (images were too slow: the browser loads ~10 at once), then points
**Open the map** at the phone it found. Found in about 12 s. The watch browser is Chrome 69: AppCache still
works over plain HTTP, service workers don't.

The page reloads itself when BLRando is updated (`ver` field). The server only answers devices connected to the
hotspot, never a shared Wi-Fi nor another app of the phone. The hotspot is recognized by the name of its network
interface (`ap*`, `swlan*`, `softap*`; `wlan1` and the next ones when Android doesn't list them as a Wi-Fi the phone
joined). Tried on Samsung phones only. Debug builds also accept loopback, for `adb forward` tests.

A watch connected to the phone by Bluetooth doesn't use its Wi-Fi: Samsung's watch app (`com.samsung.accessory`) makes
its requests for it, from the phone's own hotspot address. Such requests are accepted when their User-Agent is a watch
browser's (`Tizen` or `SM-Rxxx`): an app that pretends to be a watch would get through. Version 1.2.7 refused them
all. To try without a watch:
`adb shell curl -A "Tizen SM-R800" http://<hotspot address>:8765/ping` answers `BLRando`, and nothing without `-A`.

## Zoom between the two screens

The phone zoom is the watch zoom plus a fixed offset computed from the two screen widths (`zoomOffset`, about +1.1
on a Galaxy S25). "Whole track" gives the same result whichever device asks, and fills both screens.
"Back to position" uses the walking zoom (`CENTER_ZOOM`, 15 on the watch). The bezel and a pinch go from 10 to 17, or
from the zoom of the whole track when it is wider than that.

## Watch browser quirks (handled in `watch/main.js`)

- The bezel sends real `rotarydetent` events, and also scrolls the page by 120 px per click. Scrolling is only
  used until a real event arrives.
- No compass events: the map turns with the GPS walking direction sent by the phone, so the arrow points up.
- The page is frozen while the watch screen is off. The watch's Wi-Fi sleeps while Bluetooth is connected.
- `?debug` in the address shows which events arrive.
- If the Internet browser is missing, it can be installed over `sdb` (Tizen Studio) from a package with the
  original Samsung signature: `pkgcmd -i -t tpk -p <file> -w`.

## Testing at the desk (debug builds only)

The debug build accepts fake GPS fixes and watch messages over adb (`app/src/debug/`, absent from release builds):

```
adb shell am broadcast -a fr.amandio.blrando.DEBUG_FIX -p fr.amandio.blrando --ef lat 48.5834 --ef lon 7.7458
adb shell am broadcast -a fr.amandio.blrando.DEBUG_MSG -p fr.amandio.blrando --es b64 eyJ0IjoiaGVsbG8ifQ==
```

`DEBUG_FIX` also takes `--ef acc 40` (accuracy) and `--ef alt 200` (GPS altitude). To go through the real service,
replace the GPS of a test phone instead:

```
adb shell appops set com.android.shell android:mock_location allow
adb shell cmd location providers add-test-provider gps
adb shell cmd location providers set-test-provider-enabled gps true
adb shell cmd location providers set-test-provider-location gps --location 48.5834,7.7458 --accuracy 5
adb shell cmd location providers remove-test-provider gps
```

With `adb forward tcp:8765 tcp:8765`, the real watch page opens on the PC at `http://localhost:8765/w`.

Without a real watch polling the phone, the watch feed stops after 2 minutes: send `hello` again before other
messages. A fix counts as movement only beyond 3 m, and the walking direction is measured over 20 m.

- `watch-preview/preview.html`: the watch page on a PC, 360×360 round screen. The mouse wheel is the bezel and
  Esc the back key. `#menu` and `#armed` open the menu or the confirmation screen. By default a simulated wrist
  compass turns the map; `preview.html?watch` behaves like the Galaxy Watch 2018 browser instead (no compass).
- `watch-preview/bridge.py`: serves the preview with the phone's real frames over adb, and can walk the phone
  along its reference track.

## Icon

"BL" family icon (gradient, four outward arrows, center), see [iconkit/README.md](../iconkit/README.md).
