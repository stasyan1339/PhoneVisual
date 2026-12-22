// SPDX-License-Identifier: GPL-2.0-only
#include "radio.h"
#include "usbmode.h"
#include <jni.h>
#include <stdexcept>
#include <condition_variable>
#include <chrono>
#include <algorithm>
#include <cstring>
#include <memory>
#include <mutex>
#include <vector>

namespace {
struct Receiver {
    std::mutex mutex;
    std::condition_variable fresh;
    std::vector<uint8_t> rgbx;
    std::vector<jint> argb;
    int width = 0, height = 0;
    uint64_t frames = 0, delivered = 0;
    kp::Radio radio{[this](const kp::Frame &f) {
        if (!f.finished() || f.width <= 0 || f.height <= 0 || f.width > 720 || f.height > 576) return;
        std::unique_lock lock(mutex, std::try_to_lock);
        if (!lock) return;
        width = f.width;
        height = f.height;
        rgbx.resize(size_t(width) * height * 4);
        std::memcpy(rgbx.data(), f.data, rgbx.size());
        ++frames;
        fresh.notify_one();
    }};
};

Receiver &receiver(jlong handle) { return *reinterpret_cast<Receiver *>(handle); }

void fail(JNIEnv *env, const std::exception &error) {
    env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_lab_phonevisual_LiveRadio_open(JNIEnv *env, jobject, jint fd, jdouble hz) {
    try {
        auto rx = std::make_unique<Receiver>();
        rx->radio.open(fd);
        if (!rx->radio.superspeed()) throw std::runtime_error("Для режима 20 MS/s требуется USB SuperSpeed.");
        rx->radio.set_watch_rate(2);
        rx->radio.set_diversity(kp::Diversity::Off);
        rx->radio.watch(hz);
        return reinterpret_cast<jlong>(rx.release());
    } catch (const std::exception &error) {
        fail(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_lab_phonevisual_LiveRadio_close(JNIEnv *, jobject, jlong handle) {
    delete &receiver(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_lab_phonevisual_LiveRadio_status(JNIEnv *env, jobject, jlong handle) {
    return env->NewStringUTF(receiver(handle).radio.status_json().c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_lab_phonevisual_LiveRadio_frame(JNIEnv *env, jobject, jlong handle, jintArray output) {
    auto &rx = receiver(handle);
    std::unique_lock lock(rx.mutex);
    if (!rx.fresh.wait_for(lock, std::chrono::milliseconds(32),
                           [&] { return rx.frames != rx.delivered; })) return 0;
    const size_t count = size_t(rx.width) * rx.height;
    if (rx.frames == rx.delivered || size_t(env->GetArrayLength(output)) < count) return 0;
    rx.argb.resize(count);
    for (size_t i = 0; i < count; ++i) {
        const auto *rgb = rx.rgbx.data() + 4 * i;
        rx.argb[i] = static_cast<jint>(0xff000000u | unsigned(rgb[0]) << 16 |
                                      unsigned(rgb[1]) << 8 | rgb[2]);
    }
    env->SetIntArrayRegion(output, 0, static_cast<jsize>(count), rx.argb.data());
    rx.delivered = rx.frames;
    return static_cast<jlong>((rx.frames << 32) | (unsigned(rx.width) << 16) | unsigned(rx.height));
}

extern "C" JNIEXPORT jstring JNICALL
Java_lab_phonevisual_LiveRadio_usb3(JNIEnv *env, jobject, jint fd) {
    std::string detail;
    const auto result = wsdr::request_usb3_fd(fd, &detail);
    std::string message = wsdr::usb3_switch_name(result);
    if (!detail.empty()) message += ": " + detail;
    return env->NewStringUTF(message.c_str());
}


extern "C" JNIEXPORT void JNICALL
Java_lab_phonevisual_CleanVideoRecorder_convertYuv(JNIEnv *env, jobject, jintArray source, jbyteArray target,
                                 jint width, jint height, jboolean planar) {
    const int area = width * height;
    auto *rgb = env->GetIntArrayElements(source, nullptr);
    if (!rgb) return;
    auto *yuv = env->GetByteArrayElements(target, nullptr);
    if (!yuv) {
        env->ReleaseIntArrayElements(source, rgb, JNI_ABORT);
        return;
    }
    const auto byte = [](int v) { return static_cast<jbyte>(std::clamp(v, 0, 255)); };
    for (int y = 0; y < height; y += 2) {
        for (int x = 0; x < width; x += 2) {
            int rSum = 0, gSum = 0, bSum = 0;
            for (int dy = 0; dy < 2; ++dy) {
                for (int dx = 0; dx < 2; ++dx) {
                    const int index = (y + dy) * width + x + dx;
                    const auto pixel = static_cast<unsigned>(rgb[index]);
                    const int r = (pixel >> 16) & 255, g = (pixel >> 8) & 255, b = pixel & 255;
                    yuv[index] = byte(16 + ((66*r + 129*g + 25*b + 128) >> 8));
                    rSum += r; gSum += g; bSum += b;
                }
            }
            const int c = (y / 2) * (width / 2) + x / 2;
            yuv[area + (planar ? c : 2*c)] =
                byte(128 + ((-38*rSum - 74*gSum + 112*bSum + 512) >> 10));
            yuv[area + (planar ? area/4 + c : 2*c + 1)] =
                byte(128 + ((112*rSum - 94*gSum - 18*bSum + 512) >> 10));
        }
    }
    env->ReleaseByteArrayElements(target, yuv, 0);
    env->ReleaseIntArrayElements(source, rgb, JNI_ABORT);
}
