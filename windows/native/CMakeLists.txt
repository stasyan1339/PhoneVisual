cmake_minimum_required(VERSION 3.22)
project(PhoneVisualRadio LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
foreach(language C CXX)
  set(CMAKE_${language}_ARCHIVE_CREATE "<CMAKE_AR> ar qc <TARGET> <LINK_FLAGS> <OBJECTS>")
  set(CMAKE_${language}_ARCHIVE_APPEND "<CMAKE_AR> ar q <TARGET> <LINK_FLAGS> <OBJECTS>")
  set(CMAKE_${language}_ARCHIVE_FINISH "<CMAKE_AR> ranlib <TARGET>")
endforeach()
set(CMAKE_AR "${CMAKE_C_COMPILER}")
add_compile_definitions("$<$<COMPILE_LANGUAGE:CXX>:NOMINMAX>" WIN32_LEAN_AND_MEAN)

set(FPVDROID_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../_research/fpvDROID" CACHE PATH "Pinned fpvDROID checkout")
set(LIBUSB_ROOT "${FPVDROID_ROOT}/third_party/libusb/libusb")
add_library(phonevisual_usb STATIC)
foreach(source core descriptor hotplug io strerror sync os/events_windows os/threads_windows
               os/windows_common os/windows_usbdk)
  target_sources(phonevisual_usb PRIVATE "${LIBUSB_ROOT}/${source}.c")
endforeach()
set(winusb_source "${LIBUSB_ROOT}/os/windows_winusb.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${winusb_source}")
file(READ "${winusb_source}" winusb_code)
set(pipe_anchor "endpoint_address = (i == -1) ? 0 : priv->usb_interface[iface].endpoint[i];")
string(FIND "${winusb_code}" "${pipe_anchor}" pipe_anchor_index)
if(pipe_anchor_index LESS 0)
  message(FATAL_ERROR "Pinned libusb WinUSB endpoint setup changed")
endif()
string(REPLACE "${pipe_anchor}" "${pipe_anchor}
    /* Stream8822b submits aligned 16384-byte reads on EP 0x84. Keep them queued
       at the host controller instead of serializing them in WinUSB. */
    const uint16_t vid = dev_handle->dev->device_descriptor.idVendor;
    const uint16_t pid = dev_handle->dev->device_descriptor.idProduct;
    const bool rtl8822b = (vid == 0x0bda && pid == 0xb812) ||
                         (vid == 0x2357 && (pid == 0x0138 || pid == 0x0115 || pid == 0x012d));
    if (sub_api == SUB_API_WINUSB && endpoint_address == 0x84 &&
        dev_handle->dev->speed >= LIBUSB_SPEED_SUPER && rtl8822b) {
      ULONG maximum = 0, length = sizeof(maximum);
      if (WinUSBX[sub_api].GetPipePolicy(winusb_handle, endpoint_address,
          MAXIMUM_TRANSFER_SIZE, &length, &maximum) && maximum >= 16384) {
        policy = true;
        if (!WinUSBX[sub_api].SetPipePolicy(winusb_handle, endpoint_address,
            RAW_IO, sizeof(policy), &policy))
          usbi_warn(HANDLE_CTX(dev_handle), \"could not enable RAW_IO on streaming endpoint\");
      }
    }" winusb_code "${winusb_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/windows_winusb.c" CONTENT "${winusb_code}" @ONLY)
target_sources(phonevisual_usb PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/windows_winusb.c")
configure_file("${LIBUSB_ROOT}/libusb.h" "${CMAKE_CURRENT_BINARY_DIR}/include/libusb-1.0/libusb.h" COPYONLY)
target_include_directories(phonevisual_usb PUBLIC "${LIBUSB_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/include"
                           PRIVATE "${CMAKE_CURRENT_LIST_DIR}" "${LIBUSB_ROOT}/os")
target_link_libraries(phonevisual_usb PUBLIC setupapi user32)
add_library(PkgConfig::libusb ALIAS phonevisual_usb)
list(PREPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_LIST_DIR}/cmake")
add_subdirectory("${FPVDROID_ROOT}/native" fpvdroid EXCLUDE_FROM_ALL)

# Match the RTL8822B receive-side fixes used by the Android build.
function(patch_wifi_sdr source anchor replacement)
  set(input "${FPVDROID_ROOT}/third_party/wifi-sdr/src/${source}.cpp")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${input}")
  file(READ "${input}" code)
  string(FIND "${code}" "${anchor}" position)
  if(position LESS 0)
    message(FATAL_ERROR "Pinned wifi-sdr source changed: ${source}")
  endif()
  string(REPLACE "${anchor}" "${replacement}" code "${code}")
  set(generated "${CMAKE_CURRENT_BINARY_DIR}/wsdr_${source}.cpp")
  file(CONFIGURE OUTPUT "${generated}" CONTENT "${code}" @ONLY)
  get_target_property(sources wsdrcore SOURCES)
  list(REMOVE_ITEM sources "src/${source}.cpp")
  set_target_properties(wsdrcore PROPERTIES SOURCES "${sources}")
  target_sources(wsdrcore PRIVATE "${generated}")
endfunction()
patch_wifi_sdr(session "  _reg = std::make_unique<Reg>(h, _ss);" [=[  _reg = std::make_unique<Reg>(h, _ss);
  if (_ss && _chip == "RTL8822B")
    _reg->m8(0xFF08, 0x18, 0);]=])
patch_wifi_sdr(receiver "      c.guard_us = 4;" "      c.guard_us = cur.centre > 0 && !_caps.cu ? 2 : 4;")

# Repair isolated unlocked NTSC/PAL rows in the native analog decoder without
# delaying the rest of the field. The pinned project sources remain reusable.
get_target_property(dsp_sources fpvdroid_dsp SOURCES)
list(REMOVE_ITEM dsp_sources dsp/video.cpp)
set_target_properties(fpvdroid_dsp PROPERTIES SOURCES "${dsp_sources}")
set(video_source "${FPVDROID_ROOT}/native/dsp/video.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${video_source}")
file(READ "${video_source}" video_code)
set(row_storage "std::vector<uint8_t> fieldA, fieldB, frame;")
set(row_alloc "fieldB = fieldA;")
set(row_render "drawer.draw(field_row(l.k), R, l, DrawParams{levels.sign, lv.tip, lv.blank, filt.cdel()});")
foreach(anchor row_storage row_alloc row_render)
  string(FIND "${video_code}" "${${anchor}}" anchor_index)
  if(anchor_index LESS 0)
    message(FATAL_ERROR "Pinned fpvDROID video decoder changed at ${anchor}")
  endif()
endforeach()
string(REPLACE "${row_storage}" "${row_storage}
  std::vector<uint8_t> row_locked[2];" video_code "${video_code}")
string(REPLACE "${row_alloc}" "${row_alloc}
    for (auto &rows : row_locked) rows.assign(s.window.lines, 0);" video_code "${video_code}")
string(REPLACE "${row_render}" "auto &was_locked = row_locked[cur_field][l.k];
    const bool retain = !locked && was_locked && !hold.holding() && miss_run <= 8 &&
                        recent_n >= 128 && recent_locked * 10 >= recent_n * 9;
    if (!retain)
      ${row_render}
    was_locked = locked;" video_code "${video_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/video.cpp" CONTENT "${video_code}" @ONLY)
target_sources(fpvdroid_dsp PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/video.cpp")

# Keep fpvDROID's portable policy and replace its POSIX-only priority setup.
get_target_property(radio_sources fpvdroid_radio SOURCES)
list(REMOVE_ITEM radio_sources radio/thread_placement.cpp radio/radio.cpp radio/fallback_policy.cpp radio/frame_gate.cpp)
list(REMOVE_ITEM radio_sources radio/hdz_watch.cpp)
set_target_properties(fpvdroid_radio PROPERTIES SOURCES "${radio_sources}")
set(hdz_source "${FPVDROID_ROOT}/native/radio/hdz_watch.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${hdz_source}")
file(READ "${hdz_source}" hdz_code)
set(osd_anchor [=[      if (_set.osd_shown && _set.osd.has_font()) {
        {
          std::lock_guard<std::mutex> l(_sm);
          osd = _osd;
        }
        _set.osd.draw(osd, rgbx.data(), m.w, m.h, y0, y1);
      }]=])
string(FIND "${hdz_code}" "${osd_anchor}" osd_index)
if(osd_index LESS 0)
  message(FATAL_ERROR "Pinned HDZero OSD draw point changed")
endif()
string(PREPEND hdz_code "#include <cstring>\n")
string(REPLACE "namespace kp {" "namespace kp {\nvoid (*phonevisual_osd_sink)(const hdz::Osd &) = nullptr;" hdz_code "${hdz_code}")
string(REPLACE "${osd_anchor}" [=[      if (f.row1 == m.rows) {
        hdz::Osd latest;
        {
          std::lock_guard<std::mutex> l(_sm);
          latest = _osd;
        }
        if (latest.cols != osd.cols || latest.rows != osd.rows ||
            std::memcmp(latest.cell, osd.cell, sizeof(osd.cell)) != 0) {
          osd = latest;
          if (phonevisual_osd_sink) phonevisual_osd_sink(osd);
        }
      }]=] hdz_code "${hdz_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/hdz_watch.cpp" CONTENT "${hdz_code}" @ONLY)
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/hdz_watch.cpp")
set(radio_source "${FPVDROID_ROOT}/native/radio/radio.cpp")
set(fallback_source "${FPVDROID_ROOT}/native/radio/fallback_policy.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${radio_source}" "${fallback_source}")
file(READ "${radio_source}" radio_code)
file(READ "${fallback_source}" fallback_code)
set(depth_anchor "constexpr int kWatchDepth40 = 768;")
set(fallback_anchor "if (lost < static_cast<uint64_t>(kDrops)) return false;")
string(FIND "${radio_code}" "${depth_anchor}" depth_anchor_index)
string(FIND "${fallback_code}" "${fallback_anchor}" fallback_anchor_index)
if(depth_anchor_index LESS 0 OR fallback_anchor_index LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID receive policy changed")
endif()
string(REPLACE "${depth_anchor}" "constexpr int kWatchDepth40 = 1024;" radio_code "${radio_code}")
set(iq_anchor "  record_bank(b);\n  // the chip's DC filter undone")
string(FIND "${radio_code}" "${iq_anchor}" iq_index)
if(iq_index LESS 0)
  message(FATAL_ERROR "Pinned analog I/Q repair point changed")
endif()
string(REPLACE "#include \"radio.h\"" "#include \"radio.h\"\n#include \"iq_marker_repair.h\"" radio_code "${radio_code}")
string(REPLACE "${iq_anchor}"
  "  record_bank(b);\n  if (b.fs >= 40e6) phonevisual::conceal_transport_markers(b.data, _iq);\n  // the chip's DC filter undone"
  radio_code "${radio_code}")
string(REPLACE "s.rate_sel = 1;  // 40 MS/s" "s.rate_sel = 2;  // 20 MS/s" radio_code "${radio_code}")
set(diversity_anchor "const Diversity d = _diversity.load();")
string(FIND "${radio_code}" "${diversity_anchor}" diversity_index)
if(diversity_index LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID analog diversity selection changed")
endif()
string(REPLACE "${diversity_anchor}"
  "const Diversity d = fs >= 40e6 ? Diversity::Off : _diversity.load();" radio_code "${radio_code}")
target_include_directories(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_LIST_DIR}/../../app/src/main/cpp")
string(REPLACE "${fallback_anchor}"
  "/* Let isolated USB stalls pass, but switch down when gaps persist
     often enough to corrupt multiple pictures per second. */
  constexpr uint64_t kWindowsLostBanks = 40;
  if (!kept_up || lost < kWindowsLostBanks) return false;"
  fallback_code "${fallback_code}")
set(gate_source "${FPVDROID_ROOT}/native/radio/frame_gate.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${gate_source}")
file(READ "${gate_source}" gate_code)
set(gate_anchor "  if (!_on || now_ms - _last_ms < kEveryMs) return;")
string(FIND "${gate_code}" "${gate_anchor}" gate_index)
if(gate_index LESS 0)
  message(FATAL_ERROR "Pinned fpvDROID frame gate changed")
endif()
string(REPLACE "${gate_anchor}" [=[  // Windows presents whole fields. A new gap invalidates the field being built
  // even when a previous gap occurred less than 100 ms ago.
  if (!_on) return;]=] gate_code "${gate_code}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/frame_gate.cpp" CONTENT "${gate_code}" @ONLY)
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/radio.cpp" CONTENT "${radio_code}" @ONLY)
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/fallback_policy.cpp" CONTENT "${fallback_code}" @ONLY)
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/radio.cpp" "${CMAKE_CURRENT_BINARY_DIR}/fallback_policy.cpp"
               "${CMAKE_CURRENT_BINARY_DIR}/frame_gate.cpp")
set(placement "${FPVDROID_ROOT}/native/radio/thread_placement.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${placement}")
file(READ "${placement}" placement_source)
string(REPLACE "#include <pthread.h>\n#include <sched.h>\n#include <sys/resource.h>\n#include <unistd.h>"
               "#include <windows.h>" placement_source "${placement_source}")
string(REPLACE "  const int tid = static_cast<int>(gettid());\n  const int rc = setpriority(PRIO_PROCESS, tid, -10);"
               "  const int tid = static_cast<int>(GetCurrentThreadId());\n  const int rc = SetThreadPriority(GetCurrentThread(), std::strcmp(what, \"usb stream\") == 0 ? THREAD_PRIORITY_HIGHEST : THREAD_PRIORITY_ABOVE_NORMAL) ? 0 : -1;"
               placement_source "${placement_source}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/thread_placement.cpp" CONTENT "${placement_source}" @ONLY)
target_sources(fpvdroid_radio PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/thread_placement.cpp")

# The upstream HDZero watch test builds its own copy of this translation unit.
if(TARGET kp_hdz_watch_tests)
  get_target_property(hdz_watch_test_sources kp_hdz_watch_tests SOURCES)
  list(REMOVE_ITEM hdz_watch_test_sources radio/thread_placement.cpp)
  set_target_properties(kp_hdz_watch_tests PROPERTIES SOURCES "${hdz_watch_test_sources}")
  target_sources(kp_hdz_watch_tests PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/thread_placement.cpp")
endif()

add_executable(PhoneVisual.Radio radio_main.cpp)
target_link_libraries(PhoneVisual.Radio PRIVATE fpvdroid_radio)
