# devourer consumes this target; the Windows build uses the pinned libusb sources.
set(PkgConfig_FOUND TRUE)
macro(pkg_check_modules prefix)
  if("${prefix}" STREQUAL "libusb")
    set(libusb_FOUND TRUE)
  else()
    set("${prefix}_FOUND" FALSE)
  endif()
endmacro()
