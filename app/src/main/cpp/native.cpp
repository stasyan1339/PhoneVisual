#include "ofdm.h"
#include <jni.h>
#include <libusb.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdio>
#include <numbers>
#include <unistd.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <arm_neon.h>

using Complex = std::complex<float>;
constexpr float tau = 2 * std::numbers::pi_v<float>;
constexpr int maxFft = 4096;

extern "C" JNIEXPORT jstring JNICALL Java_lab_phonevisual_Native_probe(JNIEnv* env, jobject, jint fd) {
    const int owned = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (owned < 0) return env->NewStringUTF("Не удалось дублировать USB FD");
    libusb_context* ctx = nullptr;
    libusb_device_handle* handle = nullptr;
    const libusb_init_option option{LIBUSB_OPTION_NO_DEVICE_DISCOVERY, {.ival = 1}};
    int result = libusb_init_context(&ctx, &option, 1);
    if (result == 0) result = libusb_wrap_sys_device(ctx, owned, &handle);
    libusb_device_descriptor desc{};
    if (result == 0) result = libusb_get_device_descriptor(libusb_get_device(handle), &desc);
    char message[256]{};
    if (result == 0) {
        const int speed = ioctl(owned, USBDEVFS_GET_SPEED);
        const char* link = speed == 3 ? "High-Speed (480 Mbit/s)" :
            speed == 5 ? "SuperSpeed (5 Gbit/s)" : speed == 6 ? "SuperSpeedPlus" :
            speed == 2 ? "Full-Speed (12 Mbit/s)" : speed == 1 ? "Low-Speed (1.5 Mbit/s)" : "unknown";
        std::snprintf(message, sizeof(message), "libusb %04x:%04x | bcdDevice %04x | bcdUSB %04x | link %s",
                      desc.idVendor, desc.idProduct, desc.bcdDevice, desc.bcdUSB, link);
    } else std::snprintf(message, sizeof(message), "libusb: %s", libusb_error_name(result));
    if (handle) libusb_close(handle);
    if (ctx) libusb_exit(ctx);
    close(owned);
    return env->NewStringUTF(message);
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_Native_synthesize(
    JNIEnv* env, jobject, jobject buffer, jlong start, jint count, jint rate, jboolean ofdm) {
    auto* out = static_cast<Complex*>(env->GetDirectBufferAddress(buffer));
    if (!out || count < 0 || rate <= 0 ||
        env->GetDirectBufferCapacity(buffer) < static_cast<jlong>(count) * static_cast<jlong>(sizeof(Complex))) return;
    if (ofdm) {
        ofdm::generate(out, start, count);
    } else {
        for (int i = 0; i < count; ++i) {
            const double time = double(start + i) / rate;
            out[i] = std::polar(.45f, float(tau * std::fmod(time * 125000., 1.)))
                + std::polar(.18f, float(-tau * std::fmod(time * 310000., 1.)));
        }
    }
}

namespace {
void fft(Complex* values, unsigned n) {
    for (unsigned i = 1, j = 0; i < n; ++i) {
        unsigned bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(values[i], values[j]);
    }
    for (unsigned width = 2; width <= n; width *= 2) {
        for (unsigned k = 0; k < width / 2; ++k) {
            const auto rotation = std::polar(1.f, -tau * k / width);
            for (unsigned i = k; i < n; i += width) {
                const auto even = values[i], odd = rotation * values[i + width / 2];
                values[i] = even + odd;
                values[i + width / 2] = even - odd;
            }
        }
    }
}


}

extern "C" JNIEXPORT jfloat JNICALL Java_lab_phonevisual_Native_analyze(
    JNIEnv* env, jobject, jobject buffer, jfloatArray bins, jboolean measurePrefix) {
    const int n = env->GetArrayLength(bins);
    const auto* in = static_cast<const Complex*>(env->GetDirectBufferAddress(buffer));
    if (!in || n < 128 || n > maxFft || (n & (n - 1)) ||
        env->GetDirectBufferCapacity(buffer) < static_cast<jlong>(n * sizeof(Complex))) return 0;
    thread_local std::array<Complex, maxFft> fftData;
    thread_local std::array<float, maxFft> window, db;
    thread_local int windowSize = 0;
    if (windowSize != n) {
        for (int i = 0; i < n; ++i) window[i] = .5f - .5f * std::cos(tau * i / n);
        windowSize = n;
    }
    for (int i = 0; i < n; i += 4) {
        const auto iq = vld2q_f32(reinterpret_cast<const float*>(in + i));
        const auto w = vld1q_f32(window.data() + i);
        const float32x4x2_t filtered{{vmulq_f32(iq.val[0], w), vmulq_f32(iq.val[1], w)}};
        vst2q_f32(reinterpret_cast<float*>(fftData.data() + i), filtered);
    }
    fft(fftData.data(), n);
    for (int i = 0; i < n; ++i) {
        const auto sample = fftData[(i + n / 2) % n] * (2.f / n);
        const auto power = std::norm(sample);
        db[i] = std::isfinite(power) ? 10 * std::log10(std::max(1e-14f, power)) : -140.f;
    }
    env->SetFloatArrayRegion(bins, 0, n, db.data());
    return measurePrefix ? ofdm::cyclicPrefixScore(in, n) : 0;
}

extern "C" JNIEXPORT void JNICALL Java_lab_phonevisual_Native_convertCs16(
    JNIEnv* env, jobject, jobject input, jobject output, jint count) {
    const auto* source = static_cast<const int16_t*>(env->GetDirectBufferAddress(input));
    auto* target = static_cast<float*>(env->GetDirectBufferAddress(output));
    if (!source || !target || count < 0 ||
        env->GetDirectBufferCapacity(input) < count * 4LL ||
        env->GetDirectBufferCapacity(output) < count * 8LL) return;
    for (int i = 0; i < count * 2; ++i) target[i] = source[i] * (1.f / 32768);
}
