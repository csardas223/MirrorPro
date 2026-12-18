# Mirror Pro

See and control an Android phone from a Chromebook (or any computer) browser, wirelessly. Built for a Samsung Galaxy Z Flip 6, works on Android 10 and newer.

- The phone app shares its screen over WebRTC (Wi-Fi mode) or Bluetooth LE (Bluetooth mode) and accepts taps, swipes, keys, text, trackpad events and more through an accessibility service and the app itself.
- The controller is a single web page, hosted on GitHub Pages: https://csardas223.github.io/MirrorPro/
- Pairing uses a 6-character code shown on the phone, or a QR code on the phone that holds the pairing link. Signaling goes through the free public PeerJS server; the video and controls go directly between the two devices.
- No accounts, no analytics. Nothing leaves the phone except the live stream to the browser you paired with, and the files and clipboard text you send yourself.

## Install

1. On the phone, open https://csardas223.github.io/MirrorPro/ and press **Download APK**. The APK is hosted on the site itself (`MirrorPro.apk`, same folder as the page), so it downloads straight from there. Installing an APK from a browser needs "allow from this source" when Android asks.
2. Open it and allow installing from this source (Chrome or My Files) when Android asks.
3. Open Mirror Pro. It starts mirroring by itself: tap **Start now** on the system screen-sharing prompt (the one required tap per session). Allow Nearby devices for Bluetooth, notifications, and Modify system settings (used for dim screen, rotate and show touches).
4. Tap Enable control and turn on "Mirror Pro control" (Accessibility, Installed apps). Taps, swipes, typing, Back/Home and Trackpad mode need this.
5. On the Chromebook, open the controller page, type the code and press Connect. Or open the pairing link from the phone's QR (`https://csardas223.github.io/MirrorPro/#CODE`), or press **Scan QR** on the page and show the phone's QR to the Chromebook camera (where the browser supports the camera barcode detector).

### Samsung: "Restricted setting" / greyed-out switch

Android blocks accessibility for sideloaded apps until you allow it once:
Settings, Apps, Mirror Pro, then the ⋮ menu (top right), then **Allow restricted settings**. Go back to Accessibility and turn on "Mirror Pro control". (The ⋮ option only appears after you have tried to turn the switch on once.)

## Using it

The page is laid out top to bottom in the order you use it: header (code, Connect / Bluetooth, status, Download APK), the big phone picture, then three short rows of controls, then the phone clipboard box. **Touch** and **Trackpad** are the only two highlighted mode buttons; the Trackpad button opens Trackpad mode on the phone as well.

- The mirrored picture is as large as the window allows. It always shows the whole phone screen, letterboxed when the window has another shape, and resizes with the window and in fullscreen.
- **Access code**: the site asks for an access code on a new browser. A wrong code on the first try blocks that browser for good (cookie + localStorage, plus a cache-busting query). A browser that already passed is not blocked by a wrong retry. Settings has a switch to ask for the code on every load. This is a browser-side gate on a static site, not a server block: clearing site data removes it.
- Click: tap. Hold half a second: long press. Drag: swipe or drag. Wheel: scroll.
- **Hover pointer**: while the mouse is over the mirrored picture, the same orange-on-white pointer is drawn on the phone's own screen (a `TYPE_ACCESSIBILITY_OVERLAY` window from the accessibility service). It hides after a short idle or when the mouse leaves the picture. The page throttles the positions (about 30 ms on Wi-Fi, 80 ms on Bluetooth).
- Buttons: Back, Home, Recents, Notif (notification shade), Lock, Shot (screenshot). Esc is Back.
- **Type** box: keys go to the phone's focused text field. **Enter** sends the typed text to the phone and then triggers the app's send action: multi-line fields (ChatGPT, WhatsApp, Messages) get their clickable "Send" button pressed, single-line fields get `ACTION_IME_ENTER`, and each falls back to the other route (plus a tap on the Send button as the last resort). Enter in an empty Type box sends a plain Enter to the phone. **Send** does the same as Enter with text. Ctrl+V outside the boxes pastes straight to the phone.
- **Arrow keys swipe** up/down/left/right on the phone: a fast swipe over about 40% of the screen. To move the caret in the phone's focused text field instead, hold **Shift** with the arrow key, or click the **Type** box first (arrow keys typed there move the phone's caret). While the code box or a settings control has focus, keys work on that control as usual.
- **Full**: fullscreen. **Rotate L / Rotate R**: turn the phone's screen by 90° (needs Modify system settings; restores auto-rotate on Stop). **Rec**: record the mirrored picture and download it as a WebM/MP4 file (picture only, no sound).
- **Phone clipboard** box (under the controls): shows the phone's clipboard text read-only. **Refresh** reads it again; the page also reads it when the link opens and when the page becomes visible again. **Copy** copies it to the Chromebook clipboard (`navigator.clipboard.writeText`, with an `execCommand` fallback and a last-resort "text is in the Type box" hint). **Send to phone** sends the Chromebook clipboard to the phone. Android 10+ hides the clipboard from apps without input focus, so a background read can come back empty; the page says plainly when that happens: open Mirror Pro on the phone, then tap Refresh.
- **File** or dropping a file on the page: sends the file to the phone's **Downloads** folder (up to 64 MB on Wi-Fi, 2 MB on Bluetooth; Bluetooth is slow). File chunks and phone audio use their own `blk` data channel (Wi-Fi) or BULK characteristic (Bluetooth) with backpressure, so taps, typing, trackpad moves and the hover pointer never wait behind them.
- **Phone audio** (settings, Wi-Fi only): captures the phone's media playback with Android playback capture (16 kHz mono PCM) and plays it in the browser with the Web Audio API. DRM-protected apps stay silent. BLE cannot carry audio.
- **QR**: the phone shows a QR with the pairing link. The page can scan it with the Chromebook camera when `BarcodeDetector` and `getUserMedia` are available; otherwise any camera app reads the link. Opening `/#CODE` or `?code=CODE` fills the code and connects.
- "stats" shows round-trip latency, frame rate, resolution and codec (or fps, KB/s and JPEG size in Bluetooth mode).
- Both devices on the same Wi-Fi works best. Across networks it relies on the public STUN server and the free OpenRelay TURN server, which may be unavailable.

## Auto-start and background

Opening the app starts the mirroring flow by itself: the only required tap is the system screen-capture prompt. After that the foreground service (`mediaProjection|connectedDevice`) keeps running in the background, keeps the CPU awake, keeps the screen on (and dims it, if enabled), and survives swiping the app away from Recents. It keeps the link until you tap Stop, the browser disconnects (the phone then waits ready for the next browser), or the phone powers off. Lock pauses capture and keeps the link; tap Resume (in the app or in the lock notification) to continue. A checkbox in the app can turn auto-start off.

## Trackpad mode

Trackpad mode reverses the direction: the phone's physical screen becomes a touch pad that drives a cursor on the Chromebook page.

- Phone: open Mirror Pro, make sure mirroring is on, tap **Trackpad mode** (or press the page's **Trackpad** button, which sends `tp_open` and asks the phone to open it; the page's **Touch** button sends `tp_close`). The phone shows a dark touch pad (with a brighter screen so you can see it); the page shows a cursor and a "Trackpad" badge. Turn it off with Exit or Back.
- On the pad: slide one finger to move the cursor; tap to click; quick two-finger tap to right-click; slide two fingers to scroll; press and hold about 0.5 s then move to drag, or tap and quickly touch again and move to drag (tap-and-a-half).
- The page moves a custom cursor and hit-tests with `document.elementFromPoint`. Clicks activate real page controls: buttons, links, checkboxes, selects (cycling to the next option), range sliders (value from the click position, also draggable), and text inputs (focus). The wheel/two-finger scroll scrolls the nearest scrollable element or the window. Over the video area the cursor only shows a dot: in trackpad mode the phone is the input device, so the page does not send a tap back to the phone (that would loop).
- Transport: `{t:"tp",a:"move",dx,dy}`, `{"a":"click"}`, `{"a":"right"}`, `{"a":"scroll",dy}`, `{"a":"down"}` / `"up"` for drag, plus `{t:"tp",on:true|false}` when the mode starts or stops. Deltas are fractions of the phone pad's width/height. On Wi-Fi they go over the `ctl` data channel; on Bluetooth they go phone → browser through INFO notifications. `info` includes `tp` so a reconnecting page shows the cursor.
- The phone cannot both be a trackpad and still show its normal apps: while Trackpad mode is on, the mirrored picture shows the trackpad screen.

## Bluetooth mode

For networks that block peer-to-peer (school Wi-Fi, VPNs). No network is used at all.

- Phone: pick Bluetooth under Mode, tap Start (or let auto-start do it), allow Nearby devices and screen sharing. While sharing, the phone's Bluetooth name is "MirrorPro-<code>"; the original name is restored on Stop.
- Chromebook (Chrome): press Bluetooth on the controller page and pick MirrorPro-<code>. Needs Web Bluetooth, which school admins can turn off.
- The phone is a BLE peripheral (GATT service `8a1f0001-4d50-4f52-9a3c-6d6972726f72`): FRAME `…0002` (notify, JPEG chunks with a 6-byte header: frameId, chunkIdx, chunkCount as little-endian u16), CTL `…0003` (write / write without response, the same JSON control messages as Wi-Fi mode, except file chunks), BULK `…0005` (write / write without response, file header/chunks/end only, so control messages never wait behind file data), INFO `…0004` (read/notify, info JSON plus phone-to-browser replies and `tp` events). `info` includes `mtu` so the page can size file chunks.
- Picture is about 360 px on the long side by default, JPEG, roughly 3 to 8 fps depending on the link. Resolution, quality, fps and auto-adjust are in the settings panel.
- **Overdrive** (settings, Bluetooth only): re-asserts the 2M PHY, keeps up to 4 notifications in flight instead of waiting for each `onNotificationSent`, uses the full negotiated MTU, lets auto-adjust raise quality higher (up to 70) and react at higher fps, refreshes a still screen sooner, encodes JPEGs on a high-priority thread, and always drops to the newest frame when the link falls behind. The central still controls the connection priority and MTU (Web Bluetooth does not expose them). It cannot change the basic speed of BLE: it still will not reach HD. With Overdrive off, Bluetooth mode behaves as before (one notification at a time).
- Files over Bluetooth use the BULK characteristic `…0005` when the phone has it (older builds: CTL), chunked to fit the negotiated MTU; a small MTU (e.g. 23) makes file transfer unavailable and the page says so.

## Build

Requirements: JDK 17 and the Android SDK (platform 34, build-tools 34).

```
cd android
./gradlew assembleRelease
# APK: android/app/build/outputs/apk/release/app-release.apk
```

Every push to `main` builds the APK with GitHub Actions, uploads it as an artifact, publishes a release tagged `v1.0.<run number>` with the asset `MirrorPro.apk`, and copies the APK into the published site as `docs/MirrorPro.apk` (committed by the workflow with `[skip ci]`, and `docs/MirrorPro.apk` is in the workflow's `paths-ignore`, so that commit does not start another build). The page's **Download APK** button is a plain relative link to that file.

Release builds are signed with `android/app/mirrorpro.keystore` (password `mirrorpro`), which is committed on purpose so every build has the same signature and installs over the previous one. It is only for this free hobby app; do not reuse it for anything else.

To publish the controller: repository Settings, Pages, deploy from branch `main`, folder `/docs`.

## How it works

- `android/` (Kotlin): `MirrorService` is a foreground service (type mediaProjection|connectedDevice) that captures the screen with MediaProjection at up to 1080 px on the long side, 30 fps, H.264 or VP8 (hardware when available), using `io.getstream:stream-webrtc-android`. `PeerJsSignaling` speaks the PeerJS wire protocol over an OkHttp WebSocket with id `mirrorpro-<code>`. `ControlService` is the accessibility service that performs gestures (including continued strokes for drags), keys, text entry and the "send" action (Send button lookup near the focused field, `ACTION_IME_ENTER` fallback), and draws the hover pointer with `HoverOverlay` in a `TYPE_ACCESSIBILITY_OVERLAY` window. Input messages (tap, long, swipe, down/move/up, scroll, key, text, ime, hover) run on a dedicated `HandlerThread` at `THREAD_PRIORITY_URGENT_DISPLAY`, separate from file and audio work; file chunks arrive on a second `blk` data channel (audio is sent on it too) and on the BLE BULK characteristic, and replies still go out on `ctl`/INFO. `JpegCapture` + `BleServer` are the Bluetooth path. `AudioCapture` uses `AudioPlaybackCaptureConfiguration` (API 29+) and sends binary PCM (byte 0 = 1, then PCM16 mono 16 kHz) over the bulk data channel. `TrackpadActivity` is the full-screen phone pad. `ScreenRotate`/`ScreenDim` use WRITE_SETTINGS and restore the user's values on Stop. `MainActivity` shows the code, the pairing QR (`com.google.zxing:core`), the mode, auto-start and Trackpad mode.
- `docs/index.html`: plain HTML/JS, no dependencies. It has a browser-side access gate (code `81718271`, cookie + localStorage pass/block flags; see "Using it"), sends the offer with a receive-only video transceiver and two ordered data channels: `ctl` (all JSON control and small replies) and `blk` (file header/chunks/end from the browser; phone audio PCM from the phone). Control messages are JSON with coordinates normalized 0..1. It parses `#CODE`/`?code=CODE`, fits the picture to the stage, draws the shared orange/white pointer for trackpad and hover, decodes BLE JPEG chunks on a canvas, and uses `MediaRecorder` (stream or canvas capture) for recording and the Web Audio API for phone audio. When the workflow copies `docs/MirrorPro.apk`, the page's Download APK link serves it directly.

Control messages (browser → phone): `tap`, `long`, `swipe`, `down`/`move`/`up`, `scroll`, `key` (back, home, recents, notifications, quick, lock, power_dialog, screenshot, enter, backspace, del, tab, space, arrow_left/right/up/down, and `send` = press the app's Send action on the focused text field), `text`, `ime`, `hover` (`x`, `y` normalized, or `on:false` to hide the phone pointer), `ping`, `cfg` (`long`, `q`, `fps`, `auto`, `od`), `touches`, `audio` (`on`), `rotate` (`d`: +1/-1/0), `clip` (`s`), `clip_get`, `tp_open`, `tp_close`, `file` (`id`, `name`, `mime`, `size`), `file_chunk` (`id`, `i`, `n`, `d` base64), `file_end` (`id`). `file`/`file_chunk`/`file_end` travel on `blk` (or BLE BULK); everything else on `ctl` (or BLE CTL).

Phone → browser: `info` (`w`, `h`, `rot`, `on`, `control`, `paused`, `tp`, `mtu`), `pong`, `error`, `touches`, `audio` (`on`/`err`), `rotate` (`ok`), `clip` (`s`, `ok`), `clip_ok` (`ok`), `file_done` (`ok`, `name`, `err`), `tp` (`on` or `a` = move/click/right/scroll/down/up), `tp_ok`, `tp_err` (`m`: `control_off` or `open_failed`).

## Limits

- Apps that block screenshots (banking, some video apps) show black.
- Android 15 may hide notification contents while sharing.
- When the Flip is closed, the cover screen may not be mirrored; open the phone to use it.
- The phone keeps its screen on while a browser is connected and dims it to minimum if "Dim screen while mirroring" is on.
- Android asks for screen capture once per session (one tap on opening the app).
- Bluetooth is slow; Overdrive helps but is not HD. Phone audio and larger files need Wi-Fi.
- DRM-protected audio is not captured by playback capture.
- Android may hide the phone clipboard from background apps, so the phone clipboard box can come back empty while Mirror Pro is in the background; open the app and tap Refresh.
- The site access gate is client-side only (static GitHub Pages): it stops casual visitors, not someone who clears site data or reads the page source.
- The hover pointer is drawn by the accessibility overlay; on some phones a system overlay may lag or be hidden over secure screens.
- The Enter "send" action looks for a clickable Send button near the focused field and falls back to `ACTION_IME_ENTER`; an app with an unusual input layout may need a manual tap on its Send button.
- Rotation may not apply on the Flip cover screen.
- The QR scanner needs a Chromebook camera and a browser with `BarcodeDetector`; without it, open the QR's link.

## License

MIT, see [LICENSE](LICENSE).
