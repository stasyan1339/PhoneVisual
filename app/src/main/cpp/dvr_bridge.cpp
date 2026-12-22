// SPDX-License-Identifier: GPL-2.0-only
#include "dvr_bridge.h"
#include <jni.h>
#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <memory>
#include <stdexcept>
#include <atomic>
#include <cstring>
#include <mutex>
#include <vector>

namespace {
constexpr unsigned capture = 1, digital = 2, overlay = 4;
std::atomic<unsigned> options{0};
std::atomic<unsigned> epoch{0};
std::mutex mutex;
struct Picture {
    std::vector<uint8_t> rgbx;
    int width = 0, height = 0;
    int64_t timestamp = 0;
};
constexpr size_t depth = 12;
std::array<Picture, depth> queue;
std::condition_variable ready;
size_t head = 0, queued = 0;
std::atomic<uint64_t> overflow{0};
std::atomic<int> latestSize{0};
bool valid(const kp::Frame &f) {
    return f.width > 0 && f.width <= 1920 && f.height > 0 && f.height <= 1080;
}
void publish(const kp::Frame &f, unsigned generation) {
    // A recorder changing state must never block the live decoder.
    std::unique_lock lock(mutex, std::try_to_lock);
    if (!lock.owns_lock()) {
        if (options && epoch == generation) ++overflow;
        return;
    }
    if (!options || epoch != generation) return;
    if (queued == depth) { ++overflow; return; }
    auto &dst = queue[(head + queued) % depth];
    dst.width = f.width;
    dst.height = f.height;
    dst.timestamp = f.times.t_last > 0 ? static_cast<int64_t>(f.times.t_last * 1e9) :
        std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
    dst.rgbx.resize(size_t(f.width) * f.height * 4);
    std::memcpy(dst.rgbx.data(), f.data, dst.rgbx.size());
    ++queued;
    ready.notify_one();
}
}
bool phonevisual_capture_hdz() { return (options & (capture | digital)) == (capture | digital); }
bool phonevisual_record_hdz_osd() { return phonevisual_capture_hdz() && (options & overlay); }

void phonevisual_capture_analog(const kp::Frame &f) {
    if (!f.finished() || !valid(f)) return;
    latestSize.store((f.width << 16) | f.height, std::memory_order_relaxed);
    const auto generation = epoch.load();
    if ((options & (capture | digital)) == capture) publish(f, generation);
}

void phonevisual_capture_hdz_strip(const kp::Frame &f, const kp::OsdPainter &painter,
                                   const hdz::Osd &osd, bool done) {
    if (!phonevisual_capture_hdz() || !valid(f)) return;
    thread_local std::vector<uint8_t> frame;
    thread_local unsigned generation = 0;
    thread_local int nextRow = -1;
    const auto current = epoch.load();
    const int end = std::min(f.y1, f.height);
    if (f.y0 == 0) {
        frame.resize(size_t(f.width) * f.height * 4);
        generation = current;
        nextRow = 0;
    }
    const size_t stride = size_t(f.width) * 4;
    if (generation != current || nextRow != f.y0 || end <= f.y0 ||
        stride * f.height != frame.size()) {
        nextRow = -1;
        return;
    }
    const size_t offset = f.y0 * stride;
    std::memcpy(frame.data() + offset, f.data + offset, (end - f.y0) * stride);
    if (phonevisual_record_hdz_osd()) painter.draw(osd, frame.data(), f.width, f.height, f.y0, end);
    nextRow = end;
    if (done) {
        if (end == f.height) publish({frame.data(), f.width, f.height, 0, end, f.times}, generation);
        nextRow = -1;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_lab_phonevisual_receiver_AutoDvr_configure(JNIEnv *, jobject, jboolean armed, jboolean hdz, jboolean osd, jint widthHint, jint heightHint) {
    std::lock_guard lock(mutex);
    options = 0;
    ++epoch;
    head = queued = 0;
    if (armed) {
        overflow = 0;
        for (auto &picture : queue) picture.rgbx.reserve(size_t(widthHint) * heightHint * 4);
    }
    ready.notify_all();
    options = armed ? capture | (hdz ? digital : 0u) | (osd ? overlay : 0u) : 0u;
}

namespace {
GLuint shader(GLenum kind, const char *code) {
    const auto id = glCreateShader(kind);
    glShaderSource(id, 1, &code, nullptr);
    glCompileShader(id);
    GLint ok = 0;
    glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    if (!ok) { glDeleteShader(id); throw std::runtime_error("DVR shader compilation"); }
    return id;
}

struct EncoderGl {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    ANativeWindow *window = nullptr;
    GLuint program = 0, textures[2]{};
    int widths[2]{}, heights[2]{};
    int width = 0, height = 0;
    bool hasHud = false;
    double raceAspect = 0;
    int64_t sourceLast = 0, slot = 0;
    double period = 0;
    Picture frame;
    PFNEGLPRESENTATIONTIMEANDROIDPROC present = nullptr;

    void open(JNIEnv *env, jobject target, int w, int h, double fps, double aspect) {
        raceAspect = aspect;
        width = w;
        height = h;
        period = 1e9 / fps;
        window = ANativeWindow_fromSurface(env, target);
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (!window || display == EGL_NO_DISPLAY || !eglInitialize(display, nullptr, nullptr))
            throw std::runtime_error("DVR EGL display");
        constexpr EGLint recordable = 0x3142; // EGL_RECORDABLE_ANDROID
        const EGLint attr[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, recordable, EGL_TRUE, EGL_NONE};
        EGLConfig config = nullptr;
        EGLint count = 0;
        if (!eglChooseConfig(display, attr, &config, 1, &count) || !count)
            throw std::runtime_error("DVR recordable EGL configuration");
        const EGLint contextAttr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttr);
        surface = eglCreateWindowSurface(display, config, window, nullptr);
        if (context == EGL_NO_CONTEXT || surface == EGL_NO_SURFACE ||
            !eglMakeCurrent(display, surface, surface, context))
            throw std::runtime_error("DVR encoder surface");
        present = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(
            eglGetProcAddress("eglPresentationTimeANDROID"));
        if (!present) throw std::runtime_error("DVR presentation timestamps unavailable");
        eglSwapInterval(display, 0);
        const auto vertex = shader(GL_VERTEX_SHADER, R"(#version 300 es
out vec2 uv;
void main() {
    vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    uv = vec2(p.x, 1.0 - p.y);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
})");
        const auto fragment = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
precision mediump float;
in vec2 uv;
uniform sampler2D image;
out vec4 color;
void main() { color = texture(image, uv); }
)");
        program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        GLint linked = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        if (!linked) throw std::runtime_error("DVR shader link");
        glUseProgram(program);
        glGenTextures(2, textures);
        for (const auto tex : textures) {
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        glViewport(0, 0, w, h);
    }

    ~EncoderGl() {
        if (context != EGL_NO_CONTEXT && eglGetCurrentContext() == context) {
            glDeleteTextures(2, textures);
            if (program) glDeleteProgram(program);
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        // The preview renderer also uses EGL_DEFAULT_DISPLAY.
        if (window) ANativeWindow_release(window);
    }

    void upload(int slot, int w, int h, const void *pixels, int stride) {
        glBindTexture(GL_TEXTURE_2D, textures[slot]);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, stride / 4);
        if (w != widths[slot] || h != heights[slot]) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            widths[slot] = w;
            heights[slot] = h;
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        }
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    }

    bool render(JNIEnv *env, jobject hud) {
        {
            std::unique_lock lock(mutex);
            ready.wait_for(lock, std::chrono::milliseconds(30), [] { return queued || !options; });
            if (!queued) return false;
            std::swap(frame, queue[head]);
            head = (head + 1) % depth;
            --queued;
        }
        // Source capture timestamps preserve real gaps rather than inserting frames.
        if (sourceLast > 0) {
            const auto delta = frame.timestamp - sourceLast;
            slot += delta > 1.7 * period ? std::max<int64_t>(1, std::llround(delta / period)) : 1;
        }
        sourceLast = frame.timestamp;
        const auto timestamp = raceAspect > 0 ? frame.timestamp : static_cast<int64_t>(std::llround(slot * period));
        if (raceAspect > 0) {
            glClearColor(0, 0, 0, 1);
            glClear(GL_COLOR_BUFFER_BIT);
            const int videoWidth = std::min(width, static_cast<int>(std::round(height * raceAspect)));
            const int videoHeight = std::min(height, static_cast<int>(std::round(videoWidth / raceAspect)));
            glViewport((width - videoWidth) / 2, (height - videoHeight) / 2, videoWidth, videoHeight);
        }
        upload(0, frame.width, frame.height, frame.rgbx.data(), frame.width * 4);
        glDisable(GL_BLEND);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        if (raceAspect > 0) glViewport(0, 0, width, height);
        if (hud) {
            AndroidBitmapInfo info{};
            void *pixels = nullptr;
            if (AndroidBitmap_getInfo(env, hud, &info) == 0 && AndroidBitmap_lockPixels(env, hud, &pixels) == 0) {
                upload(1, info.width, info.height, pixels, info.stride);
                AndroidBitmap_unlockPixels(env, hud);
                hasHud = true;
            }
        }
        if (hasHud) {
            glBindTexture(GL_TEXTURE_2D, textures[1]);
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        if (!present(display, surface, timestamp) || !eglSwapBuffers(display, surface))
            throw std::runtime_error("DVR encoder surface lost");
        return true;
    }
};

void error(JNIEnv *env, const std::exception &e) {
    env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
}
}

extern "C" JNIEXPORT jint JNICALL
Java_lab_phonevisual_receiver_AutoDvr_latestFrameSize(JNIEnv *, jobject) {
    return latestSize.load(std::memory_order_relaxed);
}
extern "C" JNIEXPORT jlong JNICALL
Java_lab_phonevisual_receiver_AutoDvr_openSurface(JNIEnv *env, jobject, jobject surface, jint width, jint height, jdouble fps, jdouble aspect) {
    try {
        auto gl = std::make_unique<EncoderGl>();
        gl->open(env, surface, width, height, fps, aspect);
        return reinterpret_cast<jlong>(gl.release());
    } catch (const std::exception &e) { error(env, e); return 0; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_lab_phonevisual_receiver_AutoDvr_render(JNIEnv *env, jobject, jlong handle, jobject hud) {
    try { return reinterpret_cast<EncoderGl *>(handle)->render(env, hud); }
    catch (const std::exception &e) { error(env, e); return false; }
}

extern "C" JNIEXPORT void JNICALL
Java_lab_phonevisual_receiver_AutoDvr_closeSurface(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<EncoderGl *>(handle);
}

extern "C" JNIEXPORT jlong JNICALL
Java_lab_phonevisual_receiver_AutoDvr_dropped(JNIEnv *, jobject) { return overflow.load(); }
