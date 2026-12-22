import { createDvrOverlay, drawDvrVideo } from './dvr-overlay.js';

const WINDOW_MS = 120000;
const BYTE_LIMIT = 96 * 1024 * 1024;
const FPS = 60;
const FRAME_MS = 1000 / FPS;
const FRAME_DURATION_NS = Math.round(1000000000 / FPS);
const encoderConfig = (width, height) => ({
  codec: 'vp8', width, height, bitrate: 6000000, framerate: FPS, latencyMode: 'realtime', hardwareAcceleration: 'prefer-software',
});

const utf8 = new TextEncoder();
const bytes = (...values) => Uint8Array.of(...values);
function unsigned(value) {
  const result = [value % 256];
  while ((value = Math.floor(value / 256))) result.unshift(value % 256);
  return Uint8Array.from(result);
}
function size(value) {
  const length = Math.max(1, Math.ceil(Math.log2(value + 2) / 7));
  const result = new Uint8Array(length);
  for (let i = length - 1; i >= 0; i--) {
    result[i] = value % 256;
    value = Math.floor(value / 256);
  }
  result[0] |= 1 << (8 - length);
  return result;
}
const el = (id, ...payload) => [unsigned(id), size(payload.reduce((sum, item) => sum + item.byteLength, 0)), ...payload];
const integer = (id, value) => el(id, unsigned(value));
const string = (id, value) => el(id, utf8.encode(value));

export function makeLapWebm(frames, width, height) {
  const ebml = el(0x1a45dfa3, ...integer(0x4286, 1), ...integer(0x42f7, 1),
    ...integer(0x42f2, 4), ...integer(0x42f3, 8), ...string(0x4282, 'webm'),
    ...integer(0x4287, 4), ...integer(0x4285, 2));
  const info = el(0x1549a966, ...integer(0x2ad7b1, 1000000),
    ...string(0x4d80, 'PhoneVisual'), ...string(0x5741, 'PhoneVisual'));
  const dimensions = el(0xe0, ...integer(0xb0, width), ...integer(0xba, height));
  const track = el(0xae, ...integer(0xd7, 1), ...integer(0x73c5, 1), ...integer(0x83, 1),
    ...string(0x86, 'V_VP8'), ...integer(0x23e383, FRAME_DURATION_NS), ...dimensions);
  const tracks = el(0x1654ae6b, ...track);
  const clusters = [];
  let clusterStart = 0;
  let blocks = [];
  for (const frame of frames) {
    const time = Math.round(frame.time - frames[0].time);
    if (time - clusterStart >= 30000) {
      clusters.push(...el(0x1f43b675, ...integer(0xe7, clusterStart), ...blocks));
      clusterStart = time;
      blocks = [];
    }
    const offset = time - clusterStart;
    blocks.push(...el(0xa3, bytes(0x81, offset >> 8, offset & 255, 0x80), frame.data));
  }
  clusters.push(...el(0x1f43b675, ...integer(0xe7, clusterStart), ...blocks));
  return new Blob([...ebml, ...el(0x18538067, ...info, ...tracks, ...clusters)], {type:'video/webm'});
}

export function createLapBuffer(report) {
  let enabled = false;
  let encoder, canvas, ctx, layer, overlay, overlayKey, nextFrame;
  let generation = 0;
  let frames = [];
  let head = 0;
  let total = 0;

  function reset() {
    generation++;
    if (encoder?.state !== undefined && encoder.state !== 'closed') encoder.close();
    encoder = canvas = ctx = layer = undefined;
    nextFrame = 0;
    frames = [];
    head = total = 0;
    overlayKey = '';
  }

  function enable(value) {
    enabled = value;
    reset();
    if (enabled && typeof VideoEncoder === 'undefined') fail('Авто-DVR требует WebCodecs. Откройте свежий Chrome или Edge.');
  }

  function fail(error) {
    enabled = false;
    reset();
    report({error: String(error?.message ?? error)});
  }

  function start(source) {
    const units = Math.max(2, Math.min(60, 2 * Math.ceil(Math.max(source.width / 16, source.height / 9) / 2)));
    const width = 16 * units;
    const height = 9 * units;
    canvas = new OffscreenCanvas(width, height);
    ctx = canvas.getContext('2d', {alpha:false});
    const id = generation;
    encoder = new VideoEncoder({
      output(chunk) {
        if (id !== generation || chunk.type !== 'key') return;
        const data = new Uint8Array(chunk.byteLength);
        chunk.copyTo(data);
        const time = chunk.timestamp / 1000;
        frames.push({time, data});
        total += data.byteLength;
        while (head < frames.length - 1 &&
            (frames[head].time < time - WINDOW_MS || total > BYTE_LIMIT)) {
          total -= frames[head++].data.byteLength;
        }
        if (head > 240) {
          frames = frames.slice(head);
          head = 0;
        }
      },
      error(error) { if (id === generation) fail(error); },
    });
    encoder.configure(encoderConfig(width, height));
  }

  function frame(source, now) {
    if (!enabled || !overlay || now + 2 < nextFrame) return;
    try {
      if (!encoder) start(source);
      if (encoder.encodeQueueSize > 5) return;
      nextFrame = now - nextFrame >= FRAME_MS ? now + FRAME_MS : nextFrame + FRAME_MS;
      drawDvrVideo(ctx, source, overlay.sourceAspect);
      if (!layer) layer = createDvrOverlay(canvas.width, canvas.height, overlay);
      ctx.drawImage(layer, 0, 0);
      const videoFrame = new VideoFrame(canvas, {timestamp: Math.round(now * 1000)});
      try {
        // Independent VP8 frames allow cuts at either gate without re-encoding.
        encoder.encode(videoFrame, {keyFrame:true});
      } finally {
        videoFrame.close();
      }
    } catch (error) {
      fail(error);
    }
  }

  function updateOverlay(value) {
    const key = JSON.stringify(value);
    if (key === overlayKey) return;
    overlay = value;
    overlayKey = key;
    layer = undefined;
  }

  async function save({from, to, filename}) {
    const id = generation;
    try {
      await encoder?.flush();
    } catch {
      report({filename, notice:'Клип не создан: видеокодировщик прервал обработку.'});
      return;
    }
    if (!enabled || id !== generation) {
      report({filename, notice:'Клип не создан: видеобуфер был сброшен.'});
      return;
    }
    const available = frames.slice(head);
    const clip = available.filter(frame => frame.time >= from && frame.time <= to);
    if (clip.length < 2 || clip[0].time - from > 500 || to - clip.at(-1).time > 500) {
      report({filename, notice:'Клип не создан: в буфере нет полного видео между воротами.'});
      return;
    }
    const fps = (clip.length - 1) * 1000 / (clip.at(-1).time - clip[0].time);
    report({file:makeLapWebm(clip, canvas.width, canvas.height), filename, fps});
  }

  return {enable, reset, frame, overlay:updateOverlay, save};
}
