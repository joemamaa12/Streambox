# Lantern

Live TV with guide and catch-up, plus Movies and Series from a provider login.

An IPTV player for Fire TV, Android TV and phones, built to stay smooth on low-memory
sticks with very large providers. You bring your own provider login or M3U playlist.

## Install
On a Fire TV Stick: install the **Downloader** app, allow it under
Settings > My Fire TV > Developer options > Install unknown apps, then enter:

    github.com/joemamaa12/streambox/raw/main/Lantern.apk

On a phone or Android TV, open the same link in a browser and install the file.

## Build
Open in Android Studio and Run, or `./gradlew assembleDebug`.
`./gradlew testDebugUnitTest` runs the load tests (a pretend 50,000-channel provider,
a 210,000-entry guide, and a connection counter for channel changes).

## Where things are (`app/src/main/java/app/streambox/`)
- `Db.kt` - on-device database: sections, channels, guide; page-at-a-time reads
- `Sync.kt` - network clients, provider login, streamed importers (JSON, M3U, XMLTV)
- `Engine.kt` - the player: one connection at a time, reconnects, buffering; logo cache; paged list
- `MainActivity.kt` - screens (Home rows, Live TV time grid, Movies, Series, Search), remote keys, settings, catch-up

## Signing (needed for updates to install over the old version)
Every published build is signed with one key. Android only installs an update over an existing
app when the signature matches, so a build made with a different key forces an uninstall first.
The key is NOT in this repository. To build an update that installs cleanly, put the saved key
file at `~/.android/debug.keystore` before building (store password `android`, alias
`androiddebugkey`, key password `android`), then run `./gradlew assembleRelease`.
After publishing a new `Lantern.apk`, raise `versionCode` in `version.json` so installed copies offer it.
