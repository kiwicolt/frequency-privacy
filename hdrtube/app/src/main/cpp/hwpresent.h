// 10-bit HDR output without a 10-bit EGL config (see hwpresent.cc).
#pragma once

#include <android/native_window.h>

#include <string>

enum { HW_OK = 0, HW_DROPPED = 1, HW_ERROR = -1 };

// Bit 0: the entry points exist. Bit 1: 10-bit RGB buffers the GPU can render
// into and the display hardware can show are supported.
int hw_probe(int width, int height);
// Connects to the window as its buffer producer (instead of EGL).
void* hw_create(ANativeWindow* window);
void hw_set_frame_rate(void* presenter, float fps);
// GL thread, context current. hw_begin dequeues a width x height window buffer
// and binds it as the framebuffer (HW_DROPPED if it doesn't become free soon);
// draw the frame into it (row 0 is the top), then hw_end queues it.
// md: SMPTE 2086 primaries/white (8 floats), max/min luminance, MaxCLL, MaxFALL; or null.
int hw_begin(void* presenter, int width, int height);
int hw_end(void* presenter, const float* md);
// Per-step timings since the last call.
std::string hw_stats(void* presenter);
// Disconnects from the window; GL thread, context current.
void hw_destroy(void* presenter);
