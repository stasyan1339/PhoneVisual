// SPDX-License-Identifier: GPL-2.0-only
#pragma once
#include "video.h"
#include "osd_draw.h"

bool phonevisual_capture_hdz();
bool phonevisual_record_hdz_osd();
void phonevisual_capture_analog(const kp::Frame &frame);
void phonevisual_capture_hdz_strip(const kp::Frame &frame, const kp::OsdPainter &painter,
                                   const hdz::Osd &osd, bool done);
