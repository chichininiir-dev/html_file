# TV Signage Player

Native Android TV signage player for Android 7 and newer (API 24+); newer Android versions use extra features where they exist (see "Android versions" below). The app downloads media to app-private external storage and plays the local playlist, so playback continues when the network is unavailable.

## Current functionality

- Full-screen landscape playback; keeps the TV screen awake.
- Plays images and videos in one ordered playlist.
- Images are shown for 2 seconds; videos advance when playback ends.
- Uses AndroidX Media3 ExoPlayer for video playback and audio.
- Reads a JSON manifest from the LAN server on startup and every 3 minutes.
- Downloads new or changed media and removes files no longer present in a successfully processed manifest.
- Verifies downloaded file size before replacing an existing copy.
- Keeps the previous working file if a replacement download fails.
- Starts by playing already-cached files; a server/network outage does not stop offline playback.
- Remote: DPAD Right / Enter = next; DPAD Left = previous.

## Test server configuration

The current test build points to:

```
http://172.29.80.64:8090
```

Change `SERVER_URL` in:

`app/src/main/java/com/chichinini/tvplayer/MainActivity.kt`

when the PC hosting the test server gets a different LAN IP address. The Android TV/emulator and PC must be on a network where they can reach each other. The Python test server must listen on `0.0.0.0:8090`, and Windows Firewall must allow inbound TCP port 8090.

### Manifest endpoint

`GET /manifest.json`

Expected response:

```json
{
  "success": true,
  "files": [
    {"path": "Images/1.jpg", "size": 125000, "modified": "2026-12-01T10:00:00"},
    {"path": "Videos/2.mp4", "size": 25000000, "modified": "2026-12-01T10:05:00"}
  ]
}
```

Allowed paths and extensions:

- `Images/<number>.(jpg|jpeg|png|webp)`
- `Videos/<number>.(mp4|m4v|3gp|mkv)`

Use numeric filenames. Playlist order is numeric across both folders; if two files have the same number, the image is played first.

### Download endpoint

`GET /file?path=Images/1.jpg`

The server must return the raw file bytes with HTTP status 200. The `size` in the manifest must match the actual file size in bytes.

## Local storage

Files are stored under the app-specific directory:

`Android/data/com.chichinini.tvplayer/files/TVSignage/`

with `Images` and `Videos` subfolders. Android manages this app-specific location; no USB/SAF picker or broad storage permission is required.

## Open and run in Android Studio

1. Pull the latest `main` branch.
2. Open the `tv-signage-android` folder (not the repository root) in Android Studio.
3. Allow Gradle sync and install Android SDK Platform 35 if prompted.
4. Select an Android TV emulator or connect a TV with USB debugging enabled.
5. Start the Python LAN server on the PC.
6. Run the `app` configuration.

To build a debug APK: **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

The APK is normally generated at:

`app/build/outputs/apk/debug/app-debug.apk`

## Automated build

GitHub Actions builds the debug APK on changes under `tv-signage-android/`. Open the repository's **Actions → Android TV APK** workflow and download the `tv-signage-debug-apk` artifact from a successful run.

## Android versions

One APK (`minSdk 24`) runs on Android 7 and newer. Features that only exist on newer Android
versions are enabled at runtime with `Build.VERSION.SDK_INT` checks.

| Android | Behaviour |
|---|---|
| 7 – 9 (API 24–28) | Player starts automatically after the TV boots, no extra permission. |
| 10+ (API 29+) | Starting from the background is blocked unless the app may "display over other apps". The app opens that settings screen once. On TVs without that screen, grant it with adb: |

```
adb shell appops set com.chichinini.tvplayer SYSTEM_ALERT_WINDOW allow
```

Without the permission the player still works; only the automatic start after boot is skipped
(look for `TV_BOOT` in logcat).

## Important test note

The LAN IP above is only for the current local test server. Before deploying to branch TVs, replace it with the final HTTPS API address on the hosted domain and implement the server-side display authentication/configuration. Do not expose the temporary LAN test server to the public internet.

## Use as the TV home screen (launcher)

The player can be chosen as the TV's home app. After installing, press the TV's Home button and pick
"TV Signage Player" with "Always". From then on it starts after boot and Home returns to it.
Some TVs (customised Google TV / vendor launchers) do not offer the chooser; test on the target TV.
To undo: Settings > Apps > Default apps > Home app, or uninstall the player.

## Xibo player (branch `xibo-player`)

The app's entry point is now `mcast/McastActivity`: it registers with a Xibo CMS (4.x, XMDS schema 7), keeps a
local copy of the scheduled content and plays it, also offline. The earlier player that plays a folder from our
own Python server is still in the code (`MainActivity`) but is no longer launchable.

* Supported: image, video and audio regions (native), HTML widgets and PDF (shown in a WebView), the Webpage
  widget (WebView, needs access to that site), several pictures in one region, schedule with priorities and
  default layout, MD5-checked resumable downloads, boot start, usable as the TV home screen.
* Reported to the CMS each check: status (current layout, free space), file inventory, errors (log), a
  screenshot when "Request Screen Shot" was used (picked up at the next check), the MAC address when the
  system allows reading it (Wake on LAN). Files in the CMS purge list are deleted, and "Transfer to another CMS"
  is followed.
* Push from the CMS (XMR over WebSocket, CMS 4.x; the player reports client code 408 so the CMS offers it):
  Collect Now, Request Screen Shot, Purge All, Change Layout and Revert to Schedule act at once. It needs the
  CMS setting Administration > Settings > "XMR WebSocket Address" (e.g. `ws://cms-host/xmr`, reachable from the
  TV); STATUS shows the state of the channel. Send Command and Trigger a web hook are received but not
  supported (they show up in the error list).
* Send Command: the command's *code* in the CMS selects a built-in action. The CMS accepts only letters in a code:
  `restartapp`, `collectnow`, `purgeall`, `screenshot`, `reboot` (rooted devices only), `landscape`,
  `portraitright` (top of the picture to the right), `portraitleft`, `landscapeflipped`. Create the command in
  Administration > Commands with such a code and add it to the display profile.
* Wake on LAN: the player reports its real MAC address (or the one typed in Settings); the CMS sends the packet.
* Not yet: statistics / proof of play, overlays, interactive actions (web hooks), other widget types needing
  native handling.

### Start-up logo

Put `logo.png` (transparent PNG, about 1000 x 1000 px) into `app/src/main/assets/` and rebuild. It is shown in
the menus next to the name "mcast" and in
the centre of the screen (at most half of its width and height) for at least 3 seconds and until the first
layout plays. See `app/src/main/assets/README-logo.txt`.

### Setting the CMS address and key

Without typing on the TV, put them in `tv-signage-android/local.properties` (not committed to git) before building:

    cms.url=http://172.29.80.22
    cms.key=<CMS key>

or set them on a running device:

    adb shell am start -n com.chichinini.tvplayer/.mcast.McastActivity --es cms_url http://host --es cms_key KEY

or press MENU (or OK) on the remote while the player runs: a bar with STATUS / SETTINGS / HIDE appears.

* **SETTINGS** opens the connect form (display name, CMS address, CMS key). It checks that the CMS answers
  and then starts syncing. (Xibo's "activation code" pairing is not implemented: it relies on a Xibo online
  service. Use the address + key.)
* **STATUS** shows the connection state (connected / waiting for authorisation / problem), last contact with
  the CMS, last full sync, next check, the current layout, a download in progress, the last errors, the TV's
  IP address(es), Android and player versions, and free storage. "Check now" syncs immediately.

The player does not contact the CMS by itself after installation. Open SETTINGS (MENU or OK on the remote), pick
the screen orientation, enter a display name, the CMS address and key and press **Register**; only then the
display appears in the CMS (Displays) under that name and must be authorised once. Players that were already
registered stay registered after an update. The address and key typed in `local.properties` only pre-fill the form.

**Screen orientation** (SETTINGS, first button): horizontal (TV), vertical with the top of the picture to the
right, vertical with the top to the left, or horizontal upside down. Android on a TV stays landscape, so the
app turns its own content (picture, menus, logo, screenshots); the choice applies at once and is remembered.
Log tags: `MCAST_SYNC`, `MCAST_PLAYER`, `MCAST_XMR`.


## Icons, menu logo, password, advanced settings (0.10.0)

- **Menu logo:** `app/src/main/assets/logomeno.png` (transparent PNG; falls back to `logo.png` when missing). Start-up logo stays `logo.png`.
- **App icon (app list) and TV banner:** built automatically at every build from `app/src/main/assets/icon.png`
  (falls back to `logomeno.png`). Replace `icon.png` (square, transparent or not, 512 px or larger) and rebuild; nothing else to do.
- **Settings password:** `password=12345` in `local.properties`. The first run (not registered yet) opens Settings without a password;
  afterwards MENU > SETTINGS and STATUS > SETTINGS ask for it. An empty/missing password disables the prompt.
- **Advanced settings** (bottom of Settings): MAC address read from the TV (used for Wake on LAN), launcher (HOME) role on/off,
  "Choose home app" and "Open TV settings" buttons.
- The reboot command needs root (`su`); on non-rooted TVs it reports an error in STATUS.

## Overlay layouts (1.1)

"Overlay Layout" events in the CMS Schedule are shown above the playing layout (every active overlay with all its files
downloaded; checked every 15 s and after each sync). Make the overlay layout with small regions and publish it;
the layout background is not drawn, only its regions.


## In-app update (1.2)

Settings > Advanced settings > **App update**: "Check for updates" reads `version.json` from the update folder,
and if it is newer than the installed player, "Download and install" fetches the APK and opens Android's
installer. The remote must confirm once on each TV (Android does not allow silent installs for normal apps);
the first time, Android also asks to allow "Install unknown apps" for MCAST. The player checks by itself every
6 hours and the STATUS screen shows "Update ... available".

**Update folder.** By default `<CMS address>/player` (e.g. `http://172.29.80.22/player/`), so moving the system
to another server needs no change in the app: the TVs follow the CMS address. To use another place, type it in
the "Update address" field on the TV, or set `update.url=http://host/folder` in `local.properties` before building.

**Publishing a new version** (on the server, in the update folder):

```
player/version.json   {"versionCode": 17, "versionName": "1.3", "apk": "mcast.apk"}
player/mcast.apk      the new app-debug.apk (renamed)
```

`versionCode` must be higher than the installed one (`versionCode` in `app/build.gradle`). The APK must be signed
with the same key as the installed one (debug builds from the same PC are). `apk` may also be a full http(s) address.

**Serving the folder with the nginx container** (`cms-nginx`): create `/root/xibo-docker/player/`, mount it
(`- ./player:/var/www/player:ro` under the nginx service volumes) and add to `nginx.conf/default.conf` inside `server { }`:

```
location /player/ { alias /var/www/player/; autoindex off; }
```

then `docker compose up -d nginx`. Test: `curl http://SERVER/player/version.json`.
