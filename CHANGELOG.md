# Changelog

## Unreleased

- H.265 (HEVC) video as a per-server option, on phones with an HEVC encoder. H.264 stays the
  default, and existing servers and export files keep H.264.

## 0.1.0 (versionCode 1)

First release.

- Stream the camera and microphone live over SRT as H.264 and AAC in MPEG-TS.
- Caller, listener and rendezvous modes; AES-128/192/256 passphrase; stream ID; latency and
  bandwidth settings.
- Automatic reconnect with backoff; A/V sync kept across outages.
- Adaptive video bitrate driven by SRT statistics.
- Audio input choice (built-in, wired or USB, Bluetooth), noise suppression, echo cancellation,
  gain control, mute, level meter, and automatic handling of calls and other apps using the mic.
- Audio-only mode.
- Live statistics overlay.
- Streaming continues in the background with the screen off.
- Optional local MP4 recording and orientation lock.
- A list of servers, each with its own settings; import and export as JSON.
