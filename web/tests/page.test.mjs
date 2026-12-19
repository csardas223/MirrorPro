import test from "node:test";
import assert from "node:assert/strict";
import { createPage, PAGE_HTML, makeFile } from "./harness.mjs";

test("static page: overlays inside #stage, 100dvh, help wording, no admin code", () => {
  const stage = /<main id="stage">([\s\S]*?)<\/main>/.exec(PAGE_HTML);
  assert.ok(stage, "stage exists");
  assert.ok(stage[1].includes('id="hoverCursor"'), "hover cursor is inside #stage (visible in fullscreen)");
  assert.ok(stage[1].includes('id="drop"'), "drop overlay is inside #stage (visible in fullscreen)");
  assert.equal((PAGE_HTML.match(/id="hoverCursor"/g) || []).length, 1);
  assert.equal((PAGE_HTML.match(/id="drop"/g) || []).length, 1);
  assert.ok(/height:\s*100dvh/.test(PAGE_HTML), "uses 100dvh");
  assert.ok(/height:\s*100vh;[^\n]*height:\s*100dvh/.test(PAGE_HTML) || /height:\s*100dvh/.test(PAGE_HTML));
  assert.ok(PAGE_HTML.includes("touch the phone's own screen"), "trackpad help says phone screen moves the cursor");
  assert.ok(PAGE_HTML.includes("Picture touches on this page do nothing in this mode"), "trackpad notice exists");
  assert.ok(PAGE_HTML.includes("Up scrolls down, Down scrolls up, Left scrolls right, Right scrolls left"));
  assert.ok(PAGE_HTML.includes("Trackpad</b> again or <b>Touch</b> to go back"), "trackpad button is a toggle");
  assert.ok(!PAGE_HTML.includes("81718271"), "no printed admin code in page");
  assert.ok(!PAGE_HTML.includes("openrelay.metered.ca"), "dead OpenRelay TURN server removed");
});

test("static page: mobile screens scroll with a usable stage; desktop keeps full height; overlays scroll inside the panel", () => {
  const style = /<style>([\s\S]*?)<\/style>/.exec(PAGE_HTML)[1];
  const baseBody = /\n  body \{[^}]*\}/.exec(style)[0];
  assert.ok(/height:\s*100vh;\s*height:\s*100dvh/.test(baseBody), "desktop body keeps full viewport height");
  assert.ok(/overflow:\s*hidden/.test(baseBody), "desktop body does not scroll");
  const baseStage = /\n  #stage \{ flex: 1;[^}]*\}/.exec(style)[0];
  assert.ok(/flex:\s*1;\s*min-height:\s*0/.test(baseStage), "desktop stage still fills the app");
  const basePanel = /\.panel \{[^}]*\}/.exec(style)[0];
  assert.ok(/max-height:\s*88vh;\s*overflow:\s*auto/.test(basePanel), "panel scrolls inside itself");
  assert.ok(/\.overlay \{[^}]*align-items:\s*center;\s*justify-content:\s*center/.test(style), "overlays stay centered");
  const narrowAt = style.indexOf("@media (max-width: 700px)");
  assert.ok(narrowAt > style.indexOf("#stage {"), "narrow media query comes after the desktop rules");
  const narrow = style.slice(narrowAt, style.indexOf("/* Phone landscape", narrowAt));
  assert.ok(/body \{[^}]*height:\s*auto;[^}]*min-height:\s*100dvh;[^}]*overflow-y:\s*auto/.test(narrow), "phone body is auto height and scrolls vertically");
  assert.ok(/#app \{[^}]*flex:\s*none/.test(narrow), "phone app is not forced to viewport height");
  assert.ok(/#stage \{[^}]*flex:\s*none;[^}]*height:\s*56vh;\s*height:\s*56dvh;[^}]*min-height:\s*240px/.test(narrow), "phone stage has 56dvh height with a minimum");
  assert.ok(/\.panel \{[^}]*max-height:\s*88dvh;[^}]*overscroll-behavior:\s*contain/.test(narrow), "phone panel scrolls inside and keeps its height in dvh");
  const landscapeAt = style.indexOf("@media (orientation: landscape) and (max-width: 1000px) and (max-height: 500px)");
  assert.ok(landscapeAt > narrowAt, "landscape phone media query exists");
  const landscape = style.slice(landscapeAt, style.indexOf("</style>"));
  assert.ok(/body \{[^}]*height:\s*auto;[^}]*min-height:\s*100dvh;[^}]*overflow-y:\s*auto/.test(landscape), "landscape phone body scrolls");
  assert.ok(/#app \{[^}]*flex:\s*none/.test(landscape), "landscape phone app is not forced to viewport height");
  assert.ok(/#stage \{[^}]*flex:\s*none;[^}]*height:\s*58dvh;[^}]*min-height:\s*200px/.test(landscape), "landscape phone stage has a usable height");
});

test("Settings and Help overlays open, close and close buttons work in the mobile DOM", async () => {
  const p = createPage();
  const closes = p.document.querySelectorAll(".overlay .close");
  const closeSettings = closes.find((b) => b.getAttribute("data-close") === "settings");
  const closeHelp = closes.find((b) => b.getAttribute("data-close") === "help");
  assert.ok(closeSettings && closeHelp, "both overlays have close buttons");
  assert.equal(p.els.settings.hidden, true);
  assert.equal(p.els.help.hidden, true);
  p.els.setToggle.dispatch("click");
  assert.equal(p.els.settings.hidden, false);
  assert.equal(p.els.help.hidden, true);
  p.els.helpToggle.dispatch("click");
  assert.equal(p.els.help.hidden, false);
  assert.equal(p.els.settings.hidden, true);
  closeHelp.dispatch("click");
  assert.equal(p.els.help.hidden, true);
  p.els.setToggle.dispatch("click");
  assert.equal(p.els.settings.hidden, false);
  closeSettings.dispatch("click");
  assert.equal(p.els.settings.hidden, true);
  // Esc closes either overlay too.
  p.els.helpToggle.dispatch("click");
  p.document.dispatch("keydown", { key: "Escape", target: p.els.body ?? p.document.body });
  assert.equal(p.els.help.hidden, true);
});

const settingsHtml = /<div id="settings"[\s\S]*?<\/div>\s*<\/div>/.exec(PAGE_HTML);
test("Settings has a Sign out button at the bottom and help explains it", () => {
  assert.ok(settingsHtml, "settings panel exists");
  const idPos = settingsHtml[0].indexOf('id="signOut"');
  assert.ok(idPos > settingsHtml[0].indexOf('id="sTouch"'), "Sign out is below the last setting");
  assert.ok(settingsHtml[0].includes(">Sign out</button>"), "Sign out button label is clear");
  assert.ok(PAGE_HTML.includes("<b>Sign out</b> (bottom of Settings): ends this trusted device, so the site shows the login gate again."), "help has a Sign out line");
});

test("Sign out posts {} to /api/logout with JSON and reloads; a failed request shows a note and keeps the page", async () => {
  const p = createPage();
  p.els.setToggle.dispatch("click");
  assert.equal(p.els.settings.hidden, false);
  p.els.signOut.dispatch("click");
  assert.equal(p.els.signOut.disabled, true, "button is disabled while the request is in flight");
  await p.flush();
  assert.equal(p.state.fetchCalls.length, 1);
  const call = p.state.fetchCalls[0];
  assert.equal(call.url, "/api/logout", "same-origin relative URL");
  assert.equal(call.method, "POST");
  assert.equal(call.headers["Content-Type"], "application/json");
  assert.equal(call.body, "{}");
  assert.equal(call.credentials, "same-origin");
  assert.equal(p.state.reloads, 1, "page reloads after the request");
  p.els.signOut.dispatch("click");
  await p.flush();
  assert.equal(p.state.fetchCalls.length, 1, "a second click while disabled sends no second request");

  const q = createPage({ fetch: () => Promise.reject(new Error("offline")) });
  q.els.signOut.dispatch("click");
  await q.flush();
  assert.equal(q.state.reloads, 0, "no reload when the request fails");
  assert.equal(q.els.signOut.disabled, false, "button works again after a failure");
  assert.match(q.els.signOutNote.textContent, /Could not sign out/);
  q.els.signOut.dispatch("click");
  await q.flush();
  assert.equal(q.state.fetchCalls.length, 2, "retry sends the request again");
});

test("arrow keys send the required content scroll directions; Shift+Arrow and Type box keep caret behaviour", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  ctl._clear();

  const expectSwipe = async (key, x1, y1, x2, y2) => {
    ctl._clear();
    p.key(key);
    const msgs = ctl._sentJson();
    const sw = msgs.find((m) => m.t === "swipe");
    assert.ok(sw, key + " sends a swipe");
    assert.deepEqual([sw.x1, sw.y1, sw.x2, sw.y2, sw.ms], [x1, y1, x2, y2, 160]);
  };
  await expectSwipe("ArrowUp", 0.5, 0.72, 0.5, 0.28);
  await expectSwipe("ArrowDown", 0.5, 0.28, 0.5, 0.72);
  await expectSwipe("ArrowLeft", 0.75, 0.5, 0.25, 0.5);
  await expectSwipe("ArrowRight", 0.25, 0.5, 0.75, 0.5);

  // Shift+Arrow moves the phone's caret instead of scrolling.
  ctl._clear();
  p.key("ArrowUp", { shiftKey: true });
  assert.deepEqual(ctl._sentJson().filter((m) => m.t === "swipe"), []);
  assert.ok(ctl._sentJson().some((m) => m.t === "key" && m.k === "arrow_up"));

  // Arrow keys typed in the Type box move the phone's caret.
  ctl._clear();
  p.typeKey("ArrowLeft");
  assert.ok(ctl._sentJson().some((m) => m.t === "key" && m.k === "arrow_left"));
  assert.deepEqual(ctl._sentJson().filter((m) => m.t === "swipe"), []);
});

test("Type box: IME composition Enter does not send; Enter sends {t:send,id,s}; empty Enter sends key enter", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  ctl._clear();
  p.els.text.value = "hello";
  p.typeKey("Enter", { isComposing: true });
  await p.flush();
  assert.equal(ctl._sentJson().length, 0, "composing Enter is ignored");
  assert.equal(p.els.text.value, "hello");

  p.typeKey("Enter", { keyCode: 229 });
  await p.flush();
  assert.equal(ctl._sentJson().length, 0, "keyCode 229 is ignored");

  p.typeKey("Enter");
  await p.flush();
  const sent = ctl._sentJson();
  assert.equal(sent.length, 1, "one message owns typing + sending");
  assert.deepEqual(sent[0], { t: "send", id: 1, s: "hello" });
  assert.equal(p.els.text.value, "");
  assert.equal(p.els.typeNote.textContent, "Sending...");

  // Finish the first send so the box is free again.
  p.phoneWifi({ t: "send", id: 1, ok: true, how: "button", err: "" });
  await p.flush();

  // Empty box Enter still sends a plain Enter.
  ctl._clear();
  p.els.text.value = "";
  p.typeKey("Enter");
  await p.flush();
  assert.deepEqual(ctl._sentJson(), [{ t: "key", k: "enter" }]);

  // Send button on empty box says so and sends nothing.
  ctl._clear();
  p.els.send.dispatch("click");
  await p.flush();
  assert.equal(ctl._sentJson().length, 0);
  assert.match(p.els.typeNote.textContent, /Type a message first/);
});

test("wheel scroll direction matches scroll intent and ignores ctrl+wheel pinch", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  ctl._clear();

  // deltaY > 0 = scroll down = content moves up = finger drags up (y decreases).
  await p.wheel({ deltaY: 200 });
  let msgs = ctl._sentJson();
  assert.deepEqual(msgs[0], { t: "down", x: 0.5, y: 0.5 });
  await p.tick(16);
  msgs = ctl._sentJson();
  const mv = msgs.find((m) => m.t === "move");
  assert.ok(mv, "move sent on animation frame");
  assert.ok(Math.abs(mv.y - 0.4) < 1e-6);
  assert.equal(mv.x, 0.5);
  await p.tick(300);
  msgs = ctl._sentJson();
  const up = msgs[msgs.length - 1];
  assert.equal(up.t, "up");
  assert.ok(Math.abs(up.y - 0.4) < 1e-6);

  // Horizontal: deltaX > 0 = scroll right = content moves left = finger drags left (x decreases).
  ctl._clear();
  await p.wheel({ deltaX: 90, deltaY: 0 });
  await p.tick(16);
  msgs = ctl._sentJson();
  const hmv = msgs.find((m) => m.t === "move");
  assert.ok(hmv);
  assert.ok(Math.abs(hmv.x - 0.4) < 1e-6, "x " + hmv.x);
  await p.tick(300);

  // Ctrl+wheel (pinch) is ignored and not prevented.
  ctl._clear();
  const ev = await p.wheel({ ctrlKey: true, deltaY: 100 });
  await p.tick(32);
  assert.equal(ctl._sentJson().length, 0);
  assert.equal(ev.defaultPrevented, false);
});

test("two-finger touch drag on a touchscreen sends down/move/up and ignores the leftover finger", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  ctl._clear();

  // First finger starts a normal single touch.
  await p.pointerDown({ pointerId: 11, pointerType: "touch", clientX: 450, clientY: 1000 });
  // Second finger cancels single state and starts the two-finger drag at the midpoint (450,1100 -> y 0.55).
  await p.pointerDown({ pointerId: 12, pointerType: "touch", clientX: 450, clientY: 1200 });
  let msgs = ctl._sentJson();
  assert.deepEqual(msgs, [{ t: "down", x: 0.5, y: 0.55 }]);

  // Move both fingers down by 150 px (midpoint 1100 -> 1250): content follows the fingers (y increases).
  await p.pointerMove({ pointerId: 11, pointerType: "touch", clientX: 450, clientY: 1150 });
  await p.pointerMove({ pointerId: 12, pointerType: "touch", clientX: 450, clientY: 1350 });
  await p.tick(16);
  msgs = ctl._sentJson();
  const mv = msgs.find((m) => m.t === "move");
  assert.ok(mv);
  assert.ok(Math.abs(mv.y - 0.625) < 1e-6, "midpoint delta y=" + mv.y);

  // Lifting one finger ends the drag; the other finger's moves/up are ignored.
  ctl._clear();
  await p.pointerUp({ pointerId: 11, pointerType: "touch", clientX: 450, clientY: 1150 });
  msgs = ctl._sentJson();
  assert.equal(msgs[msgs.length - 1].t, "up");
  assert.ok(Math.abs(msgs[msgs.length - 1].y - 0.625) < 1e-6);
  ctl._clear();
  await p.pointerMove({ pointerId: 12, pointerType: "touch", clientX: 450, clientY: 1400 });
  await p.pointerUp({ pointerId: 12, pointerType: "touch", clientX: 450, clientY: 1400 });
  await p.tick(700); // no delayed tap/long press from the first finger
  assert.deepEqual(ctl._sentJson(), []);
});

test("trackpad mode shows a notice for picture input instead of silently ignoring it", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  p.phoneWifi({ t: "tp", on: true });
  await p.flush();
  assert.equal(p.els.tpNotice.hidden, true);
  ctl._clear();
  await p.pointerDown();
  assert.equal(p.els.tpNotice.hidden, false);
  assert.match(PAGE_HTML, /id="tpNotice"[^>]*>[^<]*touch the phone's own screen/i);
  assert.equal(ctl._sentJson().filter((m) => m.t === "tap" || m.t === "down").length, 0);
  // Notice hides again after a moment; wheel also shows it.
  await p.tick(2800);
  assert.equal(p.els.tpNotice.hidden, true);
  await p.wheel({ deltaY: 100 });
  assert.equal(p.els.tpNotice.hidden, false);
  p.phoneWifi({ t: "tp", on: false });
  await p.flush();
  assert.equal(p.els.tpNotice.hidden, true);
});

test("malformed JSON and prototype-ish send ids are rejected safely", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  p.els.text.value = "draft";
  for (const bad of ["null", "[]", "\"str\"", "123", "{}", JSON.stringify({ t: 5 }), JSON.stringify({ t: "send", id: "__proto__", ok: true }), JSON.stringify({ t: "send", id: "constructor", ok: true })]) {
    assert.doesNotThrow(() => ctl._message(bad));
  }
  await p.flush();
  assert.equal(p.els.text.value, "draft");
  assert.notEqual(p.els.text.value, undefined);
});

test("send replies: text_failed restores text; timeout keeps pending for late reply and restores text", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  p.els.text.value = "hello";
  p.els.send.dispatch("click");
  await p.flush();
  assert.deepEqual(ctl._sentJson().slice(-1)[0], { t: "send", id: 1, s: "hello" });
  assert.equal(p.els.text.value, "");

  // text_failed restores the page text.
  p.phoneWifi({ t: "send", id: 1, ok: false, how: "", err: "text_failed" });
  await p.flush();
  assert.equal(p.els.text.value, "hello");
  assert.match(p.els.typeNote.textContent, /did not reach the phone's text box/);

  // Busy also restores.
  p.els.send.dispatch("click");
  await p.flush();
  p.phoneWifi({ t: "send", id: 2, ok: false, how: "", err: "busy" });
  await p.flush();
  assert.equal(p.els.text.value, "hello");
  assert.match(p.els.typeNote.textContent, /still sending the last message/);

  // Timeout: 6 s on Wi-Fi; text restored, pending kept, late ok reply accepted by id.
  p.els.send.dispatch("click");
  await p.flush();
  assert.equal(p.els.text.value, "");
  await p.tick(5999);
  assert.equal(p.els.text.value, "");
  assert.equal(p.els.typeNote.textContent, "Sending...");
  await p.tick(1);
  assert.equal(p.els.text.value, "hello");
  assert.match(p.els.typeNote.textContent, /No reply from the phone yet/);
  assert.equal(p.els.status.textContent, "Send timed out");
  p.phoneWifi({ t: "send", id: "3", ok: true, how: "button", err: "" });
  await p.flush();
  assert.equal(p.els.typeNote.textContent, "Sent (Send button)");
  assert.equal(p.els.status.textContent, "Sent");

  // Other error texts are mapped per error (not the old generic no-button message).
  p.els.text.value = "x";
  p.els.typeNote.textContent = "";
  p.els.send.dispatch("click");
  await p.flush();
  p.phoneWifi({ t: "send", id: 4, ok: false, how: "", err: "no_button" });
  await p.flush();
  assert.match(p.els.typeNote.textContent, /no Send button was found/);
  assert.equal(p.els.text.value, "", "typed text stays on the phone for no_button");
  p.els.text.value = "y";
  p.els.send.dispatch("click");
  await p.flush();
  p.phoneWifi({ t: "send", id: 5, ok: false, how: "", err: "not_cleared" });
  await p.flush();
  assert.match(p.els.typeNote.textContent, /still has text/);
  assert.equal(p.els.text.value, "", "not_cleared does not restore the page text (text is in the phone field)");
});

test("disconnect resets session state, clipboard and restores pending send text", async () => {
  const p = createPage();
  const { ctl, blk } = await p.connectWifi();
  await p.flush();
  p.els.text.value = "pending msg";
  p.els.send.dispatch("click");
  await p.flush();
  assert.equal(p.els.text.value, "");
  p.phoneWifi({ t: "clip", ok: true, s: "clipboard text" });
  await p.flush();
  assert.equal(p.els.clipBox.value, "clipboard text");
  p.phoneWifi({ t: "info", w: 1000, h: 1000, control: false, paused: false });
  await p.flush();
  assert.match(p.els.status.textContent, /view only/);

  p.els.connect.dispatch("click"); // Disconnect
  await p.flush();
  assert.equal(p.els.text.value, "pending msg", "pending send text restored on teardown");
  assert.equal(p.els.clipBox.value, "");
  assert.equal(p.els.clipNote.textContent, "");
  assert.equal(p.els.typeNote.textContent, "");
  assert.equal(p.els.connect.textContent, "Connect");
  assert.equal(p.els.status.textContent, "Not connected");
  assert.equal(ctl.readyState, "closed");
  assert.equal(blk.readyState, "closed");
});

test("WebRTC disconnected watchdog fails and retries after ~6 s, and recovery clears it", async () => {
  const p = createPage();
  const { pc } = await p.connectWifi();
  await p.flush();
  const socketsBefore = p.state.sockets.length;

  p.els.video._rect = null;
  pc.connectionState = "disconnected";
  pc.onconnectionstatechange();
  await p.flush();
  assert.equal(p.els.status.textContent, "Connection unstable");
  // Recovers by itself: no retry.
  pc.connectionState = "connected";
  pc.onconnectionstatechange();
  await p.tick(6000);
  assert.equal(p.state.sockets.length, socketsBefore);

  // Stays disconnected: after 6 s the page fails over to a fresh connection.
  pc.connectionState = "disconnected";
  pc.onconnectionstatechange();
  await p.tick(5999);
  assert.equal(p.state.sockets.length, socketsBefore);
  await p.tick(1);
  assert.match(p.els.status.textContent, /Connection lost/);
  await p.tick(3000);
  assert.ok(p.state.sockets.length > socketsBefore, "retry started a new signaling socket");
});

test("BLE disconnect retries with a tracked timer until the limit, then fails loudly", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
  assert.equal(p.els.ble.textContent, "Disconnect");
  assert.equal(p.els.code.disabled, true);

  // While Bluetooth is connected, Connect and code-box Enter must not start Wi-Fi in parallel.
  p.els.code.value = "ABC123";
  p.els.code.dispatch("keydown", { key: "Enter" });
  p.els.connect.dispatch("click");
  await p.flush();
  assert.equal(p.state.sockets.length, 0, "no Wi-Fi signaling socket opened while BLE is on");
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");

  // Link drops; the next two reconnect attempts fail, the third succeeds (delays 1s, 1s, 2s).
  dev.gatt.connected = false;
  dev.gatt.failNext = 2;
  dev.emit("gattserverdisconnected");
  await p.flush();
  assert.match(p.els.status.textContent, /Reconnecting \(1\/10\)/);
  assert.equal(p.els.ble.textContent, "Disconnect", "still wanted while reconnecting");
  await p.tick(1000);
  assert.match(p.els.status.textContent, /Reconnecting \(2\/10\)/);
  await p.tick(1000);
  assert.match(p.els.status.textContent, /Reconnecting \(3\/10\)/);
  await p.tick(2000);
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
  assert.equal(dev.gatt.connectCalls, 4);

  // Now fail every retry: after 10 retries (backoff 1,1,2,2,4,4,6,6,6,6 s) it stops.
  dev.gatt.connected = false;
  dev.gatt.failNext = 20;
  dev.emit("gattserverdisconnected");
  await p.flush();
  const delays = [1000, 1000, 2000, 2000, 4000, 4000, 6000, 6000, 6000, 6000];
  for (let i = 0; i < delays.length; i++) {
    assert.match(p.els.status.textContent, new RegExp("Reconnecting \\(" + (i + 1) + "\\/10\\)"));
    await p.tick(delays[i]);
  }
  assert.match(p.els.status.textContent, /Bluetooth connection failed/);
  assert.equal(p.els.ble.textContent, "Bluetooth");
  assert.equal(p.els.code.disabled, false);
  assert.equal(p.clock.timers.size <= 1, true, "no leaked reconnect timer");
});

test("BLE reconnect wakes immediately on visibility/focus after sleep", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  // Drop, and make the first timed attempt fail if it runs; wake should succeed at once.
  dev.gatt.connected = false;
  dev.emit("gattserverdisconnected");
  await p.flush();
  assert.match(p.els.status.textContent, /Reconnecting \(1\/10\)/);
  const callsBefore = dev.gatt.connectCalls;
  p.document.hidden = false;
  p.document.dispatch("visibilitychange");
  await p.flush();
  await p.flush();
  assert.equal(dev.gatt.connectCalls, callsBefore + 1, "visibility change reconnects at once");
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
  // No stale reconnect timer is left behind.
  await p.tick(7000);
  assert.equal(dev.gatt.connectCalls, callsBefore + 1);
});

test("BLE long text is chunked into text_part/text_end before send; replies by id; write failure restores text", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");

  const longText = "Hello \"quote\" \\ backslash\nline two — ünïcode 😀 " + "abc def ghi jkl ".repeat(60);
  p.els.text.value = longText;
  p.els.send.dispatch("click");
  await p.flush();
  await p.flush();

  const bulkWrites = dev.bulk.parsed();
  assert.ok(bulkWrites.length > 2, "long text split into multiple chunks");
  assert.ok(dev.bulk.written.every((b) => b.byteLength <= 500), "each write fits a BLE write");
  const parts = bulkWrites.filter((m) => m.t === "text_part");
  const ends = bulkWrites.filter((m) => m.t === "text_end");
  assert.ok(parts.length >= 2);
  assert.equal(ends.length, 1);
  assert.equal(parts[0].typ, "send");
  assert.equal(parts[0].id, "1");
  assert.equal(parts[0].n, parts.length);
  for (let i = 0; i < parts.length; i++) {
    assert.equal(parts[i].i, i);
    assert.equal(parts[i].g, parts[0].g);
    assert.equal(parts[i].typ, "send");
  }
  assert.equal(parts.map((m) => m.s).join(""), longText);
  assert.equal(ends[0].g, parts[0].g);
  assert.equal(bulkWrites.some((m) => m.t === "send"), false, "no raw {t:send} before/after chunks");
  assert.equal(p.els.text.value, "");

  // Reply arrives with the same id (as a string from the reassembled envelope).
  p.phoneBle({ t: "send", id: "1", ok: true, how: "button", err: "" });
  await p.flush();
  assert.equal(p.els.typeNote.textContent, "Sent (Send button)");
  assert.equal(p.els.status.textContent, "Sent");

  // A failed write restores the text and surfaces the failure.
  dev.bulk.written.length = 0;
  dev.bulk.failNextWrites = 1;
  p.els.text.value = "second";
  p.els.send.dispatch("click");
  await p.flush();
  await p.flush();
  assert.match(p.els.typeNote.textContent, /Could not send/);
  assert.equal(p.els.text.value, "second");
  // The failed write triggers the reconnect loop; let it recover.
  await p.tick(1000);
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
});

test("BLE control write failure is surfaced, cancels local drag and resyncs", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  dev.ctl.written.length = 0;
  // Start a drag at the picture, then fail the next control write (key Back).
  await p.pointerDown();
  await p.pointerMove({ clientX: 480, clientY: 1040 });
  await p.flush();
  assert.ok(dev.ctl.parsed().some((m) => m.t === "down"));
  dev.ctl.failNextWrites = 1;
  p.key("Escape");
  await p.flush();
  assert.match(p.els.status.textContent, /Bluetooth control write failed/);
  // Local drag state was cancelled: releasing the pointer sends nothing more.
  const writesBefore = dev.ctl.written.length;
  await p.pointerUp({ clientX: 480, clientY: 1040 });
  await p.flush();
  assert.equal(dev.ctl.written.length, writesBefore);
  await p.tick(1000);
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
});

test("BLE long phone replies are reassembled from reply_part/reply_end envelopes", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  const text = "clipboard line 😀 ".repeat(120);
  const full = JSON.stringify({ t: "clip", ok: true, s: text });
  const a = full.slice(0, 200), b = full.slice(200, 401), c = full.slice(401);
  const env = (i, n, s) => ({ t: "reply_part", g: 7, i, n, s });
  // Out of order and duplicate parts are accepted/ignored safely; nothing shows until reply_end.
  dev.info.notify(env(2, 3, c));
  dev.info.notify(env(0, 3, a));
  dev.info.notify(env(0, 3, a));
  dev.info.notify(env(1, 3, b));
  await p.flush();
  assert.equal(p.els.clipBox.value, "");
  dev.info.notify({ t: "reply_part", g: 7, i: 9, n: 3, s: "bad" });
  dev.info.notify({ t: "reply_end", g: 7 });
  await p.flush();
  assert.equal(p.els.clipBox.value, text);
  assert.match(p.els.clipNote.textContent, /Updated from the phone/);

  // A gap means the reply is dropped, not half-applied.
  const clipBefore = p.els.clipBox.value;
  dev.info.notify({ t: "reply_part", g: 8, i: 0, n: 2, s: JSON.stringify({ t: "clip", ok: true, s: "broken" }).slice(0, 10) });
  dev.info.notify({ t: "reply_end", g: 8 });
  await p.flush();
  assert.equal(p.els.clipBox.value, clipBefore);

  // Very large replies still parse when complete.
  const big = JSON.stringify({ t: "clip", ok: true, s: "x".repeat(5000) });
  const partSize = 333, n = Math.ceil(big.length / partSize);
  for (let i = 0; i < n; i++) dev.info.notify(env(i, n, big.slice(i * partSize, (i + 1) * partSize)));
  dev.info.notify({ t: "reply_end", g: 7 });
  await p.flush();
  assert.equal(p.els.clipBox.value, "x".repeat(5000));
});

test("BLE refuses MTU below 96 with a clear message (full info, minimal info, or later marker)", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 23 },
  });
  const dev = await p.connectBle();
  await p.flush();
  assert.match(p.els.status.textContent, /packet size is too small/);
  assert.match(p.els.msg.textContent, /packet size is too small/);
  assert.equal(p.els.ble.textContent, "Bluetooth");
  assert.equal(dev.gatt.connected, false);
  await p.tick(20000);
  assert.match(p.els.status.textContent, /packet size is too small/, "no reconnect loop for a refused MTU");

  // Minimal {"t":"info","m":23} marker from the phone is refused too.
  const p2 = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p2.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 23, minimalInfo: true },
  });
  const dev2 = await p2.connectBle();
  await p2.flush();
  assert.match(p2.els.status.textContent, /packet size is too small/);
  assert.equal(dev2.gatt.connected, false);

  // A connected link that later reports a tiny MTU is refused too.
  const p3 = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p3.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  await p3.connectBle();
  await p3.flush();
  p3.phoneBle({ t: "info", m: 23 });
  await p3.flush();
  assert.match(p3.els.status.textContent, /packet size is too small/);
  assert.equal(p3.els.ble.textContent, "Bluetooth");
});

test("BLE at MTU 96 sizes control long writes and text chunks from mtu-3", async () => {
  const relay = { urls: "turn:relay.example.com:3478", u: "alice", p: "secret" };
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 96 },
    storage: { mp_relay: JSON.stringify(relay) },
  });
  const dev = await p.connectBle();
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");
  dev.ctl.calls.length = 0;
  dev.ctl.written.length = 0;
  // Changing a setting sends cfg with the saved relay: larger than mtu-3 (93), so writeValue.
  p.els.sQ.value = "60";
  p.els.sQ.dispatch("change");
  await p.flush();
  const cfgCall = dev.ctl.calls.find((c) => { try { return JSON.parse(new TextDecoder().decode(c.bytes)).t === "cfg"; } catch (e) { return false; } });
  assert.ok(cfgCall, "cfg was sent");
  assert.equal(cfgCall.type, "value", "oversized control JSON uses writeValue long write");
  assert.ok(cfgCall.bytes.byteLength > 93);
  const cfg = JSON.parse(new TextDecoder().decode(cfgCall.bytes));
  assert.deepEqual(cfg.relay, relay);

  // Long text chunks each fit mtu-3 (93 bytes) and use the BULK queue.
  dev.bulk.calls.length = 0;
  dev.bulk.written.length = 0;
  const longText = "abcdefghij".repeat(40);
  p.els.text.value = longText;
  p.els.send.dispatch("click");
  await p.flush();
  await p.flush();
  const writes = dev.bulk.parsed();
  const parts = writes.filter((m) => m.t === "text_part");
  assert.ok(parts.length >= 2, "text was chunked");
  assert.ok(dev.bulk.written.every((b) => b.byteLength <= 93), "every chunk fits mtu-3");
  assert.equal(parts.map((m) => m.s).join(""), longText);
  assert.equal(writes.some((m) => m.t === "send"), false, "no raw send before chunks");
});

test("BLE clipboard send waits for clip_ok, aborts on write error, and times out cleanly", async () => {
  const clipText = "clipboard line 😀 ".repeat(80);
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
    clipboard: { readText: () => Promise.resolve(clipText) },
  });
  const dev = await p.connectBle();
  await p.flush();
  dev.bulk.calls.length = 0;
  dev.bulk.written.length = 0;
  p.els.clipTo.dispatch("click");
  await p.flush();
  await p.flush();
  const msgs = dev.bulk.parsed();
  assert.ok(msgs.some((m) => m.t === "text_part" && m.typ === "clip"));
  assert.equal(msgs.some((m) => m.t === "clip"), false, "long clipboard is chunked");
  assert.match(p.els.status.textContent, /Waiting for the phone/);
  assert.doesNotMatch(p.els.status.textContent, /Copied to the phone clipboard/);
  p.phoneBle({ t: "clip_ok", ok: true });
  await p.flush();
  assert.equal(p.els.status.textContent, "Copied to the phone clipboard");
  assert.equal(p.els.clipNote.textContent, "Sent to the phone clipboard");

  // A failed write aborts and never waits for clip_ok.
  dev.bulk.failNextWrites = 1;
  p.els.clipTo.dispatch("click");
  await p.flush();
  await p.flush();
  assert.match(p.els.status.textContent, /Could not send the clipboard/);
  assert.doesNotMatch(p.els.status.textContent, /Waiting for the phone/);
  await p.tick(1000);
  await p.flush();
  assert.equal(p.els.status.textContent, "Connected over Bluetooth");

  // No clip_ok reply: timeout reports failure.
  p.els.clipTo.dispatch("click");
  await p.flush();
  await p.flush();
  assert.match(p.els.status.textContent, /Waiting for the phone/);
  await p.tick(5000);
  assert.match(p.els.status.textContent, /No reply from the phone/);
});

test("BLE file upload stops at the first failed write and sends no file_end", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  dev.bulk.calls.length = 0;
  dev.bulk.written.length = 0;
  const file = makeFile("big.bin", new Uint8Array(600).fill(65));
  // File header write succeeds; the first chunk write fails.
  const origWrite = dev.bulk.writeValue.bind(dev.bulk);
  let writeNo = 0;
  dev.bulk.writeValue = function (data) {
    writeNo++;
    if (writeNo === 2) {
      const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
      dev.bulk.written.push(bytes);
      dev.bulk.calls.push({ type: "value", bytes });
      return Promise.reject(new Error("write failed"));
    }
    return origWrite(data);
  };
  p.els.filePick.files = [file];
  p.els.filePick.dispatch("change");
  await p.flush();
  await p.flush();
  await p.flush();
  const msgs = dev.bulk.parsed();
  assert.ok(msgs.some((m) => m.t === "file"));
  assert.ok(msgs.some((m) => m.t === "file_chunk"));
  assert.equal(msgs.some((m) => m.t === "file_end"), false, "no file_end after a failed chunk write");
  assert.match(p.els.status.textContent, /File failed/);
});

test("BLE without BULK routes file writes through the CTL queue", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247, noBulk: true },
  });
  const dev = await p.connectBle();
  await p.flush();
  dev.ctl.calls.length = 0;
  dev.ctl.written.length = 0;
  const file = makeFile("small.txt", new Uint8Array(200).fill(66));
  p.els.filePick.files = [file];
  p.els.filePick.dispatch("change");
  await p.flush();
  await p.flush();
  await p.flush();
  const msgs = dev.ctl.parsed();
  assert.ok(msgs.some((m) => m.t === "file"));
  assert.ok(msgs.some((m) => m.t === "file_chunk"));
  assert.ok(msgs.some((m) => m.t === "file_end"));
});

test("drag cleanup sends move+up at the latest point on mode switch, blur, lost capture and disconnect", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  const startDrag = async () => {
    ctl._clear();
    await p.pointerDown({ clientX: 450, clientY: 1000 });
    await p.pointerMove({ clientX: 500, clientY: 1100 });
    await p.tick(16);
    assert.ok(ctl._sentJson().some((m) => m.t === "down"));
    assert.ok(ctl._sentJson().some((m) => m.t === "move"));
  };
  const expectEnd = (msgs) => {
    const last = msgs.slice(-2);
    assert.deepEqual(last[0], { t: "move", x: 0.5556, y: 0.55 });
    assert.deepEqual(last[1], { t: "up", x: 0.5556, y: 0.55 });
  };
  await startDrag();
  p.phoneWifi({ t: "tp_ok" });
  await p.flush();
  expectEnd(ctl._sentJson());
  p.phoneWifi({ t: "tp", on: false });
  await p.flush();

  await startDrag();
  p.window.dispatch("blur");
  await p.flush();
  expectEnd(ctl._sentJson());

  await startDrag();
  p.els.screen.dispatch("lostpointercapture", { pointerId: 1, pointerType: "mouse" });
  await p.flush();
  expectEnd(ctl._sentJson());

  await startDrag();
  p.els.connect.dispatch("click");
  await p.flush();
  expectEnd(ctl._sentJson());
});

test("BLE taps before the first frame use info.w/h, not the default 300x150 canvas", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p.connectBle();
  await p.flush();
  dev.ctl.calls.length = 0;
  dev.ctl.written.length = 0;
  await p.pointerDown({ clientX: 450, clientY: 500 });
  await p.pointerUp({ clientX: 450, clientY: 500 });
  await p.flush();
  const tap = dev.ctl.parsed().find((m) => m.t === "tap");
  assert.ok(tap);
  assert.ok(Math.abs(tap.x - 0.5) < 1e-3, "x " + tap.x);
  assert.ok(Math.abs(tap.y - 0.25) < 1e-3, "y " + tap.y);
});

test("Trackpad button toggles off when trackpad mode is on", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  ctl._clear();
  p.els.modePad.dispatch("click");
  await p.flush();
  assert.deepEqual(ctl._sentJson().filter((m) => m.t === "tp_open" || m.t === "tp_close"), [{ t: "tp_open" }]);
  p.phoneWifi({ t: "tp_ok" });
  await p.flush();
  ctl._clear();
  p.els.modePad.dispatch("click");
  await p.flush();
  assert.deepEqual(ctl._sentJson().filter((m) => m.t === "tp_open" || m.t === "tp_close"), [{ t: "tp_close" }]);
  assert.match(p.els.status.textContent, /Turning off Trackpad/);
});

test("settings default to Wi-Fi before the first connection and save under mp_cfg_wifi", async () => {
  const p = createPage();
  assert.equal(p.els.setMode.textContent, "Wi-Fi");
  p.els.sQ.value = "60";
  p.els.sQ.dispatch("change");
  await p.flush();
  const wifi = JSON.parse(p.localStorage.getItem("mp_cfg_wifi"));
  assert.equal(wifi.q, 60);
  assert.equal(p.localStorage.getItem("mp_cfg_ble"), null);
});

test("old app without proto:2 gets legacy text + key send; new app gets {t:send}", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  p.phoneWifi({ t: "info", w: 900, h: 2000, rot: 0, on: true, control: true, paused: false, tp: false, mtu: 0 });
  await p.flush();
  ctl._clear();
  p.els.text.value = "legacy hello";
  p.typeKey("Enter");
  await p.flush();
  assert.deepEqual(ctl._sentJson(), [{ t: "text", s: "legacy hello" }, { t: "key", k: "send" }]);
  assert.equal(p.els.text.value, "");
  assert.match(p.els.typeNote.textContent, /older phone app/);
  await p.tick(6000);
  assert.match(p.els.typeNote.textContent, /older phone app/, "no send timeout for legacy path");
});

test("EXPIRE stops without retry; retry budget resets only after 30 s stable", async () => {
  const p = createPage();
  const { ws } = await p.connectWifi();
  await p.flush();
  const before = p.state.sockets.length;
  ws.onmessage({ data: JSON.stringify({ type: "EXPIRE" }) });
  await p.flush();
  assert.match(p.els.status.textContent, /Phone not found/);
  assert.equal(p.els.connect.textContent, "Connect");
  await p.tick(10000);
  assert.equal(p.state.sockets.length, before, "no auto-retry after EXPIRE");

  // Flapping connections before 30 s must not reset the retry budget forever.
  const p2 = createPage();
  let conn = await p2.connectWifi();
  for (let i = 0; i < 21; i++) {
    conn.pc.connectionState = "failed";
    conn.pc.onconnectionstatechange();
    await p2.flush();
    if (i < 20) {
      await p2.tick(3000);
      const ws2 = p2.state.sockets[p2.state.sockets.length - 1];
      ws2.readyState = 1;
      ws2.onmessage({ data: JSON.stringify({ type: "OPEN" }) });
      await p2.flush();
      const pc2 = p2.state.pcs[p2.state.pcs.length - 1];
      pc2.connectionState = "connected";
      pc2.onconnectionstatechange();
      await p2.flush();
      pc2.channels.ctl._open();
      pc2.channels.blk._open();
      await p2.flush();
      conn = { ws: ws2, pc: pc2, ctl: pc2.channels.ctl, blk: pc2.channels.blk };
    }
  }
  assert.equal(p2.els.connect.textContent, "Connect");
  assert.doesNotMatch(p2.els.status.textContent, /Retrying/);
});

test("page asks for info on ctl open and BLE connect", async () => {
  const p = createPage();
  const { ctl } = await p.connectWifi();
  await p.flush();
  assert.ok(ctl._sentJson().some((m) => m.t === "info_get"));
  const p2 = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p2.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  const dev = await p2.connectBle();
  await p2.flush();
  assert.ok(dev.ctl.parsed().some((m) => m.t === "info_get"));
});

test("custom relay reaches the phone in OFFER and cfg; default has no dead TURN", async () => {
  const relay = { urls: "turn:relay.example.com:3478", u: "alice", p: "secret" };
  const p = createPage({ storage: { mp_relay: JSON.stringify(relay) } });
  const { ws, ctl } = await p.connectWifi();
  await p.flush();
  const offer = ws.sent.map((s) => JSON.parse(s)).find((m) => m.type === "OFFER");
  assert.ok(offer);
  assert.deepEqual(offer.payload.relay, relay);
  assert.equal(offer.payload.replace, false);
  const cfg = ctl._sentJson().find((m) => m.t === "cfg");
  assert.ok(cfg);
  assert.deepEqual(cfg.relay, relay);

  // Without a saved relay the page sends an empty relay object (phones clear old relay settings).
  const p2 = createPage();
  const w2 = await p2.connectWifi();
  await p2.flush();
  const offer2 = w2.ws.sent.map((s) => JSON.parse(s)).find((m) => m.type === "OFFER");
  assert.deepEqual(offer2.payload.relay, { urls: "", u: "", p: "" });
  const cfg2 = w2.ctl._sentJson().find((m) => m.t === "cfg");
  assert.deepEqual(cfg2.relay, { urls: "", u: "", p: "" });
});

test("two viewers: busy/replaced LEAVE stops auto-retry and manual Connect asks to replace", async () => {
  const p = createPage();
  const { ws, pc } = await p.connectWifi();
  await p.flush();
  const socketsBefore = p.state.sockets.length;

  // Another viewer already connected: busy LEAVE must stop retry and not reconnect on its own.
  ws.onmessage({ data: JSON.stringify({ type: "LEAVE", src: "mirrorpro-abc123", payload: { reason: "busy" } }) });
  await p.flush();
  assert.match(p.els.status.textContent, /Another device is already connected/);
  assert.match(p.els.msg.textContent, /Press Connect to take over/);
  assert.equal(p.els.connect.textContent, "Connect");
  await p.tick(5000);
  assert.equal(p.state.sockets.length, socketsBefore, "no auto-retry after LEAVE");
  assert.equal(pc.closed, true);

  // The user presses Connect again: this explicit offer carries replace:true.
  p.els.connect.dispatch("click");
  await p.flush();
  const ws2 = p.state.sockets[p.state.sockets.length - 1];
  ws2.readyState = 1;
  ws2.onmessage({ data: JSON.stringify({ type: "OPEN" }) });
  await p.flush();
  const offer = ws2.sent.map((s) => JSON.parse(s)).find((m) => m.type === "OFFER");
  assert.ok(offer);
  assert.equal(offer.payload.replace, true);

  // A connected page that gets replaced stops retrying too.
  const p2 = createPage();
  const w = await p2.connectWifi();
  await p2.flush();
  const n2 = p2.state.sockets.length;
  w.ws.onmessage({ data: JSON.stringify({ type: "LEAVE", src: "mirrorpro-abc123", payload: { reason: "replaced" } }) });
  await p2.flush();
  assert.match(p2.els.status.textContent, /Another device took over/);
  await p2.tick(4000);
  assert.equal(p2.state.sockets.length, n2);
});

test("BLE clipboard refresh times out cleanly instead of staying on Reading", async () => {
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
  });
  await p.connectBle();
  await p.flush();
  p.els.clipRefresh.dispatch("click");
  assert.match(p.els.clipNote.textContent, /Reading/);
  await p.tick(4000);
  assert.match(p.els.clipNote.textContent, /No reply from the phone/);
});

test("BLE frame decode queue is invalidated on link stop (stale decode is not drawn)", async () => {
  const bitmaps = [];
  const p = createPage({
    bluetooth: {
      requestDevice: () => Promise.resolve(p.pickBleDevice()),
      getAvailability: () => Promise.resolve(true),
    },
    ble: { mtu: 247 },
    createImageBitmap: () => new Promise((resolve) => bitmaps.push(resolve)),
  });
  const dev = await p.connectBle();
  await p.flush();
  // Send one complete one-chunk frame through the FRAME characteristic.
  const frame = new Uint8Array(6 + 4);
  frame[0] = 1; frame[1] = 0; // frame id 1
  frame[2] = 0; frame[3] = 0; // chunk 0
  frame[4] = 1; frame[5] = 0; // count 1
  frame.set([1, 2, 3, 4], 6);
  dev.frame.notifyBytes(frame);
  await p.flush();
  assert.equal(bitmaps.length, 1, "decode started");
  // Disconnect before the decode finishes.
  p.els.ble.dispatch("click");
  await p.flush();
  bitmaps[0]({ width: 12, height: 20, close() {} });
  await p.flush();
  assert.equal(p.els.canvas.width, 0, "stale decode must not draw after stop");
  assert.equal(p.els.canvas.hidden, true);
});

test("file transfer reports success only after file_done with matching id and ok", async () => {
  const p = createPage();
  const { blk, ctl } = await p.connectWifi();
  await p.flush();
  blk._clear();
  const file = makeFile("note.txt", new Uint8Array(20000).fill(65));
  p.els.filePick.files = [file];
  p.els.filePick.dispatch("change");
  await p.flush();
  await p.flush();
  let msgs = blk._sentJson();
  assert.equal(msgs[0].t, "file");
  assert.ok(msgs.some((m) => m.t === "file_chunk"));
  assert.equal(msgs[msgs.length - 1].t, "file_end");
  assert.match(p.els.status.textContent, /Waiting for the phone to save/);
  assert.doesNotMatch(p.els.status.textContent, /File sent/);
  const id = msgs[0].id;

  // Wrong id is ignored.
  p.phoneWifi({ t: "file_done", id: "nope", ok: true, name: "note.txt" });
  await p.flush();
  assert.match(p.els.status.textContent, /Waiting for the phone/);

  // Matching ok confirms saved.
  p.phoneWifi({ t: "file_done", id, ok: true, name: "note.txt", err: "" });
  await p.flush();
  assert.match(p.els.status.textContent, /Saved to the phone's Downloads: note\.txt/);

  // A transfer interrupted by link loss fails loudly.
  const file2 = makeFile("big.bin", new Uint8Array(50000).fill(66));
  p.els.filePick.files = [file2];
  p.els.filePick.dispatch("change");
  p.els.connect.dispatch("click"); // disconnect immediately, closing data channels
  await p.flush();
  await p.flush();
  assert.match(p.els.status.textContent, /File failed/);
});

test("QR camera stops on pagehide and qrVideo.srcObject is cleared", async () => {
  const track = { stopped: 0, stop() { this.stopped++; } };
  const stream = { getTracks: () => [track] };
  const p = createPage({
    mediaDevices: { getUserMedia: () => Promise.resolve(stream) },
  });
  p.els.scanQr.dispatch("click");
  await p.flush();
  assert.equal(p.els.qrVideo.srcObject, stream);
  assert.equal(p.els.qrBox.hidden, false);
  p.window.dispatch("pagehide");
  await p.flush();
  assert.equal(track.stopped, 1);
  assert.equal(p.els.qrVideo.srcObject, null);
  assert.equal(p.els.qrBox.hidden, true);
});

test("clipboard copy fallback never overwrites the Type box", async () => {
  const p = createPage({ execCommandResult: false });
  const { ctl } = await p.connectWifi();
  await p.flush();
  p.phoneWifi({ t: "clip", ok: true, s: "line1\nline2" });
  await p.flush();
  p.els.text.value = "my draft";
  p.els.clipCopy.dispatch("click");
  await p.flush();
  assert.equal(p.els.text.value, "my draft");
  assert.match(p.els.clipNote.textContent, /Phone clipboard box/);
  // No leftover temp textarea in the body.
  assert.equal(p.document.body.children.length, 0);
  assert.ok(ctl);
});

test("relay Save handles blocked localStorage with an error note", () => {
  const p = createPage({ storageBlocked: true });
  p.els.rUrls.value = "turn:example.com:443";
  assert.doesNotThrow(() => p.els.rSave.dispatch("click"));
  assert.equal(p.state.reloads, 0);
  assert.match(p.els.rNote.textContent, /Could not save/);
});

test("recorder stop race: button is disabled while stopping and old onstop does not corrupt a new recording", async () => {
  class FakeMR {
    static isTypeSupported() { return true; }
    constructor(stream, opts) {
      this.mimeType = opts.mimeType || "video/webm";
      this.state = "inactive";
    }
    start() { this.state = "recording"; }
    stop() { this.state = "inactive"; FakeMR.last = this; }
    finish() { if (this.onstop) this.onstop(); }
  }
  const p = createPage({ MediaRecorder: FakeMR });
  await p.connectWifi();
  p.els.video.srcObject = {};
  await p.flush();
  p.els.rec.dispatch("click");
  await p.flush();
  const first = FakeMR.last;
  // Actually last is set only on stop; grab the active one via button text.
  assert.equal(p.els.rec.textContent, "Stop rec");
  // Stop: button disabled until onstop runs. Find recorder instance through stop.
  p.els.rec.dispatch("click");
  const rec1 = FakeMR.last;
  assert.ok(rec1);
  assert.equal(p.els.rec.disabled, true);
  assert.equal(p.els.rec.textContent, "Stopping...");
  // Clicking Rec while stopping does not start another recording.
  p.els.rec.dispatch("click");
  assert.equal(p.els.rec.textContent, "Stopping...");
  // Old recorder finishes: button resets and a new recording can start.
  rec1.finish();
  await p.flush();
  assert.equal(p.els.rec.disabled, false);
  assert.equal(p.els.rec.textContent, "Rec");
  p.els.rec.dispatch("click");
  await p.flush();
  assert.equal(p.els.rec.textContent, "Stop rec");
  // A late duplicate onstop from the old recorder must not reset the new one.
  rec1.finish();
  await p.flush();
  assert.equal(p.els.rec.textContent, "Stop rec");
  assert.equal(first, undefined);
});

test("audio sources and AudioContext are stopped on teardown", async () => {
  const sources = [];
  class FakeAudioCtx {
    constructor() { this.state = "running"; this.currentTime = 0; this.destination = {}; this.closed = false; }
    createBuffer(ch, n, rate) { return { duration: n / rate, getChannelData: () => new Float32Array(n) }; }
    createBufferSource() {
      const s = { buffer: null, connect() {}, disconnect() {}, start() { s.started = true; }, stop() { s.stopped = true; } };
      sources.push(s);
      return s;
    }
    resume() { return Promise.resolve(); }
    suspend() { this.state = "suspended"; return Promise.resolve(); }
    close() { this.closed = true; this.state = "closed"; return Promise.resolve(); }
  }
  const p = createPage({ storage: { mp_audio: "1" }, AudioContext: FakeAudioCtx });
  const { ctl } = await p.connectWifi();
  await p.flush();
  // Send one PCM16 frame on ctl (byte 0 = 1, then two samples).
  ctl._message(p.ctxArrayBuffer(new Uint8Array([1, 0, 0, 0, 0])));
  await p.flush();
  assert.equal(sources.length, 1);
  assert.equal(sources[0].started, true);
  p.els.connect.dispatch("click");
  await p.flush();
  assert.equal(sources[0].stopped, true, "audio source stopped on teardown");
});
