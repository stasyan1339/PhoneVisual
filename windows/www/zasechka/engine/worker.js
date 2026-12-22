// Hosts kepyur.wasm (web/kepyur_web.cpp). Its main thread serves libusb's proxied WebUSB calls and the stream's
// bulk-IN reads; it never blocks.
// Page -> worker: {t:'cmd', text}, {t:'canvas', canvas} (the video's OffscreenCanvas, once: frames are drawn here).
// Worker -> page: {t:'ready'}, {t:'fatal', msg}, {t:'ev', json}, {t:'painted', n, ms} (each second), {t:'log', text}.
import createKepyur from './kepyur.js';
import { FrameGate } from './frame-gate.js';
import { createAnalogFilter } from './analog-filter.js';
import { wsdrBulkIn } from './wsdr_bulkin.js';
import { createDvrOverlay, drawDvrVideo } from './dvr-overlay.js';
import { createLapBuffer } from './lap-buffer.js';

const laps = createLapBuffer(message => self.postMessage({t:'auto-dvr', ...message}));

const queue = [];
const gate = new FrameGate();
let bulkActive = false;
let mod = null;
let nativeSocket = null;
const handle = (m) => {
  if (m.t === 'cmd') {
    if (nativeSocket) {
      if (nativeSocket.readyState === WebSocket.OPEN) nativeSocket.send(m.text);
      return;
    }
    const p = mod.stringToNewUTF8(m.text);
    mod._kp_cmd(p);
    mod._free(p);
  } else if (m.t === 'quality') {
    video.clean = m.clean === true;
    if (!video.clean) gate.reset();
  } else if (m.t === 'canvas') {
    video.canvas = m.canvas;
    video.ctx = m.canvas.getContext('2d', { alpha: false, desynchronized: true });
  } else if (m.t === 'dvr') {
    video.dvr = m.canvas?.getContext('2d', { alpha: false }) ?? null;
    video.dvrOverlay = null;
    video.dvrOverlayKey = '';
    if (video.dvr) {
      video.dvr.imageSmoothingEnabled = false;
      setDvrOverlay(m.overlay);
    }
  } else if (m.t === 'dvr-overlay') {
    setDvrOverlay(m.overlay);
  } else if (m.t === 'lap-enable') {
    laps.enable(m.enabled);
  } else if (m.t === 'lap-overlay') {
    laps.overlay(m.overlay);
  } else if (m.t === 'lap-reset') {
    laps.reset();
  } else if (m.t === 'lap-save') {
    void laps.save(m);
  }
};

function setDvrOverlay(overlay) {
  if (!video.dvr || !overlay) return;
  const key = JSON.stringify(overlay);
  if (key === video.dvrOverlayKey) return;
  const { width, height } = video.dvr.canvas;
  video.dvrOverlay = createDvrOverlay(width, height, overlay);
  video.dvrSourceAspect = overlay.sourceAspect;
  video.dvrOverlayKey = key;
}

// The video: each frame (RGBA in the wasm heap, malloc'd by on_frame) drawn on the page's canvas, then freed and
// acked with how long it took from the decoder (Radio::note_display). The heap is shared memory, which ImageData
// cannot wrap: one copy into an ImageData kept per frame size.
const video = { canvas: null, ctx: null, dvr: null, dvrOverlay: null, dvrSourceAspect: null, dvrOverlayKey: '', img: null, clean: false, filter: undefined, n: 0, ms: 0, since: 0 };
function onFrame(p, w, h, ts) {
  let shown = 0;
  try {
    shown = drawFrame(bulk.M.HEAPU8.subarray(p, p + w * h * 4), w, h, ts);
  } finally {
    bulk.M._free(p);
    bulk.M._kp_frame_ack(shown);
  }
}

function drawFrame(pixels, w, h, ts, opaque = false) {
  let shown = 0;
  if (video.clean && gate.drop()) return 0;
  if (video.ctx) {
    if (video.canvas.width !== w || video.canvas.height !== h) {
      video.canvas.width = w;
      video.canvas.height = h;
    }
    if (!video.img || video.img.width !== w || video.img.height !== h) {
      video.img = new ImageData(w, h);
      self.postMessage({ t: 'frame-size', width: w, height: h });
    }
    video.img.data.set(pixels);
    if (opaque) for (let i = 3; i < pixels.length; i += 4) video.img.data[i] = 255;
    let filtered = false;
    if (video.clean) {
      try {
        if (video.filter === undefined) {
          video.filter = createAnalogFilter();
          self.postMessage({ t: 'quality', available: !!video.filter });
        }
        if (video.filter) {
          filtered = video.filter(video.img, video.ctx);
          if (!filtered) throw new Error('WebGL context lost');
        }
      } catch {
        video.filter = null;
        self.postMessage({ t: 'quality', available: false });
      }
    }
    if (!filtered) video.ctx.putImageData(video.img, 0, 0);
    if (video.dvr) {
      drawDvrVideo(video.dvr, video.canvas, video.dvrSourceAspect);
      if (video.dvrOverlay) video.dvr.drawImage(video.dvrOverlay, 0, 0);
    }
    laps.frame(video.canvas, performance.timeOrigin + performance.now());
    shown = Math.max(Date.now() - ts, 0.01);
    video.n++;
    video.ms += shown;
  }
  const now = performance.now();
  if (now - video.since > 1000) {
    self.postMessage({ t: 'painted', n: video.n, ms: video.n ? video.ms / video.n : 0, hidden: gate.hidden });
    video.n = 0;
    video.ms = 0;
    video.since = now;
  }
  return shown;
}
self.onmessage = ({ data }) => (mod || nativeSocket?.readyState === WebSocket.OPEN ? handle(data) : queue.push(data));

function startNative() {
  const url = new URL('/api/native-radio/stream', self.location.href);
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
  nativeSocket = new WebSocket(url);
  nativeSocket.binaryType = 'arraybuffer';
  nativeSocket.onopen = () => {
    nativeSocket.send('frame-ack');
    self.postMessage({ t: 'ready' });
    for (const q of queue.splice(0)) handle(q);
  };
  nativeSocket.onclose = () => self.postMessage({ t: 'fatal', msg: 'Соединение с приёмником WinUSB закрыто' });
  nativeSocket.onmessage = ({ data }) => {
    if (typeof data === 'string') {
      const event = JSON.parse(data);
      if (event.ev === 'status') {
        const st = event.st;
        if (st.mode === 'watch') {
          st.watch = { kind: st.kind, mhz: st.watch_hz / 1e6, locked: st.video?.locked, fps: st.video?.fps };
        }
        st.ant_snr_db = st.antennas && [st.antennas.snr_a, st.antennas.snr_b];
      }
      self.postMessage({ t: 'ev', json: event });
      return;
    }
    try {
      if (data.byteLength < 8) return;
      const header = new DataView(data, 0, 8);
      const width = header.getUint32(0, true), height = header.getUint32(4, true);
      if (width && height && width * height * 4 === data.byteLength - 8)
        drawFrame(new Uint8Array(data, 8), width, height, Date.now(), true);
    } finally {
      if (nativeSocket.readyState === WebSocket.OPEN) nativeSocket.send('frame-ack');
    }
  };
}

// The stream's bulk-IN reader: wifi-sdr's web/site/wsdr_bulkin.js (src/bulkin_js.h has the contract), copied beside
// this file by scripts/build-web.sh.
const bulk = { M: null };
const { wsdrBulkStart, wsdrBulkStop } = wsdrBulkIn(() => bulk.M, (text) => self.postMessage({ t: 'log', text }));

try {
  const params = new URL(self.location.href).searchParams;
  if (params.get('rx') === 'native') {
    startNative();
  } else {
    const wideFm = params.get('fm') === 'wide';
    const m = await createKepyur({
      locateFile: (name, prefix) => prefix + (wideFm && name === 'kepyur.wasm' ? 'kepyur-wide-fm.wasm' : name),
      wsdrBulkStart: (...args) => {
        bulkActive = true;
        wsdrBulkStart(...args);
      },
      wsdrBulkStop: (...args) => {
        if (bulkActive && video.clean) gate.gap(performance.now());
        bulkActive = false;
        wsdrBulkStop(...args);
      },
      onEvent: (json) => self.postMessage({ t: 'ev', json }),
      onFrame,
      print: (text) => self.postMessage({ t: 'log', text }),
      printErr: (text) => self.postMessage({ t: 'log', text }),
    });
    bulk.M = m;
    m._kp_init();
    mod = m;
    self.postMessage({ t: 'ready' });
    for (const q of queue.splice(0)) handle(q);
  }
} catch (e) {
  self.postMessage({ t: 'fatal', msg: String(e?.message ?? e) });
}
