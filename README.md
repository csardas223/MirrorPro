# Mirror Pro

See and control an Android phone from a Chromebook (or any computer) browser, wirelessly. Built for a Samsung Galaxy Z Flip 6, works on Android 10 and newer.

- The phone app shares its screen over WebRTC and accepts taps, swipes, keys and text through an accessibility service.
- The controller is a single web page, hosted on GitHub Pages: https://csardas223.github.io/MirrorPro/
- Pairing uses a 6-character code shown on the phone. Signaling goes through the free public PeerJS server; the video and controls go directly between the two devices.
- No accounts, no analytics. Nothing leaves the phone except the live stream to the browser you paired with.

## Install

1. On the phone, download the APK: https://github.com/csardas223/MirrorPro/releases/latest/download/MirrorPro.apk
2. Open it and allow installing from this source (Chrome or My Files) when Android asks.
3. Open Mirror Pro and tap Start, then allow screen sharing (pick the entire screen).
4. Tap Enable control and turn on "Mirror Pro control" (Accessibility, Installed apps).
5. On the Chromebook, open the controller page, type the code and press Connect.

### Samsung: "Restricted setting" / greyed-out switch

Android blocks accessibility for sideloaded apps until you allow it once:
Settings, Apps, Mirror Pro, then the ⋮ menu (top right), then **Allow restricted settings**. Go back to Accessibility and turn on "Mirror Pro control". (The ⋮ option only appears after you have tried to turn the switch on once.)

## Using it

- Click: tap. Hold half a second: long press. Drag: swipe or drag. Wheel: scroll.
- Buttons: Back, Home, Recents, Notif (notification shade), Lock, Shot (screenshot). Esc is Back.
- Typing goes into the text box under the phone; Enter sends it into the focused field on the phone. Enter or Backspace in an empty box are sent as those keys.
- "stats" shows round-trip latency, frame rate, resolution and codec.
- Both devices on the same Wi-Fi works best. Across networks it relies on the public STUN server and the free OpenRelay TURN server, which may be unavailable.

## Bluetooth mode

For networks that block peer-to-peer (school Wi-Fi, VPNs). No network is used at all.

- Phone: pick Bluetooth under Mode, tap Start, allow Nearby devices and screen sharing. While sharing, the phone's Bluetooth name is "MirrorPro-<code>"; the original name is restored on Stop.
- Chromebook (Chrome): press Bluetooth on the controller page and pick MirrorPro-<code>. Needs Web Bluetooth, which school admins can turn off.
- The phone is a BLE peripheral (GATT service `8a1f0001-4d50-4f52-9a3c-6d6972726f72`): FRAME `…0002` (notify, JPEG chunks with a 6-byte header: frameId, chunkIdx, chunkCount as little-endian u16), CTL `…0003` (write / write without response, the same JSON control messages as Wi-Fi mode), INFO `…0004` (read/notify, info JSON).
- Picture is about 360 px on the long side, JPEG, roughly 3 to 8 fps depending on the link.

## Build

Requirements: JDK 17 and the Android SDK (platform 34, build-tools 34).

```
cd android
./gradlew assembleRelease
# APK: android/app/build/outputs/apk/release/app-release.apk
```

Every push to `main` builds the APK with GitHub Actions, uploads it as an artifact and publishes a release tagged `v1.0.<run number>` with the asset `MirrorPro.apk`, so the download link above always points to the newest build.

Release builds are signed with `android/app/mirrorpro.keystore` (password `mirrorpro`), which is committed on purpose so every build has the same signature and installs over the previous one. It is only for this free hobby app; do not reuse it for anything else.

To publish the controller: repository Settings, Pages, deploy from branch `main`, folder `/docs`.

## How it works

- `android/` (Kotlin): `MirrorService` is a foreground service (type mediaProjection) that captures the screen with MediaProjection at up to 720 px on the long side, 30 fps, H.264 or VP8 (hardware when available), using `io.getstream:stream-webrtc-android`. `PeerJsSignaling` speaks the PeerJS wire protocol over an OkHttp WebSocket with id `mirrorpro-<code>`. `ControlService` is the accessibility service that performs gestures (including continued strokes for drags) and global actions.
- `docs/index.html`: plain HTML/JS, no dependencies. It registers as `mirrorpro-web-<random>`, sends the offer with a receive-only video transceiver and a `ctl` data channel, and sends control messages as JSON with coordinates normalized 0..1.

Control messages: `tap`, `long`, `swipe`, `down`/`move`/`up`, `scroll`, `key` (back, home, recents, notifications, quick, lock, power_dialog, screenshot, enter, backspace), `text`, `ping`/`pong`. The phone sends `info` with its screen size and rotation.

## Limits

- Apps that block screenshots (banking, some video apps) show black.
- Android 15 may hide notification contents while sharing.
- When the Flip is closed, the cover screen may not be mirrored; open the phone to use it.
- The phone keeps its screen on while a browser is connected.

## License

MIT, see [LICENSE](LICENSE).
