// SPDX-License-Identifier: GPL-2.0-only
#pragma once
#include "stream88xx.h"

#include <algorithm>
#include <array>
#include <complex>
#include <cstring>
#include <vector>

namespace phonevisual {

inline void bridge_iq(std::vector<std::complex<float>> &iq, size_t first, size_t count) {
    // Replace only samples occupied by the known transport marker. Preserve phase
    // slope at an edge, or use the slope on both sides to unwrap an interior gap.
    const size_t after = first + count;
    if (after > iq.size()) return;
    if (first < 2) {
        if (after + 1 >= iq.size()) return;
        const float delta = std::arg(iq[after + 1] * std::conj(iq[after]));
        const auto step = std::polar(1.0f, -delta);
        auto value = iq[after];
        for (size_t i = after; i > first;) iq[--i] = value *= step;
        return;
    }
    const auto left = iq[first - 1];
    const float prior = std::arg(left * std::conj(iq[first - 2]));
    if (after == iq.size()) {
        const auto step = std::polar(1.0f, prior);
        auto value = left;
        for (size_t i = first; i < after; ++i) iq[i] = value *= step;
        return;
    }
    const auto right = iq[after];
    const float next = after + 1 < iq.size() ? std::arg(iq[after + 1] * std::conj(right)) : prior;
    constexpr float turn = 6.28318530718f;
    const float steps = static_cast<float>(count + 1);
    const float wrapped = std::arg(right * std::conj(left));
    const float delta = (wrapped + turn * std::round(((prior + next) * 0.5f * steps - wrapped) / turn)) / steps;
    const float a = std::abs(left), b = std::abs(right);
    const float angle = std::arg(left);
    for (size_t i = 0; i < count; ++i) {
        const float t = static_cast<float>(i + 1);
        iq[first + i] = std::polar(a + (b - a) * (t / steps), angle + delta * t);
    }
}

inline void conceal_transport_markers(const std::vector<uint8_t> &raw, std::vector<std::complex<float>> &iq) {
    using Stream = wsdr::Stream8822b;
    if (raw.size() != Stream::kBankBytes || iq.size() != Stream::kBankSamples) return;
    // The marker comparison and positions mirror BankAssembler::end_bank.
    constexpr std::array<uint8_t, 12> descriptor{
        Stream::kChunk & 0xff, (Stream::kChunk >> 8) & 0x3f, 0, 0x80, 0, 0, 0, 0, 0, 0, 0, 0x10};
    constexpr std::array<uint8_t, 8> sentinel{0xe1, 0xf1, 0x47, 0x5e, 0xa5, 0xa5, 0xa5, 0xa5};
    for (size_t part = 0; part < 4; ++part) {
        const size_t at = Stream::kPrefix + part * Stream::kChunk - 24;
        if (std::memcmp(raw.data() + at, descriptor.data(), descriptor.size()) == 0) {
            if (part == 0) bridge_iq(iq, 0, (at + 24) / 8);
            else bridge_iq(iq, at / 8, 24 / 8);
        }
    }
    if (std::memcmp(raw.data() + raw.size() - 8, sentinel.data(), sentinel.size()) == 0)
        bridge_iq(iq, iq.size() - 1, 1);
}

} // namespace phonevisual
