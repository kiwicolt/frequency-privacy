// Direct presentation of 10-bit frames to the display hardware (see hwpresent.cc).
#pragma once

#include <android/native_window.h>

#include <string>

enum { HW_OK = 0, HW_DROPPED = 1, HW_ERROR = -1 };

// A decoded picture: three planes of 16-bit samples holding 10-bit values.
struct HwFrame {
  const void* planes[3];
  int row_len[3];  // in samples
  int width, height;
};

// Bit 0: the platform has the APIs (Android 10+). Bit 1: 10-bit RGB buffers usable
// by the display hardware can be allocated.
int hw_probe(int width, int height);
// Which display buffer formats/usages this device supports, for diagnostics.
std::string hw_survey();
void* hw_create(ANativeWindow* window);
void hw_set_frame_rate(void* presenter, float fps);
// md: SMPTE 2086 primaries/white (8 floats), max/min luminance, MaxCLL, MaxFALL; or null.
int hw_present(void* presenter, const HwFrame& frame, int view_w, int view_h, int dataspace,
               const float* md);
// Per-step timings since the last call.
std::string hw_stats(void* presenter);
void hw_hide(void* presenter);
const char* hw_info(void* presenter);
void hw_destroy(void* presenter);
