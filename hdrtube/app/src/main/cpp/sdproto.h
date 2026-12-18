// Wire protocol between softdec's remote backend (in the app process) and
// hdrdec_helper (a separate decoder process).
//
// Why a separate process: the NVIDIA Shield TV 2019 runs a 32-bit Android
// userspace on a 64-bit kernel and CPU. The app therefore runs 32-bit code,
// but the kernel can still run a self-contained (static) 64-bit executable,
// and Android's app seccomp policy on ARM is dual-architecture. dav1d and
// ffvp9 are 19-35% faster as 64-bit code on the same core (measured with these
// exact builds), so decoding moves into a 64-bit helper process while the app
// stays 32-bit.
//
// Transport: a SOCK_STREAM Unix socket (helper side is fd 3) carrying
// [SdpHeader][payload] messages, plus shared memory for decoded pictures. The
// app creates each shared-memory pool when the helper asks for one
// (NEED_POOL) and passes the fd with SCM_RIGHTS (POOL). The helper writes each
// decoded picture into a free slot and sends PICTURE; the app hands the slot
// to the GPU straight from the shared mapping and sends RELEASE when done.
//
// Every struct here has the same layout on 32-bit ARM and AArch64 (fixed-size
// fields, 64-bit values 8-byte aligned); SDP_CHECK_LAYOUT verifies the sizes.
#ifndef HDRTUBE_SDPROTO_H
#define HDRTUBE_SDPROTO_H

#include <stdint.h>

#include "softdec.h"

#define SDP_VERSION 1
#define SDP_SLOTS 12

enum {
  // app -> helper
  SDP_OPEN = 1,     // SdpOpen; reply STATUS (text = decoder version or error)
  SDP_SEND = 2,     // SdpSend + bitstream bytes; reply STATUS
  SDP_DRAIN = 3,    // reply STATUS
  SDP_RECEIVE = 4,  // reply PICTURE, NEED_POOL or STATUS (AGAIN / EOF / ERROR)
  SDP_FLUSH = 5,    // reply STATUS
  SDP_RELEASE = 6,  // SdpRelease; no reply
  SDP_CLOSE = 7,    // no reply; helper exits
  SDP_POOL = 8,     // SdpPool + fd (SCM_RIGHTS); no reply
  // helper -> app
  SDP_STATUS = 100,     // SdpStatus
  SDP_PICTURE = 101,    // SdpPicture
  SDP_NEED_POOL = 102,  // SdpNeedPool
};

typedef struct SdpHeader {
  uint32_t type;
  uint32_t size;  // payload bytes that follow
} SdpHeader;

typedef struct SdpOpen {
  int32_t protocol;
  int32_t codec;
  int32_t threads;
  int32_t max_frame_delay;
  int32_t apply_film_grain;
  int32_t skip_filters;
} SdpOpen;

typedef struct SdpStatus {
  int32_t code;
  char text[252];
} SdpStatus;

typedef struct SdpSend {
  int64_t pts;
} SdpSend;

typedef struct SdpRelease {
  uint32_t pool_id;
  uint32_t slot;
} SdpRelease;

typedef struct SdpNeedPool {
  uint64_t slot_size;
  uint32_t slot_count;
  uint32_t reserved;
} SdpNeedPool;

typedef struct SdpPool {
  uint64_t slot_size;
  uint32_t slot_count;
  uint32_t pool_id;
} SdpPool;

typedef struct SdpPicture {
  uint32_t pool_id;
  uint32_t slot;
  int32_t width;
  int32_t height;
  int32_t bit_depth;
  int32_t chroma_420;
  uint64_t offsets[3];  // from the start of the slot
  int64_t strides[3];   // bytes
  int64_t pts;
  int32_t primaries;
  int32_t transfer;
  int32_t matrix;
  int32_t full_range;
  SdHdrMeta hdr;  // ints only
} SdpPicture;

#define SDP_CHECK_LAYOUT()                                        \
  _Static_assert(sizeof(SdpHeader) == 8, "SdpHeader");            \
  _Static_assert(sizeof(SdpOpen) == 24, "SdpOpen");               \
  _Static_assert(sizeof(SdpStatus) == 256, "SdpStatus");          \
  _Static_assert(sizeof(SdpSend) == 8, "SdpSend");                \
  _Static_assert(sizeof(SdpRelease) == 8, "SdpRelease");          \
  _Static_assert(sizeof(SdpNeedPool) == 16, "SdpNeedPool");       \
  _Static_assert(sizeof(SdpPool) == 16, "SdpPool");               \
  _Static_assert(sizeof(SdHdrMeta) == 56, "SdHdrMeta");           \
  _Static_assert(sizeof(SdpPicture) == 96 + 56, "SdpPicture")

// Packed layout the helper writes a picture in: 64-byte aligned rows.
static inline uint64_t sdp_row_bytes(int width, int bit_depth) {
  return ((uint64_t)width * (bit_depth > 8 ? 2 : 1) + 63) & ~(uint64_t)63;
}

static inline uint64_t sdp_picture_bytes(int width, int height, int bit_depth) {
  int cw = (width + 1) / 2, ch = (height + 1) / 2;
  return sdp_row_bytes(width, bit_depth) * height + 2 * sdp_row_bytes(cw, bit_depth) * ch;
}

#endif  // HDRTUBE_SDPROTO_H
