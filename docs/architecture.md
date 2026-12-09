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
├── MediaService.kt          MediaBrowserService exposing MediaSession token, Continue Watching browse tree, and `mediaPlayback` foreground service for Android 15 audio focus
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
│   ├── CarPlayer.kt         Media3 1.9.0 ExoPlayer + Jellyfin FFmpeg extension (EXTENSION_RENDERER_MODE_PREFER), PCM-only stereo AudioSink, explicit USAGE_MEDIA audio focus, per-request headers, external subtitles, track selection
│   ├── StereoDownmixAudioProcessor.kt  ITU-R BS.775 multichannel (3..8+ ch) to 2-channel 16-bit stereo PCM downmixer for Android Auto's stereo audio sink
│   ├── SessionBridge.kt     Mirrors ExoPlayer state/metadata to framework MediaSession & routes steering-wheel/media-card actions
│   ├── Gestures.kt          Pure math for double-tap skip, drag-to-seek, seek-bar tap, clock formatting (adapted from yt-auto)
│   └── WheelKeys.kt         Steering-wheel tap-to-skip / hold-to-seek state machine (adapted from yt-auto)
├── server/
│   ├── Bencode.kt           BEP-3 bencode encoder/decoder with raw `info` slice capture for exact SHA-1 infoHash
│   ├── TorrentMetainfo.kt   `.torrent` & `ut_metadata` info-dict parser + `.torrent` builder
│   ├── EngineHelpers.kt     `GuessFileIdx`, `fileMustInclude` regex matcher, MIME table, `range-parser` parity, raw-byte URL encoding
│   ├── PieceStore.kt        Contiguous disk-backed `RandomAccessFile` piece cache with SHA-1 verification, blocking streaming reads, and block seeding
│   ├── PeerDiscovery.kt     HTTP/HTTPS tracker (BEP-3/23), UDP tracker (BEP-15), lightweight DHT `get_peers` (BEP-5), and direct peer sources
│   ├── PeerWire.kt          TCP Peer Wire Protocol (BEP-3 + BEP-10 + BEP-9 `ut_metadata` leeching & seeding, 16-block pipelining)
│   ├── TorrentEngine.kt     Swarm manager, inbound TCP listener, streaming lookahead piece scheduler, and `server.js`-compatible `statsJson`
│   ├── SubtitlesConverter.kt  `/subtitles.vtt` and `/subtitles.srt` converter with millisecond offset and `&` escaping
│   ├── StremioServer.kt     HTTP/1.1 `EngineFS` server (`/settings`, `/network-info`, `/stats.json`, `/create`, `/:ih/create`, `/:ih/:idx`, `/subtitles.*`, `/proxy`)
│   └── BuiltInServerController.kt  Process-wide lazy lifecycle manager starting `StremioServer` on `127.0.0.1:11470..11474`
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
5. **Pure-Kotlin bundled Stremio streaming server (`server/`):** Eliminates the need to run a separate Node.js runtime or native libtorrent binary while preserving HTTP/1.1 and BitTorrent wire parity with Stremio's original `server.js` v4.20.8 (verified by `OriginalServerParityTest`). `Settings.useBuiltInServer` defaults to `true`, with `Settings.effectiveServerUrl(context)` lazily booting `BuiltInServerController` on demand or falling back to a user-configured external server URL.
