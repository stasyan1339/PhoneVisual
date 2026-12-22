// SPDX-License-Identifier: GPL-2.0-only
#include "radio.h"
#include "session.h"
#include "usbmode.h"
#include <libusb.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <io.h>
#include <iostream>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <stdexcept>
#include <thread>
#include <vector>

namespace {
struct ReceiverUsb {
  int bus;
  std::string port;
  bool superspeed;
};

std::optional<ReceiverUsb> find_rtl8822b() {
  libusb_context *context = nullptr;
  if (libusb_init(&context) != 0) return {};
  std::unique_ptr<libusb_context, decltype(&libusb_exit)> guard(context, libusb_exit);
  libusb_device **devices = nullptr;
  const auto count = libusb_get_device_list(context, &devices);
  if (count < 0) return {};
  std::optional<ReceiverUsb> found;
  for (decltype(libusb_get_device_list(context, &devices)) i = 0; i < count; ++i) {
    libusb_device_descriptor descriptor{};
    auto *device = devices[i];
    if (libusb_get_device_descriptor(device, &descriptor) != 0 ||
        wsdr::realtek_pid(descriptor.idVendor, descriptor.idProduct) != wsdr::kPid8812bu) continue;
    if (found) {
      found.reset();
      break;
    }
    uint8_t ports[8];
    const auto length = libusb_get_port_numbers(device, ports, sizeof ports);
    if (length <= 0) continue;
    std::string path;
    for (int j = 0; j < length; ++j) {
      if (j != 0) path += '.';
      path += std::to_string(ports[j]);
    }
    found = ReceiverUsb{libusb_get_bus_number(device), std::move(path), libusb_get_device_speed(device) >= LIBUSB_SPEED_SUPER};
  }
  libusb_free_device_list(devices, 1);
  return found;
}

void prepare_usb3() {
  const auto device = find_rtl8822b();
  if (!device || device->superspeed) return;
  std::string detail;
  const auto result = wsdr::request_usb3(wsdr::kPid8812bu, device->bus, device->port, &detail);
  std::cerr << "RTL8822B USB 3 switch: " << wsdr::usb3_switch_name(result) << ' ' << detail << '\n';
  if (result != wsdr::Usb3Switch::Requested) return;

  const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (std::chrono::steady_clock::now() < deadline) {
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    const auto current = find_rtl8822b();
    if (current && current->superspeed) return;
  }
}
}

namespace {
std::mutex output;
std::FILE *protocol = nullptr;
std::atomic<bool> show_frames{false};
std::atomic<bool> stopping{false};
std::mutex frames_mutex;
std::condition_variable frame_ready;
struct FrameBuffer {
  uint32_t width = 0, height = 0;
  std::vector<uint8_t> pixels;
};
FrameBuffer pending;
bool available = false;
bool awaiting_display = false;
bool paced_display = false;

std::string quote(std::string_view text) {
  std::string result = "\"";
  for (const unsigned char c : text) {
    if (c < 32) continue;
    if (c == '"' || c == '\\') result += '\\';
    result += static_cast<char>(c);
  }
  return result + '"';
}

void event(const std::string &json) {
  std::lock_guard lock(output);
  const uint32_t size = static_cast<uint32_t>(json.size());
  std::fwrite(&size, sizeof size, 1, protocol);
  std::fwrite(json.data(), 1, size, protocol);
  std::fflush(protocol);
}

void frame(const kp::Frame &f) {
  if (!show_frames || f.y0 != 0 || !f.finished() || f.width <= 0 || f.height <= 0) return;
  std::unique_lock lock(frames_mutex, std::try_to_lock);
  if (!lock) return;
  pending.width = f.width;
  pending.height = f.height;
  pending.pixels.resize(size_t(f.width) * f.height * 4);
  std::memcpy(pending.pixels.data(), f.data, pending.pixels.size());
  available = true;
  frame_ready.notify_one();
}

bool write_frame(const FrameBuffer &current) {
  const uint32_t header[] = {0x80000000u | (uint32_t(current.pixels.size()) + 8), current.width, current.height};
  std::lock_guard lock(output);
  return std::fwrite(header, sizeof header, 1, protocol) == 1 &&
         std::fwrite(current.pixels.data(), 1, current.pixels.size(), protocol) == current.pixels.size() &&
         std::fflush(protocol) == 0;
}

void send_frames() {
  FrameBuffer current;
  for (;;) {
    {
      std::unique_lock lock(frames_mutex);
      frame_ready.wait(lock, [] { return (available && !awaiting_display) || stopping; });
      if (stopping) return;
      std::swap(current, pending);
      available = false;
      if (!show_frames) continue;
      awaiting_display = paced_display;
    }
    if (!write_frame(current)) return;
  }
}
}

namespace kp {
extern void (*phonevisual_osd_sink)(const hdz::Osd &);
}

static void send_osd(const hdz::Osd &osd) {
  const int cols = std::clamp(osd.cols, 0, hdz::Osd::COLS);
  const int rows = std::clamp(osd.rows, 0, hdz::Osd::ROWS);
  std::ostringstream json;
  json << "{\"ev\":\"osd\",\"cols\":" << cols << ",\"rows\":" << rows << ",\"cells\":[";
  for (int row = 0; row < rows; ++row)
    for (int col = 0; col < cols; ++col) {
      if (row != 0 || col != 0) json << ',';
      json << osd.cell[row][col];
    }
  json << "]}";
  event(json.str());
}

int main(int argc, char **argv) {
  const int descriptor = _dup(_fileno(stdout));
  if (descriptor < 0) return 1;
  const auto pipe = std::unique_ptr<std::FILE, decltype(&std::fclose)>(_fdopen(descriptor, "wb"), &std::fclose);
  if (!pipe || _setmode(descriptor, _O_BINARY) == -1 || _dup2(_fileno(stderr), _fileno(stdout))) return 1;
  protocol = pipe.get();
  if (argc == 2 && std::string_view(argv[1]) == "--self-test-video") {
    FrameBuffer test{720, 480, std::vector<uint8_t>(720 * 480 * 4)};
    for (size_t i = 0; i < test.pixels.size(); ++i) test.pixels[i] = static_cast<uint8_t>(i);
    if (!write_frame(test)) return 1;
    event("{\"ev\":\"self-test-video\"}");
    return 0;
  }
  kp::Radio radio(frame);
  kp::phonevisual_osd_sink = send_osd;
  kp::PictureOpts picture{};
  picture.comb = true;
  picture.smooth_lines = true;
  radio.set_picture(picture);
  std::thread display(send_frames);
  std::thread status([&] {
    while (!stopping) {
      std::this_thread::sleep_for(std::chrono::milliseconds(250));
      if (!stopping) event("{\"ev\":\"status\",\"st\":" + radio.status_json() + "}");
    }
  });
  for (std::string line; std::getline(std::cin, line);) {
    std::istringstream input(line);
    std::string op, result, error;
    input >> op;
    if (op == "frame-ack") {
      {
        std::lock_guard lock(frames_mutex);
        paced_display = true;
        awaiting_display = false;
      }
      frame_ready.notify_one();
      continue;
    }
    try {
      if (op == "open") {
        prepare_usb3();
        radio.open(-1);
        result = radio.superspeed() ? "USB 3" : "USB 2";
      } else if (op == "close") {
        show_frames = false;
        radio.close();
      } else if (op == "idle" || op == "stop") {
        show_frames = false;
        radio.idle();
      } else if (op == "scan") {
        radio.scan();
        show_frames = true;
      } else if (op == "watch") {
        double hz;
        int kind;
        if (!(input >> hz >> kind) || (kind != 0 && kind != 1) || hz < 2300e6 || hz > 6100e6)
          throw std::invalid_argument("watch: frequency in Hz and mode 0 (analog) or 1 (HDZero) required");
        radio.watch(hz, kind == 1 ? kp::Kind::Hdz : kp::Kind::Analog);
        show_frames = true;
      } else if (op == "watchrate") {
        int rate;
        if (!(input >> rate) || (rate != 1 && rate != 2)) throw std::invalid_argument("watchrate: 1 or 2");
        radio.set_watch_rate(rate);
      } else if (op == "comb") {
        int enabled;
        if (!(input >> enabled) || (enabled != 0 && enabled != 1))
          throw std::invalid_argument("comb: 0 or 1");
        picture.comb = enabled != 0;
        radio.set_picture(picture);
      } else if (op == "offset") {
        int enable;
        if (!(input >> enable) || (enable != 0 && enable != 1)) throw std::invalid_argument("offset: 0 or 1");
        radio.set_offset_tuning(enable != 0);
      } else if (op == "diversity") {
        int mode;
        if (!(input >> mode) || mode < 0 || mode > 2) throw std::invalid_argument("diversity: 0, 1 or 2");
        radio.set_diversity(static_cast<kp::Diversity>(mode));
      } else if (op == "test") {
        int rate;
        double seconds;
        if (!(input >> rate >> seconds) || (rate != 1 && rate != 2) || !(seconds >= 1 && seconds <= 60))
          throw std::invalid_argument("test: rate and seconds");
        show_frames = false;
        radio.stream_test(rate, seconds);
      } else {
        throw std::invalid_argument("unknown command");
      }
    } catch (const std::exception &e) {
      error = e.what();
    }
    event("{\"ev\":\"reply\",\"cmd\":" + quote(op) + ",\"ok\":" + (error.empty() ? "true" : "false") +
          ",\"text\":" + quote(error.empty() ? result : error) + "}");
  }
  {
    std::lock_guard lock(frames_mutex);
    stopping = true;
  }
  frame_ready.notify_one();
  radio.close();
  status.join();
  display.join();
}
