# Stremio Auto Testing Guide

## Overview

`tools/check.sh` runs the full automated verification pipeline:

1. **JVM Unit Tests** (`./gradlew :app:testDebugUnitTest`)
2. **Release Build** (`./gradlew :app:assembleRelease` -> `StremioAuto.apk`)
3. **Instrumented E2E Tests on Android 15 Emulator** (`./gradlew :app:connectedDebugAndroidTest` with AndroidX Test Orchestrator and `clearPackageData=true`)
4. **Release APK Smoke Test** (installs `StremioAuto.apk`, launches `MainActivity`, verifies process stays alive for 5 s with no `FATAL EXCEPTION` in `logcat`, and uninstalls)

## Why There Is No Real Android Auto Host in Automated Tests

Running the real Android Auto host (`com.google.android.projection.gearhead`) on an emulator requires a Google Play system image (`google_apis_playstore`) plus the official Android Auto APK bundle installed over the privileged system stub, paired with the Desktop Head Unit (DHU). Because downloading external APK bundles is manual and fragile for headless CI, Stremio Auto tests the full car pipeline **in-process** on the headless Android 15 emulator:

- **`CarHarness` (`CarSurfaceHost` + `ImageReader`):** Attaches a real `VirtualDisplay` + `Presentation` to an `ImageReader` `Surface` at 800×480 (160 dpi) and 1920×720 (240 dpi), injects synthetic touch/scroll/scale events, plays real Media3 video/audio/subtitle fixtures from an in-process `MockWebServer` (`FakeStremio`), and captures PNG screenshots to `app/build/e2e-shots/` while asserting every frame is non-blank.
- **`TestCarContext` (`CarSessionE2E`):** Verifies `CarScreen.onGetTemplate()` returns a `NavigationTemplate` with Back/Home/Search, confirms `SurfaceCallback` registration via `TestAppManager`, feeds an `ImageReader` `SurfaceContainer` through `onSurfaceAvailable`, verifies `CarSearchScreen` submission, and checks `CarLink.pending` auto-playback.

## JVM Unit Tests (`app/src/test`)

- `AddonClientTest`: Catalog/meta/stream/subtitle URL encoding, resource string vs object + `idPrefixes` matrix, board & search catalog selection (including legacy `extraRequired`/`extraSupported`).
- `ModelsAndResolverTest`: Cinemeta series parsing (season 0 placed last), direct/HLS/proxyHeaders/torrent resolution, dropping `ytId`/`externalUrl`, `bingeGroup` next-stream picking.
- `ProgressStoreTest`: Resume threshold, ≥ 92% watched removal, local-over-account Continue Watching merge.
- `RepositoryTest`: MockWebServer tests for default addons, login `ApiException` mapping, and per-addon timeout/error isolation during parallel stream loading.
- `CarHelpersTest`: Double-tap skip, drag-to-seek, seek-bar tap, clock formatting, split-screen `contentBounds`, `WheelKeys` tap/hold, `InstallCheck`.
- `LiveApiJvmTest` (opt-in via `-Dlive=1`): Exercises `StremioApi` and `Repository` directly against live `https://api.strem.io` and `https://v3-cinemeta.strem.io` (movie catalog ≥ 10 items, movie detail, and series `tt0944947` with 128 episodes and season 0 last).

## Instrumented E2E Tests (`app/src/androidTest`)

All mocked E2E tests run against `FakeStremio` (an in-process `MockWebServer` on `127.0.0.1` serving fake Stremio API responses, addons A/B/C/D, Range-capable Media3 test videos, SRT subtitles, streaming server endpoints, and generated PNG posters):

1. `CarBoardE2E`: Non-blank rendering at 800×480 and 1920×720, catalog chips, vertical/horizontal scrolling, pagination beyond 20 items, widescreen column count.
2. `CarPlaybackE2E`: Poster -> Detail -> Watch -> Streams -> playback advancing, `MediaSession` state & metadata, tap-to-show overlay, double-tap +10 s seek, pause toggle, Back to Streams, and real non-blank video frame rendering.
3. `CarFormatsE2E`: MKV embedded SRT + external Addon B SRT track selection, plus AC3 MP4 and DTS MKV decoding via Jellyfin FFmpeg (`FfmpegAudioRenderer`).
4. `CarStreamsE2E`: Addon A/B stream grouping, custom `proxyHeaders` (`X-Test: 1`), torrent routing to `/server/<hash>/0`, and dead streaming server badge + error panel recovery.
5. `CarSeriesE2E`: Season chips (Specials last), S1E3 playback -> 5 s countdown -> autoplay S2E1 using matching `bingeGroup` addon, and autoplay-off returning to Detail.
6. `ResumeE2E`: Play -> seek -> pause -> Continue Watching chip appears -> reopen resumes from saved position.
7. `CarSessionE2E`: `CarScreen` `NavigationTemplate`, `SurfaceCallback`, `SurfaceContainer` rendering, `CarSearchScreen` submission, and `CarLink.pending` consumption on attach.
8. `MediaControlsE2E`: `MediaController` driving play, pause, custom −10/+10 actions, and `skipToNext` episode switching.
9. `PhoneLoginE2E`: Wrong password error mapping, valid sign-in, account-only Addon C sync, Library chip on phone board, and sign-out.
10. `PhoneAddonsE2E`: Adding custom Addon D by URL, verifying its catalog chip on the board, removing it, and error handling on a 404 manifest URL.
11. `PhoneBrowseRemoteE2E`: Phone search -> detail -> stream tap queues pending with waiting message -> attaching `CarHarness` auto-plays -> phone `RemoteBar` controls +10 s and pause on the car player.
12. `LiveSmokeE2E` (opt-in via `LIVE=1`): Runs the live Cinemeta board + detail flow on-device (best run on a real phone or an emulator with unrestricted external Cloudflare connectivity; on headless emulators where netsim drops Cloudflare packets, use `./gradlew :app:testDebugUnitTest -Dlive=1` instead).
