#include "ofdm.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <numbers>

namespace ofdm {
using Complex = std::complex<float>;
constexpr float tau = 2 * std::numbers::pi_v<float>;

void generate(Complex* out, int64_t start, int count) {
    constexpr int length = 64, prefix = 16;
    thread_local std::array<Complex, length> symbol;
    thread_local int64_t previous = -1;
    for (int i = 0; i < count; ++i) {
        const int64_t time = start + i;
        const int64_t index = time / (length + prefix);
        if (index != previous) {
            for (int n = 0; n < length; ++n) {
                Complex sample{};
                for (int k = -12; k <= 12; ++k) {
                    if (k == 0) continue;
                    const uint32_t bits = static_cast<uint32_t>(index) * 2654435761u
                        ^ static_cast<uint32_t>(k) * 2246822519u;
                    const float angle = tau * (k * n / float(length) + ((bits ^ (bits >> 15)) & 3) * .25f);
                    sample += std::polar(.035f, angle);
                }
                symbol[n] = sample;
            }
            previous = index;
        }
        out[i] = symbol[(time % (length + prefix) + length - prefix) % length];
    }
}

float cyclicPrefixScore(const Complex* in, int n) {
    constexpr int length = 64, prefix = 16, period = length + prefix;
    float best = 0;
    for (int offset = 0; offset < period; ++offset) {
        Complex correlation{};
        float first = 0, second = 0;
        for (int pos = offset; pos + period <= n; pos += period) {
            for (int i = pos; i < pos + prefix; ++i) {
                correlation += std::conj(in[i]) * in[i + length];
                first += std::norm(in[i]);
                second += std::norm(in[i + length]);
            }
        }
        best = std::max(best, std::abs(correlation) / std::sqrt(first * second + 1e-20f));
    }
    return best;
}
}
