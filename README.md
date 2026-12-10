# Stremio Auto

Watch your Stremio library and addons on your car's Android Auto screen, powered by a native Android Auto interface and Media3 ExoPlayer (with FFmpeg audio decoding for AC3, EAC3, and DTS), with your phone acting as a browse companion and remote control.

> [!WARNING]
> **Watching video while driving is dangerous and, depending on your country, may be illegal.**
> Use Stremio Auto only while parked or let passengers operate it. **Use at your own risk**—the authors take no responsibility for fines, accidents, damage, or any other consequence of using this software.

## Features

- **Stremio's look, on the phone and in the car:** The same colours, Plus Jakarta Sans type and layouts as the Stremio app: catalog rows with SEE ALL on Home, Discover's type / catalog / genre / year dropdowns over a poster grid, Library, search rows, and Stremio-style addon cards. In the car it uses Stremio's landscape layout: a left navigation rail and a split detail view (info on the left, streams or episodes on the right), tested at 800×480 and 1920×720.
- **Detail & stream selection like Stremio:** Backdrop hero with the title logo, runtime · year · IMDb line, genre and cast chips, and the movie's streams right on its page (addon tabs, green play cards, Last Played pinned, optional sort); series show season pills and episode rows, and an episode opens its own stream page. Local + Stremio account Library sync (`datastorePut`) and Watched toggles sit at the top right.
- **Native Media3 + FFmpeg playback:** Hardware-first `MediaCodec` decoding for standard AAC/MP3 with Jellyfin Media3 FFmpeg audio fallback for AC3 / EAC3 / DTS / TrueHD, zero-allocation 5.1/7.1 stereo downmixing for Android Auto's PCM audio sink, and Android 15 `mediaPlayback` foreground audio focus support.
- **In-player controls & embedded/addon subtitles:** Cinema gradient overlay with deterministic tap & jitter-scroll reveal, in-overlay **Audio & Subtitles Track Picker**, **Playback Speed** (`0.75×`–`2.0×`), **Aspect Ratio** (`Fit`/`Fill`/`Stretch`), **Streams** switcher, and a live **P2P swarm stats HUD** (`peers · MB/s · %`).
- **Touch gestures & steering-wheel controls:** Tap to show/hide player controls, double-tap left/right to skip ±10 s, drag horizontally to seek, plus Android Auto media card controls and steering-wheel buttons (tap for next episode, hold to seek ±10 s).
- **Series & autoplay next episode:** Season pills (with Specials placed last), episode progress bars, air dates, per-episode watched toggles, and a 5-second autoplay countdown that automatically prefers the next episode's matching `bingeGroup` or same addon.
- **Continue Watching & reconnect resume:** Tracks watch progress locally, merges with your Stremio account library, supports dismissing Continue Watching entries, marks items watched at ≥ 92%, and resumes where you left off when reconnecting to the car.
- **Phone companion & remote control:** Stremio's bottom navigation (**Home**, **Discover**, **Library**, **Addons**, **Settings**), Addons manager (install by URL), search, stream queueing for the car, and a lifecycle-aware `RemoteBar` that pauses polling when the phone screen is off.
- **Built-in BitTorrent streaming server + low-power mobile lifecycle:** Plays direct HTTP/HLS/Debrid addon streams directly (including custom `proxyHeaders`), and streams P2P torrent (`infoHash`) streams out of the box via a bundled pure-Kotlin port of Stremio's `EngineFS` streaming server with mobile thermal limits (20 peers, upload choking, automatic idle/disconnect shutdown, and optional ~48 MB windowed lookahead + 720p car resolution battery toggles).

## Requirements

- Android 10 (API 29) or newer.
- A car or head unit with Android Auto.
- A Stremio account is optional (default public catalogs work signed out; sign in on the phone to sync your addons and Library).

## Installation

Google Play does not allow video apps on Android Auto, and Android Auto hides navigation/template apps that were not installed by the Play Store (`com.android.vending`). A plain APK install or `adb install` will usually not appear in your car's app launcher.

### Option 1: Install with KingInstaller (Recommended)

1. Download `StremioAuto.apk` from the [latest release](https://github.com/japhethLG/stremio-auto/releases/latest) (or build it).
2. Install [KingInstaller](https://github.com/fcaronte/KingInstaller/releases) on your phone.
3. Open KingInstaller, select `StremioAuto.apk`, and tap **Install as king**.
   - Try the default method first (all extra toggles off).
   - If Android Auto still hides the app (common on newer Android/Pixel/Samsung builds), enable KingInstaller's **Shizuku** method (using [Shizuku](https://shizuku.rikka.app/) over Wireless Debugging) or **Root** method on rooted devices.
   - Note: avoid `adb install -i com.android.vending` on Android Auto 14+, as Android Auto rejects installs whose requester is `com.android.shell`.
4. Open **Stremio Auto** on your phone to sign in and configure addons, then connect to Android Auto and launch **Stremio Auto** from the car's app grid.

**Updates:** the app checks for a new release every time it opens and every 15 minutes in the background. When one is out it shows *Stremio Auto 0.N is available* (and a notification, if you allow them); **Settings › Updates › Check for updates** checks right away. **Update** downloads it, checks it, and opens it in KingInstaller: choose **Install as king** again, so Android Auto keeps showing the app. Your sign-in and settings are kept. See [docs/releasing.md](docs/releasing.md).

### Option 2: Android Auto Developer Settings (Unknown Sources)

If installer spoofing is not available on your phone:

1. Open **Android Auto** settings on your phone (*Settings › Connected devices › Android Auto*).
2. Scroll to the bottom and tap **Version** 10 times to unlock Developer settings.
3. Open the top-right **⋮** menu › **Developer settings** and enable **Unknown sources**.
4. Force-stop Android Auto (or reboot the phone) and reconnect to your car.
5. Under **Customize launcher**, confirm **Stremio Auto** is checked.

## Built-In Streaming Server (for Torrents)

- **Debrid & HTTP addons** (Real-Debrid, TorBox, AllDebrid, direct MP4/MKV/HLS streams) play **directly inside Stremio Auto**.
- **P2P torrent streams** (`infoHash`) work **out of the box** via Stremio Auto's bundled pure-Kotlin port of Stremio's original `EngineFS` streaming server (`server.js` v4.20.8) implementing BEP-3/5/9/10/15/23 BitTorrent peer wire, `ut_metadata`, HTTP/1.1 Range streaming with sequential piece prioritization, DLNA headers, `/subtitles.vtt` & `/subtitles.srt` conversion, and `/proxy`.
- The built-in server is enabled by default under **Settings › Streaming Server** (listening locally on `127.0.0.1:11470`–`11474`) with mobile thermal protections (max 20 peers, upload seeding choked, `4 MB/s` soft cap once `≥ 16 MiB` buffered, automatic pause/removal when playback stops, and full shutdown on car disconnect). Uncheck **Use built-in streaming server** if you prefer an external Stremio server on your phone or LAN, or toggle **Limit torrent lookahead buffer (~48 MB, saves battery)** and **Limit car video resolution to 720p (saves battery)** in Settings to tune smoothness vs. phone temperature.

## How It Works

Android Auto restricts third-party apps to rigid templates and only grants a raw drawing `Surface` to apps registered in the `NAVIGATION` category. Stremio Auto registers a `CarAppService` under `androidx.car.app.category.NAVIGATION`, returns a `NavigationTemplate` with action strips, wraps Android Auto's map `Surface` in a `VirtualDisplay` + `Presentation`, and renders its native View browse UI and a `TextureView`-backed Media3 `PlayerView` onto that display. Touch events forwarded through `SurfaceCallback` (`onClick`, `onScroll`, `onScale`) are dispatched into the View hierarchy or mapped to player seek gestures, while a shared `MediaSession` and `MediaBrowserService` handle the Android Auto now-playing card, steering-wheel keys, and phone `RemoteBar`.

## Building & Testing

This project uses the shared JDK 21 and Android SDK linked under `tools/`:

```bash
. tools/env.sh

# Build signed release APK -> ./StremioAuto.apk
./gradlew :app:assembleRelease

# Fetch original Stremio server.js (v4.20.8) used by the differential parity test suite
tools/fetch-orig-server.sh

# Run JVM unit tests + 7-part differential parity suite vs original server.js
./gradlew :app:testDebugUnitTest

# Run JVM unit tests including live Stremio API + Cinemeta smoke test
./gradlew :app:testDebugUnitTest -Dlive=1

# Run full verification suite (unit + parity tests, release build, all emulator E2E tests, release smoke test)
tools/check.sh

# Run a single E2E class on the emulator (saves screenshots to app/build/e2e-shots/)
tools/e2e.sh BuiltInTorrentE2E
```

### Releases

Releases are built, signed and published by GitHub Actions (**Actions › Release › Run workflow**, or `gh workflow run release.yml --ref main`); CI runs the unit tests on every push and pull request. See [docs/releasing.md](docs/releasing.md).

### Release Signing Keystore

Release builds are signed using `signing/release.jks` and `signing/keystore.properties` (both gitignored; falls back to the debug keystore if absent). **Back up `signing/release.jks` and `signing/keystore.properties` safely** so future APK updates can install cleanly over existing installs.

### Manual Desktop Head Unit (DHU) Testing

The automated E2E suite runs on a headless `google_apis` emulator without a real Android Auto host (see [docs/testing.md](docs/testing.md)). To test the real Android Auto projection host manually on a desktop:

1. Create a `google_apis_playstore` AVD and install `extras;google;auto` (`desktop-head-unit`).
2. Install the official Android Auto update over the emulator's stub, enable Android Auto Developer Settings › **Start head unit server**, forward `adb forward tcp:5277 tcp:5277`, and launch `desktop-head-unit`.
3. Install `StremioAuto.apk` (with Unknown sources enabled in Android Auto) and open **Stremio Auto** from the DHU app launcher.

## Documentation

- [docs/architecture.md](docs/architecture.md) — module/package architecture, car projection pipeline, audio routing, and playback flow.
- [docs/performance.md](docs/performance.md) — screen-off heating investigation, `yt-auto` vs. BitTorrent/Media3 root causes, battery toggles, and before/after benchmarks.
- [docs/testing.md](docs/testing.md) — unit tests, differential parity suite vs original `server.js`, all 14 instrumented E2E suites, and emulator testing strategy.
- [docs/releasing.md](docs/releasing.md) — the release workflow, version.json, and how installed apps update through KingInstaller.

## Credits

Portions derived from [yt-auto](https://github.com/begati/yt-auto) by Evandro Begati, MIT License. See [NOTICE](NOTICE) for full third-party credits.
