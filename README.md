# SRT Streamer

[![Build](https://github.com/Magicking/srt-streamer-android-app/actions/workflows/build.yml/badge.svg)](https://github.com/Magicking/srt-streamer-android-app/actions/workflows/build.yml)

An Android app that streams the camera and microphone live to a server over
[SRT](https://github.com/Haivision/srt). Video is H.264 or H.265 (HEVC) and audio is AAC-LC, both
carried in one MPEG-TS stream.

Features:

- **Camera:** preview with front/back switch, tap-to-focus, pinch zoom and torch; 720p, 1080p and
  4K (where the device supports it) at 24, 30 or 60 fps; video bitrate and keyframe interval.
- **Video codec:** H.264, or H.265 (HEVC, Main profile) on phones with an HEVC encoder. H.265 needs
  roughly a third less bitrate for the same picture; the receiver must support HEVC (ffmpeg, OBS,
  MediaMTX and SRT Live Server do).
- **Adaptive bitrate:** the video bitrate drops when SRT reports loss, retransmissions, rising RTT
  or a filling send buffer, and climbs back once the link is stable.
- **Audio:** built-in, wired/USB or Bluetooth mic; 44.1 or 48 kHz, mono or stereo, 64–320 kbps;
  noise suppression, echo cancellation and gain control (each toggled separately, when the device
  has them).
- **Audio controls:** VU meter, and mute that keeps sending silence so the stream never drops.
  Calls and other apps taking the mic mute the stream automatically and you are told.
- **Audio-only mode** for low bandwidth.
- **SRT:** caller, listener and rendezvous modes; stream ID; AES-128/192/256 passphrase; latency
  and max bandwidth.
- **Reconnect:** automatic, with exponential backoff, keeping A/V sync across outages.
- **Stats overlay:** bitrates, FPS, RTT, loss, retransmissions, dropped frames, audio level, A/V
  drift and duration.
- **Background streaming:** keeps going with the screen off or the app in the background, through a
  foreground service with a Stop action in the notification.
- **Extras:** optional local MP4 recording while streaming, and orientation lock.

## Servers

The app keeps a list of servers. Each one is a named profile that holds every setting: the SRT
connection, video, audio and the general options.

- **Pick the server:** tap the chip at the top of the camera screen. The picker is locked while
  live, because a stream keeps the settings it started with.
- **Manage the list:** choose **Manage servers** in the picker. From there you can:
  - add a server, which starts from the defaults;
  - edit or rename one (tap the row);
  - duplicate, set active, export, or delete one (the row's ⋮ menu);
  - reorder the list by dragging the handle.

  The last server cannot be deleted. During a stream the active server's settings are locked,
  except the mic input and audio effects; any other server can be edited freely.
- **Import and export:** the download and upload icons import and export JSON through the system
  file picker. Exported files contain the **passphrases in plain text**; the app warns before
  writing one. Importing adds the servers to the list, and a clashing name gets " (2)".

The export format:

```json
{"format": "srt-streamer-profiles", "version": 1,
 "profiles": [{"name": "LAN", "settings": {"srt_host": "192.168.1.148", "srt_port": 9000, "video_codec": "H265", "video_resolution": "FHD_1080"}}]}
```

A missing or invalid value falls back to its default, so hand-written files only need the fields
that differ. Settings saved before servers existed appear as a server named **Default**.

## Install

SRT Streamer is being prepared for [IzzyOnDroid](https://apt.izzysoft.de/fdroid/) and
[F-Droid](https://f-droid.org/). Until it is listed there, install the APK from the
[releases page](https://github.com/Magicking/srt-streamer-android-app/releases), or build it
yourself as below.

The store listing (descriptions, screenshots, changelogs) lives in `fastlane/metadata/android/`,
and the draft F-Droid build recipe in `distribution/fdroid/`.

### Signed release builds

The release APK is unsigned unless a `keystore.properties` file exists at the repository root.
That file is gitignored; never commit it or the keystore.

```properties
storeFile=/absolute/path/to/release.jks
storePassword=…
keyAlias=srtstreamer
keyPassword=…
```

```sh
./gradlew clean assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

Release builds are reproducible when built clean: a clean build of a commit is byte-identical to
F-Droid's build of the same commit, including after F-Droid strips the signing block. Always
include `clean`; an incremental build can produce a different `classes.dex`.

## Build

Requirements:

- JDK 21. The Gradle daemon is pinned to it in `gradle/gradle-daemon-jvm.properties`; newer JDKs
  are not supported by AGP 9.5.
- Android SDK with platform `android-37` and build-tools 36. Put the path in `local.properties`
  (`sdk.dir=/path/to/Android/Sdk`).

```sh
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew test                   # all JVM unit tests
./gradlew :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app targets API 35 and runs on Android 8.0 (API 26) and later.

## Testing the stream with a standard receiver

Find the receiving machine's LAN address (for example `192.168.1.148`). On the phone, open
**Settings**, enter that address and port `9000`, pick the mode, go back, and press the red
button.

### App as caller (the usual setup)

Run a listener on the receiving machine, then press Start in the app.

**Watch it live with ffplay:**

```sh
ffplay -fflags nobuffer 'srt://0.0.0.0:9000?mode=listener&latency=120000'
```

**Record it to a file:**

```sh
ffmpeg -i 'srt://0.0.0.0:9000?mode=listener&latency=120000' -c copy out.ts
```

**Relay it with srt-live-transmit** (from the SRT project), forwarding to a local UDP player:

```sh
srt-live-transmit 'srt://:9000?mode=listener' udp://127.0.0.1:1234
ffplay udp://127.0.0.1:1234
```

**OBS Studio:** add a *Media Source*, untick *Local File*, and set the input to
`srt://0.0.0.0:9000?mode=listener`.

ffmpeg's SRT `latency` is in microseconds; the app's latency setting is in milliseconds.

ffmpeg and ffplay exit when the app disconnects. To accept reconnects, run them in a loop, or use
`srt-live-transmit`, which keeps listening.

### App as listener

Set the app's mode to **Listener** and the port to `9000`; the host is ignored. Press Start; the
status stays at *Connecting* until a receiver calls in. Then, from the receiving machine:

```sh
ffplay 'srt://PHONE_IP:9000?mode=caller&latency=120000'
```

### Encryption

Set the same passphrase (10–79 bytes) and key length on both sides. ffmpeg's `pbkeylen` is in
bytes: 16, 24 or 32 for AES-128, -192 or -256.

```sh
ffplay 'srt://0.0.0.0:9000?mode=listener&passphrase=correcthorse42&pbkeylen=16'
```

A mismatched passphrase shows *Encryption doesn't match the receiver* in caller mode. In listener
mode libsrt rejects the bad caller internally, so the app just keeps waiting.

### Stream ID

Servers that route by stream ID, such as SRT Live Server or MediaMTX, read it from the **Stream
ID** setting. For example, MediaMTX expects `publish:mystream`.

## Troubleshooting

**Engine log.** The engine logs state changes, events and a stats line every 5 s:

```sh
adb logcat -s SrtEngine
```

**A host that is down usually shows as a timeout.** SRT runs over UDP, so it shows up as
*Connection timed out* (after 5 s) rather than *Host unreachable*. Check the address, the port,
the receiver, and any firewall on the receiving machine (UDP).

**Short gaps on Wi-Fi.** These mean packets arrived after the latency window and SRT dropped them.
Raise **Latency** (for example to 300–500 ms) for an unreliable network.

## Debug control (debug builds only)

Debug builds include a broadcast receiver so settings and the stream can be driven from adb, for
scripted testing. It is not in release builds.

```sh
ctl() { adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer "$@"; }
ctl --es cmd set --es host 192.168.1.148 --ei port 9000 --es mode caller --ei res 1080
ctl --es cmd start          # the app must be in the foreground (Android 14+ rule)
ctl --es cmd dump           # state, camera and stats, logged under SrtDebug
ctl --es cmd list           # servers, * marks the active one
ctl --es cmd add --es name LAN
ctl --es cmd select --es name LAN   # `set` always edits the active server
ctl --es cmd stop
```

Supported commands and setting keys are listed in
`app/src/debug/kotlin/app/srtstreamer/debug/DebugControlReceiver.kt`.

## Architecture

Kotlin, coroutines and flows, Jetpack Compose with MVVM, and manual dependency wiring. The code is
split into modules; arrows point at dependencies.

```
app  ──▶  streaming  ──▶  media:camera, media:audio, media:encoder, media:tsmux,
                          transport:srt, transport:abr, recording
                              └──▶  core:sync, core:settings  ──▶  core:model
```

| Module | Role |
|---|---|
| `core:model` | Pure Kotlin contracts: settings, `StreamState`, `StreamError`, events, stats, `EncodedFrame`, `StreamTransport`. |
| `core:sync` | Session clock, per-track PTS normalizer, audio timestamper, A/V drift meter. |
| `core:settings` | Validation and DataStore persistence. |
| `media:camera` | Camera2 controller: preview and encoder targets, lens switch, focus, zoom, torch, capability query. |
| `media:audio` | `AudioRecord` capture, input routing (wired, USB, Bluetooth SCO), effects, mute, level meter, interruption handling. |
| `media:encoder` | `MediaCodec` H.264 or H.265 (surface input) and AAC encoders, plus a GL stage that rotates camera frames for portrait streams. |
| `media:tsmux` | Pure Kotlin MPEG-TS muxer producing 1316-byte SRT payloads. |
| `transport:srt` | SRT over [srtdroid](https://github.com/ThibaultBee/srtdroid) (libsrt): caller, listener and rendezvous, stats, error mapping, backoff. |
| `transport:abr` | Adaptive bitrate controller driven by SRT statistics. |
| `recording` | MP4 recorder fed by the same encoded frames (`MediaMuxer`). |
| `streaming` | `StreamingEngine`: state machine, send queue, reconnect, stats, foreground service. |
| `app` | Compose UI, ViewModels, permissions. |

### How the pieces fit

**A/V sync.** One monotonic session clock is created per stream, and both tracks are timestamped
on it. Video uses camera sensor timestamps, with the clock offset for the lens. Audio uses
`AudioRecord.getTimestamp`, with a sample-count fallback. The clock, encoders and muxer survive
reconnects and bitrate changes, so timestamps never jump backwards or re-base. Measured drift on a
OnePlus 10 Pro is +14 to +19 ms (audio slightly ahead).

**Send path.** Encoder threads feed the muxer, which writes into a bounded queue (at most about
1.5 s of stream). A single coroutine drains the queue to the socket.

- If the queue overflows, it is flushed whole and a keyframe is requested, so stale video is never
  sent late.
- During an outage, frames are dropped and counted.
- On reconnect, the PAT/PMT go out first, then a keyframe.

**Portrait streams.** The camera always delivers landscape sensor buffers, so a GL stage rotates
them into an encoder configured at the upright size. The orientation is fixed for the duration of
a stream; the UI locks the screen while streaming.

**Interruptions.** When a call or another app takes the mic, the stream keeps sending silence on
the same timeline, and real audio resumes on its own afterwards. A user mute is kept separate, so
it is never undone by a resume.

## Tests

- **Unit tests:** `./gradlew test` runs about 550 JVM tests.
- **Required areas:**
  - settings validation and persistence (`core:settings`);
  - bitrate adaptation (`transport:abr`);
  - A/V sync logic, including continuity across a reconnect and a bitrate change (`core:sync`).
- **Muxer output:** `media:tsmux` checks its output with ffprobe when ffmpeg is installed, and
  skips those tests otherwise.
- **Engine:** the state machine, send queue, reconnect sequence and stats run against fakes.

Device-level behaviour was checked manually and with the debug control hook, on a OnePlus 10 Pro
(Android 16) and an API 35 emulator:

- portrait 1080p30 and landscape;
- encryption, including a wrong passphrase;
- reconnect after Wi-Fi loss, and streaming with the screen off;
- caller and listener modes;
- audio-only, mute and local recording;
- the permission flow.

## Known limitations

- **Plaintext passphrase:** it is stored as plain text in the app's private DataStore, not in the
  Android Keystore.
- **No high-speed camera sessions:** a frame rate that a lens can only reach in high-speed mode is
  shown as unsupported.
- **H.265 is 8-bit only:** Main profile, no 10-bit or HDR.
- **Rotation is fixed per stream:** turning the phone during a stream does not rotate the stream.
- **Camera taken by another app:** the stream continues with audio only, and video resumes on its
  own when the camera is free. Nothing in the UI says that video is paused.
- **No mic level before going live:** the meter only moves once a stream starts.
- **Listener mode and a wrong passphrase:** a caller with the wrong passphrase cannot be detected;
  the app keeps waiting.
- **Recordings on Android 8–9:** they go to the app's own Movies folder and do not appear in the
  gallery.

## License

SRT Streamer is free software, released under the
[GNU General Public License, version 3 or later](LICENSE) (GPL-3.0-or-later).

It includes srtdroid (Apache-2.0), with SRT 1.5.7 (MPL-2.0) and OpenSSL 3.5.1 (Apache-2.0) built
into it, plus AndroidX, Kotlin libraries and Reorderable (Apache-2.0). The full list is in
[`app/src/main/assets/third_party_notices.txt`](app/src/main/assets/third_party_notices.txt),
which the app also shows under **Manage servers → About and licenses** (the ⓘ icon).
