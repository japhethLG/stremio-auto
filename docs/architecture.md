# Stremio Auto Architecture

Stremio Auto is a single-module Android application (`io.github.stremioauto`, debug suffix `.debug`) written in Kotlin using classic Android `View` / `RecyclerView` layouts so the same UI runs identically inside an Android Auto `Presentation` (which has no Compose `LifecycleOwner`) and the phone `MainActivity`.

## Package Layout

```text
app/src/main/java/io/github/stremioauto/
├── AppGraph.kt              Process-wide OkHttpClient, Coil ImageLoader (allowHardware=false), Repository, Settings, Account, ProgressStore
├── CarLink.kt               Process-wide bridge between phone UI, MediaService, MediaSession, and the live CarSurfaceHost
├── InstallCheck.kt          Play Store installer verification & KingInstaller prompt (adapted from yt-auto)
├── MainActivity.kt          Phone launcher: banners, search bar, shared Navigator (PHONE mode), bottom RemoteBar
├── SettingsActivity.kt      Stremio login/logout, addon management, streaming server URL + test, language & car preferences
├── RemoteBar.kt             MediaController-bound phone playback control bar (adapted from yt-auto)
├── MediaService.kt          MediaBrowserService exposing MediaSession token and Continue Watching browse tree
├── data/
│   ├── Models.kt            kotlinx.serialization models for Stremio API, manifests, catalogs, meta, streams, subtitles, library
│   ├── AddonClient.kt       URL builder, resource/idPrefix capability matcher, board & search catalog filters
│   ├── StremioApi.kt        OkHttp client for login, logout, addonCollectionGet, datastoreGet, manifest fetch, server check
│   ├── StreamResolver.kt    Resolves HTTP/HLS/proxyHeaders/infoHash torrent URLs and picks autoplay-next streams by bingeGroup
│   ├── Repository.kt        Coroutine repository with in-memory caching and parallel per-addon stream fetching (10 s timeout)
│   ├── Settings.kt          SharedPreferences wrapper (debug-only apiBase override)
│   ├── Account.kt           Auth key & email persistence
│   ├── ProgressStore.kt     Local playback progress, ≥ 92% watched removal, and Continue Watching merge with account library
│   └── PlayRequest.kt       Serializable handoff payload between browse UI, CarLink, and PlayerPage
├── ui/
│   ├── UiStyle.kt           Dark Stremio palette, UiConfig (CAR vs PHONE sizing), Coil poster loader
│   ├── Page.kt / Navigator.kt  View page stack keeping background pages alive and restoring state cleanly on Back
│   ├── BoardPage.kt         Horizontal catalog chips (Continue Watching, Library, addon catalogs) + responsive poster grid with paging
│   ├── SearchResultsPage.kt Multi-catalog search grouped by catalog
│   ├── DetailPage.kt        Hero metadata, Watch CTA for movies, season tabs (Specials last) + episode list for series
│   └── StreamsPage.kt       Parallel addon stream groups, Last Played pinning, torrent server availability badges
├── player/
│   ├── CarPlayer.kt         Media3 1.9.0 ExoPlayer + Jellyfin FFmpeg extension (EXTENSION_RENDERER_MODE_ON), per-request headers, external subtitles, track selection
│   ├── SessionBridge.kt     Mirrors ExoPlayer state/metadata to framework MediaSession & routes steering-wheel/media-card actions
│   ├── Gestures.kt          Pure math for double-tap skip, drag-to-seek, seek-bar tap, clock formatting (adapted from yt-auto)
│   └── WheelKeys.kt         Steering-wheel tap-to-skip / hold-to-seek state machine (adapted from yt-auto)
└── car/
    ├── StremioCarAppService.kt  CarAppService (NAVIGATION category), CarConnection reconnect observer, session installer check
    ├── CarScreen.kt         Car Screen + SurfaceCallback building NavigationTemplate with action strips
    ├── CarTemplates.kt      CarSearchScreen (SearchTemplate), CarSettingsScreen & CarTracksScreen (ListTemplate)
    ├── CarSurfaceHost.kt    VirtualDisplay + Presentation owner (plain Context, testable without CarContext)
    ├── PlayerPage.kt        TextureView PlayerView, tap-catcher overlay, skip/drag indicators, error panel, 5 s autoplay countdown
    └── SurfaceRules.kt      Split-screen visible/stable area bounds, strip pinning, Binder-safe artwork scaling (adapted from yt-auto)
```

## Key Design Decisions

1. **No WebView:** Native Stremio protocol parsing + Media3 `ExoPlayer` with `org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1` handles MKV containers, AC3/EAC3/DTS audio, custom `proxyHeaders`, and embedded/external subtitles reliably without transcoding.
2. **Playback only in the car:** Selecting a stream on the phone immediately starts playback if `CarSurfaceHost` is attached; otherwise `CarLink` stores it as `pending` and sets `MediaSession` to `STATE_ERROR` ("Open Stremio Auto in the car to play"), which `CarSurfaceHost` consumes automatically on attach.
3. **Plain `Context` in `CarSurfaceHost`:** Separating `CarSurfaceHost` from `CarScreen` allows the exact same `VirtualDisplay` + `Presentation` + `PlayerView` rendering path to be driven in instrumented E2E tests using an `ImageReader` surface.
4. **Software bitmaps in Coil (`allowHardware(false)`):** Prevents `GrallocUploadThread` hardware-bitmap EGL context stalls across `VirtualDisplay` boundaries on emulators and certain head-unit GPUs.
