// SPDX-License-Identifier: GPL-2.0-only
// Bulk-IN EP 0x84 reader for the C2H streamers: a ring of async transfers reaped strictly in
// submission order (one transfer = one C2H packet), so packets come back in the order the chip sent them.
#pragma once

#include <libusb.h>

#include <algorithm>
#include <chrono>
#include <deque>
#include <stdexcept>
#include <string>
#include <vector>

#if defined(__linux__)
#include <time.h>
#endif

namespace wsdr {

// A cancelled transfer that did not reap in time: give it, and the buffer the kernel may still
// copy into, to a callback that frees both once libusb reaps it, so its owner can go away now.
// libusb reads callback/user_data only at completion, on the thread that handles events.
inline void orphan_transfer(libusb_transfer *x, std::vector<uint8_t> &&buf) {
  struct Orphan {
    std::vector<uint8_t> buf; // a moved vector keeps its storage: the address the kernel has
    static void LIBUSB_CALL done(libusb_transfer *t) {
      delete static_cast<Orphan *>(t->user_data);
      libusb_free_transfer(t);
    }
  };
  x->user_data = new Orphan{std::move(buf)};
  x->callback = Orphan::done;
}

// fpvDROID: what a reader has done since it was made, for the stream thread's account of itself (BankInfo::polls
// and the two times): polls, its passes through libusb's event loop (each a poll(), in which the thread sleeps if
// no transfer has completed, and the reaps that follow it). And, only while it is told to time them
// (InOrderReader::time): submit_ns, the time its resubmits took (one usbfs SUBMITURB each, which does not sleep),
// and pass_ns, the thread's time on a core in its passes (the poll, and the kernel's copy of each transfer reaped).
struct ReaderTally {
  uint64_t polls = 0, submit_ns = 0, pass_ns = 0;
};

#if defined(__EMSCRIPTEN__) && defined(WSDR_JS_BULKIN)
} // namespace wsdr
#include "bulkin_js.h" // the web build's reader: WebUSB transfers kept queued from JavaScript
namespace wsdr {
#else
class InOrderReader {
public:
  // Fewest transfers a ring runs with when usbfs memory runs short (the 8812BU's default below 20 MS/s).
  static constexpr size_t kMinDepth = 64;

  InOrderReader(libusb_device_handle *h, libusb_context *ctx, int depth)
      : _h(h), _ctx(ctx), _want(static_cast<size_t>(std::max(depth, 1))) {}
  ~InOrderReader() { stop(); }

  // Posts the ring. The kernel caps the memory of all posted usbfs transfers system-wide
  // (usbcore.usbfs_memory_mb, 16 MiB by default: ~1000 of these, shared by every adapter); past it
  // the submit fails with NO_MEM, and the ring runs with what it got, if that is kMinDepth or more
  // (MEASURED: depth 1200 alone, or 768 next to an 8812CU streaming with 256, hit it).
  void start() {
    _slots.resize(_want); // (after stop(): no transfer points into _slots any more)
    for (size_t i = 0; i < _slots.size(); i++) {
      Slot &s = _slots[i];
      s.buf.resize(16384);
      s.x = libusb_alloc_transfer(0);
      if (!s.x)
        throw std::runtime_error("libusb_alloc_transfer");
      libusb_fill_bulk_transfer(s.x, _h, 0x84, s.buf.data(), static_cast<int>(s.buf.size()), cb, &s, 0);
      if (const int rc = post(i)) {
        if (rc != LIBUSB_ERROR_NO_MEM || i < kMinDepth)
          throw std::runtime_error(std::string("bulk-IN submit: ") + libusb_error_name(rc));
        libusb_free_transfer(s.x);
        _slots.resize(i); // (shrinking keeps the posted slots where they are)
        break;
      }
    }
  }
  size_t depth() const { return _slots.size(); } // transfers posted by start()
  // Transfers completed and waiting at the head (polls libusb once, without waiting).
  size_t ready() {
    pass(0);
    size_t n = 0;
    for (const size_t i : _fifo) {
      if (_slots[i].busy)
        break;
      n++;
    }
    return n;
  }
  // Next completed transfer (head of the queue); false on timeout.
  struct Done {
    const uint8_t *data;
    int len;
    int status;
  };
  bool next(Done &d, unsigned timeout_ms) {
    const size_t i = _fifo.front();
    const auto dl = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (_slots[i].busy) {
      // past the deadline, reap once more before giving up (the thread may have slept through it)
      const bool late = std::chrono::steady_clock::now() >= dl;
      const int rc = pass(late ? 0 : 2000);
      if (rc < 0 && rc != LIBUSB_ERROR_INTERRUPTED)
        throw std::runtime_error(std::string("libusb events: ") + libusb_error_name(rc));
      if (late && _slots[i].busy)
        return false;
    }
    d = {_slots[i].buf.data(), _slots[i].x->actual_length, _slots[i].x->status};
    return true;
  }
  const ReaderTally &tally() const { return _tally; }
  // fpvDROID: on: the tally's submit_ns and pass_ns are kept. Two clock readings around every resubmit and every
  // pass, the passes' by a system call each: for a look at where the thread's time goes, not for every run.
  void time(bool on) { _timed = on; }
  void release() { // resubmit the head transfer at the tail
    const size_t i = _fifo.front();
    _fifo.pop_front();
    submit(i);
  }
  void drain(unsigned ms) {
    const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
    Done d;
    while (std::chrono::steady_clock::now() < end)
      if (next(d, 1))
        release();
  }
  void stop() {
    for (auto &s : _slots)
      if (s.x && s.busy)
        libusb_cancel_transfer(s.x);
    for (int n = 0; n < 500; n++) {
      bool any = false;
      for (auto &s : _slots)
        any |= s.x && s.busy;
      if (!any)
        break;
      timeval tv{0, 2000};
      libusb_handle_events_timeout_completed(_ctx, &tv, nullptr);
    }
    for (auto &s : _slots) {
      if (!s.x)
        continue;
      if (s.busy)
        orphan_transfer(s.x, std::move(s.buf));
      else
        libusb_free_transfer(s.x);
      s.x = nullptr;
      s.busy = false;
    }
    _fifo.clear();
  }

private:
  struct Slot {
    libusb_transfer *x = nullptr;
    std::vector<uint8_t> buf;
    bool busy = false;
  };
  static void LIBUSB_CALL cb(libusb_transfer *x) { static_cast<Slot *>(x->user_data)->busy = false; }
  // fpvDROID: the thread's time on a core so far, in ns (the wall clock where the OS keeps no such count)
  static int64_t cpu_ns() {
#if defined(__linux__)
    timespec ts;
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000 + ts.tv_nsec;
#else
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
        .count();
#endif
  }
  // fpvDROID: one pass through libusb's event loop, counted: a poll() of at most timeout_us and the reaps after it
  int pass(int timeout_us) {
    timeval tv{0, timeout_us};
    _tally.polls++;
    if (!_timed)
      return libusb_handle_events_timeout_completed(_ctx, &tv, nullptr);
    const int64_t t0 = cpu_ns();
    const int rc = libusb_handle_events_timeout_completed(_ctx, &tv, nullptr);
    _tally.pass_ns += static_cast<uint64_t>(cpu_ns() - t0);
    return rc;
  }
  int post(size_t i) {
    _slots[i].busy = true;
    const auto t0 = _timed ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    const int rc = libusb_submit_transfer(_slots[i].x);
    if (_timed)
      _tally.submit_ns += static_cast<uint64_t>(
          std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now() - t0).count());
    if (rc) {
      _slots[i].busy = false;
      return rc;
    }
    _fifo.push_back(i);
    return 0;
  }
  void submit(size_t i) {
    if (const int rc = post(i))
      throw std::runtime_error(std::string("bulk-IN submit: ") + libusb_error_name(rc));
  }

  libusb_device_handle *_h;
  libusb_context *_ctx;
  size_t _want;
  std::vector<Slot> _slots;
  std::deque<size_t> _fifo;
  ReaderTally _tally;
  bool _timed = false;
};
#endif
} // namespace wsdr
