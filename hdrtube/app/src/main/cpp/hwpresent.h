// Direct presentation of rendered frames to the display hardware (see hwpresent.cc).
#pragma once

#include <android/native_window.h>

#include <string>

enum { HW_OK = 0, HW_DROPPED = 1, HW_ERROR = -1 };

// Bit 0: the platform has the APIs (Android 10+). Bit 1: 10-bit RGB buffers
// the GPU can render into and the display hardware can show are available.
int hw_probe(int width, int height);
void* hw_create(ANativeWindow* window);
void hw_set_frame_rate(void* presenter, float fps);
// GL thread, context current. hw_begin binds a free 10-bit render target of
// width x height (HW_DROPPED if none is free soon); draw the frame into it,
// then hw_end shows it, letterboxed into the view.
// md: SMPTE 2086 primaries/white (8 floats), max/min luminance, MaxCLL, MaxFALL; or null.
int hw_begin(void* presenter, int width, int height);
int hw_end(void* presenter, int view_w, int view_h, const float* md);
// Per-step timings since the last call.
std::string hw_stats(void* presenter);
void hw_hide(void* presenter);
void hw_destroy(void* presenter);
