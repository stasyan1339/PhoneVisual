// SPDX-License-Identifier: GPL-2.0-only
// Continuous LA streaming from the 8822B: stream8822b.S on the embedded CPU ships each completed
// 64 KiB ring bank (8192 samples) as four C2H data packets + one trailer; this side reassembles the
// banks in order and checks them. Rates are 80 MHz >> rate_sel; over USB 2 (~44 MB/s measured C2H)
// rate_sel 5 (2.5 MS/s, 20 MB/s) is the comfortable setting and 4 (5 MS/s, 40 MB/s) the ceiling.
//
// Integrity checks per bank:
//   framing   every packet is the expected C2H descriptor + length, in order; trailer seq matches (fpvDROID:
//             BankAssembler below, which a test can feed without an adapter)
//   timing    the CPU's own stamps: shipping must end before the ADC re-enters the bank
//   staleness live data: the descriptors and the last-sample sentinel the CPU wrote last revolution
//             must have been overwritten by the ADC (if not, that part of the bank is old data);
//             synthetic data: exact pattern match outside those windows
#pragma once

#include <libusb.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "la88xx.h"
#include "session.h"

namespace wsdr {

struct StreamCfg {
  LaRingCfg la;            // la.rate_sel picks the rate (80 MHz >> rate_sel; LaRingCfg default 2)
  bool synthetic = false;  // host-filled banks, LA left stopped: transport/framing self-test
  int depth = 32;          // bulk-IN transfers kept queued
  int guard_us = 20;       // ship a bank this long after the ADC is due to finish it (< 0: test only)
  bool gapped = false;     // capture one bank, stop, ship, re-arm (banks not contiguous)
  unsigned pkt_timeout_ms = 200;
  // 8822B, continuous, la.igi >= 0: the stream follows this IGI while it runs, no restart (FINDINGS
  // "Gain changes while streaming"). Stream8822c ignores it.
  const std::atomic<int> *live_igi = nullptr;
  std::atomic<unsigned> *gain_retries = nullptr; // counts the transfers of it the chip refused (each is sent again)
  // fpvDROID: the onboard program switches the RX DMA enables off and on when the C2H engine has not taken a
  // request after this many us, which frees a wedged one (SEND in stream8822b.S; unwedge() in stream88xx.cpp). The
  // engine takes a 16 KiB packet in 38..49 us on USB 3 and in ~350 us on USB 2, where it never wedges: for USB 3
  // only. 0: the program waits for ever, as upstream. on_unwedge: called on the stream thread for each such pulse.
  unsigned unwedge_us = 0;
  std::function<void()> on_unwedge;
  // fpvDROID: the onboard program does not ship a bank it would start too late to go out whole before the ADC comes
  // back to it, and the next one goes on time (counted in StreamStats::skipped and as dropped banks).
  bool skip_late = true;
  // fpvDROID: called on the stream thread each time run() drops a bank instead of handing it to on_bank (late or
  // overrun), as it happens: StreamStats only comes back when the run ends, and a run that keeps dropping an
  // occasional bank never does. at_start: one of the first banks of the run (start_late_skips), else mid_drops.
  std::function<void(bool at_start)> on_drop;
  // fpvDROID: the reader times its resubmits and its passes through libusb (BankInfo::submit_ns, pass_ns)
  bool time_reader = false;
};

struct BankInfo {
  uint32_t seq = 0;
  int bank = 0;            // 0 / 1 (seq & 1)
  double late_us = 0;      // shipping start - bank due time
  double ship_us = 0;      // data packets, start to end
  double end_us = 0;       // end - due time; must stay below period - guard
  bool stale = false;      // live: a stale descriptor survived (bank not rewritten by the ADC)
  bool pattern_bad = false; // synthetic: payload differs from the fill pattern
  int igi = -1;            // fixed gain the bank was captured at, both paths (-1: chip AGC, or a live
                           // gain change may be part-way through the bank)
  // fpvDROID: what the reader did since the bank delivered before this one (ReaderTally in bulkin88xx.h;
  // Stream8822b only; the times only with StreamCfg::time_reader)
  unsigned polls = 0, submit_ns = 0, pass_ns = 0;
};

struct StreamStats {
  uint64_t banks = 0;
  unsigned strays = 0;     // non-C2H packets skipped (MAC RX frames); fpvDROID: and what has no length of the stream's,
                           // and a data packet that came a second time
  unsigned stale = 0;
  unsigned pattern_bad = 0;
  unsigned start_retries = 0; // starts repeated because the first packet never came (issue #2)
  unsigned depth = 0;      // bulk-IN transfers posted: below StreamCfg::depth when usbfs memory ran short
  unsigned start_late_skips = 0; // AnalogRX: late banks dropped at the start of a run (behind a USB hub)
  unsigned mid_drops = 0;        // Play League: banks dropped mid-run (shipped late / overrun) instead of a restart
  unsigned bogus_stamps = 0;     // Play RX (Uncle-Wade's fork): trailers with a stamp that is no time, their banks
                                 // dropped (one dropped already for another fault is in mid_drops too)
  double late_max_us = 0, ship_max_us = 0, end_max_us = 0;
  double wall_s = 0;
  std::string error;       // empty unless the stream stopped on a fault
  bool wedged = false;     // fpvDROID: the fault was the C2H wedge; run() has pulsed the RX DMA, so one new start
                           // may bring the stream back, and if not, opening the adapter again does
  unsigned rx_pulses = 0;  // fpvDROID: RX DMA pulses the onboard program gave to free a stuck request (unwedge_us)
  unsigned mended = 0;     // fpvDROID: packets that came with their start twice after such a pulse, put right
  unsigned cut = 0;        // fpvDROID: packets that came short of their end (their bank is dropped, the run goes on)
  unsigned skipped = 0;    // fpvDROID: banks the onboard program did not ship, being too late for them (skip_late)
  unsigned resyncs = 0;    // fpvDROID: times the count of packets was off and the stream went on from the next
                           // trailer (BankAssembler): a bank that ended without its trailer, a trailer of a later bank
};

// fpvDROID: what the onboard program writes behind the trailer's prefix (stream8822b.S, "Trailer payload"). Times
// are 5 x REG 0x568, fifths of a us; counts are since the run started.
struct TrailerStamps {
  uint32_t seq;       // the bank's number in the run
  uint32_t target5;   // when the bank was due
  uint32_t start5;    // when its first data packet started
  uint32_t end5;      // when its last one had gone
  uint32_t pulses;    // RX DMA pulses given (StreamCfg::unwedge_us)
  uint32_t taken5[4]; // when each data packet had been taken: taken5[k] is when packet k + 1 starts (the last
                      // one is not read by the stream)
  uint32_t skipped;   // banks skipped (StreamCfg::skip_late)
};
static_assert(sizeof(TrailerStamps) == 40, "the onboard program writes ten words");

class Stream8822b {
public:
  static constexpr size_t kBankBytes = 0x10000;
  static constexpr size_t kBankSamples = kBankBytes / 8;
  static constexpr size_t kPrefix = 128;
  static constexpr size_t kChunk = 16352;
  // fpvDROID: + the pulse count, when each data packet was taken and the banks skipped (was kPrefix + 16)
  static constexpr size_t kTrailerPayload = kPrefix + sizeof(TrailerStamps);

  Stream8822b(Session &s, const StreamCfg &c) : _s(s), _c(c) {}
  double fs() const { return 80e6 / (1u << _c.la.rate_sel); }
  double period_us() const { return kBankSamples / fs() * 1e6; }
  // Streams until on_bank returns false, stop is set, or a fault. bank points at kBankBytes bytes
  // (kBankSamples little-endian u64 LA words). Restores every register it touched.
  StreamStats run(const std::function<bool(const uint8_t *bank, const BankInfo &)> &on_bank,
                  const std::atomic<bool> *stop = nullptr);

private:
  Session &_s;
  StreamCfg _c;
};

// fpvDROID: the framing of Stream8822b::run, apart from the adapter so that a test can feed it what a phone's
// stream looked like: the bulk-IN transfers go in, in the order the chip sent them, and whole banks come out.
//
// A bank is handed on when its four data packets came with their descriptor, in order, and then its trailer: with
// the bank's number, or one that the chip's own count of skipped banks accounts for, and with stamps that are in
// time, having begun after a trailer. That rule is as strict as it ever was, and the count of packets is not all
// of it: a data packet that is byte for byte the one before it is that packet sent again and is skipped, so a
// bank that lost a packet and had another twice does not pass for whole. What does not meet the rule costs the
// bank in hand, not the run:
//  - a trailer that comes early (a bank short of a packet), a packet cut short or overwritten, a late bank;
//  - a trailer whose stamps are no time (Play RX's; counted in StreamStats::bogus_stamps, not as a late bank);
//  - a trailer at the end of a transfer, after K x 1024 bytes of whatever ran on into it: it still ends its bank;
//  - no trailer where one is due: that bank cannot be checked, nor can the next, which did not begin after one;
//  - a short bank's trailer with a number the count cannot place (a trailer that came twice): the bank after it;
//  - a trailer of a bank a little further on: banks went by unseen (in strays), and the count goes on from the
//    trailer's.
// Each bank lost so is counted as it happens (StreamCfg::on_drop, StreamStats::mid_drops) and leaves its hole in
// BankInfo::seq. MEASURED on a Pixel 8 Pro at 40 MS/s: the last three, and a limit on banks dropped close together
// that is gone, each ended the run: 232 of the 251 new starts on record there, 5 to 76 a minute once the phone was
// throttled (768 transfers posted). Each new start was a hole of ~97 ms, 475 banks, in a spell that it did not
// end: 63 % of all the banks those runs lost (fpvDROID's patches/c2h-wedge.md, "A framing fault costs its bank").
//
// feed() throws (std::runtime_error: the run ends and the Receiver starts it anew) for what it cannot place: a
// packet that is none of the stream's where a data packet is due, more than 256 strays in one bank, the trailer of
// a bank that has its packets with a number behind the count, zero or far ahead, or with counts that run
// backwards; and for a stream that hands on next to nothing: kLostRunUs of banks lost in a row with none handed
// on between, or more than kLostShare in a hundred of the banks of the last kLostSpanUs.
class BankAssembler {
public:
  // A trailer this many banks ahead of the count, or fewer, is believed: more than that unseen is not a slip.
  static constexpr uint32_t kMaxResync = 64;
  // Banks lost in a row, as time, that end the run: about what a new start costs, so one is no dearer than going on.
  static constexpr uint32_t kLostRunUs = 50000;
  // ... and with a bank handed on between them now and then: more than kLostShare in a hundred of the banks this
  // side has had in the last kLostSpanUs (lost()).
  static constexpr uint32_t kLostSpanUs = 200000;
  static constexpr uint32_t kLostShare = 90;

  // c and st must outlive this: the run's settings (the rate and guard its deadlines follow, gapped, synthetic,
  // on_drop, on_unwedge) and its counts.
  BankAssembler(const StreamCfg &c, StreamStats &st);
  // One completed transfer; what is wanted of it is copied before this returns. True: a bank is whole, bank() and
  // info(), until the next feed().
  bool feed(const uint8_t *data, int len);
  // A full transfer is kept back until the next one shows what it was (a packet that came with its start twice).
  bool holding() const { return _held; }
  // No transfer followed the one kept back within the run's timeout: it was a stray.
  void nothing_followed();
  const uint8_t *bank() const { return _bank.data(); }
  const BankInfo &info() const { return _out; } // (igi, polls and the reader's times are the run's to fill in)
  uint32_t seq() const { return _seq; } // the bank being put together
  int part() const { return _part; }    // the packet of it due next (4: the trailer)

private:
  int32_t adc_back5(size_t at) const;
  void stray(const uint8_t *p, int n);
  void had(bool lost);
  void lost(uint32_t banks, const char *why = "");
  void mid_drop(const std::string &why);
  void drop(const std::string &why);
  void drop_cut();
  bool count_from(const TrailerStamps &ts, bool must);
  bool trailer(const uint8_t *pkt);
  bool end_bank();

  const StreamCfg &_c;
  StreamStats &_st;
  const uint32_t _period5; // a bank, in fifths of a us
  const int32_t _guard5;
  const uint32_t _lost_limit; // kLostRunUs in banks
  uint8_t _data_desc[24], _trl_desc[24];
  std::vector<uint8_t> _bank, _mend;
  BankInfo _bi, _out;
  uint32_t _seq = 0;
  int _part = 0;
  bool _late = false;      // the bank in hand is dropped already: its packets are still read, to stay in step
  bool _held = false;      // _mend has a full transfer that may be a packet's start come twice
  bool _untrailed = false; // the bank before ended without its trailer, or on one that could not be placed: where
                           // this one began, or what the count is, is a guess
  bool _counted = false;   // the bank in hand is counted as lost already (it is the bank before: count_from)
  bool _seen[2] = {false, false};
  unsigned _strays_here = 0; // strays skipped while this bank was read
  unsigned _odd_k = 0;       // packets put back together from a cut point other than 8192
  unsigned _again = 0;       // data packets that came a second time, whole, and were skipped
  uint32_t _lost_run = 0;    // banks this side dropped since the last one handed on
  // The banks this side has had lately, kLostSpanUs of them at the most, each handed on (0) or lost (1), in a ring:
  // _had_at is where the next goes, _had_n how many are in it, _had_lost how many of those were lost.
  std::vector<uint8_t> _had;
  uint32_t _had_at = 0, _had_n = 0, _had_lost = 0;
};

// 8822B LA dma_type with both RX paths in one word: path A I/Q [11:0]/[23:12], path B [35:24]/[47:36],
// post-DFIR at every rate; B leads A by ~146 ns (FINDINGS "8822B dual-path tap"). dma_type 0 is A alone.
constexpr int kDmaBothPaths8822b = 4;

// LA word -> 12-bit I / Q (path A layout, dma_type 0/1).
inline int la_i(uint64_t w) { return static_cast<int>(static_cast<int32_t>(static_cast<uint32_t>(w & 0xFFF) << 20) >> 20); }
inline int la_q(uint64_t w) { return static_cast<int>(static_cast<int32_t>(static_cast<uint32_t>((w >> 12) & 0xFFF) << 20) >> 20); }

} // namespace wsdr
