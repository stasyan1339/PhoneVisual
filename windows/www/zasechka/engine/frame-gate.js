// Frame suppression policy based on fpvDROID native/radio/frame_gate.{h,cpp} (GPL-2.0).
// The browser callback delivers whole frames. Hold the last good frame over a
// transport gap, without repeatedly freezing on a damaged link.
export class FrameGate {
  #remaining = 0;
  #lastGap = -Infinity;
  hidden = 0;

  gap(now) {
    if (now - this.#lastGap < 500) return;
    this.#lastGap = now;
    this.#remaining = 2;
  }

  drop() {
    if (!this.#remaining) return false;
    this.#remaining--;
    this.hidden++;
    return true;
  }

  reset() {
    this.#remaining = 0;
    this.#lastGap = -Infinity;
    this.hidden = 0;
  }
}
