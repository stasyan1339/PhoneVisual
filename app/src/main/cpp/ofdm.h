#pragma once
#include <complex>
#include <cstdint>

namespace ofdm {
void generate(std::complex<float>* out, int64_t start, int count);
float cyclicPrefixScore(const std::complex<float>* in, int n);
}
