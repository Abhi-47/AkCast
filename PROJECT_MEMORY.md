# AkCast — Complete Project Memory & Context

> **For future AI chats / contributors:** Read this file first when opening this repository to pick up with full verified specs, protocol details, smoothness fixes, and hardware context. **Keep all 3 repositories (`AkCast`, `AkProjector`, `BtRelay`) strictly separate — never merge.**

*Last updated: 2027-01-02*

---

## 1. All Repositories (Strictly Separate, under `Abhi-47`)

| Repo | Renamed From | Latest Release | Commit | Packages / APKs |
| :--- | :--- | :--- | :--- | :--- |
| **[`Abhi-47/AkCast`](https://github.com/Abhi-47/AkCast)** *(this repo)* | `GenCast` (2026-12-31) | **[`v2.0.1`](https://github.com/Abhi-47/AkCast/releases/tag/v2.0.1)** | `1cd12c2` | `com.akcast.sender` (`AkCast-Sender.apk`, `versionCode=4`) · `com.akcast.receiver` (`AkCast-Receiver.apk`, `versionCode=4`, label `AkCast TV`) |
| **[`Abhi-47/AkProjector`](https://github.com/Abhi-47/AkProjector)** | `GenProjector` (2026-12-31) | **[`v2.1.2`](https://github.com/Abhi-47/AkProjector/releases/tag/v2.1.2)** | `d16be76` | `com.akprojector.launcher` (`AkProjector-Launcher.apk`) · `com.akprojector.remote` (`AkProjector-Remote.apk`) |
| **[`Abhi-47/BtRelay`](https://github.com/Abhi-47/BtRelay)** | — | **[`v1.3.5`](https://github.com/Abhi-47/BtRelay/releases/tag/v1.3.5)** | `52d686d` | `com.btrelay.app` (`BtRelay.apk`) · `com.btrelay.sender` (`BtRelay-ProjectorSender.apk`) |

---

## 2. Why `AkCast` Exists & Target Hardware
- **Why standalone:** Ported OnePlus ROM (`OnePlus CPH2807`, Android 17 API 37) lacks working built-in Miracast/Cast, and the projector has no `com.android.systemui` or built-in modern cast receiver. `AkCast` streams native **1080p H.264 + 48 kHz stereo audio** directly over Wi-Fi.
- **Sender (`:sender`, `com.akcast.sender`, `minSdk 29`, `targetSdk 35`):**
  - Compose Alpine Midnight phone UI.
  - Uses `MediaProjection` + `VirtualDisplay` + HW `MediaCodec` H.264 (`AVCProfileBaseline`, `KEY_MAX_B_FRAMES=0`, VBR `6 Mbps` default) + `AudioPlaybackCapture` (`48 kHz` stereo PCM16LE batched in `20 ms` / `3840 B` chunks) inside a `mediaProjection|microphone` foreground service.
  - Holds `WIFI_MODE_FULL_LOW_LATENCY` lock while casting and `MulticastLock` during discovery (auto-switches IP when hotspot subnet rotates).
- **Receiver (`:receiver`, `com.akcast.receiver`, `minSdk 26`, `targetSdk 35`):**
  - Pure Android framework TV app (no Compose, ~`816 KB` APK, ~`25.6 MB` PSS RAM).
  - Explicitly prefers **`OMX.hisi.video.decoder.avc`** on `Hi3751V350` projectors (`KEY_OPERATING_RATE=60`, `KEY_LOW_LATENCY=1`, `KEY_PRIORITY=0`), falling back to `createDecoderByType("video/avc")`.
  - Centered Alpine Midnight standby UI (`AkCast` + `<ip>:9100` + `HW H.264 Ready`).
- **Projector Hardware:** `Hisilicon HiDPTAndroid Hi3751V350` (`EO9026`, `Newlink LT6XX`, Android 12 API 31, `armeabi-v7a`, `1920x1080`, `972 MB` RAM, `userdebug`, `SELinux Permissive`, `persist.adb.tcp.port=5555`).
- **Wi-Fi Link (verified 2026-12-31):** `AndroidAP` **5 GHz (`5180 MHz`, Wi-Fi 5 / 802.11ac, `180/200 Mbps`, RSSI `-38 dBm`)**. Rotating hotspot IP history: `10.167.135.145` → `10.192.160.145` → **`172.22.185.145`**.

---

## 3. Wire Protocol & Ports
- **`TCP :9100`** (`TCP_NODELAY`, `512 KB` socket buffers, `DSCP EF 0xB8`):
  - Frame format: `[type:1][len:4 BE][ptsUs:8 BE][payload]`
  - Types: `1` = H.264 `SPS/PPS` (`csd-0`) · `2` = IDR keyframe · `3` = P-frame · `4` = PCM16LE `48 kHz` stereo (`20 ms` chunks) · `5` = metadata `<w>x<h>|<fps>|<sr>|<ch>` · `6` = keepalive ping.
  - Back-channel: single byte `'K'` (`0x4B`) requests instant `SPS/PPS` + IDR keyframe.
- **`UDP :9101`**: discovery beacon `AKCT|<model>|<ip>|9100` every `1.5 s`.

---

## 4. Critical Safety Note (Projector Boot Safety)
- **NEVER** disable `com.newlink.nlprovision` or `com.newlink.overseaslauncher`, and **NEVER** write `/data/local/nlsu/update_after_boot.sh` on `Hi3751V350` projectors (causes an infinite `loading` boot hang requiring factory reset).

---

## 5. Complete Version & Audit History
- **`v1.0.0` (`5f16d6d`, as `GenCast`):** Initial standalone sender + receiver, `OMX.hisi.video.decoder.avc`, `GCST` discovery. Verified live on Hi3751V350.
- **`v1.1.0` (`5b2f648`):** Major smoothness overhaul — `AVCProfileBaseline`, `KEY_MAX_B_FRAMES=0`, VBR `6 Mbps` default, async `LinkedBlockingQueue` TX writer thread, `20 ms` audio batching (`3840 B` = `50 pkt/s` vs `141 pkt/s`), async Rx `AudioTrack` worker, `feedDecoderBlocking()` never drops P-frames after 10 ms, `KEY_OPERATING_RATE=60`, Rx `WIFI_MODE_FULL_LOW_LATENCY`, centered standby UI.
- **`v2.0.0` (`28622b8`):** Full rename `GenCast` → **`AkCast`** (`com.akcast.sender`, `com.akcast.receiver`, beacon `AKCT`, APKs `AkCast-Sender.apk` / `AkCast-Receiver.apk`, GitHub repo renamed to `Abhi-47/AkCast`). Verified live standby & `AKCT` beacon on `172.22.185.145`.
- **`v2.0.1` (`1cd12c2`, Current):** Audit fixes:
  - Added `audioLock` around `playAudio()` and `releaseAudioTrack()` in `receiver/MainActivity.kt` (fixes `AudioTrack` race on stop/reconnect).
  - Checked `fmt.containsKey(KEY_WIDTH)` & `KEY_HEIGHT` before reading on `INFO_OUTPUT_FORMAT_CHANGED`.
  - Flushed TCP output immediately on `TYPE_CONFIG`, `TYPE_META`, `TYPE_IDR`, empty queue, or every `20 ms` (prevents latency buildup under continuous 30–60 fps + audio).
  - When `txQueue` fills on a critical packet, drops stale `TYPE_AUDIO` packets first instead of `P-frames`.

---

## 6. Pending & Build Notes
- **Installed on projector (2026-12-31):** `com.akcast.receiver` `v2.0.0` — **pending upgrade to `v2.0.1`** once projector reconnects (uninstall old first if `INSTALL_FAILED_UPDATE_INCOMPATIBLE` due to fresh CI debug keystore).
- **Phone APK:** Uninstall any old `com.gencast.sender` before installing `AkCast-Sender.apk` (`v2.0.1`).
- **Build:** No local Gradle in chroot; GitHub Actions (`.github/workflows/build.yml`) builds both APKs and publishes GitHub Releases on every `v*` tag.
