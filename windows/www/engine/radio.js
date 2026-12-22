// The page's side of the radio: commands to public/worker.js (kepyur.wasm, web/kepyur_web.cpp), each answered by
// a "reply" event; status, OSD, log and frame events from it.
//   worker -> page: {t:'ready'}, {t:'fatal', msg}, {t:'ev', json}, {t:'painted', n, ms}, {t:'log', text}
//   page -> worker: {t:'cmd', text}, {t:'canvas', canvas} (the video's OffscreenCanvas, transferred)

/** A command's answer: ok and the bridge's text. Rejects with Error('timeout: OP') when none comes in timeoutMs. */
export function createRadio(worker, { timeoutMs = 15000, readyMs = 30000 } = {}) {
  const waiting = new Map(); // op -> FIFO of pending {resolve, timer}: the bridge answers one command at a time, in order
  const handlers = {};
  const fire = (type, v) => (handlers[type] ?? []).forEach((fn) => fn(v));
  let readyResolve;
  const readyP = new Promise((r) => (readyResolve = r));
  let fatal = null;

  worker.onmessage = ({ data: m }) => {
    if (m.t === 'painted') fire('painted', m);
    else if (m.t === 'frame-size') fire('frame-size', m);
    else if (m.t === 'auto-dvr') fire('auto-dvr', m);
    else if (m.t === 'quality') fire('quality', m);
    else if (m.t === 'ev') {
      const e = typeof m.json === 'string' ? JSON.parse(m.json) : m.json;
      if (e.ev === 'reply') {
        fire('log', `< ${e.cmd}: ${e.text}`);
        const q = waiting.get(e.cmd);
        const w = q?.shift();
        if (w) {
          clearTimeout(w.timer);
          w.resolve({ ok: e.ok, text: e.text });
        }
      } else fire(e.ev, e); // status, osd
    } else if (m.t === 'log') fire('log', m.text);
    else if (m.t === 'ready') readyResolve(true);
    else if (m.t === 'fatal') {
      fatal = m.msg;
      fire('fatal', m.msg);
      readyResolve(false);
    }
  };

  // the worker itself failed (its script did not load, or it died): nothing more will come from it
  worker.onerror = (e) => {
    fatal = e?.message || 'the receiver stopped';
    fire('fatal', fatal);
    readyResolve(false);
  };

  return {
    cmd(text) {
      const op = text.split(' ')[0];
      fire('log', `> ${text}`);
      return new Promise((resolve, reject) => {
        const w = { resolve, timer: 0 };
        w.timer = setTimeout(() => {
          const q = waiting.get(op);
          q?.splice(q.indexOf(w), 1);
          reject(new Error(`timeout: ${op}`));
        }, timeoutMs);
        if (!waiting.has(op)) waiting.set(op, []);
        waiting.get(op).push(w);
        worker.postMessage({ t: 'cmd', text });
      });
    },
    /** Resolves once the module runs; rejects if it could not start (or did not within readyMs). */
    async ready() {
      let timer;
      const ok = await Promise.race([readyP, new Promise((r) => (timer = setTimeout(() => r(null), readyMs)))]);
      clearTimeout(timer);
      if (ok === true) return;
      throw new Error(fatal ?? 'the receiver did not start');
    },
    on(type, fn) {
      (handlers[type] ??= []).push(fn);
    },
    post(m, transfer) {
      worker.postMessage(m, transfer);
    },
  };
}
