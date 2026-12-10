# Stremio Auto Performance & Thermal Optimization

This document records the screen-off heating investigation, root causes (separating patterns inherited from `yt-auto` from Stremio Auto's built-in BitTorrent server and Media3 player), implemented fixes, user-configurable battery toggles, and measured before/after benchmarks.

## Summary of Measured Improvements

| Metric | Before | After | Key Fix |
|---|---|---|---|
| **Screen-off idle main-thread wakeups (10 s, `mWakefulness=Asleep`)** | **38** (~3.8/s continuously) | **0** | Pause `RemoteBar` polling in `MainActivity.onStop()` (`1000 ms` visible-only interval) |
| **Torrent piece scheduler locks per 16 MB (4,000-piece torrent, 50% done)** | **2,064,000** (`15 ms` uncontended, spikes across 55 peers) | **1,000** (`< 1 ms`) | Single-lock `BitSet.nextClearBit()` batch scan in `PieceStore.nextMissingPieces()` |
| **5.1 / 7.1 surround downmix heap allocations / min (48 kHz)** | **~8.64M** (~144k objects/s) | **0** | Inline primitive `Float` ITU-R BS.775 math in `StereoDownmixAudioProcessor` |
| **Mobile BitTorrent peer threads & upload traffic** | Up to **55** peers + uncapped upload seeding + never stopped | Max **20** peers, upload choked (`allowSeeding = false`), `4 MB/s` soft cap once `≥ 16 MiB` buffered, paused on stop/pause & destroyed on disconnect | Mobile profile in `BuiltInServerController` + `TorrentEngine` / `PeerWire` / `PeerDiscovery` |
| **Audio decoding for standard AAC / MP3** | Software CPU FFmpeg (`EXTENSION_RENDERER_MODE_PREFER`) | Low-power hardware `MediaCodec` (`EXTENSION_RENDERER_MODE_ON`), FFmpeg fallback for AC3/EAC3/DTS/TrueHD | `CarPlayer` renderer mode + no-arg PCM-only `DefaultAudioSink` |

---

## Root Causes & Fixes

### 1. Patterns Inherited from `yt-auto`
- **Detached `VirtualDisplay` + `Presentation` staying alive forever (`CarSurfaceHost.kt`):**
  - *Issue:* Copied from `yt-auto`'s `YoutubeScreen.onSurfaceDestroyed()`, `detachSurface()` only set `display.surface = null` and paused playback, leaving a `60 Hz` `FLAG_NEVER_BLANK` `VirtualDisplay`, `Presentation`, codecs, and `MediaService` foreground service alive indefinitely after switching to another car app or closing the screen. When `keepPlayingInBackground` was enabled, full video frames kept decoding into the detached `TextureView`.
  - *Fix:* `detachSurface()` now immediately disables video decoding (`CarPlayer.setVideoDecodingEnabled(false)`) and detaches `PlayerView` during background audio-only playback, or pauses playback + active torrents otherwise. After a `10 s` grace period (`DETACH_GRACE_MS`, allowing instant recovery from brief interruptions like a reverse camera), `releaseDetachedDisplay` tears down `VirtualDisplay` + `Presentation` (and stops `MediaService` FGS / schedules torrent cleanup when not playing in background). On re-attach, `attach()` re-enables video decoding and rebinds `PlayerView` seamlessly via `PlayerPage.reattachActivePlayback()` without restarting active audio.
- **Unpaused `RemoteBar` Binder polling loop while screen is off (`RemoteBar.kt`, `MainActivity.kt`):**
  - *Issue:* Copied from `yt-auto`'s `RemoteBar`, the tick runnable started in `init` and ran forever until `onDestroy()` (at `500 ms`), waking the main thread and calling `MediaController.playbackState` over Binder ~3.8 times per second even with the phone locked and no car connected.
  - *Fix:* Added `RemoteBar.setUiVisible(Boolean)` wired to `MainActivity.onStart()` / `onStop()`, stopping the timer completely while backgrounded/asleep and using a `1000 ms` interval while visible.
- **Foreground service & car disconnect cleanup (`CarLink.kt`, `CarPlayer.kt`, `MediaService.kt`):**
  - *Issue:* Pausing playback never stopped the `mediaPlayback` foreground service, and `CarConnection == CONNECTION_TYPE_NOT_CONNECTED` left the server and `MediaSession` active.
  - *Fix:* Added a `30 s` idle-pause cooldown in `CarPlayer` that stops `MediaService` FGS and pauses the active torrent engine (cancelled immediately on resume). On car disconnect (when `!keepPlayingInBackground`), `CarLink.onCarDisconnected()` stops playback, stops `MediaService` FGS, shuts down `BuiltInServerController`, and deactivates `MediaSession` when idle.

### 2. Built-In BitTorrent Server Port (`io.github.stremioauto.server`)
- **Automatic engine & server lifecycle (`BuiltInServerController.kt`, `StremioServer.kt`, `StreamsSection.kt`):**
  - *Issue:* Once started, `TorrentEngine` instances kept downloading multi-GB movies to completion, seeding to up to 55 peers, and polling trackers/DHT every 30 s forever after playback stopped. Opening a stream list also booted `StremioServer` eagerly even for Direct-HTTP-only titles.
  - *Fix:* `BuiltInServerController` now pauses the active engine immediately on playback stop (scheduling cache/engine removal after `15 s` so quick file switches stay instant), pauses after `10 s` when paused, removes any other stale engines when starting a new torrent, and shuts down `StremioServer` completely on car disconnect. `StreamsSection` only checks/boots the streaming server when at least one torrent stream is returned.
- **Mobile connection cap, upload choking & optional lookahead window (`TorrentEngine.kt`, `PeerWire.kt`, `BuiltInServerController.kt`):**
  - Mobile defaults passed by `BuiltInServerController`: `defaultMaxConnections = 20`, `allowSeeding = false` (chokes remote upload requests to protect phone battery/modem while keeping `allowSeeding = true` and `55` connections as defaults on `StremioServer`/`TorrentEngine` for `OriginalServerParityTest`), and a `4 MB/s` (~32 Mbps) soft download cap that only engages once `≥ 16 MiB` is already verified ahead of playback.
  - Added optional **windowed lookahead streaming** (~48 MiB window ahead of active HTTP cursors + file start/end pieces for container headers/seeking; zero downloads when no cursor is active), controlled live by `Settings.torrentWindowedStreaming`.
- **Scheduler lock contention (`PieceStore.kt`, `TorrentEngine.kt`):**
  - Replaced the per-piece `for (p in 0 until pieceCount) store.hasPiece(p)` loop inside `pickNextBlocks()` with `PieceStore.nextMissingPieces()` and `verifiedCountInRange()` using `BitSet.nextClearBit()` / `nextSetBit()` under a single lock acquisition.
- **Tracker/DHT radio storm & dead peer churn (`PeerDiscovery.kt`):**
  - Added `shouldContinueDiscovery` callback so the 30 s tracker/DHT re-announce skips radio wakeups when paused or once `≥ 8` healthy unchoked peers are connected.
  - Added exponential backoff (`30 s` → `300 s`) per failed peer so unreachable swarm IPs are not re-dialed every 30 s.

### 3. Media3 & Audio Pipeline (`player/`, `car/PlayerPage.kt`)
- **Hardware-first audio decoding (`CarPlayer.kt`):** Switched `EXTENSION_RENDERER_MODE_PREFER` → `EXTENSION_RENDERER_MODE_ON`. Because `DefaultAudioSink.Builder()` (no-arg) + `AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES` enforces PCM-only stereo output without passthrough, hardware `MediaCodec` decodes standard AAC/MP3 at low power while Jellyfin FFmpeg (`libffmpegJNI.so`) seamlessly decodes AC3/EAC3/DTS/TrueHD.
- **Zero-allocation surround downmix (`StereoDownmixAudioProcessor.kt`):** Replaced per-frame `Pair<Float, Float>` allocation with inline primitive `Float` math for 3..8+ channel PCM16 and PCM_FLOAT inputs.
- **Play-only tick loop & hidden-overlay skip (`CarPlayer.kt`, `PlayerPage.kt`):** `CarPlayer.tickRunnable` runs only while playing or buffering (`playWhenReady`), `PlayerPage.onPositionTick()` skips `SeekBar`/`TextView` mutations while `overlay.visibility != View.VISIBLE` (syncing immediately when the overlay is shown), and periodic `SharedPreferences` progress saves run every `15 s` instead of `5 s` (still saving immediately on pause, seek, exit, and `detachSurface()`).
- **Car display video resolution cap (`CarPlayer.kt`, `CarSurfaceHost.kt`):** `DefaultTrackSelector` applies `setMaxVideoSize(...)` with `setExceedVideoConstraintsIfNecessary(true)` sized to the car display (or `1280×720` when the 720p toggle is enabled) so adaptive HLS/DASH streams avoid decoding 4K for a 480p/720p car head unit while single-track streams still play normally.

---

## User-Configurable Battery & Thermal Settings

Under **Settings** (`SettingsActivity`):

1. **Streaming Server (Torrents) › `Limit torrent lookahead buffer (~48 MB, saves battery)`** (`Settings.torrentWindowedStreaming`, default **off**):
   - **Off (default):** Downloads sequentially beyond the immediate buffer while actively playing for maximum smoothness on slower or variable swarms, while still pausing/stopping immediately when playback pauses, stops, or disconnects.
   - **On:** Restricts P2P downloads strictly to a ~48 MiB window ahead of the current playback position (plus container header/footer pieces) and stops all downloads whenever no HTTP playback cursor is active. Takes effect live without restarting the app.
2. **Playback & Car Preferences › `Limit car video resolution to 720p (saves battery)`** (`Settings.limitCarVideo720p`, default **off**):
   - Caps adaptive video selection to `1280×720` on car displays (`setExceedVideoConstraintsIfNecessary(true)` keeps direct single-track streams playable).

---

## Reproducing the Screen-Off Wakeup Measurement

With `StremioAuto.apk` installed on an Android 15 device or emulator:

```bash
adb shell "am start -n io.github.stremioauto/.MainActivity" && sleep 4
PID=$(adb shell pidof io.github.stremioauto | tr -d '\r')
adb shell "input keyevent 223" && sleep 2   # Screen OFF (KEYCODE_SLEEP)
adb shell "sh -c '
  PID=$PID
  C1=\$(awk \"/^voluntary_ctxt_switches:/ {print \\\$2}\" /proc/\$PID/task/\$PID/status)
  sleep 10
  C2=\$(awk \"/^voluntary_ctxt_switches:/ {print \\\$2}\" /proc/\$PID/task/\$PID/status)
  echo \"10s screen-off main-thread voluntary ctx switches: \$((C2-C1))\"
'"
```
