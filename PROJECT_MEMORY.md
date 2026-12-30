# GenCast — Project Memory & Context

> Standalone repo separate from `GenProjector` and `BtRelay`.

- **Repo:** `https://github.com/Abhi-47/GenCast` (initial release `v1.0.0`)
- **Modules:**
  - `:sender` (`com.gencast.sender`, `GenCast-Sender.apk`) — Compose Alpine Midnight phone app (`minSdk 29`, `targetSdk 35`). Uses `MediaProjection` + `VirtualDisplay` + HW `MediaCodec` H.264 + `AudioPlaybackCapture` (`48 kHz` stereo PCM16LE) with `mediaProjection|microphone` foreground service.
  - `:receiver` (`com.gencast.receiver`, `GenCast-Receiver.apk`) — Pure Android framework TV receiver (no Compose, `<15 MB` RAM). Explicitly prefers **`OMX.hisi.video.decoder.avc`** on `Hi3751V350` projectors, falling back to `createDecoderByType("video/avc")`.
- **Target Hardware:**
  - Sender: `OnePlus CPH2807` (Android 17 API 37).
  - Receiver: `Hisilicon HiDPTAndroid Hi3751V350` (Android 12 API 31, `armeabi-v7a`, `1920x1080`, `972 MB` RAM).
  - Wi-Fi: `AndroidAP` **5 GHz (`5180 MHz`, Wi-Fi 5 / 802.11ac, `180/200 Mbps`)**.
- **Wire Protocol:**
  - `TCP :9100` (`TCP_NODELAY`, `256 KB` buffers): `[type:1][len:4 BE][ptsUs:8 BE][payload]`
    - `1` = H.264 `SPS/PPS` (`csd-0`) · `2` = IDR keyframe · `3` = P-frame · `4` = PCM16LE 48 kHz stereo · `5` = metadata `<w>x<h>|<fps>|<sr>|<ch>` · `6` = keepalive
    - Back-channel: single byte `'K'` (`0x4B`) requests instant `SPS/PPS` + IDR keyframe.
  - `UDP :9101`: discovery beacon `GCST|<model>|<ip>|9100` every `1.5 s`.
- **Build:** GitHub Actions (`.github/workflows/build.yml`) builds both APKs and publishes GitHub Releases on `v*` tags.
