# Mirror Pro

See and control an Android phone from a Chromebook (or any computer) browser, wirelessly. Built for a Samsung Galaxy Z Flip 6, works on Android 10 and newer.

- The phone app shares its screen over WebRTC (Wi-Fi mode) or Bluetooth LE (Bluetooth mode) and accepts taps, swipes, keys, text, Trackpad mode and more through an accessibility service and the app itself.
- The controller is a single web page, hosted on GitHub Pages: https://csardas223.github.io/MirrorPro/
- Pairing uses a 6-character code shown on the phone, or a QR code on the phone that holds the pairing link. Signaling goes through the free public PeerJS server; the video and controls go directly between the two devices.
- No accounts, no analytics. Nothing leaves the phone except the live stream to the browser you paired with, and the files and clipboard text you send yourself.

## Install

1. On the phone, open https://csardas223.github.io/MirrorPro/ and press **Download APK**. The APK is hosted on the site itself (`MirrorPro.apk`, same folder as the page), so it downloads straight from there. Installing an APK from a browser needs "allow from this source" when Android asks.
2. Open it and allow installing from this source (Chrome or My Files) when Android asks.
3. Open Mirror Pro. It starts mirroring by itself: tap **Start now** on the system screen-sharing prompt (the one required tap per session). Allow Nearby devices for Bluetooth, notifications, and Modify system settings (used for dim screen, rotate and show touches).
4. Tap Enable control and turn on "Mirror Pro control" (Accessibility, Installed apps). Taps, swipes, typing, Back/Home and Trackpad mode need this.
5. On the Chromebook, open the controller page, type the code and press Connect. Or open the pairing link from the phone's QR (`https://csardas223.github.io/MirrorPro/#CODE`), or press **Scan QR** on the page and show the phone's QR to the Chromebook camera (where the browser supports the camera barcode detector).
6. Updates later come from inside the app: open Mirror Pro and look at **App update** (see "In-app update" below).

### Samsung: "Restricted setting" / greyed-out switch

Android blocks accessibility for sideloaded apps until you allow it once:
Settings, Apps, Mirror Pro, then the ⋮ menu (top right), then **Allow restricted settings**. Go back to Accessibility and turn on "Mirror Pro control". (The ⋮ option only appears after you have tried to turn the switch on once.)

## In-app update

The app can update itself without downloading another APK in the browser.

- Every build's workflow writes `docs/version.json` next to `docs/MirrorPro.apk` on the site (`versionName`, `versionCode`, `apk`, `url`). The values come from the APK Gradle actually built (`output-metadata.json`), so they always match the hosted APK.
- When Mirror Pro opens, **App update** (near the top of the app) reads `https://csardas223.github.io/MirrorPro/version.json` and compares `versionCode` with the installed app's `versionCode`. It shows the installed version, then "Up to date" or the new version with an **Update** button. **Check for updates** checks again. If the check fails (no internet, bad file) it says it could not check; it never shows "Up to date" without a valid answer from the site.
- **Update** downloads `https://csardas223.github.io/MirrorPro/MirrorPro.apk` straight into a PackageInstaller session (`MODE_FULL_INSTALL`, streamed to the installer, no storage permission needed) with a progress bar and plain text ("Downloading version 1.0.12: 45% (7.0 MB of 15.6 MB)"). When the download finishes it opens Android's install screen. The first time, Android asks you to allow installs from Mirror Pro; the app says so and opens that settings page for you, and the update starts by itself when you come back.
- Every build is signed with the same committed keystore, so the new APK replaces the old app and keeps its data (pairing code, preferences). Installing closes Mirror Pro (mirroring stops); open it again and start mirroring after the update.
- The app declares `REQUEST_INSTALL_PACKAGES`. Android 10 and newer only.

## Using it

The page is laid out top to bottom in the order you use it: header (code, Connect / Bluetooth, status, Download APK), the big phone picture, then three short rows of controls, then the phone clipboard box. **Touch** and **Trackpad** are the only two highlighted mode buttons; the Trackpad button turns Trackpad mode on or off on the phone (a cursor on the phone screen).

- The mirrored picture is as large as the window allows. It always shows the whole phone screen, letterboxed when the window has another shape, and resizes with the window and in fullscreen.
- **Access code**: the site asks for an access code on a new browser. A wrong code on the first try blocks that browser for good (cookie + localStorage, plus a cache-busting query). A browser that already passed is not blocked by a wrong retry. Settings has a switch to ask for the code on every load. This is a browser-side gate on a static site, not a server block: clearing site data removes it.
- Click: tap. Hold half a second: long press. Drag: swipe or drag. Wheel: scroll.
- **Hover pointer**: while the mouse is over the mirrored picture, the same rounded orange/white pointer is drawn on the phone's own screen (a `TYPE_ACCESSIBILITY_OVERLAY` window from the accessibility service, same drawing code as the Trackpad cursor). It hides after a short idle, when the mouse leaves the picture, or while Trackpad mode is on. The page sends the first position at once and then coalesces moves to one message per animation frame; on Bluetooth, hover messages are dropped while earlier writes are still queued.
- Buttons: Back, Home, Recents, Notif (notification shade), Lock, Shot (screenshot). Esc is Back.
- **Type** box: keys go to the phone's focused text field. **Enter** sends the typed text to the phone and then triggers the app's send action: multi-line fields (ChatGPT, WhatsApp, Messages) get their clickable "Send" button pressed, single-line fields get `ACTION_IME_ENTER`, and each falls back to the other route (plus a tap on the Send button as the last resort). Enter in an empty Type box sends a plain Enter to the phone. **Send** does the same as Enter with text. Ctrl+V outside the boxes pastes straight to the phone.
- **Arrow keys swipe** on the phone: a fast swipe over about 40% of the screen. Up scrolls down, Down scrolls up, Left scrolls right, Right scrolls left. To move the caret in the phone's focused text field instead, hold **Shift** with the arrow key, or click the **Type** box first (arrow keys typed there move the phone's caret). While the code box or a settings control has focus, keys work on that control as usual.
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

Trackpad mode puts a cursor on the phone's own screen. The phone keeps showing its normal home screen or whatever app is open; there is no pad screen. The whole phone screen, edge to edge, is the touch surface for that cursor, and the cursor is used to tap, hold, drag and scroll the phone itself.

- Turn it on from the phone (Mirror Pro, **Trackpad mode**, needs Enable control) or from the page (**Trackpad**, which sends `tp_open`; **Touch** sends `tp_close`). The page shows a "Trackpad" badge; the phone shows the cursor. Turn it off from either place.
- **Cursor on the phone**: the cursor is drawn by the accessibility service in a full-screen `TYPE_ACCESSIBILITY_OVERLAY` window on top of the normal phone UI, so it appears in the mirrored picture and the phone UI stays visible and usable under it. It uses the same drawing code as the hover pointer (`PointerArt`): rounded orange fill with a white outline.
- **Drag anywhere**: one finger down and moved anywhere on the phone screen moves the cursor by the same number of pixels as the finger, on both axes (equal speed in every direction). Every touch sample, including batched historical samples, is applied in order, and the overlay redraws only the old and new cursor rectangles, so the cursor glides smoothly. A drag only moves the cursor; it does not touch the app under the finger.
- **Stays inside the screen**: the cursor is clamped to the phone's real display rectangle minus system bar and cutout insets, allowing for the whole pointer box (including its own size), so it never leaves the screen or half-hangs off an edge. It is clamped continuously during a drag and again after rotation or resize (the relative position is kept, then clamped).
- **Tap at the cursor**: a quick single tap on the phone screen taps the phone at the cursor position, not at the finger position (`tap` at the cursor). Hold still about 0.5 s: long press at the cursor (`long`). Move after the hold, or tap then touch again quickly and move: drag at the cursor (`down`, `move`, `up` with continued strokes). Two fingers up/down: scroll the app at the cursor (`scroll`); a quick two-finger tap: long press at the cursor. Pressed feedback shows while holding or dragging. Plain cursor movement cannot send Android hover events (no public API for that), so apps that draw their own hover highlight may not show it until the tap or drag.
- **How taps reach the app**: injected touches (`dispatchGesture`) only reach the app below when the overlay does not take them. For each gesture that starts a new touch stream (tap, long press, drag start, scroll step) the overlay briefly becomes click-through (`FLAG_NOT_TOUCHABLE`), waits about 36 ms for the window update, dispatches the gesture, and becomes touchable again about 90 ms after dispatch. A finger that is already down keeps being delivered to the overlay, so holds and drags keep tracking; continued drag strokes go to the app touch stream that was already started. If an injected touch still lands on the overlay, it is ignored and the gesture is retried after a longer wait.
- **Transport**: works over Wi-Fi and Bluetooth. The page only sends `tp_open` / `tp_close`; the phone replies with `{t:"tp",on:true|false}` and includes `tp` in `info` so a reconnecting page shows the badge. The cursor and all gestures are handled on the phone, so no cursor positions travel over the link.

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

Every push to `main` builds the APK with GitHub Actions, uploads it as an artifact, publishes a release tagged `v1.0.<run number>` with the asset `MirrorPro.apk`, and publishes both `docs/MirrorPro.apk` and `docs/version.json` to the site (committed by the workflow with `[skip ci]`; both paths are in the workflow's `paths-ignore`, so that commit does not start another build). The page's **Download APK** button is a plain relative link to that file, and the app's in-app update reads `docs/version.json` and downloads that same `docs/MirrorPro.apk`.

Release builds are signed with `android/app/mirrorpro.keystore` (password `mirrorpro`), which is committed on purpose so every build has the same signature and installs over the previous one. It is only for this free hobby app; do not reuse it for anything else.

To publish the controller: repository Settings, Pages, deploy from branch `main`, folder `/docs`.

## How it works

- `android/` (Kotlin): `MirrorService` is a foreground service (type mediaProjection|connectedDevice) that captures the screen with MediaProjection at up to 1080 px on the long side, 30 fps, H.264 or VP8 (hardware when available), using `io.getstream:stream-webrtc-android`. `PeerJsSignaling` speaks the PeerJS wire protocol over an OkHttp WebSocket with id `mirrorpro-<code>`. `ControlService` is the accessibility service that performs gestures (including continued strokes for drags), keys, text entry and the "send" action (Send button lookup near the focused field, `ACTION_IME_ENTER` fallback), draws the hover pointer with `HoverOverlay` and runs Trackpad mode with `TrackpadOverlay` (cursor, touch surface, click-through gesture injection) in `TYPE_ACCESSIBILITY_OVERLAY` windows. `TrackpadEngine`/`TrackpadCursor` hold the pure trackpad logic (cursor movement and clamping, tap/hold/drag/scroll state machine, no Android imports) and `PointerArt` is the shared pointer drawing path; JVM unit tests for the trackpad logic live in `android/app/src/test`. Input messages (tap, long, swipe, down/move/up, scroll, key, text, ime, hover) run on a dedicated `HandlerThread` at `THREAD_PRIORITY_URGENT_DISPLAY`, separate from file and audio work; file chunks arrive on a second `blk` data channel (audio is sent on it too) and on the BLE BULK characteristic, and replies still go out on `ctl`/INFO. `JpegCapture` + `BleServer` are the Bluetooth path. `AudioCapture` uses `AudioPlaybackCaptureConfiguration` (API 29+) and sends binary PCM (byte 0 = 1, then PCM16 mono 16 kHz) over the bulk data channel. `ScreenRotate`/`ScreenDim` use WRITE_SETTINGS and restore the user's values on Stop. `MainActivity` shows the code, the pairing QR (`com.google.zxing:core`), the mode, auto-start, the Trackpad mode switch, and the **App update** section. `Updater` checks `docs/version.json`, downloads `docs/MirrorPro.apk` straight into a `PackageInstaller` session with progress, asks for the "install unknown apps" permission when needed (opening that settings page), and commits the session; the same keystore signs every build so the update installs over the old app.
- `docs/index.html`: plain HTML/JS, no dependencies. It has a browser-side access gate (code `81718271`, cookie + localStorage pass/block flags; see "Using it"), sends the offer with a receive-only video transceiver and two ordered data channels: `ctl` (all JSON control and small replies) and `blk` (file header/chunks/end from the browser; phone audio PCM from the phone). Control messages are JSON with coordinates normalized 0..1. It parses `#CODE`/`?code=CODE`, fits the picture to the stage, draws the orange/white hover pointer, switches Trackpad mode on and off, decodes BLE JPEG chunks on a canvas, and uses `MediaRecorder` (stream or canvas capture) for recording and the Web Audio API for phone audio. When the workflow copies `docs/MirrorPro.apk`, the page's Download APK link serves it directly.

Control messages (browser → phone): `tap`, `long`, `swipe`, `down`/`move`/`up`, `scroll`, `key` (back, home, recents, notifications, quick, lock, power_dialog, screenshot, enter, backspace, del, tab, space, arrow_left/right/up/down, and `send` = press the app's Send action on the focused text field), `text`, `ime`, `hover` (`x`, `y` normalized, or `on:false` to hide the phone pointer), `ping`, `cfg` (`long`, `q`, `fps`, `auto`, `od`), `touches`, `audio` (`on`), `rotate` (`d`: +1/-1/0), `clip` (`s`), `clip_get`, `tp_open`, `tp_close`, `file` (`id`, `name`, `mime`, `size`), `file_chunk` (`id`, `i`, `n`, `d` base64), `file_end` (`id`). `file`/`file_chunk`/`file_end` travel on `blk` (or BLE BULK); everything else on `ctl` (or BLE CTL).

Phone → browser: `info` (`w`, `h`, `rot`, `on`, `control`, `paused`, `tp`, `mtu`), `pong`, `error`, `touches`, `audio` (`on`/`err`), `rotate` (`ok`), `clip` (`s`, `ok`), `clip_ok` (`ok`), `file_done` (`ok`, `name`, `err`), `tp` (`on`: true/false), `tp_ok`, `tp_err` (`m`: `control_off`).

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
- The hover pointer and the Trackpad cursor are drawn by the accessibility overlay; on some phones a system overlay may lag or be hidden over secure screens.
- Trackpad mode cannot send Android hover events while the cursor moves (no public API for accessibility services), so hover highlights that an app draws only for a real mouse may not appear; taps, long presses, drags and scrolls land at the cursor.
- Trackpad mode needs the control service (Enable control) and a phone screen that is on; the brief click-through window for each new gesture is about 36 ms, so a second finger that touches the screen in that instant may reach the app directly.
- The Enter "send" action looks for a clickable Send button near the focused field and falls back to `ACTION_IME_ENTER`; an app with an unusual input layout may need a manual tap on its Send button.
- Rotation may not apply on the Flip cover screen.
- The QR scanner needs a Chromebook camera and a browser with `BarcodeDetector`; without it, open the QR's link.

## License

MIT, see [LICENSE](LICENSE).
