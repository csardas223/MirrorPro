# Mirror Pro

See and control an Android phone from a Chromebook (or any computer) browser, wirelessly. Built for a Samsung Galaxy Z Flip 6, works on Android 10 and newer.

- The phone app shares its screen over WebRTC (Wi-Fi mode) or Bluetooth LE (Bluetooth mode) and accepts taps, swipes, keys, text, trackpad events and more through an accessibility service and the app itself.
- The controller is a single web page, hosted on GitHub Pages: https://csardas223.github.io/MirrorPro/
- Pairing uses a 6-character code shown on the phone, or a QR code on the phone that holds the pairing link. Signaling goes through the free public PeerJS server; the video and controls go directly between the two devices.
- No accounts, no analytics. Nothing leaves the phone except the live stream to the browser you paired with, and the files and clipboard text you send yourself.

## Install

1. On the phone, download the APK: https://github.com/csardas223/MirrorPro/releases/latest/download/MirrorPro.apk
2. Open it and allow installing from this source (Chrome or My Files) when Android asks.
3. Open Mirror Pro. It starts mirroring by itself: tap **Start now** on the system screen-sharing prompt (the one required tap per session). Allow Nearby devices for Bluetooth, notifications, and Modify system settings (used for dim screen, rotate and show touches).
4. Tap Enable control and turn on "Mirror Pro control" (Accessibility, Installed apps). Taps, swipes, typing, Back/Home and Trackpad mode need this.
5. On the Chromebook, open the controller page, type the code and press Connect. Or open the pairing link from the phone's QR (`https://csardas223.github.io/MirrorPro/#CODE`), or press **Scan QR** on the page and show the phone's QR to the Chromebook camera (where the browser supports the camera barcode detector).

### Samsung: "Restricted setting" / greyed-out switch

Android blocks accessibility for sideloaded apps until you allow it once:
Settings, Apps, Mirror Pro, then the ⋮ menu (top right), then **Allow restricted settings**. Go back to Accessibility and turn on "Mirror Pro control". (The ⋮ option only appears after you have tried to turn the switch on once.)

## Using it

- Click: tap. Hold half a second: long press. Drag: swipe or drag. Wheel: scroll.
- Buttons: Back, Home, Recents, Notif (notification shade), Lock, Shot (screenshot). Esc is Back.
- Typing goes into the text box under the phone ("paste"); Enter sends it into the focused field on the phone. Enter or Backspace in an empty box are sent as those keys. Ctrl+V outside the boxes pastes straight to the phone.
- **Arrow keys swipe** up/down/left/right on the phone: a fast swipe over about 40% of the screen. To move the caret in the phone's focused text field instead, hold **Shift** with the arrow key, or click the **paste** box first (arrow keys typed there move the phone's caret). While the code box or a settings control has focus, keys work on that control as usual.
- **Full**: fullscreen. **Rotate L / Rotate R**: turn the phone's screen by 90° (needs Modify system settings; restores auto-rotate on Stop). **Rec**: record the mirrored picture and download it as a WebM/MP4 file (picture only, no sound).
- **Clip →**: sends the Chromebook clipboard to the phone. **Clip ←**: copies the phone clipboard into the browser. Android 10+ hides the clipboard from apps without input focus, so reading the phone clipboard in the background may return nothing; the page says so.
- **File** or dropping a file on the page: sends the file to the phone's **Downloads** folder (up to 64 MB on Wi-Fi, 2 MB on Bluetooth; Bluetooth is slow). Chunks are queued with backpressure and reassembled on the phone.
- **Phone audio** (settings, Wi-Fi only): captures the phone's media playback with Android playback capture (16 kHz mono PCM) and plays it in the browser with the Web Audio API. DRM-protected apps stay silent. BLE cannot carry audio.
- **QR**: the phone shows a QR with the pairing link. The page can scan it with the Chromebook camera when `BarcodeDetector` and `getUserMedia` are available; otherwise any camera app reads the link. Opening `/#CODE` or `?code=CODE` fills the code and connects.
- "stats" shows round-trip latency, frame rate, resolution and codec (or fps, KB/s and JPEG size in Bluetooth mode).
- Both devices on the same Wi-Fi works best. Across networks it relies on the public STUN server and the free OpenRelay TURN server, which may be unavailable.

## Auto-start and background

Opening the app starts the mirroring flow by itself: the only required tap is the system screen-capture prompt. After that the foreground service (`mediaProjection|connectedDevice`) keeps running in the background, keeps the CPU awake, keeps the screen on (and dims it, if enabled), and survives swiping the app away from Recents. It keeps the link until you tap Stop, the browser disconnects (the phone then waits ready for the next browser), or the phone powers off. Lock pauses capture and keeps the link; tap Resume (in the app or in the lock notification) to continue. A checkbox in the app can turn auto-start off.

## Trackpad mode

Trackpad mode reverses the direction: the phone's physical screen becomes a touch pad that drives a cursor on the Chromebook page.

- Phone: open Mirror Pro, make sure mirroring is on, tap **Trackpad mode**. The phone shows a dark touch pad (with a brighter screen so you can see it); the page shows a cursor and a "Trackpad" badge. Turn it off with Exit or Back.
- On the pad: slide one finger to move the cursor; tap to click; quick two-finger tap to right-click; slide two fingers to scroll; press and hold about 0.5 s then move to drag, or tap and quickly touch again and move to drag (tap-and-a-half).
- The page moves a custom cursor and hit-tests with `document.elementFromPoint`. Clicks activate real page controls: buttons, links, checkboxes, selects (cycling to the next option), range sliders (value from the click position, also draggable), and text inputs (focus). The wheel/two-finger scroll scrolls the nearest scrollable element or the window. Over the video area the cursor only shows a dot: in trackpad mode the phone is the input device, so the page does not send a tap back to the phone (that would loop).
- Transport: `{t:"tp",a:"move",dx,dy}`, `{"a":"click"}`, `{"a":"right"}`, `{"a":"scroll",dy}`, `{"a":"down"}` / `"up"` for drag, plus `{t:"tp",on:true|false}` when the mode starts or stops. Deltas are fractions of the phone pad's width/height. On Wi-Fi they go over the `ctl` data channel; on Bluetooth they go phone → browser through INFO notifications. `info` includes `tp` so a reconnecting page shows the cursor.
- The phone cannot both be a trackpad and still show its normal apps: while Trackpad mode is on, the mirrored picture shows the trackpad screen.

## Bluetooth mode

For networks that block peer-to-peer (school Wi-Fi, VPNs). No network is used at all.

- Phone: pick Bluetooth under Mode, tap Start (or let auto-start do it), allow Nearby devices and screen sharing. While sharing, the phone's Bluetooth name is "MirrorPro-<code>"; the original name is restored on Stop.
- Chromebook (Chrome): press Bluetooth on the controller page and pick MirrorPro-<code>. Needs Web Bluetooth, which school admins can turn off.
- The phone is a BLE peripheral (GATT service `8a1f0001-4d50-4f52-9a3c-6d6972726f72`): FRAME `…0002` (notify, JPEG chunks with a 6-byte header: frameId, chunkIdx, chunkCount as little-endian u16), CTL `…0003` (write / write without response, the same JSON control messages as Wi-Fi mode), INFO `…0004` (read/notify, info JSON plus phone-to-browser replies and `tp` events). `info` includes `mtu` so the page can size file chunks.
- Picture is about 360 px on the long side by default, JPEG, roughly 3 to 8 fps depending on the link. Resolution, quality, fps and auto-adjust are in the settings panel.
- **Overdrive** (settings, Bluetooth only): re-asserts the 2M PHY, keeps up to 4 notifications in flight instead of waiting for each `onNotificationSent`, uses the full negotiated MTU, lets auto-adjust raise quality higher (up to 70) and react at higher fps, refreshes a still screen sooner, encodes JPEGs on a high-priority thread, and always drops to the newest frame when the link falls behind. The central still controls the connection priority and MTU (Web Bluetooth does not expose them). It cannot change the basic speed of BLE: it still will not reach HD. With Overdrive off, Bluetooth mode behaves as before (one notification at a time).
- Files over Bluetooth use the same CTL characteristic, chunked to fit the negotiated MTU; a small MTU (e.g. 23) makes file transfer unavailable and the page says so.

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

- `android/` (Kotlin): `MirrorService` is a foreground service (type mediaProjection|connectedDevice) that captures the screen with MediaProjection at up to 1080 px on the long side, 30 fps, H.264 or VP8 (hardware when available), using `io.getstream:stream-webrtc-android`. `PeerJsSignaling` speaks the PeerJS wire protocol over an OkHttp WebSocket with id `mirrorpro-<code>`. `ControlService` is the accessibility service that performs gestures (including continued strokes for drags), keys and text entry. `JpegCapture` + `BleServer` are the Bluetooth path. `AudioCapture` uses `AudioPlaybackCaptureConfiguration` (API 29+) and sends binary PCM (byte 0 = 1, then PCM16 mono 16 kHz) over the data channel. `TrackpadActivity` is the full-screen phone pad. `ScreenRotate`/`ScreenDim` use WRITE_SETTINGS and restore the user's values on Stop. `MainActivity` shows the code, the pairing QR (`com.google.zxing:core`), the mode, auto-start and Trackpad mode.
- `docs/index.html`: plain HTML/JS, no dependencies. It registers as `mirrorpro-web-<random>`, sends the offer with a receive-only video transceiver and a `ctl` data channel, and sends control messages as JSON with coordinates normalized 0..1. It parses `#CODE`/`?code=CODE`, renders the trackpad cursor, decodes BLE JPEG chunks on a canvas, and uses `MediaRecorder` (stream or canvas capture) for recording and the Web Audio API for phone audio.

Control messages (browser → phone): `tap`, `long`, `swipe`, `down`/`move`/`up`, `scroll`, `key` (back, home, recents, notifications, quick, lock, power_dialog, screenshot, enter, backspace, del, tab, space, arrow_left/right/up/down), `text`, `ime`, `ping`, `cfg` (`long`, `q`, `fps`, `auto`, `od`), `touches`, `audio` (`on`), `rotate` (`d`: +1/-1/0), `clip` (`s`), `clip_get`, `file` (`id`, `name`, `mime`, `size`), `file_chunk` (`id`, `i`, `n`, `d` base64), `file_end` (`id`).

Phone → browser: `info` (`w`, `h`, `rot`, `on`, `control`, `paused`, `tp`, `mtu`), `pong`, `error`, `touches`, `audio` (`on`/`err`), `rotate` (`ok`), `clip` (`s`, `ok`), `clip_ok` (`ok`), `file_done` (`ok`, `name`, `err`), `tp` (`on` or `a` = move/click/right/scroll/down/up).

## Limits

- Apps that block screenshots (banking, some video apps) show black.
- Android 15 may hide notification contents while sharing.
- When the Flip is closed, the cover screen may not be mirrored; open the phone to use it.
- The phone keeps its screen on while a browser is connected and dims it to minimum if "Dim screen while mirroring" is on.
- Android asks for screen capture once per session (one tap on opening the app).
- Bluetooth is slow; Overdrive helps but is not HD. Phone audio and larger files need Wi-Fi.
- DRM-protected audio is not captured by playback capture.
- Android may hide the phone clipboard from background apps, so Clip ← can return nothing while Mirror Pro is in the background.
- Rotation may not apply on the Flip cover screen.
- The QR scanner needs a Chromebook camera and a browser with `BarcodeDetector`; without it, open the QR's link.

## License

MIT, see [LICENSE](LICENSE).
