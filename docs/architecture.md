# Stremio Auto Architecture

Stremio Auto is a single-module Android application (`io.github.stremioauto`, debug suffix `.debug`) written in Kotlin using classic Android `View` / `RecyclerView` layouts so the same UI runs identically inside an Android Auto `Presentation` (which has no Compose `LifecycleOwner`) and the phone `MainActivity`.

## Package Layout

```text
app/src/main/java/io/github/stremioauto/
├── AppGraph.kt              Process-wide OkHttpClient, Coil ImageLoader (allowHardware=false), Repository, Settings, Account, ProgressStore
├── CarLink.kt               Process-wide bridge between phone UI, MediaService, MediaSession, and live CarSurfaceHost; tears down server/FGS on car disconnect
├── InstallCheck.kt          Play Store installer verification & KingInstaller prompt (adapted from yt-auto)
├── MainActivity.kt          Phone launcher: single dismissible status banner, search bar, 4-tab bottom nav (Board/Discover/Library/Addons), shared Navigator, lifecycle-aware RemoteBar
├── SettingsActivity.kt      Stremio login/logout, addon management, streaming server URL/test + windowed buffer toggle, language & car playback/720p cap preferences
├── RemoteBar.kt             MediaController-bound phone playback control bar (pauses polling in onStop() to eliminate screen-off wakeups)
├── MediaService.kt          MediaBrowserService exposing MediaSession token, Continue Watching browse tree, and `mediaPlayback` foreground service for Android 15 audio focus
├── data/
│   ├── Models.kt            kotlinx.serialization models for Stremio API, manifests, catalogs (+ genre options), meta (+ cast/director/logo), streams, subtitles, library
│   ├── AddonClient.kt       URL builder, resource/idPrefix capability matcher, board & search catalog filters
│   ├── StremioApi.kt        OkHttp client for login, logout, addonCollectionGet, datastoreGet, datastorePut (library sync), manifest fetch, server check
│   ├── StreamBadgeParser.kt Pure-Kotlin parser extracting quality/HDR/codec/audio/size/seeder/source badges from addon stream metadata
│   ├── StreamResolver.kt    Resolves HTTP/HLS/proxyHeaders/infoHash torrent URLs and picks autoplay-next streams by bingeGroup
│   ├── Repository.kt        Coroutine repository with in-memory caching, genre-filtered catalog paging, local+synced library management, and parallel per-addon stream fetching (10 s timeout)
│   ├── Settings.kt          SharedPreferences wrapper (debug-only apiBase override, local library, torrentWindowedStreaming, limitCarVideo720p)
│   ├── Account.kt           Auth key & email persistence
│   ├── ProgressStore.kt     Local playback progress, persistent watched IDs, Continue Watching dismiss, ≥ 92% watched tracking, and account library merge
│   └── PlayRequest.kt       Serializable handoff payload between browse UI, CarLink, and PlayerPage
├── ui/
│   ├── UiStyle.kt           Obsidian-violet Stremio design system (cardBg, accentButtonBg, gradientBg, semantic pill badges, violet SeekBar styling, UiConfig CAR vs PHONE)
│   ├── Page.kt / Navigator.kt  View page stack keeping background pages alive and restoring state cleanly on Back
│   ├── BoardPage.kt         Home/Discover/Library modes, non-clipping catalog chips, Discover genre & Library type sub-filters, IMDb/year/watched poster badges, Continue Watching dismiss
│   ├── SearchResultsPage.kt Multi-catalog search grouped by catalog with rating/type/watched pills
│   ├── DetailPage.kt        Full-bleed backdrop + vertical scrim, optional logo, metadata/genre pills, cast/director credits, Resume CTA, Library sync & Watched toggles, season tabs & episode progress/watched states
│   ├── StreamsPage.kt       Mini poster header, addon filter pill tabs, inline quality/codec/source pills, Last Played pinning, lazy torrent server reachability check
│   └── AddonsPage.kt        Dedicated phone Addons manager tab (install by URL, addon cards with resource/type badges, remove, reset)
├── player/
│   ├── CarPlayer.kt         Media3 1.9.0 ExoPlayer + Jellyfin FFmpeg extension (EXTENSION_RENDERER_MODE_ON), PCM-only stereo AudioSink, explicit USAGE_MEDIA audio focus, play-only tick loop, 30 s idle-pause FGS/torrent cooldown, video decode disable & car display resolution cap, speed control, track selection
│   ├── StereoDownmixAudioProcessor.kt  Zero-allocation ITU-R BS.775 multichannel (3..8+ ch) to 2-channel stereo PCM downmixer for Android Auto's stereo audio sink
│   ├── SessionBridge.kt     Mirrors ExoPlayer state/metadata to framework MediaSession & routes steering-wheel/media-card actions
│   ├── Gestures.kt          Pure math for double-tap skip, drag-to-seek, seek-bar tap, clock formatting (adapted from yt-auto)
│   └── WheelKeys.kt         Steering-wheel tap-to-skip / hold-to-seek state machine (adapted from yt-auto)
├── server/
│   ├── Bencode.kt           BEP-3 bencode encoder/decoder with raw `info` slice capture for exact SHA-1 infoHash
│   ├── TorrentMetainfo.kt   `.torrent` & `ut_metadata` info-dict parser + `.torrent` builder
│   ├── EngineHelpers.kt     `GuessFileIdx`, `fileMustInclude` regex matcher, MIME table, `range-parser` parity, raw-byte URL encoding
│   ├── PieceStore.kt        Contiguous disk-backed `RandomAccessFile` piece cache with SHA-1 verification, single-lock `BitSet.nextClearBit()` scheduling helpers, blocking streaming reads, and block seeding
│   ├── PeerDiscovery.kt     HTTP/HTTPS tracker (BEP-3/23), UDP tracker (BEP-15), lightweight DHT `get_peers` (BEP-5), direct peers, healthy-peer pause guard, and dead-peer exponential backoff
│   ├── PeerWire.kt          TCP Peer Wire Protocol (BEP-3 + BEP-10 + BEP-9 `ut_metadata`, 16-block pipelining, configurable `allowSeeding`)
│   ├── TorrentEngine.kt     Swarm manager, inbound TCP listener, pause/resume, optional ~48 MiB windowed lookahead + soft speed cap, and `server.js`-compatible `statsJson`
│   ├── SubtitlesConverter.kt  `/subtitles.vtt` and `/subtitles.srt` converter with millisecond offset and `&` escaping
│   ├── StremioServer.kt     HTTP/1.1 `EngineFS` server (`/settings`, `/network-info`, `/stats.json`, `/create`, `/:ih/create`, `/:ih/:idx`, `/subtitles.*`, `/proxy`)
│   └── BuiltInServerController.kt  Process-wide lazy lifecycle manager starting mobile-tuned `StremioServer` (20 peers, no seeding, 4 MB/s soft cap) with automatic pause/removal & car-disconnect shutdown
└── car/
    ├── StremioCarAppService.kt  CarAppService (NAVIGATION category), CarConnection disconnect/reconnect observer, session installer check
    ├── CarScreen.kt         Car Screen + SurfaceCallback building NavigationTemplate with action strips
    ├── CarTemplates.kt      CarSearchScreen (SearchTemplate), CarSettingsScreen & CarTracksScreen (ListTemplate)
    ├── CarSurfaceHost.kt    VirtualDisplay + Presentation owner (plain Context, testable without CarContext), deterministic overlay tap & jitter-scroll reveal, 10 s detached display release + audio-only background mode
    ├── PlayerPage.kt        TextureView PlayerView, cinema gradient overlay, live P2P swarm HUD, Streams switcher, Speed/Aspect toggles, in-overlay Audio & Subtitles Track Picker, skip/drag indicators, error panel, 5 s autoplay countdown
    └── SurfaceRules.kt      Split-screen visible/stable area bounds, strip pinning, Binder-safe artwork scaling (adapted from yt-auto)
```

## Key Design Decisions

1. **No WebView:** Native Stremio protocol parsing + Media3 `ExoPlayer` with `org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1` handles MKV containers, AC3/EAC3/DTS/TrueHD audio, custom `proxyHeaders`, and embedded/external subtitles reliably without transcoding.
2. **Playback only in the car:** Selecting a stream on the phone immediately starts playback if `CarSurfaceHost` is attached; otherwise `CarLink` stores it as `pending` and sets `MediaSession` to `STATE_ERROR` ("Open Stremio Auto in the car to play"), which `CarSurfaceHost` consumes automatically on attach.
3. **Plain `Context` in `CarSurfaceHost`:** Separating `CarSurfaceHost` from `CarScreen` allows the exact same `VirtualDisplay` + `Presentation` + `PlayerView` rendering path to be driven in instrumented E2E tests using an `ImageReader` surface.
4. **Software bitmaps in Coil (`allowHardware(false)`):** Prevents `GrallocUploadThread` hardware-bitmap EGL context stalls across `VirtualDisplay` boundaries on emulators and certain head-unit GPUs.
5. **Pure-Kotlin bundled Stremio streaming server (`server/`):** Eliminates the need to run a separate Node.js runtime or native libtorrent binary while preserving HTTP/1.1 and BitTorrent wire parity with Stremio's original `server.js` v4.20.8 (verified by `OriginalServerParityTest`). `Settings.useBuiltInServer` defaults to `true`, with `BuiltInServerController` applying mobile thermal/connection limits and automatic teardown while `StremioServer` preserves full parity defaults for tests.
6. **Android 15 Audio Routing & Hardware-First Decoding:** `MediaService` runs as a `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK` foreground service during active playback so Android 15's `AS.HardeningEnforcer` grants `AUDIOFOCUS_GAIN` on `USAGE_MEDIA` while the phone screen is off. `CarPlayer` uses `EXTENSION_RENDERER_MODE_ON` with a no-arg PCM-only `DefaultAudioSink` and zero-allocation `StereoDownmixAudioProcessor`, so low-power hardware `MediaCodec` decodes standard AAC/MP3 while Jellyfin FFmpeg handles AC3/EAC3/DTS/TrueHD and downmixes 5.1/7.1 cleanly to 2-channel PCM for Android Auto.
7. **Screen-Off Thermal & Power Management:** `RemoteBar` pauses polling in `MainActivity.onStop()`, `CarPlayer` ticks only while playing and releases FGS/torrent activity after idle pause, `CarSurfaceHost` disables video decoding on surface detach and releases detached `VirtualDisplay`s after 10 s, and `BuiltInServerController` pauses/destroys torrent engines on stop/disconnect. See [docs/performance.md](performance.md) for full root-cause analysis and before/after benchmarks.
