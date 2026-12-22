#include <jni.h>
#include "../../../../third_party/kepyur/hdz/hdz.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <limits>
#include <vector>

namespace {
struct Replay {
    explicit Replay(double offset, bool narrow)
        : decoder({offset, 8, 1, narrow ? hdz::Band::Narrow : hdz::Band::Wide}) {}

    hdz::Decoder decoder;
    std::vector<uint8_t> rgbx;
    std::vector<jint> argb;
    int width = 0;
    int height = 0;
    const hdz::Mode* mode = nullptr;
};

Replay* instance(jlong handle) { return reinterpret_cast<Replay*>(handle); }

void fail(JNIEnv* env, const char* text) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), text);
}
}

extern "C" JNIEXPORT jlong JNICALL Java_lab_phonevisual_HdZeroNative_open(
    JNIEnv* env, jobject, jdouble offset, jboolean narrow) {
    if (!std::isfinite(offset) || std::abs(offset) > 15e6) {
        fail(env, "Invalid HDZero frequency offset");
        return 0;
    }
    try {
        return reinterpret_cast<jlong>(new Replay(offset, narrow));
    } catch (const std::exception& error) {
        fail(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_HdZeroNative_close(
    JNIEnv*, jobject, jlong handle) {
    delete instance(handle);
}

extern "C" JNIEXPORT jint JNICALL Java_lab_phonevisual_HdZeroNative_push(
    JNIEnv* env, jobject, jlong handle, jobject buffer, jint bytes) {
    auto* replay = instance(handle);
    const auto* samples = static_cast<const int16_t*>(env->GetDirectBufferAddress(buffer));
    if (!replay || !samples || bytes <= 0 || bytes % 4 || env->GetDirectBufferCapacity(buffer) < bytes) {
        fail(env, "Invalid HDZero IQ buffer");
        return 0;
    }
    try {
        int count = 0;
        replay->decoder.push(samples, bytes / 4, [&](const uint8_t* pixels, const hdz::Mode& mode) {
            replay->width = mode.w;
            replay->height = mode.h;
            replay->mode = &mode;
            replay->rgbx.assign(pixels, pixels + 4ULL * mode.w * mode.h);
            ++count;
        });
        return count;
    } catch (const std::exception& error) {
        fail(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_HdZeroNative_status(
    JNIEnv* env, jobject, jlong handle, jintArray data, jshortArray cells) {
    const auto* replay = instance(handle);
    if (!replay || env->GetArrayLength(data) != 9 || env->GetArrayLength(cells) < 53 * 20) return;
    const auto status = replay->decoder.status();
    const auto& osd = replay->decoder.osd();
    const auto capped = [](uint64_t value) {
        return static_cast<jint>(std::min<uint64_t>(value, std::numeric_limits<jint>::max()));
    };
    const char* aspect = replay->mode ? hdz::picture_aspect(*replay->mode, osd) : nullptr;
    const std::array<jint, 9> values{replay->width, replay->height, status.locked, osd.cols, osd.rows,
                                    capped(osd.packets), capped(osd.bad), capped(status.held),
                                    aspect && aspect[0] == '1'};
    env->SetIntArrayRegion(data, 0, values.size(), values.data());
    for (int row = 0; row < osd.rows; ++row) {
        std::array<jshort, hdz::Osd::COLS> line{};
        std::copy_n(osd.cell[row], osd.cols, line.begin());
        env->SetShortArrayRegion(cells, row * osd.cols, osd.cols, line.data());
    }
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_HdZeroNative_frame(
    JNIEnv* env, jobject, jlong handle, jintArray output) {
    auto* replay = instance(handle);
    if (!replay) return;
    const size_t count = replay->rgbx.size() / 4;
    if (count == 0 || static_cast<size_t>(env->GetArrayLength(output)) < count) return;
    try {
        replay->argb.resize(count);
        for (size_t i = 0; i < count; ++i) {
            const auto* pixel = &replay->rgbx[i * 4];
            replay->argb[i] = static_cast<jint>(0xff000000u | (uint32_t(pixel[0]) << 16) |
                                               (uint32_t(pixel[1]) << 8) | pixel[2]);
        }
        env->SetIntArrayRegion(output, 0, count, replay->argb.data());
    } catch (const std::exception& error) {
        fail(env, error.what());
    }
}
