# AkCast (v2.0.1) — Native 1080p Wi-Fi Screen Cast

> See [PROJECT_MEMORY.md](PROJECT_MEMORY.md) for full hardware context, wire protocol, smoothness/audit fixes, and companion repos (`AkProjector`, `BtRelay`).

Low-latency, **no-built-in-Cast-required** Wi-Fi Screen Casting from any Android phone (including ported ROMs without Miracast/Google Cast) to Android TV / projectors at **native 1920×1080** using **hardware H.264** encoding & decoding plus **48 kHz internal phone audio**.

## Included APKs (from Releases)

| APK | Install On | Purpose |
| :--- | :--- | :--- |
| **`AkCast-Sender.apk`** | Android phone (`API 29+`) | Alpine Midnight phone app — captures screen via `MediaProjection` + HW H.264 + `AudioPlaybackCapture` (`48 kHz` stereo), auto-discovers TV on Wi-Fi |
| **`AkCast-Receiver.apk`** | Android TV / projector (`API 26+`) | Ultra-lightweight pure-Android receiver (<15 MB RAM) — dedicated **`OMX.hisi.video.decoder.avc`** zero-copy `SurfaceView` + low-latency `AudioTrack` |

## Key Features
- **Works Without Miracast / Built-in Cast:** Uses standard Android `MediaProjection` + `MediaCodec` H.264 directly over local Wi-Fi (`TCP :9100`, `TCP_NODELAY`).
- **Native 1080p @ 30 / 60 fps:** Defaults to **`1920×1080 • 30 fps • 6 Mbps` VBR** (0 B-frames Baseline) + **48 kHz stereo phone audio** (toggleable `720p`, `60 fps`, `4/8/12 Mbps`, `Video Only`).
- **Auto-Discovery + Auto-Switch IP:** Receiver broadcasts `AKCT|<model>|<ip>|9100` on **UDP `:9101`**; Sender holds a `MulticastLock` and automatically updates whenever hotspot subnets change.
- **Auto Aspect-Ratio & Rotation:** Rotating your phone sideways seamlessly switches the projector to **full edge-to-edge 1920×1080**; portrait stays crisp & centered without stretching.
- **Zero-Artifact TCP Streaming:** Uses framed `TCP_NODELAY` with instant `'K'` IDR keyframe recovery on connect/reset.

See [PROJECT_MEMORY.md](PROJECT_MEMORY.md) for architecture details and hardware notes.
