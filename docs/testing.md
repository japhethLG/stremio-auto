# Stremio Auto Testing Guide

## Overview

`tools/check.sh` runs the full automated verification pipeline (**54 total tests** across JVM unit, differential parity, and Android 15 emulator E2E suites):

1. **JVM Unit & Differential Parity Tests** (`./gradlew :app:testDebugUnitTest`)
2. **Release Build** (`./gradlew :app:assembleRelease` -> `StremioAuto.apk`)
3. **Instrumented E2E Tests on Android 15 Emulator** (`./gradlew :app:connectedDebugAndroidTest` with AndroidX Test Orchestrator and `clearPackageData=true`)
4. **Release APK Smoke Test** (installs `StremioAuto.apk`, launches `MainActivity`, verifies process stays alive for 5 s with no `FATAL EXCEPTION` in `logcat`, and uninstalls)

## Why There Is No Real Android Auto Host in Automated Tests

Running the real Android Auto host (`com.google.android.projection.gearhead`) on an emulator requires a Google Play system image (`google_apis_playstore`) plus the official Android Auto APK bundle installed over the privileged system stub, paired with the Desktop Head Unit (DHU). Because downloading external APK bundles is manual and fragile for headless CI, Stremio Auto tests the full car pipeline **in-process** on the headless Android 15 emulator:

- **`CarHarness` (`CarSurfaceHost` + `ImageReader`):** Attaches a real `VirtualDisplay` + `Presentation` to an `ImageReader` `Surface` at 800×480 (160 dpi) and 1920×720 (240 dpi), injects synthetic touch/scroll/scale events, plays real Media3 video/audio/subtitle fixtures from an in-process `MockWebServer` (`FakeStremio`), and captures PNG screenshots to `app/build/e2e-shots/` while asserting every frame is non-blank.
- **`TestCarContext` (`CarSessionE2E`):** Verifies `CarScreen.onGetTemplate()` returns a `NavigationTemplate` with Back/Home/Search, confirms `SurfaceCallback` registration via `TestAppManager`, feeds an `ImageReader` `SurfaceContainer` through `onSurfaceAvailable`, verifies `CarSearchScreen` submission, and checks `CarLink.pending` auto-playback.

## JVM Unit Tests (`app/src/test`)

- `AddonClientTest`: Catalog/meta/stream/subtitle URL encoding, resource string vs object + `idPrefixes` matrix, board & search catalog selection (including legacy `extraRequired`/`extraSupported`).
- `AudioPipelineTest`: Verifies ITU-R BS.775 stereo downmixing in `StereoDownmixAudioProcessor` across mono/stereo pass-through, 5.1 PCM16, 5.1 PCM_FLOAT, and 7.1 PCM16 inputs.
- `CarHelpersTest`: Double-tap skip, drag-to-seek, seek-bar tap, clock formatting, split-screen `contentBounds`, `WheelKeys` tap/hold, `InstallCheck`.
- `ModelsAndResolverTest`: Cinemeta series parsing (season 0 placed last), direct/HLS/proxyHeaders/torrent resolution, dropping `ytId`/`externalUrl`, `bingeGroup` next-stream picking.
- `PerformanceOptimizationTest`: Verifies single-lock `PieceStore.nextMissingPieces()` & `verifiedCountInRange()`, windowed streaming mode (zero background downloads without an active HTTP stream cursor, smooth streaming once `openStream()` is active), `TorrentEngine.setPaused()` halt/resume, `allowSeeding = false` choking remote leechers, and `PeerDiscovery` dead-peer retry backoff.
- `ProgressStoreTest`: Resume threshold, ≥ 92% watched tracking, persistent `markWatched`/`markUnwatched`, `dismissContinueWatching`, `latestForMeta`, and local-over-account Continue Watching merge.
- `RepositoryTest`: MockWebServer tests for default addons, login `ApiException` mapping, per-addon timeout/error isolation during parallel stream loading, genre-filtered `catalogPage`, and local + synced `datastorePut` library toggling.
- `StreamBadgeParserTest`: Extraction of `4K`/`1080p`/`720p`, `DV`/`HDR10+`, `HEVC`/`H.264`, `Atmos`/`DTS`/`AC3`, file size, seeders, and `Direct`/`Proxy`/`P2P`/`Server offline` badges.
- `server/BencodeAndMetainfoTest`: Bencode round-trip & lexicographic key sorting, raw `info` SHA-1 exactness, single/multi-file `.torrent` build & parse, `GuessFileIdx`, `fileMustInclude`, byte range parsing, and `/subtitles.vtt`/`/subtitles.srt` conversion.
- `server/BitTorrentWireTest`: Loopback BEP-3/23 HTTP tracker + Kotlin seeder + magnet-only Kotlin leecher verifying BEP-9 `ut_metadata`, cross-piece mid-file seeking, and SHA-1 corrupt-piece rejection.
- `server/OriginalServerParityTest`: **7-part differential parity suite** booting the real original Stremio `server.js` v4.20.8 (downloaded via `tools/fetch-orig-server.sh`) under Node alongside our Kotlin `StremioServer` and comparing both servers side-by-side:
  1. `GET`/`POST /settings`, `/network-info`, `/favicon.ico` (`404`), and CORS preflight/headers.
  2. Engine lifecycle: `POST /create`, `POST /:ih/create` (`fileMustInclude` & `guessFileIdx`), `/stats.json?sys=1`, `/:ih/stats.json`, `/:ih/:idx/stats.json`, `/:ih/remove`, `/removeAll`.
  3. HTTP streaming (`200`, `HEAD`, `206` start/cross-piece/open-tail/suffix ranges, `idx=-1` auto-selection, filename route, `?f=`, `?external=1` `307`, `?download=1`, `?subtitles=`, DLNA headers, `500` errors, and byte-for-byte SHA-256 equality).
  4. Magnet-only BEP-9 `ut_metadata` fetch via loopback tracker.
  5. `/subtitles.vtt` & `/subtitles.srt` (with/without `offset=1500`, `&` escaping, and `500` on missing upstream).
  6. `/proxy/:opts/:pathname` HTTPS forwarding, `h=`/`r=` header injection, and HLS `.m3u8` playlist rewriting.
  7. Bidirectional BitTorrent wire interoperability: Kotlin seeds -> Original `server.js` leeches (magnet-only) AND Original `server.js` seeds -> fresh Kotlin `StremioServer` leeches (magnet-only), both verified by SHA-256.
- `LiveApiJvmTest` (opt-in via `-Dlive=1`): Exercises `StremioApi` and `Repository` directly against live `https://api.strem.io` and `https://v3-cinemeta.strem.io` (movie catalog ≥ 10 items, movie detail, and series `tt0944947` with 128 episodes and season 0 last).

## Instrumented E2E Tests (`app/src/androidTest`)

All mocked E2E tests run against `FakeStremio` (an in-process `MockWebServer` on `127.0.0.1` serving fake Stremio API responses including `/api/datastorePut`, addons A/B/C/D with genre catalog extras and cast/director metadata, Range-capable Media3 test videos, SRT subtitles, streaming server endpoints, and generated PNG posters):

1. `CarBoardE2E`: The car's Stremio layout at 800×480 and 1920×720: left rail on section roots, Home's catalog rows (vertical scroll moves the list, horizontal scroll the nearest row that can move), SEE ALL into Discover, grid paging beyond 20 items, widescreen column count, and the full-width split detail page with the rail hidden.
2. `CarPlaybackE2E`: Poster -> Detail -> Watch -> Streams -> playback advancing, `MediaSession` state & metadata, `MediaService.isForeground` + Android 15 `hasAudioFocus`, deterministic overlay tap-to-show/hide (including split-screen `visibleArea` margin tap and capacitive jitter-scroll tap), speed & aspect cycling, in-overlay Audio & Subtitles Track Picker open/close (`car-player-tracks-800x480.png`), double-tap +10 s seek, pause toggle, Back to Streams, and real non-blank video frame rendering.
3. `CarFormatsE2E`: `USAGE_MEDIA` + `AUDIO_CONTENT_TYPE_MOVIE` + full-volume + active `MediaSession` checks, MKV embedded SRT + external Addon B SRT track selection, plus AC3 MP4 and DTS MKV decoding via Jellyfin FFmpeg (`EXTENSION_RENDERER_MODE_ON` fallback) with valid `audioSessionId`.
4. `CarStreamsE2E`: Addon A/B stream grouping, custom `proxyHeaders` (`X-Test: 1`), torrent routing to `/server/<hash>/0`, and dead streaming server badge + error panel recovery.
5. `CarSeriesE2E`: Season pills (Specials last), S1E3 playback -> 5 s countdown -> autoplay S2E1 using matching `bingeGroup` addon, and autoplay-off returning to Detail.
6. `ResumeE2E`: Play -> seek -> pause -> the movie heads Home's Continue Watching row -> tapping it resumes from the saved position.
7. `CarSessionE2E`: `CarScreen` `NavigationTemplate`, `SurfaceCallback`, `SurfaceContainer` rendering, `CarSearchScreen` submission, and `CarLink.pending` consumption on attach.
8. `MediaControlsE2E`: `MediaController` driving play, pause, custom −10/+10 actions, and `skipToNext` episode switching.
9. `PhoneLoginE2E`: Wrong password error mapping, valid sign-in, account-only Addon C sync, the synced library item in the phone's Library tab, and sign-out.
10. `PhoneAddonsE2E`: Adding custom Addon D by URL in Settings, verifying its catalog row on Home, removing it, and error handling on a 404 manifest URL.
11. `PhoneBrowseRemoteE2E`: Phone search -> detail -> stream tap queues pending with waiting message -> attaching `CarHarness` auto-plays -> phone `RemoteBar` controls +10 s and pause on the car player.
12. `BuiltInTorrentE2E`: Real multi-file BitTorrent streaming through the bundled pure-Kotlin `BuiltInServerController` + `StremioServer` against a loopback tracker + seeder on the Android 15 emulator — verifies torrent rows are enabled (not greyed out), plays `sample.mp4` (`fileIdx=1`) with verified non-blank video frame (`car-builtin-torrent.png`), and auto-selects `long_1080p_lowbitrate.mp4` (`fileIdx=null` -> `-1`) with +10 s double-tap HTTP `206` Range seeking.
13. `UiFeaturesE2E`: Car Discover dropdowns (genre `Sci-Fi` / `All genres`, year, year + genre, the per-year catalog with no "All years"), Detail Library & Watched toggles, the detail page's addon tabs (`Addon B` / `All`), the saved movie in Library, plus the phone's bottom navigation and Discover / Library dropdowns and installing Addon D directly from `AddonsPage` (`phone-discover.png`, `phone-addons-page.png`).
14. `LiveSmokeE2E` (opt-in via `LIVE=1`): Runs the live Cinemeta Home rows + detail flow on-device (best run on a real phone or an emulator with unrestricted external Cloudflare connectivity; on headless emulators where netsim drops Cloudflare packets, use `./gradlew :app:testDebugUnitTest -Dlive=1` instead).

## Performance & Screen-Off Profiling

See [docs/performance.md](performance.md) for the screen-off wakeup measurement commands, before/after benchmarks (`38 → 0` screen-off main-thread wakeups / 10 s), and thermal optimization details.
