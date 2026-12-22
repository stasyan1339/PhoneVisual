#include <jni.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <vector>

namespace {
constexpr float deviation = .8f;
using IQ = std::complex<float>;

class MonochromeDecoder {
public:
    MonochromeDecoder(std::vector<jint>& output, int width, int height, int lineLength)
        : output(output), width(width), height(height), lineLength(lineLength) {}

    void sample(IQ iq) {
        const float cvbs = std::arg(iq * std::conj(previous)) / deviation;
        previous = iq;
        if (cvbs < -.18f) {
            if (++syncWidth == lineLength / 4) line = -1;
            return;
        }
        if (syncWidth >= lineLength / 20) {
            if (syncWidth < lineLength / 8) ++line;
            elapsed = syncWidth;
        }
        syncWidth = 0;
        const int time = elapsed++ - lineLength * 11 / 64;
        const int activeLength = lineLength * 52 / 64;
        if (line < 0 || line >= height || time < 0 || time >= activeLength) return;
        const int x = time * width / activeLength;
        const auto level = static_cast<unsigned>(std::clamp(cvbs, 0.f, 1.f) * 255 + .5f);
        output[line * width + x] = static_cast<jint>(0xff000000u | level * 0x010101u);
    }

private:
    std::vector<jint>& output;
    int width, height, lineLength;
    int syncWidth = 0, line = -1, elapsed = 0;
    IQ previous{1, 0};
};

const auto rotations = [] {
    // Voltage indices 0..255, followed by blanking and the negative sync tip.
    std::array<IQ, 258> result{};
    for (int i = 0; i < 256; ++i) result[i] = std::polar(1.f, deviation * i / 255);
    result[256] = IQ(1, 0);
    result[257] = std::polar(1.f, -.4f * deviation);
    return result;
}();
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_Native_video(
    JNIEnv* env, jobject, jintArray image, jboolean pal, jint frame) {
    const int width = pal ? 768 : 640;
    const int height = pal ? 576 : 480;
    if (env->GetArrayLength(image) != width * height) return;
    const int lineLength = pal ? 1024 : 1017;
    const int activeLength = lineLength * 52 / 64;
    thread_local std::vector<jint> pixels;
    pixels.resize(width * height);
    std::fill(pixels.begin(), pixels.end(), static_cast<jint>(0xff000000u));
    MonochromeDecoder decoder(pixels, width, height, lineLength);
    IQ oscillator{1.f, 0.f};
    const int marker = frame * width / 64;
    for (int line = -1; line < height; ++line) {
        const int syncEnd = line < 0 ? lineLength / 2 : lineLength * 3 / 40;
        const int activeStart = lineLength * 11 / 64;
        for (int i = 0; i < lineLength; ++i) {
            const int active = i - activeStart;
            int voltage = i < syncEnd ? 257 : 256;
            if (line >= 0 && active >= 0 && active < activeLength) {
                const int x = active * width / activeLength;
                voltage = 24 + 28 * (x * 8 / width);
                if (line > height / 2 && line < height * 3 / 4)
                    voltage = ((x / (1 + x * 7 / width) + line / 3) & 1) ? 210 : 45;
                if (std::abs(x - marker) < 6 && line > height / 8 && line < height / 3)
                    voltage = 250;
            }
            oscillator *= rotations[voltage];
            decoder.sample(oscillator);
        }
        oscillator /= std::abs(oscillator);
    }
    env->SetIntArrayRegion(image, 0, pixels.size(), pixels.data());
}
