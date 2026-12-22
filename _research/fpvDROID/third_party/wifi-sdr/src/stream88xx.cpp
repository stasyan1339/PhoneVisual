// SPDX-License-Identifier: GPL-2.0-only
#include "stream88xx.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <optional>
#include <span>
#include <string>
#include <stdexcept>
#include <thread>

#include "bulkin88xx.h"
#include "c2h88xx.h"
#include "cpu88xx.h"
#include "stream8822b.h"

namespace wsdr {

namespace {
using clk = std::chrono::steady_clock;

constexpr uint32_t kStateOff = 0x1000;  // DMEM offset of the program's state block
constexpr uint32_t kRecOff = 0x1100;    // bank records (0x40 apart)
constexpr uint32_t kMagic = 0x57535431u;
constexpr uint32_t kTrailerOcp = 0x18701000u; // RX SRAM; C2H address 0x1000
// Live gain: byte i = i, in the trailer's page past the trailer. start() leaves the packet-buffer debug
// window on this page, so register kIgiTabReg + v reads v while the stream runs.
constexpr uint32_t kIgiTabOcp = kTrailerOcp + 0x800;
constexpr uint16_t kIgiTabReg = 0x8800;
constexpr uint32_t kBankCpu[2] = {0xB87A0000u, 0xB87B0000u};
constexpr uint32_t kBankC2h[2] = {0x16000u, 0x06000u}; // TXFF 0x20000 / 0x30000 aliases
constexpr uint8_t kSentinel[8] = {0xE1, 0xF1, 0x47, 0x5E, 0xA5, 0xA5, 0xA5, 0xA5}; // stream8822b.S

constexpr unsigned kStartRetries = 2;
constexpr uint32_t kStartGraceBanks = 4; // AnalogRX: late banks tolerated (dropped) at the start of a run
constexpr unsigned kMaxStrays = 256;     // fpvDROID: strays skipped within one bank before the run ends
// fpvDROID: the lengths of the stream's transfers: a data packet and a trailer with their descriptors, a whole
// transfer, and a packet short of its last 1016 bytes (BankAssembler::feed)
constexpr int kData = static_cast<int>(24 + Stream8822b::kChunk);
constexpr int kTrl = static_cast<int>(24 + Stream8822b::kTrailerPayload);
constexpr int kFull = 16384, kCut = 15360;
// fpvDROID: the most banks the chip's count of skipped banks, or of its pulses, moves from one trailer to the next
// (20 s of banks at 40 MS/s). Past it the trailer is not one the count can go by: a count that ran backwards is.
constexpr uint32_t kMaxSkips = 100000;

// fpvDROID: the slack in a bank's deadlines (adc_back5 in run()), in fifths of a us. kPartMargin5: for a packet taken
// unevenly. kBankSend5: how long a whole bank takes to go out at USB 3, part 0's start to the trailer (a Pixel 8 Pro
// at 40 MS/s: 168..181 us for 90 % of banks, median 173).
constexpr int32_t kPartMargin5 = 100; // 20 us
constexpr int32_t kBankSend5 = 825;   // 165 us
// Play RX (Uncle-Wade's fork, its wifi-sdr-0006): a trailer stamp further than this from when its bank was due is no
// time. Twice on an 8812BU at 40 MS/s (Windows) bank 8 of a run read "part 1 started 429280460 us after due": 2^31
// ticks less ~1 M, not a wrap (a wrap leaves the int32 differences right). Taken as lateness it ended the run, the 5th
// failed start in a row, so the receiver gave up. Here a late bank costs only itself (BankAssembler::mid_drop), but
// a stamp as far before its due time is not late, and the bank went on with times that are none (BankInfo::end_us,
// from which fpvDROID's Radio has when the bank was sampled).
constexpr int32_t kStampSane5 = 5 * 1000000; // 1 s

// Whether the stamps the framing goes by are times: when each data packet started and when the last had gone.
bool stamps_sane(const TrailerStamps &ts) {
  for (const uint32_t t5 : {ts.start5, ts.taken5[0], ts.taken5[1], ts.taken5[2], ts.end5}) {
    const int32_t since_due5 = static_cast<int32_t>(t5 - ts.target5);
    if (since_due5 < -kStampSane5 || since_due5 > kStampSane5)
      return false;
  }
  return true;
}

size_t chunk_off(int k) { return Stream8822b::kPrefix + static_cast<size_t>(k) * Stream8822b::kChunk; }

// fpvDROID: when the ADC is back at byte `at` of a bank, in fifths of a us after the bank is due: it is back at the
// bank's first byte (period - guard) after due, and goes through the bank in one period. Each deadline is this
// less some slack:
//  - data packet k may start until the ADC is back at its descriptor, at chunk_off(k) - 24, less kPartMargin5.
//    The chip takes a packet faster than the ADC writes one (16376 bytes in 38..49 us against 51 at 40 MS/s), so
//    a part that starts ahead of the ADC stays ahead. (That is the part's own bytes. While it goes out after
//    the ADC is back at the bank's first byte, the ADC's samples there are lost: BankInfo::stale two banks
//    on, and why the Receiver's guard is short at 40 MS/s);
//  - the bank may end until the ADC is back at its end, less kPartMargin5: after that the sentinel written behind
//    it would land on the next revolution's samples;
//  - the onboard program skips a bank that would start too late to go out whole before the ADC is back at its
//    first byte: that time less kBankSend5 (skip5 in run()).
int32_t adc_back5(uint32_t period5, int32_t guard5, size_t at) {
  return static_cast<int32_t>(period5) - guard5 + static_cast<int32_t>(at * period5 / Stream8822b::kBankBytes);
}

void desc(uint8_t *d, size_t payload) {
  std::memset(d, 0, 24);
  d[0] = static_cast<uint8_t>(payload & 0xFF);
  d[1] = static_cast<uint8_t>((payload >> 8) & 0x3F);
  d[3] = 0x80;  // OWN
  d[11] = 0x10; // C2H
}

std::string hex12(const uint8_t *p) {
  char b[40];
  for (int i = 0; i < 12; i++)
    std::snprintf(b + 3 * i, 4, "%02x%s", p[i], i < 11 ? "." : "");
  return b;
}

uint8_t fill(int bank, size_t i) { // synthetic pattern
  uint32_t x = static_cast<uint32_t>(i) * 0x9E3779B1u ^ (bank ? 0x5bd1e995u : 0x1b873593u);
  x ^= x >> 15;
  x *= 0x2c1b3c6du;
  return static_cast<uint8_t>(x >> 24);
}

// Where the CPU program got to, for a missed first packet: its DMEM state block (magic, seq, state,
// t_arm), the chip clock, the C2H trigger and the LA engine. fpvDROID: and the RX DMA registers the C2H wedge
// is known by (notes/c2h-wedge-handoff.md: r288 BIT7 overflow, r280 / r10c / r284 / r290 as left).
std::string chip_state(Reg &r, Cpu8822b &cpu) {
  try {
    const uint32_t now = r.r32(0x0568);
    uint32_t s[5];
    cpu.dmem_read(kStateOff, s, sizeof s);
    char b[320];
    std::snprintf(b, sizeof b,
                  "; magic %08x seq %u state %u t_arm %u now %u r294 %08x r7c0 %08x r288 %08x r284 %08x r280 %08x "
                  "r10c %08x r290 %08x",
                  s[0], s[1], s[2], s[4], now, r.r32(0x0294), r.r32(0x07C0), r.r32(0x0288), r.r32(0x0284),
                  r.r32(0x0280), r.r32(0x010C), r.r32(0x0290));
    return b;
  } catch (const std::exception &e) {
    return std::string("; state unreadable: ") + e.what();
  }
}

// fpvDROID: the C2H engine has wedged (FINDINGS §4, notes/c2h-wedge-handoff.md, signature (a)): no packet has come
// for a whole timeout, yet the request last written to 0x294 is still pending (BIT16). A working engine takes a
// request in ~40 us; this one never will. It depends on the USB 3 host: never on most, every few seconds on one AMD
// xHCI controller, every few seconds to minutes on a Pixel 8 Pro. A new start alone does not bring it back; unwedge()
// below does. Read twice, apart.
bool c2h_wedged(Reg &r) {
  try {
    if (!(r.r32(0x0294) & 0x10000u))
      return false;
    std::this_thread::sleep_for(std::chrono::milliseconds(2));
    return (r.r32(0x0294) & 0x10000u) != 0;
  } catch (...) {
    return false; // the chip does not answer: not this (an unplug, which the Receiver reports as Lost)
  }
}

// fpvDROID: what frees a wedged engine without opening the adapter again: the RX DMA enables in REG_CR
// (HCI_RXDMA_EN and RXDMA_EN, 0x100 bits 1 and 3) off and on. MEASURED on a Pixel 8 Pro at 20 MS/s, 93 wedges, each
// given one of nine candidates in turn and then a new start: this one brought the stream back 13 times of 13, and
// REG_CR = 0 and back 13 of 13; a new start alone, 0x294 = 0, RW_RELEASE_EN, RXPKT_RELEASE_POLL, the RXDMA mode and
// aggregation off and on, SET_INTERFACE and a USB port reset, 0 of 13 or 14 each. A wedged chip reads RXDMA_REQ
// (0x284 BIT19) clear where a streaming one has it set; the pulse sets it again. The onboard program gives the same
// pulse by itself, within the bank (StreamCfg::unwedge_us); this one is for a wedge that got past it.
void unwedge(Reg &r) {
  const uint16_t cr = r.r16(0x0100);
  r.w16(0x0100, static_cast<uint16_t>(cr & ~0x000Au));
  std::this_thread::sleep_for(std::chrono::milliseconds(2));
  r.w16(0x0100, cr);
}

} // namespace

BankAssembler::BankAssembler(const StreamCfg &c, StreamStats &st)
    : _c(c), _st(st), _period5(512u << c.la.rate_sel), _guard5(c.guard_us * 5),
      _lost_limit(std::max<uint32_t>(8, kLostRunUs * 5 / _period5)), _bank(Stream8822b::kBankBytes),
      _mend(2 * kFull), _had(std::max<uint32_t>(64, kLostSpanUs * 5 / _period5)) {
  desc(_data_desc, Stream8822b::kChunk);
  desc(_trl_desc, Stream8822b::kTrailerPayload);
}

int32_t BankAssembler::adc_back5(size_t at) const { return wsdr::adc_back5(_period5, _guard5, at); }

void BankAssembler::stray(const uint8_t *p, int n) {
  if (_st.strays < 8) {
    std::fprintf(stderr, "stream: stray bank %u part %d len %d:", _seq, _part, n);
    for (int i = 0; i < std::min(n, 24); i++)
      std::fprintf(stderr, " %02x", p[i]);
    std::fprintf(stderr, "\n");
  }
  _st.strays++;
  if (++_strays_here > kMaxStrays)
    throw std::runtime_error("framing: bank " + std::to_string(_seq) + ": more than " + std::to_string(kMaxStrays) +
                             " strays");
}

void BankAssembler::nothing_followed() {
  _held = false;
  stray(_mend.data(), kFull);
}

// One more bank this side has had: handed on, or lost (not one the chip skipped: lost()).
void BankAssembler::had(bool lost) {
  if (_had_n == _had.size())
    _had_lost -= _had[_had_at]; // the oldest of them goes
  else
    _had_n++;
  _had[_had_at] = lost;
  _had_lost += lost;
  if (++_had_at == _had.size())
    _had_at = 0;
}

// Banks this side has dropped since the last one it handed on. A slip costs one to three; a spell of broken
// packets on a throttled Pixel 8 Pro lost up to a quarter of its banks and still handed on the rest. kLostRunUs
// of them with nothing between is neither, and a new start then costs no more than going on.
// Nor is a stream that still hands on a bank now and then: each one begins that count again, and with one bank
// in fifty whole (fed to it: no phone's log has such a stream, the spells on record lost 9 to 27 % of their
// banks) the run went on for as long as it was fed, 98 % of it lost. An analog watch leaves such a stream by
// falling back to 20 MS/s; an HDZero watch has no other rate, and nothing but a new start to try. So the run also
// ends when more than kLostShare in a hundred of the banks of the last kLostSpanUs were lost: by this side, as
// above, for banks the chip skipped say that the host paused, not that the stream is broken. The ~475 banks a new
// start costs are then ones of which fewer than a tenth would have come. why, if not empty, ends the error: what
// the last of them was lost for, where the run's log would not otherwise say.
void BankAssembler::lost(uint32_t banks, const char *why) {
  _lost_run += banks;
  if (_lost_run > _lost_limit)
    throw std::runtime_error("framing: bank " + std::to_string(_seq) + ": " + std::to_string(_lost_run) +
                             " banks lost in a row" + why);
  for (uint32_t i = 0; i < banks; i++)
    had(true);
  if (_had_n == _had.size() && _had_lost * 100 > kLostShare * _had_n)
    throw std::runtime_error("framing: bank " + std::to_string(_seq) + ": " + std::to_string(_had_lost) +
                             " of the last " + std::to_string(_had_n) + " banks lost" + why);
}

// Play League: a bank the host collected too late mid-run (Windows pauses a bulk-IN read for a few hundred us now
// and then: ~1-3 a minute per adapter) used to end the run, and the restart cost far more than the bank. The bank is
// overrun either way - its trailer ends late, or the ADC overwrote a part's CPU-written descriptor before it
// shipped (right length, wrong descriptor) - and the stream carries on in step (the trailer's seq still checks), so
// drop just that bank, as at the start of a run. Banks are timestamped on arrival, so a dropped one leaves no time
// shift.
// fpvDROID: and so for each bank in turn, however close together they come: a new start does not end a spell of
// them (they came in clusters of 2 to 5 through one), it only adds its hole. Only lost() ends the run.
void BankAssembler::mid_drop(const std::string &why) {
  lost(1);
  _st.mid_drops++;
  if (_st.mid_drops <= 4 || _st.mid_drops % 50 == 0)
    std::fprintf(stderr, "stream: bank %u %s, dropped (%u this run)\n", _seq, why.c_str(), _st.mid_drops);
}

// The bank in hand cannot be handed on: dropped, unless it is already, as a late one is: among the first few of a
// run or mid-run. Its remaining packets are still read, so that the count of them stays in step.
void BankAssembler::drop(const std::string &why) {
  if (_late)
    return;
  _late = true;
  if (_seq >= kStartGraceBanks)
    mid_drop(why);
  else if (_st.start_late_skips++ < 4)
    std::fprintf(stderr, "stream: bank %u %s at the start of the run, dropped\n", _seq, why.c_str());
}

// A packet of the bank in hand came short of its end, so the bank cannot be completed.
void BankAssembler::drop_cut() {
  _st.cut++;
  drop("part " + std::to_string(_part) + " cut short");
}

// A trailer's number for its bank against the count kept here, and the chip's counts with it. True: the trailer
// is taken, and the count goes on from it. If it cannot be placed: with `must` the run ends (throws); without, it
// is left unread (false), as a short bank's trailer always was.
bool BankAssembler::count_from(const TrailerStamps &ts, bool must) {
  const uint32_t jump = ts.seq - _seq, skips = ts.skipped - _st.skipped, pulses = ts.pulses - _st.rx_pulses;
  enum class Is { Off, InStep, Skipped, Ahead, Before } is = Is::Off;
  if (skips <= kMaxSkips && pulses <= kMaxSkips) {
    if (jump == 0)
      is = Is::InStep;
    else if (jump == skips)
      is = Is::Skipped;
    else if (jump <= kMaxResync)
      is = Is::Ahead;
    else if (_untrailed && ts.seq + 1 == _seq)
      is = Is::Before;
  }
  if (is == Is::Off) {
    // A number behind the count, far ahead of it, or zero mid-run (MEASURED: 17 of 251 new starts on a Pixel 8 Pro,
    // cause not known), or counts that ran backwards: nothing says where the stream is.
    if (!must)
      return false;
    if (jump)
      throw std::runtime_error("trailer seq " + std::to_string(ts.seq) + " != " + std::to_string(_seq));
    throw std::runtime_error("trailer of bank " + std::to_string(_seq) + ": skipped " + std::to_string(ts.skipped) +
                             " after " + std::to_string(_st.skipped) + ", pulses " + std::to_string(ts.pulses) +
                             " after " + std::to_string(_st.rx_pulses));
  }
  if (is == Is::Skipped || is == Is::Ahead) {
    for (uint32_t i = 0; i < jump; i++) {
      _st.mid_drops++;
      if (_c.on_drop)
        _c.on_drop(_seq + i < kStartGraceBanks);
    }
  }
  if (is == Is::Skipped) {
    // The onboard program skipped banks it was too late for, and counts them in the trailer: this is the bank
    // after them, in step and on time again. Dropped banks to the caller, but none of this side's (lost()).
    if (ts.skipped <= 8 || ts.skipped % 500 < jump)
      std::fprintf(stderr, "stream: bank %u: the chip skipped %u bank(s) it was too late for (%u this run)\n",
                   ts.seq, jump, ts.skipped);
    _seq = ts.seq;
  } else if (is == Is::Ahead) {
    // More banks went by than the chip skipped: their packets and trailers were among the strays, or taken for
    // this bank's. What is in hand may be of several banks, so it goes with them, and the count is the trailer's.
    // MEASURED (as above): 40 of the 251, the trailer 1 to 6 banks ahead (once 25), none behind.
    // (Or fewer went by than it skipped: the count here was a bank ahead of the chip's, by a bank given up for
    // want of its trailer that was this one's beginning, a packet too many in it, and the chip skipped banks
    // before it. So the chip's count of skipped banks is not held against the step of its number: that would end
    // the run where every bank is accounted for. Whichever it was, the bank in hand is not handed on.)
    _st.resyncs++;
    if (_st.resyncs <= 4 || _st.resyncs % 50 == 0)
      std::fprintf(stderr, "stream: bank %u: the count was at %u, %u bank(s) went by unseen (%u slips this run)\n",
                   ts.seq, _seq, jump, _st.resyncs);
    _seq = ts.seq;
    lost(jump);
    drop("put together across them");
  } else if (is == Is::Before) {
    // The bank before was given up for want of its trailer (feed()), and here that trailer is: what came since
    // was still that bank's (a packet too many in it), counted as lost already. Or the bank before was a trailer
    // that came twice, counted as a bank of no packets, and this is the bank it was counted for. If what came
    // since was dropped as a bank of its own, that was no bank: its count is taken back (the caller has not heard
    // of it: end_bank()).
    if (_late)
      (_seq < kStartGraceBanks ? _st.start_late_skips : _st.mid_drops)--;
    _seq = ts.seq;
    _late = _counted = true;
  }
  // A bank that began where no trailer had been, or after one that could not be placed, is not handed on, whatever
  // its own trailer says: which of its packets the first one in hand was, or what the count was, is a guess
  // (feed()).
  if (_untrailed)
    drop("began without a trailer before it");
  _st.skipped = ts.skipped;
  if (pulses) { // the onboard program freed a stuck request (see SEND)
    if (ts.pulses <= 3 || ts.pulses % 200 == 0)
      std::fprintf(stderr, "stream: bank %u: the chip pulsed its RX DMA to free a stuck packet (%u this run, "
                           "%u packets put back together), the bank ended %.0f us after due\n",
                   _seq, ts.pulses, _st.mended, static_cast<int32_t>(ts.end5 - ts.target5) / 5.0);
    if (_c.on_unwedge)
      for (uint32_t i = 0; i < pulses; i++)
        _c.on_unwedge();
    _st.rx_pulses = ts.pulses;
  }
  return true;
}

// The trailer that ends the bank in hand: its number, then whether the bank went out in time.
bool BankAssembler::trailer(const uint8_t *pkt) {
  std::memcpy(_bank.data(), pkt + 24, Stream8822b::kPrefix);
  TrailerStamps ts;
  std::memcpy(&ts, pkt + 24 + Stream8822b::kPrefix, sizeof ts);
  count_from(ts, true);
  // Play RX (Uncle-Wade's fork, wifi-sdr-0006): stamps that are no time (stamps_sane) say nothing of when the bank
  // went out, so nothing is made of them. The bank is dropped here (0.2 ms at 40 MS/s), before it could be judged
  // late: not counted as one the host was late for (StreamStats::mid_drops), and no times of it reach the caller.
  // In gapped mode too, which the fork leaves out: there its times would still go on to the picture's delay. It is
  // a bank this side lost all the same (lost()): a stream whose stamps were all no time would hand on nothing, and
  // only a new start could mend it.
  if (!stamps_sane(ts)) {
    if (_st.bogus_stamps++ < 8 || _st.bogus_stamps % 100 == 0)
      std::fprintf(stderr, "stream: bank %u: a trailer stamp that is no time, dropped (%u this run): due %08x, "
                           "parts started %08x %08x %08x %08x, taken %08x, ended %08x (fifths of a us)\n",
                   _seq, _st.bogus_stamps, ts.target5, ts.start5, ts.taken5[0], ts.taken5[1], ts.taken5[2],
                   ts.taken5[3], ts.end5);
    if (!_late) {
      _late = true;
      if (_seq >= kStartGraceBanks)
        lost(1, ", the last for a trailer stamp that is no time");
    }
    return end_bank();
  }
  const int32_t end5 = static_cast<int32_t>(ts.end5 - ts.target5);
  _bi.late_us = static_cast<int32_t>(ts.start5 - ts.target5) / 5.0;
  _bi.ship_us = static_cast<int32_t>(ts.end5 - ts.start5) / 5.0;
  _bi.end_us = end5 / 5.0;
  // fpvDROID: late is a part that started after the ADC came back to it, or a bank that ended after the ADC
  // came back to its end (adc_back5). Before, late was a bank that ended after the ADC came back to its
  // first byte: that dropped every bank of a host whose banks take a little longer to go out (an LG G7+ at
  // 40 MS/s), though each of their parts was read out ahead of the ADC.
  std::string late_why;
  for (int k = 0; k < 4 && late_why.empty(); k++) {
    const int32_t at5 = static_cast<int32_t>((k == 0 ? ts.start5 : ts.taken5[k - 1]) - ts.target5);
    if (at5 > adc_back5(chunk_off(k) - 24) - kPartMargin5)
      late_why = "part " + std::to_string(k) + " started " + std::to_string(at5 / 5) + " us after due";
  }
  if (late_why.empty() && end5 > adc_back5(Stream8822b::kBankBytes) - kPartMargin5)
    late_why = "ended " + std::to_string(static_cast<int>(_bi.end_us)) + " us after due";
  if (!_c.gapped && !late_why.empty()) { // gapped: the LA is stopped while a bank ships
    // AnalogRX: behind a USB hub the first bank of a run ships ~190 us late every time (the hub's
    // downstream link waking up), and the run used to fail on it, restart, and fail again for ever.
    // A late bank among the first few is dropped (its samples are partly overwritten); Play League: and so is
    // one mid-run (see mid_drop).
    if (_seq < kStartGraceBanks) {
      _late = true;
      if (_st.start_late_skips++ < 4)
        std::fprintf(stderr, "stream: bank %u %s at the start of the run, dropped\n", _seq, late_why.c_str());
    } else if (!_late) {
      mid_drop(late_why);
      _late = true;
    }
  }
  return end_bank();
}

// The bank in hand has ended: handed on (true), or not (AnalogRX: a late bank at the start of the run; fpvDROID: nor
// one dropped mid-run; either way the caller hears of it now). The next one begins.
bool BankAssembler::end_bank() {
  const int b = _c.gapped ? 0 : static_cast<int>(_seq & 1);
  const bool whole = !_late;
  if (whole) {
    _bi.seq = _seq;
    _bi.bank = b;
    // CPU-written windows: descriptors ([104,128) and the 24 bytes before chunks 1..3) and the
    // sentinel in the last sample. In live data the ADC must have overwritten all of them.
    const uint8_t *tail = _bank.data() + Stream8822b::kBankBytes - 8;
    if (_c.synthetic) {
      for (size_t i = 0; i < Stream8822b::kBankBytes - 8 && !_bi.pattern_bad; i++) {
        bool win = false;
        for (int k = 0; k < 4; k++)
          win |= i >= chunk_off(k) - 24 && i < chunk_off(k);
        _bi.pattern_bad = !win && _bank[i] != fill(b, i);
      }
    } else if (_seen[b]) {
      for (int k = 0; k < 4; k++)
        _bi.stale |= std::memcmp(_bank.data() + chunk_off(k) - 24, _data_desc, 12) == 0;
      _bi.stale |= std::memcmp(tail, kSentinel, 8) == 0;
    }
    _st.banks++;
    _st.stale += _bi.stale;
    _st.pattern_bad += _bi.pattern_bad;
    _st.late_max_us = std::max(_st.late_max_us, _bi.late_us);
    _st.ship_max_us = std::max(_st.ship_max_us, _bi.ship_us);
    _st.end_max_us = std::max(_st.end_max_us, _bi.end_us);
    _out = _bi;
    _lost_run = 0;
    had(false);
  } else if (!_counted && _c.on_drop) {
    _c.on_drop(_seq < kStartGraceBanks);
  }
  _seen[b] = true;
  _seq++;
  _part = 0;
  _late = _counted = _untrailed = false;
  _strays_here = 0;
  _bi = BankInfo{};
  return whole;
}

bool BankAssembler::feed(const uint8_t *data, int len) {
  // fpvDROID: a data packet can come with K bytes before it, K a multiple of the 1024-byte USB packet: a full
  // 16384-byte transfer with the packet's descriptor at K, and one of K - 8 bytes with the rest. Two things do
  // that (MEASURED on a Pixel 8 Pro at 20 MS/s; 10 of the odd ones recorded, the stream in step after each):
  //  - the onboard program freed the packet with an RX DMA pulse (SEND in stream8822b.S), and the K bytes are
  //    what had left the chip by then, the packet's own start: then all of it comes again. K is 8192 for a
  //    wedged packet (97 % of the wedges are at a bank's first packet, and the bank still ends inside its
  //    time, ~275 us after due of the 390 allowed), and 6144, 13312 or 14336 were seen where the pulse came on
  //    a packet that was only slow. The packet at K is whole.
  //  - the packet before came short of its last 1016 bytes (the chip, no pulse about it), so nothing ended its
  //    transfer and the next packet ran on in it: K is 15360 and the bytes before K are not the packet's
  //    start. The bank cannot be completed and is dropped; the packet at K is the next one, whole.
  // Before, only K = 8192 was put right, and each of the others cost a new start (2 to 10 a minute).
  // So a full transfer is kept back (_held) until the next one shows which it was.
  if (_held) {
    _held = false;
    const int k = len + 8;
    if (k >= 1024 && k <= kCut && k % 1024 == 0 && std::memcmp(_mend.data() + k, _data_desc, 12) == 0) {
      std::memcpy(_mend.data() + kFull, data, static_cast<size_t>(len));
      // (the second only ever with K = 15360, and not at a bank's last data packet, which the trailer follows)
      if (k != kCut || _part == 3 ||
          std::memcmp(_mend.data(), _mend.data() + k, static_cast<size_t>(kFull - k)) == 0) {
        _st.mended++; // its own start, then all of it
        if (k != 8192 && (++_odd_k <= 4 || _odd_k % 50 == 0))
          std::fprintf(stderr, "stream: bank %u part %d: the packet came with its first %d bytes twice, put back "
                               "together (%u such this run)\n", _seq, _part, k, _odd_k);
      } else { // the packet before, cut short, then this one: the next part
        drop_cut();
        _part++;
      }
      std::memcpy(_bank.data() + chunk_off(_part), _mend.data() + k + 24, Stream8822b::kChunk);
      _part++;
      return false;
    }
    // not that: the full transfer was a stray, and the one in hand is looked at afresh
    stray(_mend.data(), kFull);
  }
  // fpvDROID: a trailer is a short USB packet, so it always ends its transfer, but it need not begin it: when
  // what went before it ended on a 1024-byte USB packet, that ran on into the trailer's transfer (as a part 3 cut
  // at 15360 was recorded doing: 15552 bytes). MEASURED on a Pixel 8 Pro at 40 MS/s: seven of the strays logged
  // straight before a new start for a data packet where a trailer was due were K x 1024 + 192 bytes long (1216,
  // 2240, 6336, 8384, 9408, 11456, 12480; three began with a data packet's descriptor), and no other stray of those
  // spells ended 192 past a multiple of 1024. (A stray's first 24 bytes are logged: the trailer at their end is
  // inferred.) The trailer is the bank's all the same. The bank is dropped, for it lacks what was cut or has bytes
  // nothing accounts for, and the count stays in step.
  const int before = len - kTrl;
  const bool tail = before >= 1024 && before % 1024 == 0 && std::memcmp(data + before, _trl_desc, 12) == 0;
  // fpvDROID: nor is a transfer of no length a packet of the stream can have one of its packets, whatever its
  // byte 11 says: a data packet, a trailer, or the full transfer that starts a packet with bytes before it.
  // MEASURED on a Pixel 8 Pro at 40 MS/s, 11 new starts in 3 minutes recorded: three were a 134..138-byte packet
  // that is none of the stream's (the same bytes each time, 0b b4 82 cd ...) and happens to have that bit set,
  // and after a pause of the host come bare 24-byte descriptors and pieces of packets. Skipped, the bank they
  // were in comes one part short and is dropped as any such bank; the run goes on. More than kMaxStrays in one
  // bank still ends it.
  const bool c2h = len >= 24 && (data[11] & 0x10);
  if (!tail && (!c2h || (len != kData && len != kTrl && len != kFull))) {
    stray(data, len);
    return false;
  }
  if (tail) {
    if (_part < 4 && std::memcmp(data, _data_desc, 12) == 0) {
      drop_cut();
    } else {
      stray(data, before);
      drop("came with " + std::to_string(before) + " bytes before its trailer");
    }
    return trailer(data + before);
  }
  const bool is_trailer = len == kTrl && std::memcmp(data, _trl_desc, 12) == 0;
  // AnalogRX: the late start (above) overruns the next bank too; the chip then sends that bank's trailer
  // early, one 16 KiB part short. Within the first banks of a run, drop the incomplete bank and go on.
  // Play League: mid-run the same overrun is dropped too (see mid_drop), once per bank.
  // fpvDROID: its number is read all the same, where it says how far the stream has got: a short bank often
  // follows banks that went by unseen, and the count is then right for the bank after it.
  if (_part < 4 && is_trailer) {
    const bool at_start = _seq < kStartGraceBanks; // (by the count as it stood: banks skipped before it are not)
    TrailerStamps ts;
    std::memcpy(&ts, data + 24 + Stream8822b::kPrefix, sizeof ts);
    const bool placed = count_from(ts, false);
    if (_counted) {
      // (the trailer of the bank before, which is counted: count_from())
    } else if (at_start) {
      if (_st.start_late_skips++ < 4)
        std::fprintf(stderr, "stream: bank %u short (%d of 4 parts) at the start of the run, dropped\n", _seq, _part);
    } else if (!_late) {
      mid_drop("short (" + std::to_string(_part) + " of 4 parts)");
    }
    _late = true;
    end_bank();
    if (!placed) {
      // Its number could not be placed, and the count has gone on by one all the same: by a bank too many if this
      // was a trailer that came twice, which reads as a bank of no packets. So the count is a guess, as it is
      // after a bank without a trailer: the next bank is not handed on, and its trailer puts the count right,
      // also where it is the one this was taken for (count_from()). Else a later bank that came without its
      // trailer could end on the trailer of the one after it with the count, a bank ahead, agreeing by chance.
      _st.resyncs++;
      if (_st.resyncs <= 4 || _st.resyncs % 50 == 0)
        std::fprintf(stderr, "stream: bank %u: a short bank's trailer, numbered %u, is not the count's (%u slips "
                             "this run)\n", _seq - 1, ts.seq, _st.resyncs);
      _untrailed = true;
    }
    return false;
  }
  // fpvDROID: a data packet that is byte for byte the one before it in its bank is that packet sent again (what a
  // pulse does that falls on a packet just as it has gone), not the next one: skipped, and the bank goes on with
  // the packets it has. Taken for the next, it stands in a lost packet's place and the bank passes for whole with
  // a quarter of it wrong: of the faults fed to the framing at random, the one that got a wrong bank out. The
  // whole packet is compared, which costs no more than its first bytes (the next packet's differ at once).
  // Samples do not come twice. MEASURED on five recordings of the app's, both antennas, an empty channel and weak
  // signals among them, 351,558 packets: none began with even the two samples that the packet before it began
  // with (fpvDROID's patches/c2h-wedge.md, "A framing fault costs its bank").
  if (_part >= 1 && len == kData && std::memcmp(data, _data_desc, 12) == 0 &&
      std::memcmp(data + 24, _bank.data() + chunk_off(_part - 1), Stream8822b::kChunk) == 0) {
    if (++_again <= 4 || _again % 50 == 0)
      std::fprintf(stderr, "stream: bank %u part %d: the packet before it came again, skipped (%u such this run)\n",
                   _seq, _part, _again);
    stray(data, len);
    return false;
  }
  if (_part == 4) {
    if (is_trailer)
      return trailer(data);
    // fpvDROID: a packet where the bank's trailer is due. MEASURED: 168 of the 251 new starts above. The trailer
    // went with a stray (as the ones above did before they were looked for), or the bank had a packet too many
    // that was not the one before it over again. Either way the bank cannot be checked and is dropped. What is in
    // hand is taken for the next bank's first packet, so that the count of packets goes on, but that is a guess:
    // the next bank is not handed on either (count_from), and the stream is in step again from its trailer. Two
    // banks, where a new start cost ~475.
    if (len != kData && len != kFull)
      throw std::runtime_error("framing: bank " + std::to_string(_seq) + " part 4 len " + std::to_string(len) +
                               " desc " + hex12(data));
    drop("ended without its trailer");
    _st.resyncs++;
    end_bank();
    _untrailed = true;
  }
  if (len == kFull) {
    std::memcpy(_mend.data(), data, kFull);
    _held = true;
    return false;
  }
  if (len != kData || std::memcmp(data, _data_desc, 12) != 0) {
    // Play League: a data part of the right length whose descriptor the ADC overwrote (an overrun, see
    // mid_drop): keep reading the bank's parts so the stream stays in step, then drop the bank.
    if (len != kData || _seq < kStartGraceBanks)
      throw std::runtime_error("framing: bank " + std::to_string(_seq) + " part " + std::to_string(_part) +
                               " len " + std::to_string(len) + " desc " + hex12(data));
    if (!_late)
      mid_drop("part " + std::to_string(_part) + " overwritten (" + hex12(data) + ")");
    _late = true;
  }
  std::memcpy(_bank.data() + chunk_off(_part), data + 24, Stream8822b::kChunk);
  _part++;
  return false;
}

StreamStats Stream8822b::run(const std::function<bool(const uint8_t *, const BankInfo &)> &on_bank,
                             const std::atomic<bool> *stop) {
  StreamStats st;
  if (_c.gapped && _c.synthetic) {
    st.error = "gapped mode needs live data";
    return st;
  }
  Reg &r = _s.reg();
  std::optional<C2hRxPath> rx; // its constructor reads registers: built inside the try (unplug -> error)
  La8822b la(r);
  Cpu8822b cpu(r);
  InOrderReader rd(_s.handle(), _s.context(), _c.depth);
  rd.time(_c.time_reader);
  ReaderTally told; // fpvDROID: the reader's tally as the last bank delivered had it (BankInfo::polls)
  // fpvDROID: how late a bank may start before the onboard program skips it: with the guards the Receiver sets, 36 us
  // at 40 MS/s and ~225 us at 20 MS/s (0: never; so in gapped mode, where every round starts afresh). A bank that
  // starts later has parts going out after the ADC is back in it, and the chip often sends such a part short; a pause
  // leaves several banks in a row late, each then a bank lost. Skipped at once, it costs one bank and the next is on
  // time. The measurements are in fpvDROID's patches/c2h-wedge.md.
  const uint32_t period5 = 512u << _c.la.rate_sel;
  const int32_t guard5 = _c.guard_us * 5;
  const uint32_t skip5 = _c.skip_late && !_c.gapped
                             ? static_cast<uint32_t>(std::max(1, adc_back5(period5, guard5, 0) - kBankSend5))
                             : 0;

  uint8_t data_desc[24], trl_desc[24];
  desc(data_desc, kChunk);
  desc(trl_desc, kTrailerPayload);
  const auto t0 = clk::now();
  // Live gain. While the streamer runs the chip executes most register writes with the data of the last
  // control-IN transfer instead of the data sent (MEASURED: a blind write landed about 1 time in 5), so a
  // write is preceded by a read of the wanted byte from the table (it lands as that byte either way) and
  // followed by a read-back. One transfer per bank: five in one bank made a bank miss its deadline
  // (MEASURED, 1 change in 27). With both paths' bytes alike (bit 7 kept per register) one table read
  // serves both writes, as a control-OUT leaves the last IN data alone, so path B follows path A one
  // bank later instead of three.
  struct {
    uint16_t reg;
    uint8_t keep; // bit 7 of the byte, not IGI
  } igi_reg[2] = {{0x0C50, 0}, {0x0E50, 0}};
  enum class Op : uint8_t { Tab, Write, Check };
  struct Step {
    Op op;
    uint8_t reg; // igi_reg index
  };
  static constexpr Step kBoth[] = {{Op::Tab, 0}, {Op::Write, 0}, {Op::Write, 1}, {Op::Check, 0}, {Op::Check, 1}};
  static constexpr Step kEach[] = {{Op::Tab, 0}, {Op::Write, 0}, {Op::Check, 0},
                                   {Op::Tab, 1}, {Op::Write, 1}, {Op::Check, 1}};
  const bool live = _c.live_igi && _c.la.igi >= 0 && !_c.gapped && !_c.synthetic;
  std::span<const Step> prog = kBoth;
  int live_ph = -1, live_want = 0, live_applied = 0, live_fails = 0;
  // Which banks have the new gain. A write lands while the chip captures a bank past the one just
  // delivered: the next, or later by the banks already shipped and waiting in the ring (5 transfers
  // each), plus one shipping and one capturing. Banks from the first write up to that bound for the
  // last write may be mixed (BankInfo::igi -1).
  bool mixed = false;
  uint64_t write_bound = 0; // first bank captured after the latest write
  const auto live_gain = [&](uint64_t seq) {
    if (live_ph < 0) {
      const int w = _c.live_igi->load(std::memory_order_relaxed) & 0x7F;
      if (w == live_applied)
        return;
      live_want = w;
      live_ph = live_fails = 0;
    }
    const Step &op = prog[live_ph];
    const auto &g = igi_reg[op.reg];
    const uint8_t v = static_cast<uint8_t>(live_want | g.keep);
    try {
      switch (op.op) {
      case Op::Tab:
        r.r8(static_cast<uint16_t>(kIgiTabReg + v));
        live_ph++;
        break;
      case Op::Write:
        r.w8(g.reg, v);
        mixed = true;
        write_bound = seq + rd.ready() / 5 + 3;
        live_ph++;
        break;
      case Op::Check:
        if (r.r8(g.reg) == v) {
          if (++live_ph == static_cast<int>(prog.size())) {
            live_applied = live_want;
            live_ph = -1;
          }
          break;
        }
        if (++live_fails > 16)
          throw std::runtime_error("live gain: the IGI write does not hold"); // a restart sets it (la.igi)
        while (prog[live_ph].op != Op::Tab) // again from this register's table read
          live_ph--;
      }
    } catch (const UsbError &) {
      // MEASURED (Quest 3S, 2026-12-01: 3 in 16 min of watching): the chip refuses one of these transfers now
      // and then (LIBUSB_ERROR_PIPE) while the stream goes on. The same transfer again with the next bank:
      // ending the stream for it cost 0.8 s of picture.
      if (++live_fails > 16)
        throw;
      if (_c.gain_retries)
        ++*_c.gain_retries;
    }
  };
  // The gain of a bank just delivered, before live_gain() acts on it.
  const auto bank_gain = [&](uint64_t seq) {
    if (mixed && live_ph < 0 && seq >= write_bound)
      mixed = false;
    return mixed ? -1 : live_applied;
  };
  // The whole start sequence; repeatable (load() halts and platform-resets the CPU first).
  const auto start = [&](bool rxdma_cycle = false) {
    cpu.load(stream8822b_bin, stream8822b_bin_len);
    // MEASURED (2026-11-30, USB 3, ~1 per 25-90 s at any rate): the MAC RX DMA can wedge mid-transfer;
    // bulk-IN then gets nothing, and a CPU reload does not bring it back (a re-open did). Cycling
    // RXDMA_EN (REG_CR bit 3) with the CPU halted does: 6 of 6 (`wsdr_probe stallfix`); HCI_RXDMA_EN
    // (bit 1) or clearing the C2H request (0x294) did not. Only on a start retry (a wedged chip's
    // starts all miss the first packet): cycled on every start, 23-30 of 200 sweep starts needed a
    // retry against 0 of 200 without.
    if (rxdma_cycle) {
      const uint8_t cr = r.r8(0x0100);
      r.w8(0x0100, static_cast<uint8_t>(cr & ~0x08));
      r.w8(0x0100, cr);
    }
    rx->apply(true); // MAC RX on, no frames accepted: the LA writer needs it
    la.configure(_c.la);
    for (auto &g : igi_reg)
      g.keep = r.r8(g.reg) & 0x80;
    prog = igi_reg[0].keep == igi_reg[1].keep ? std::span<const Step>(kBoth) : std::span<const Step>(kEach);
    live_ph = -1;
    live_applied = _c.la.igi;
    mixed = false;
    if (_c.synthetic) {
      std::vector<uint8_t> pat(kBankBytes);
      for (int b = 0; b < 2; b++) {
        for (size_t i = 0; i < kBankBytes; i++)
          pat[i] = fill(b, i);
        r.sram_write(La8822b::kRingOcp + static_cast<uint32_t>(b) * kBankBytes, pat.data(), pat.size());
      }
    }
    uint8_t trl[24 + kTrailerPayload] = {};
    std::memcpy(trl, trl_desc, 24);
    r.sram_write(kTrailerOcp, trl, sizeof trl);

    // fpvDROID: five more words: the wait before an RX DMA pulse (StreamCfg::unwedge_us, 0 for none), the
    // program's own note of when a request was written, its count of pulses, how late a bank may start before the
    // program skips it (skip5), and its count of banks skipped
    uint32_t state[15] = {0, 0, 0, 0, 0, _c.synthetic ? 0u : 1u, period5, static_cast<uint32_t>(guard5), 0,
                          _c.gapped ? 1u : 0u, _c.unwedge_us, 0, 0, skip5, 0};
    std::memcpy(&state[8], data_desc, 4);
    cpu.dmem_write(kStateOff, state, sizeof state);
    uint32_t rec[2][16] = {};
    for (int b = 0; b < 2; b++) {
      rec[b][0] = kBankCpu[b];
      for (int k = 0; k < 4; k++) {
        const uint32_t d = static_cast<uint32_t>(chunk_off(k) - 24);
        rec[b][1 + 2 * k] = kBankCpu[b] + d;
        rec[b][2 + 2 * k] = c2h_request(kBankC2h[b] + d);
      }
    }
    cpu.dmem_write(kRecOff, rec, sizeof rec);
    { // the last SRAM access before the CPU starts: it leaves the debug window on the table's page
      uint8_t tab[256];
      for (int i = 0; i < 256; i++)
        tab[i] = static_cast<uint8_t>(i);
      r.sram_write(kIgiTabOcp, tab, sizeof tab);
    }

    rd.start();
    st.depth = static_cast<unsigned>(rd.depth());
    rd.drain(10);  // fpvDROID: was 30 ms; a packet ships in ~40 us (see the Receiver's pause between starts)
    cpu.start();
    // Now and then (~1 start in 30, issue #2) the CPU stalls at its first MAC-register access (the LA
    // arm) until the host itself reads the MAC block; a read of 0x0003 or 0x0080 does not release it.
    // MEASURED: a stalled CPU armed exactly at the host's next 0x0568 read, ~20 ms later; polling
    // 0x7C0 from here on, 0 stalls in ~3000 starts against 47 in 1088 without (armed by the 1st read
    // in 97 %, else the 2nd).
    // Bounded: a synthetic run never arms, and in gapped mode the CPU may stop the LA again.
    const auto p0 = clk::now();
    while (r.r8(0x07C0) != 0xCB && clk::now() - p0 < std::chrono::milliseconds(1)) {
    }
  };
  // rd.next in slices of at most 20 ms, so that a stop request ends a long wait early.
  const auto next = [&](InOrderReader::Done &d, unsigned ms) {
    for (unsigned waited = 0;; waited += 20) {
      if (rd.next(d, std::min(20u, ms - waited)))
        return true;
      if (waited + 20 >= ms || (stop && *stop))
        return false;
    }
  };
  // The first bank is due one period + guard after the start. If it does not come within a few
  // periods, start again (a stalled start used to cost the 200 ms pkt_timeout_ms and a Receiver
  // restart); the last attempt waits the full pkt_timeout_ms before calling it a fault.
  const unsigned first_ms =
      std::max(20u, static_cast<unsigned>((4 * period_us() + std::max(_c.guard_us, 0)) / 1000));
  try {
    rx.emplace(r);
    la.snapshot(); // before cpu.load(): its SRAM writes move the debug window (0x0106 / 0x0140)
    start();

    // fpvDROID: the transfers go to the assembler one by one, and a bank comes out of it whole or is counted as
    // dropped there (BankAssembler in stream88xx.h). What is left here is the waiting: the first packet of a run,
    // the wedge, a stop.
    BankAssembler as(_c, st);
    for (;;) {
      const bool first = as.seq() == 0 && as.part() == 0;
      if (stop && *stop && as.part() == 0 && !as.holding())
        break;
      InOrderReader::Done d;
      // (a transfer kept back by the assembler is waited on as any packet mid-run is)
      const bool retry = first && !as.holding() && st.start_retries < kStartRetries;
      if (!next(d, retry ? first_ms : _c.pkt_timeout_ms)) {
        if (stop && *stop)
          break;
        if (as.holding()) {
          as.nothing_followed();
          continue;
        }
        // fpvDROID: the C2H wedge (see c2h_wedged; wifi-sdr's FINDINGS call it the RX-DMA stall), said so at once,
        // ahead of the start retry below, which would cycle RXDMA_EN for it in place: run() pulses the RX DMA on
        // its way out instead (unwedge) and the Receiver starts once more; wedged again before a bank came, it
        // gives up (RxGaveUp::Wedged) and its owner opens the adapter again
        if (c2h_wedged(r)) {
          st.wedged = true;
          throw std::runtime_error("C2H wedged (bank " + std::to_string(as.seq()) + " part " +
                                   std::to_string(as.part()) + ")" + chip_state(r, cpu));
        }
        // fpvDROID: the chip's state for a run's first packet only. wifi-sdr reads it mid-stream too, for the stall,
        // whose message above has it already; for any other fault mid-stream its dozen reads would only add to the
        // restart's hole.
        const std::string why = first ? chip_state(r, cpu) : "";
        if (retry) {
          std::fprintf(stderr, "stream: no first packet in %u ms, starting again%s\n", first_ms, why.c_str());
          st.start_retries++;
          cpu.halt();
          rd.stop();
          start(true);
          continue;
        }
        throw std::runtime_error("no packet within timeout (bank " + std::to_string(as.seq()) + " part " +
                                 std::to_string(as.part()) + ")" + why);
      }
      if (d.status != LIBUSB_TRANSFER_COMPLETED)
        throw std::runtime_error("bulk-IN status " + std::to_string(d.status));
      const bool whole = as.feed(d.data, d.len);
      rd.release();
      if (!whole)
        continue;
      BankInfo bi = as.info();
      bi.igi = bank_gain(bi.seq);
      if (live)
        live_gain(bi.seq);
      const ReaderTally tally = rd.tally();
      bi.polls = static_cast<unsigned>(tally.polls - told.polls);
      bi.submit_ns = static_cast<unsigned>(tally.submit_ns - told.submit_ns);
      bi.pass_ns = static_cast<unsigned>(tally.pass_ns - told.pass_ns);
      told = tally;
      if (!on_bank(as.bank(), bi))
        break;
    }
  } catch (const std::exception &e) {
    st.error = e.what();
  }
  st.wall_s = std::chrono::duration<double>(clk::now() - t0).count();
  try {
    cpu.halt();
  } catch (...) {
  }
  rd.stop();
  if (st.wedged) { // fpvDROID: free the engine for the next start; the Receiver allows that start one try
    try {
      unwedge(r);
    } catch (...) {
    }
  }
  la.restore();
  if (rx)
    rx->restore();
  return st;
}

} // namespace wsdr
