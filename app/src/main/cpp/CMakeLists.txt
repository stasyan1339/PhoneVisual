cmake_minimum_required(VERSION 3.22)
project(phonevisual LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../..")
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(CMAKE_HOST_WIN32 AND EXISTS "${ROOT}/.tooling/psp-mips/bin/psp-as.exe")
  set(MIPS_AS "${ROOT}/.tooling/psp-mips/bin/psp-as.exe" CACHE FILEPATH "")
  set(MIPS_LD "${ROOT}/.tooling/psp-mips/bin/psp-ld.exe" CACHE FILEPATH "")
  set(MIPS_OBJCOPY "${ROOT}/.tooling/psp-mips/bin/psp-objcopy.exe" CACHE FILEPATH "")
endif()
list(PREPEND CMAKE_MODULE_PATH "${ROOT}/windows/native/cmake")
# The imported target is resolved after fpvDROID declares its Android libusb.
add_library(PkgConfig::libusb INTERFACE IMPORTED GLOBAL)
target_link_libraries(PkgConfig::libusb INTERFACE usb-1.0-static)
add_subdirectory("${ROOT}/_research/fpvDROID/native" fpvdroid EXCLUDE_FROM_ALL)
configure_file("${ROOT}/_research/fpvDROID/third_party/libusb/libusb/libusb.h"
               "${CMAKE_CURRENT_BINARY_DIR}/include/libusb-1.0/libusb.h" COPYONLY)
target_include_directories(usb-1.0-static PUBLIC "${CMAKE_CURRENT_BINARY_DIR}/include")
# Open the analog receiver at 20 MS/s, including its initial tune.
set(radio_src "${ROOT}/_research/fpvDROID/native/radio/radio.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${radio_src}")
file(READ "${radio_src}" radio_code)
set(rate_anchor "s.rate_sel = 1;  // 40 MS/s")
string(FIND "${radio_code}" "${rate_anchor}" rate_index)
if(rate_index LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID initial radio rate changed")
endif()
string(REPLACE "${rate_anchor}" "s.rate_sel = 2;  // 20 MS/s" radio_code "${radio_code}")
# At 40 MS/s on Android keep the analog pipeline within its real-time budget.
set(diversity_anchor "const Diversity d = _diversity.load();")
set(picture_anchor "_fe->set_picture(_picture.load(std::memory_order_relaxed));")
foreach(anchor diversity_anchor picture_anchor)
  string(FIND "${radio_code}" "${${anchor}}" anchor_pos)
  if(anchor_pos LESS 0)
    message(FATAL_ERROR "Pinned fpvDROID analog pipeline changed at ${anchor}")
  endif()
endforeach()
string(REPLACE "${diversity_anchor}"
  "const Diversity d = fs >= 40e6 ? Diversity::Off : _diversity.load();" radio_code "${radio_code}")
string(REPLACE "${picture_anchor}" [=[
auto picture = _picture.load(std::memory_order_relaxed);
  if (_fe_fs >= 40e6) {
    picture.strips = false;
  }
  _fe->set_picture(picture);
]=] radio_code "${radio_code}")
set(repair_anchor "  record_bank(b);\n  // the chip's DC filter undone")
string(FIND "${radio_code}" "${repair_anchor}" repair_pos)
if(repair_pos LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID analog IQ repair point changed")
endif()
string(PREPEND radio_code "#include \"iq_marker_repair.h\"\n")
string(REPLACE "${repair_anchor}"
  "  record_bank(b);\n  if (b.fs >= 40e6) phonevisual::conceal_transport_markers(b.data, _iq);\n  // the chip's DC filter undone"
  radio_code "${radio_code}")
# Publish the already accumulated antenna statistics more often for the HUD.
set(meter_anchor "if (t_ms - _comb_t0_ms < 1000) return;")
string(FIND "${radio_code}" "${meter_anchor}" meter_pos)
if(meter_pos LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID antenna meter cadence changed")
endif()
string(REPLACE "${meter_anchor}" "if (t_ms - _comb_t0_ms < 160) return;" radio_code "${radio_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/android_radio.cpp" CONTENT "${radio_code}" @ONLY)
get_target_property(radio_sources fpvdroid_radio SOURCES)
list(REMOVE_ITEM radio_sources radio/radio.cpp)
set_target_properties(fpvdroid_radio PROPERTIES SOURCES "${radio_sources}")
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/android_radio.cpp")

# The analog 40 MS/s tune uses an offset centre. A shorter guard gives the
# 8822B more USB transfer time before it reuses that ADC bank.
set(receiver_src "${ROOT}/_research/fpvDROID/third_party/wifi-sdr/src/receiver.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${receiver_src}")
file(READ "${receiver_src}" receiver_code)
set(guard_anchor "      c.guard_us = 4;")
string(FIND "${receiver_code}" "${guard_anchor}" guard_pos)
if(guard_pos LESS 0)
  message(FATAL_ERROR "Pinned wifi-sdr guard setting changed")
endif()
string(REPLACE "${guard_anchor}" "      c.guard_us = cur.centre > 0 && !_caps.cu ? 2 : 4;"
               receiver_code "${receiver_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/android_receiver.cpp" CONTENT "${receiver_code}" @ONLY)
get_target_property(wsdr_sources wsdrcore SOURCES)
list(REMOVE_ITEM wsdr_sources src/receiver.cpp)
set_target_properties(wsdrcore PROPERTIES SOURCES "${wsdr_sources}")
target_sources(wsdrcore PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/android_receiver.cpp")

# Measure which part of USB recovery costs time on a real Android host.
set(stream_src "${ROOT}/_research/fpvDROID/third_party/wifi-sdr/src/stream88xx.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${stream_src}")
file(READ "${stream_src}" stream_code)
set(cleanup_anchor [=[  try {
    cpu.halt();
  } catch (...) {
  }
  rd.stop();
  if (st.wedged)]=])
set(restore_anchor [=[  if (rx)
    rx->restore();
  return st;]=])
foreach(anchor cleanup_anchor restore_anchor)
  string(FIND "${stream_code}" "${${anchor}}" anchor_pos)
  if(anchor_pos LESS 0)
    message(FATAL_ERROR "Pinned wifi-sdr fault instrumentation point changed (${anchor})")
  endif()
endforeach()
string(REPLACE "${cleanup_anchor}" [=[  const auto cleanup_started = clk::now();
  try {
    cpu.halt();
  } catch (...) {
  }
  const auto halt_done = clk::now();
  rd.stop();
  const auto bulk_done = clk::now();
  if (st.wedged)]=] stream_code "${stream_code}")
string(REPLACE "${restore_anchor}" [=[  if (rx)
    rx->restore();
  if (!st.error.empty()) {
    const auto ms = [](auto elapsed) { return std::chrono::duration<double, std::milli>(elapsed).count(); };
    __android_log_print(ANDROID_LOG_WARN, "fpvdroid",
                        "USB stream cleanup: halt %.1f ms, bulk cancel %.1f ms, restore %.1f ms (%s)",
                        ms(halt_done - cleanup_started), ms(bulk_done - halt_done),
                        ms(clk::now() - bulk_done), st.error.c_str());
  }
  return st;]=] stream_code "${stream_code}")
string(PREPEND stream_code "#include <android/log.h>\n")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/android_stream88xx.cpp" CONTENT "${stream_code}" @ONLY)
get_target_property(wsdr_sources wsdrcore SOURCES)
list(REMOVE_ITEM wsdr_sources src/stream88xx.cpp)
set_target_properties(wsdrcore PROPERTIES SOURCES "${wsdr_sources}")
target_sources(wsdrcore PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/android_stream88xx.cpp")

# Backport wifi-sdr eecc41f, used by Kepyur 0.1.0: the RTL8822B must
# decline host-initiated U1/U2 after every SuperSpeed bring-up.
set(session_src "${ROOT}/_research/fpvDROID/third_party/wifi-sdr/src/session.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${session_src}")
file(READ "${session_src}" session_code)
set(session_anchor "  _reg = std::make_unique<Reg>(h, _ss);")
string(FIND "${session_code}" "${session_anchor}" session_pos)
if(session_pos LESS 0)
  message(FATAL_ERROR "Pinned wifi-sdr Session::open changed")
endif()
string(REPLACE "${session_anchor}" [=[  _reg = std::make_unique<Reg>(h, _ss);
  if (_ss && _chip == "RTL8822B")
    _reg->m8(0xFF08, 0x18, 0);]=] session_code "${session_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/android_session.cpp" CONTENT "${session_code}" @ONLY)
get_target_property(wsdr_sources wsdrcore SOURCES)
list(REMOVE_ITEM wsdr_sources src/session.cpp)
set_target_properties(wsdrcore PROPERTIES SOURCES "${wsdr_sources}")
target_sources(wsdrcore PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/android_session.cpp")



add_library(phonevisual SHARED native.cpp video.cpp ofdm.cpp live_radio.cpp)
# Keep the stream at 40 for an isolated burst. The upstream LostBlocksRule
# still detects repeated or severe loss, and hard restart recovery is intact.
set(fallback_src "${ROOT}/_research/fpvDROID/native/radio/fallback_policy.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${fallback_src}")
file(READ "${fallback_src}" fallback_code)
set(fallback_anchor "if (lost < static_cast<uint64_t>(kDrops)) return false;")
string(FIND "${fallback_code}" "${fallback_anchor}" fallback_pos)
if(fallback_pos LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID fallback policy changed")
endif()
string(REPLACE "${fallback_anchor}"
  "if (!kept_up || lost < static_cast<uint64_t>(kDrops)) return false;"
  fallback_code "${fallback_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/android_fallback.cpp" CONTENT "${fallback_code}" @ONLY)
get_target_property(radio_sources fpvdroid_radio SOURCES)
list(REMOVE_ITEM radio_sources radio/fallback_policy.cpp)
set_target_properties(fpvdroid_radio PROPERTIES SOURCES "${radio_sources}")
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/android_fallback.cpp")
target_compile_options(phonevisual PRIVATE -O3 -Wall -Wextra)
target_link_libraries(phonevisual PRIVATE fpvdroid_radio)

set(HDZ ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/kepyur/hdz)
add_library(phonevisual_replay_dsp STATIC ${HDZ}/tables.cpp ${HDZ}/blocks.cpp ${HDZ}/resample.cpp ${HDZ}/fft.cpp
    ${HDZ}/frontend.cpp ${HDZ}/datalink.cpp ${HDZ}/hdz.cpp ${HDZ}/select.cpp)
set_target_properties(phonevisual_replay_dsp PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(phonevisual_replay_dsp PUBLIC ${HDZ})
target_compile_options(phonevisual_replay_dsp PRIVATE -O3 -ffast-math)
target_sources(phonevisual PRIVATE hdzero_replay.cpp)
target_link_libraries(phonevisual PRIVATE phonevisual_replay_dsp)

# The offline decoder uses a different Kepyur revision with its own ABI.
target_compile_definitions(phonevisual_replay_dsp PRIVATE hdz=phonevisual_replay_hdz)
set_source_files_properties(hdzero_replay.cpp PROPERTIES COMPILE_DEFINITIONS "hdz=phonevisual_replay_hdz")


set(pilot_jni "${ROOT}/_research/fpvDROID/native/jni/fpvdroid_jni.cpp")
set(hdz_watch "${ROOT}/_research/fpvDROID/native/radio/hdz_watch.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${pilot_jni}" "${hdz_watch}")
file(READ "${pilot_jni}" pilot_code)
string(REPLACE "Java_com_fpvdroid_app_Native_" "Java_lab_phonevisual_receiver_Native_"
               pilot_code "${pilot_code}")
file(READ "${hdz_watch}" hdz_code)
set(pilot_sink "[](const Frame &f) { g_screen->post(f); }")
set(hdz_sink "      if (_set.osd_shown && _set.osd.has_font()) {")
set(hdz_draw "        _set.osd.draw(osd, rgbx.data(), m.w, m.h, y0, y1);\n      }\n      _frames(Frame{rgbx.data(), m.w, m.h, y0, y1, f.times});")
string(FIND "${pilot_code}" "${pilot_sink}" pilot_pos)
string(FIND "${hdz_code}" "${hdz_sink}" hdz_pos)
string(FIND "${hdz_code}" "${hdz_draw}" draw_pos)
if(pilot_pos LESS 0 OR hdz_pos LESS 0 OR draw_pos LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID DVR integration points changed")
endif()
string(REPLACE "${pilot_sink}" "[](const Frame &f) { g_screen->post(f); phonevisual_capture_analog(f); }"
               pilot_code "${pilot_code}")
string(REPLACE "${hdz_sink}" [=[
      const bool screenOsd = _set.osd_shown && _set.osd.has_font();
      if (screenOsd || phonevisual_record_hdz_osd()) {
]=] hdz_code "${hdz_code}")
string(REPLACE "${hdz_draw}" [=[
      }
      if (phonevisual_capture_hdz())
        phonevisual_capture_hdz_strip(Frame{rgbx.data(), m.w, m.h, y0, y1, f.times},
                                      _set.osd, osd, f.row1 == m.rows);
      const uint8_t *screen = rgbx.data();
      if (screenOsd) {
        screen_rgbx.resize(rgbx.size());
        const size_t stride = size_t(m.w) * 4;
        std::memcpy(screen_rgbx.data() + stride * y0, rgbx.data() + stride * y0, stride * (y1 - y0));
        _set.osd.draw(osd, screen_rgbx.data(), m.w, m.h, y0, y1);
        screen = screen_rgbx.data();
      }
      _frames(Frame{screen, m.w, m.h, y0, y1, f.times});
]=] hdz_code "${hdz_code}")
string(REPLACE "  const hdz::Mode *shape" "  std::vector<uint8_t> screen_rgbx;\n  const hdz::Mode *shape"
               hdz_code "${hdz_code}")
string(PREPEND pilot_code "#include \"dvr_bridge.h\"\n")
string(PREPEND hdz_code "#include \"dvr_bridge.h\"\n#include <cstring>\n")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/pilot_jni.cpp" CONTENT "${pilot_code}" @ONLY)
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/pilot_hdz.cpp" CONTENT "${hdz_code}" @ONLY)
set_target_properties(fpvdroid PROPERTIES SOURCES "${CMAKE_CURRENT_BINARY_DIR}/pilot_jni.cpp")
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/dvr_bridge.cpp")
target_include_directories(fpvdroid PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
get_target_property(radio_sources fpvdroid_radio SOURCES)
list(REMOVE_ITEM radio_sources radio/hdz_watch.cpp)
set_target_properties(fpvdroid_radio PROPERTIES SOURCES "${radio_sources}")
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/pilot_hdz.cpp")
target_include_directories(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
# Native color conversion for the shared Android MP4 recorder.
target_sources(fpvdroid PRIVATE live_radio.cpp)

# Standalone Android diagnostic. It uses the same HDZero watch and DSP as the
# APK, with upstream's deterministic test transmitter instead of USB input.
set(pilot_native "${ROOT}/_research/fpvDROID/native")
add_executable(phonevisual_hdz_check EXCLUDE_FROM_ALL "${pilot_native}/tests/hdz_watch_tests.cpp")
target_include_directories(phonevisual_hdz_check PRIVATE "${pilot_native}/tools" "${pilot_native}/tests")
target_compile_options(phonevisual_hdz_check PRIVATE -O2)
target_link_libraries(phonevisual_hdz_check PRIVATE fpvdroid_radio)
add_executable(phonevisual_analog_check EXCLUDE_FROM_ALL "${pilot_native}/tests/decoder_tests.cpp")
target_include_directories(phonevisual_analog_check PRIVATE "${pilot_native}/tests")
target_compile_options(phonevisual_analog_check PRIVATE -O2)
target_link_libraries(phonevisual_analog_check PRIVATE fpvdroid_dsp)
target_link_libraries(fpvdroid PRIVATE jnigraphics)
