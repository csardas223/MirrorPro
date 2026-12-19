// Minimal fake DOM + browser environment to load web/index.html and test its real
// inline script in Node (no external dependencies). Timers are virtual so reconnect
// loops, send timeouts and watchdogs can be tested deterministically.
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const PAGE_PATH = path.resolve(__dirname, "..", "index.html");
export const PAGE_HTML = fs.readFileSync(PAGE_PATH, "utf8");

export function makeClock() {
  let now = 0;
  let nextId = 1;
  const timers = new Map();
  function setTimeoutFn(fn, ms = 0, ...args) {
    const id = nextId++;
    timers.set(id, { fn, args, due: now + Math.max(0, Number(ms) || 0), interval: 0 });
    return id;
  }
  function clearTimeoutFn(id) { timers.delete(id); }
  function setIntervalFn(fn, ms = 0, ...args) {
    const id = nextId++;
    const iv = Math.max(1, Number(ms) || 1);
    timers.set(id, { fn, args, due: now + iv, interval: iv });
    return id;
  }
  function clearIntervalFn(id) { timers.delete(id); }
  async function flush() {
    for (let i = 0; i < 40; i++) await Promise.resolve();
    await new Promise((r) => setImmediate(r));
    for (let i = 0; i < 20; i++) await Promise.resolve();
  }
  async function tick(ms) {
    const target = now + Math.max(0, Number(ms) || 0);
    for (;;) {
      await flush();
      let pickId = null, pick = null;
      for (const [id, t] of timers) {
        if (t.due > target) continue;
        if (!pick || t.due < pick.due || (t.due === pick.due && id < pickId)) { pick = t; pickId = id; }
      }
      if (!pick) break;
      now = pick.due;
      if (pick.interval) pick.due = now + pick.interval;
      else timers.delete(pickId);
      pick.fn(...pick.args);
      await flush();
    }
    now = target;
    await flush();
  }
  return {
    setTimeout: setTimeoutFn, clearTimeout: clearTimeoutFn,
    setInterval: setIntervalFn, clearInterval: clearIntervalFn,
    tick, flush, timers,
    get now() { return now; },
  };
}

class FakeClassList {
  constructor() { this.set = new Set(); }
  add(c) { this.set.add(c); }
  remove(c) { this.set.delete(c); }
  contains(c) { return this.set.has(c); }
}

class FakeElement {
  constructor(id = "", tag = "DIV", attrs = {}) {
    this.id = id;
    this.tagName = tag.toUpperCase();
    this.attrs = attrs;
    this.hidden = false;
    this.disabled = false;
    this.value = "";
    this.textContent = "";
    this.style = {};
    this.className = "";
    this.classList = new FakeClassList();
    this._listeners = new Map();
    this.children = [];
    this.parentNode = null;
    this.clientWidth = 0;
    this.clientHeight = 0;
    this.clientLeft = 0;
    this.clientTop = 0;
    this.videoWidth = 0;
    this.videoHeight = 0;
    this.width = 0;
    this.height = 0;
    this.checked = false;
    this.files = null;
    this._rect = null;
    this.onclick = null;
    this.onchange = null;
  }
  addEventListener(type, fn) {
    if (!this._listeners.has(type)) this._listeners.set(type, []);
    this._listeners.get(type).push(fn);
  }
  removeEventListener(type, fn) {
    const l = this._listeners.get(type);
    if (!l) return;
    const i = l.indexOf(fn);
    if (i >= 0) l.splice(i, 1);
  }
  dispatch(type, ev = {}) {
    const evt = Object.assign({
      type, target: this, currentTarget: this,
      defaultPrevented: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() {},
    }, ev);
    if (type === "click" && typeof this.onclick === "function") this.onclick.call(this, evt);
    if (type === "change" && typeof this.onchange === "function") this.onchange.call(this, evt);
    const list = (this._listeners.get(type) || []).slice();
    for (const fn of list) fn.call(this, evt);
    return evt;
  }
  getBoundingClientRect() {
    if (this._rect) return this._rect;
    return { left: 0, top: 0, width: 100, height: 100 };
  }
  focus() {}
  blur() {}
  select() {}
  setSelectionRange() {}
  pause() {}
  play() { return Promise.resolve(); }
  click() { this.dispatch("click"); }
  remove() { if (this.parentNode) this.parentNode.removeChild(this); }
  appendChild(c) { this.children.push(c); if (c && typeof c === "object") c.parentNode = this; return c; }
  removeChild(c) {
    const i = this.children.indexOf(c);
    if (i >= 0) this.children.splice(i, 1);
    if (c) c.parentNode = null;
    return c;
  }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  getAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null; }
  captureStream() { return {}; }
}

function parseElements(html) {
  const elements = new Map();
  const all = [];
  const tagRe = /<([a-zA-Z][a-zA-Z0-9]*)\b([^>]*)>/g;
  let m;
  while ((m = tagRe.exec(html))) {
    const tag = m[1].toUpperCase();
    const attrStr = m[2];
    const attrs = {};
    const attrRe = /([a-zA-Z0-9_:-]+)(?:="([^"]*)")?/g;
    let a;
    while ((a = attrRe.exec(attrStr))) attrs[a[1]] = a[2] !== undefined ? a[2] : "";
    if (tag === "SCRIPT" || tag === "STYLE") continue;
    const el = new FakeElement(attrs.id || "", tag, attrs);
    if (attrs.class) { el.className = attrs.class; for (const c of attrs.class.split(/\s+/)) el.classList.add(c); }
    if (attrs.hidden !== undefined) el.hidden = true;
    if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") el.value = attrs.value || "";
    all.push(el);
    if (attrs.id && !elements.has(attrs.id)) elements.set(attrs.id, el);
  }
  return { elements, all };
}

function makeDataView(obj) {
  const bytes = new TextEncoder().encode(typeof obj === "string" ? obj : JSON.stringify(obj));
  return new DataView(bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
}

export function createFakeBleDevice(opts = {}) {
  const chars = {};
  function makeChar(uuid, charOpts = {}) {
    const listeners = new Map();
    const ch = {
      uuid,
      _listeners: listeners,
      written: [],
      calls: [],
      failNextWrites: charOpts.failNextWrites || 0,
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, []);
        listeners.get(type).push(fn);
      },
      removeEventListener(type, fn) {
        const l = listeners.get(type);
        if (!l) return;
        const i = l.indexOf(fn);
        if (i >= 0) l.splice(i, 1);
      },
      startNotifications() { return Promise.resolve(); },
      readValue() {
        if (opts.minimalInfo) {
          return Promise.resolve(makeDataView({ t: "info", m: opts.mtu || 247 }));
        }
        return Promise.resolve(makeDataView({
          t: "info", w: 900, h: 2000, rot: 0, on: true, control: true, paused: false, tp: false,
          mtu: opts.mtu || 247, proto: 2,
        }));
      },
      writeValue(data) {
        const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
        ch.written.push(bytes);
        ch.calls.push({ type: "value", bytes });
        if (ch.failNextWrites > 0) { ch.failNextWrites--; return Promise.reject(new Error("write failed")); }
        return Promise.resolve();
      },
      writeValueWithoutResponse(data) {
        const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
        ch.written.push(bytes);
        ch.calls.push({ type: "wwr", bytes });
        if (ch.failNextWrites > 0) { ch.failNextWrites--; return Promise.reject(new Error("write failed")); }
        return Promise.resolve();
      },
      notify(obj) {
        const v = makeDataView(obj);
        for (const fn of (listeners.get("characteristicvaluechanged") || []).slice()) fn({ target: { value: v } });
      },
      notifyBytes(bytes) {
        const copy = new Uint8Array(bytes);
        const v = new DataView(copy.buffer);
        for (const fn of (listeners.get("characteristicvaluechanged") || []).slice()) fn({ target: { value: v } });
      },
      parsed() { return ch.written.map((b) => { try { return JSON.parse(new TextDecoder().decode(b)); } catch (e) { return { _raw: new TextDecoder().decode(b) }; } }); },
    };
    chars[uuid] = ch;
    return ch;
  }
  const frame = makeChar("frame", opts.frame || {});
  const ctl = makeChar("ctl", opts.ctl || {});
  const info = makeChar("info", opts.info || {});
  const bulk = opts.noBulk ? null : makeChar("bulk", opts.bulk || {});
  const byUuid = (u) => {
    if (u.includes("0002")) return frame;
    if (u.includes("0003")) return ctl;
    if (u.includes("0004")) return info;
    if (u.includes("0005")) return bulk;
    return null;
  };
  const service = {
    getCharacteristic(u) {
      const c = byUuid(u);
      if (!c) return Promise.reject(new Error("no characteristic"));
      return Promise.resolve(c);
    },
  };
  const server = {
    getPrimaryService() { return Promise.resolve(service); },
  };
  const devListeners = new Map();
  const dev = {
    _listeners: devListeners,
    gatt: {
      connected: false,
      connectCalls: 0,
      failNext: opts.connectFailures || 0,
      connect() {
        dev.gatt.connectCalls++;
        if (dev.gatt.failNext > 0) { dev.gatt.failNext--; return Promise.reject(new Error("connect failed")); }
        dev.gatt.connected = true;
        return Promise.resolve(server);
      },
      disconnect() { dev.gatt.connected = false; },
    },
    addEventListener(type, fn) {
      if (!devListeners.has(type)) devListeners.set(type, []);
      devListeners.get(type).push(fn);
    },
    removeEventListener(type, fn) {
      const l = devListeners.get(type);
      if (!l) return;
      const i = l.indexOf(fn);
      if (i >= 0) l.splice(i, 1);
    },
    emit(type, ev = {}) {
      for (const fn of (devListeners.get(type) || []).slice()) fn.call(dev, ev);
    },
    frame, ctl, info, bulk,
  };
  return dev;
}

export function createPage(opts = {}) {
  const clock = makeClock();
  const { elements, all } = parseElements(PAGE_HTML);
  const docListeners = new Map();
  const winListeners = new Map();
  const state = {
    sockets: [],
    pcs: [],
    devices: [],
    pagehide: 0,
    reloads: 0,
    fetchCalls: [],
  };
  const documentObj = {
    hidden: false,
    visibilityState: "visible",
    fullscreenElement: null,
    body: new FakeElement("body", "BODY"),
    getElementById(id) {
      if (!elements.has(id)) elements.set(id, new FakeElement(id, "DIV"));
      return elements.get(id);
    },
    querySelectorAll(sel) {
      if (sel === ".overlay .close") return all.filter((e) => e.classList.contains("close") && e.attrs["data-close"] !== undefined);
      if (sel === "#bar button[data-k]") return all.filter((e) => e.tagName === "BUTTON" && e.attrs["data-k"] !== undefined);
      return [];
    },
    createElement(tag) {
      const el = new FakeElement("", tag.toUpperCase());
      el.parentNode = null;
      return el;
    },
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push(fn);
    },
    removeEventListener(type, fn) {
      const l = docListeners.get(type);
      if (!l) return;
      const i = l.indexOf(fn);
      if (i >= 0) l.splice(i, 1);
    },
    dispatch(type, ev = {}) {
      const evt = Object.assign({
        type, target: elements.get("body"), currentTarget: documentObj,
        defaultPrevented: false,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() {},
      }, ev);
      for (const fn of (docListeners.get(type) || []).slice()) fn.call(documentObj, evt);
      return evt;
    },
    execCommand() { return opts.execCommandResult === true; },
  };
  const winObj = {
    addEventListener(type, fn) {
      if (!winListeners.has(type)) winListeners.set(type, []);
      winListeners.get(type).push(fn);
    },
    removeEventListener(type, fn) {
      const l = winListeners.get(type);
      if (!l) return;
      const i = l.indexOf(fn);
      if (i >= 0) l.splice(i, 1);
    },
    dispatch(type, ev = {}) {
      const evt = Object.assign({
        type, currentTarget: winObj,
        defaultPrevented: false,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() {},
      }, ev);
      for (const fn of (winListeners.get(type) || []).slice()) fn.call(winObj, evt);
      return evt;
    },
    requestAnimationFrame(cb) { return clock.setTimeout(() => cb(clock.now), 16); },
    cancelAnimationFrame(id) { clock.clearTimeout(id); },
    setTimeout: clock.setTimeout, clearTimeout: clock.clearTimeout,
    setInterval: clock.setInterval, clearInterval: clock.clearInterval,
    AudioContext: opts.AudioContext,
    webkitAudioContext: opts.AudioContext,
    MediaRecorder: opts.MediaRecorder,
    BarcodeDetector: opts.BarcodeDetector,
    navigator: null,
    document: documentObj,
    location: null,
  };

  function makeChannel(label) {
    const ch = {
      label, readyState: "closed", bufferedAmount: 0, binaryType: "",
      onopen: null, onmessage: null, onclose: null,
      sent: [],
      send(data) {
        if (ch.readyState !== "open") throw new Error("channel not open");
        ch.sent.push(data);
      },
      close() { ch.readyState = "closed"; if (ch.onclose) ch.onclose(); },
      _open() { ch.readyState = "open"; if (ch.onopen) ch.onopen(); },
      _message(data) { if (ch.onmessage) ch.onmessage({ data }); },
      _sentJson() { return ch.sent.filter((s) => typeof s === "string").map((s) => JSON.parse(s)); },
      _clear() { ch.sent = []; },
    };
    return ch;
  }
  class FakePC {
    constructor(cfg) {
      this.cfg = cfg;
      this.connectionState = "new";
      this.localDescription = null;
      this.channels = {};
      this.transceivers = [];
      this.senders = [];
      this.closed = false;
      state.pcs.push(this);
    }
    addTransceiver() {
      const tr = {
        receiver: {},
        sender: { setTrack() {}, setStreams() {} },
        setCodecPreferences() {},
        setDirection() {},
        mediaType: "video",
      };
      this.transceivers.push(tr);
      return tr;
    }
    createDataChannel(label) {
      const ch = makeChannel(label);
      this.channels[label] = ch;
      return ch;
    }
    createOffer() { return Promise.resolve({ type: "offer", sdp: "v=0 fake offer" }); }
    setLocalDescription(o) { this.localDescription = o; return Promise.resolve(); }
    setRemoteDescription() { return Promise.resolve(); }
    addIceCandidate() { return Promise.resolve(); }
    getStats() { return Promise.resolve(new Map()); }
    close() {
      this.closed = true;
      this.connectionState = "closed";
      for (const ch of Object.values(this.channels)) ch.readyState = "closed";
    }
  }
  class FakeWS {
    constructor(url) {
      this.url = url;
      this.readyState = 0;
      this.sent = [];
      state.sockets.push(this);
    }
    send(d) { this.sent.push(d); }
    close() { this.readyState = 3; }
  }
  class FakeFileReader {
    readAsArrayBuffer(file) {
      Promise.resolve().then(() => {
        const src = file._bytes;
        this.result = src.buffer.slice(src.byteOffset, src.byteOffset + src.byteLength);
        if (this.onload) this.onload();
      });
    }
  }
  const nav = {
    bluetooth: opts.bluetooth,
    clipboard: opts.clipboard,
    mediaDevices: opts.mediaDevices,
  };
  winObj.navigator = nav;
  const store = new Map(Object.entries(opts.storage || {}));
  const localStorageObj = opts.localStorage || {
    getItem(k) { return store.has(k) ? store.get(k) : null; },
    setItem(k, v) {
      if (opts.storageBlocked) throw new Error("storage blocked");
      store.set(k, String(v));
    },
    removeItem(k) { store.delete(k); },
  };
  const locationObj = {
    hash: opts.hash || "",
    search: opts.search || "",
    reload() { state.reloads++; },
  };
  winObj.location = locationObj;
  const fetchImpl = function (url, init) {
    const optsInit = init || {};
    state.fetchCalls.push({
      url: String(url), method: optsInit.method || "GET", headers: optsInit.headers || {},
      body: optsInit.body, credentials: optsInit.credentials,
    });
    if (opts.fetch) return opts.fetch(url, init);
    return Promise.resolve({ ok: true, status: 200 });
  };
  winObj.fetch = fetchImpl;

  class FakeURL extends URL {
    static createObjectURL() { return "blob:fake"; }
    static revokeObjectURL() {}
  }

  const context = {
    window: winObj,
    document: documentObj,
    navigator: nav,
    localStorage: localStorageObj,
    location: locationObj,
    fetch: fetchImpl,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    setInterval: clock.setInterval,
    clearInterval: clock.clearInterval,
    requestAnimationFrame: winObj.requestAnimationFrame,
    cancelAnimationFrame: winObj.cancelAnimationFrame,
    performance: { now: () => clock.now },
    crypto: {
      getRandomValues(arr) {
        for (let i = 0; i < arr.length; i++) arr[i] = Math.floor(Math.random() * 256);
        return arr;
      },
    },
    WebSocket: FakeWS,
    RTCPeerConnection: FakePC,
    RTCRtpReceiver: { getCapabilities: () => ({ codecs: [{ mimeType: "video/H264" }, { mimeType: "video/VP8" }] }) },
    TextEncoder, TextDecoder, URL: FakeURL, URLSearchParams, Blob, btoa, atob,
    FileReader: FakeFileReader,
    MediaRecorder: opts.MediaRecorder,
    createImageBitmap: opts.createImageBitmap || (() => Promise.resolve({ width: 10, height: 20, close() {} })),
    console,
  };
  context.globalThis = context;
  vm.createContext(context);

  // Extract and run the inline scripts, in order (same as the browser).
  const scripts = [];
  const re = /<script>([\s\S]*?)<\/script>/g;
  let sm;
  while ((sm = re.exec(PAGE_HTML))) scripts.push(sm[1]);
  for (const s of scripts) vm.runInContext(s, context, { filename: "web/index.html" });

  // Predictable geometry: a 900x2000 picture at the origin.
  const els = {};
  for (const [id, el] of elements) els[id] = el;
  els.stage.clientWidth = 900;
  els.stage.clientHeight = 2000;
  const rect = { left: 0, top: 0, width: 900, height: 2000 };
  els.video._rect = rect;
  els.canvas._rect = rect;
  els.screen._rect = rect;
  els.video.videoWidth = 900;
  els.video.videoHeight = 2000;
  els.canvas.width = 0;
  els.canvas.height = 0;

  async function connectWifi(code = "ABC123") {
    els.code.value = code;
    els.connect.dispatch("click");
    await clock.flush();
    const ws = state.sockets[state.sockets.length - 1];
    ws.readyState = 1;
    if (ws.onopen) ws.onopen();
    ws.onmessage({ data: JSON.stringify({ type: "OPEN" }) });
    await clock.flush();
    const pc = state.pcs[state.pcs.length - 1];
    pc.connectionState = "connected";
    if (pc.onconnectionstatechange) pc.onconnectionstatechange();
    await clock.flush();
    pc.channels.ctl._open();
    pc.channels.blk._open();
    await clock.flush();
    // The new phone sends info immediately when the ctl channel opens (audit H1).
    phoneWifi({ t: "info", w: 900, h: 2000, rot: 0, on: true, control: true, paused: false, tp: false, mtu: 0, proto: 2 });
    await clock.flush();
    return { ws, pc, ctl: pc.channels.ctl, blk: pc.channels.blk };
  }

  function pickBleDevice() {
    const dev = opts.pickBleDevice ? opts.pickBleDevice() : createFakeBleDevice(opts.ble || {});
    state.devices.push(dev);
    return dev;
  }

  async function connectBle() {
    els.ble.dispatch("click");
    await clock.flush();
    await clock.flush();
    const dev = state.devices[state.devices.length - 1];
    return dev;
  }

  function key(key, extra = {}) {
    return documentObj.dispatch("keydown", Object.assign({ key, target: elements.get("body") }, extra));
  }

  function typeKey(key, extra = {}) {
    return els.text.dispatch("keydown", Object.assign({ key, target: els.text }, extra));
  }

  function phoneWifi(obj) {
    const pc = state.pcs[state.pcs.length - 1];
    if (!pc) return;
    pc.channels.ctl._message(typeof obj === "string" ? obj : JSON.stringify(obj));
  }

  function phoneBle(obj) {
    const dev = state.devices[state.devices.length - 1];
    if (dev) dev.info.notify(obj);
  }

  async function pointerDown(extra = {}) {
    els.screen.dispatch("pointerdown", Object.assign({
      button: 0, pointerId: 1, pointerType: "mouse", clientX: 450, clientY: 1000,
    }, extra));
  }
  async function pointerMove(extra = {}) {
    els.screen.dispatch("pointermove", Object.assign({
      pointerId: 1, pointerType: "mouse", clientX: 450, clientY: 1000,
    }, extra));
  }
  async function pointerUp(extra = {}) {
    els.screen.dispatch("pointerup", Object.assign({
      pointerId: 1, pointerType: "mouse", button: 0, clientX: 450, clientY: 1000,
    }, extra));
  }
  async function wheel(extra = {}) {
    return els.screen.dispatch("wheel", Object.assign({
      clientX: 450, clientY: 1000, deltaX: 0, deltaY: 0, deltaMode: 0, ctrlKey: false,
      preventDefault() { this.defaultPrevented = true; },
    }, extra));
  }

  function ctxArrayBuffer(bytes) {
    const arr = vm.runInContext("new Uint8Array(" + bytes.length + ")", context);
    arr.set(bytes);
    return arr.buffer;
  }

  return {
    clock, elements, els, document: documentObj, window: winObj, navigator: nav, localStorage: localStorageObj,
    state, connectWifi, connectBle, pickBleDevice, key, typeKey, phoneWifi, phoneBle,
    pointerDown, pointerMove, pointerUp, wheel, flush: clock.flush, tick: clock.tick,
    ctxArrayBuffer,
  };
}

export function makeFile(name, bytes) {
  const data = typeof bytes === "string" ? new TextEncoder().encode(bytes) : new Uint8Array(bytes);
  return { name, type: "text/plain", size: data.byteLength, _bytes: data };
}
