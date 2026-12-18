// Common interface for the software video decoders used by HDR Tube.
//
// Both backends (dav1d for AV1, FFmpeg's ffvp9 for VP9) are multi-threaded and
// therefore asynchronous: a packet that goes in does not necessarily produce a
// picture straight away. The interface is a push/pull pair modelled on
// FFmpeg's send_packet/receive_frame:
//
//   sd_send()    hands over one compressed access unit (copied internally).
//                Returns SD_AGAIN if the decoder cannot accept more input until
//                pictures have been pulled with sd_receive().
//   sd_receive() returns the next decoded picture in presentation order, or
//                SD_AGAIN if none is ready yet, or SD_EOF once sd_drain() was
//                called and every buffered picture has been returned.
//
// Pictures reference decoder-owned memory and must be returned with
// sd_release_picture() before the next sd_receive()/sd_flush()/sd_close().
#ifndef HDRTUBE_SOFTDEC_H
#define HDRTUBE_SOFTDEC_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
  SD_OK = 0,
  SD_AGAIN = 1,
  SD_EOF = 2,
  SD_ERROR = -1,
};

enum { SD_CODEC_AV1 = 1, SD_CODEC_VP9 = 2 };

// Values follow ISO/IEC 23091-4 (H.273), which AV1, VP9 and FFmpeg all use.
enum {
  SD_TRC_UNSPECIFIED = 2,
  SD_TRC_PQ = 16,   // SMPTE ST 2084
  SD_TRC_HLG = 18,  // ARIB STD-B67
  SD_PRI_BT2020 = 9,
  SD_MTX_BT2020_NCL = 9,
};

typedef struct SdHdrMeta {
  int has_mdcv;
  // Chromaticities in units of 0.00002, luminance in units of 0.0001 cd/m2
  // (the SMPTE ST 2086 / CTA-861.3 integer representation).
  int primaries[3][2];  // R, G, B; x then y
  int white_point[2];
  int max_luminance;
  int min_luminance;
  int has_cll;
  int max_cll;
  int max_fall;
} SdHdrMeta;

typedef struct SdPicture {
  int width;
  int height;
  int bit_depth;       // 8, 10 or 12
  int chroma_420;      // 1 if 4:2:0 (the only layout the renderer supports)
  const uint8_t* planes[3];
  ptrdiff_t strides[3];  // in bytes
  int64_t pts;
  // Colour description from the bitstream; -1 when the stream does not say.
  int primaries;
  int transfer;
  int matrix;
  int full_range;
  SdHdrMeta hdr;
  void* opaque;  // backend-private reference
} SdPicture;

typedef struct SdDecoder SdDecoder;

typedef struct SdOptions {
  int threads;          // 0 = backend default
  int max_frame_delay;  // AV1 only, 0 = auto
  int apply_film_grain; // AV1 only
  // Speed over exactness, for when the CPU can't keep up. These filters are
  // in-loop, so skipping them makes later frames drift slightly from what the
  // encoder intended until the next keyframe.
  //   0 = decode exactly
  //   1 = AV1: skip loop restoration;     VP9: skip deblocking on non-key frames
  //   2 = AV1: also skip CDEF and deblocking
  int skip_filters;
  // If set, decode in a separate helper process (hdrdec_helper) started from
  // this path, e.g. a 64-bit build on a 32-bit userspace. See sdproto.h.
  const char* helper_path;
} SdOptions;

SdDecoder* sd_open(int codec, const SdOptions* options, char* err, size_t err_len);
int sd_send(SdDecoder* d, const uint8_t* data, size_t size, int64_t pts);
int sd_drain(SdDecoder* d);
int sd_receive(SdDecoder* d, SdPicture* out);
void sd_release_picture(SdDecoder* d, SdPicture* pic);
// Moves a received picture out of the decoder so it can be kept after the
// next sd_receive() and released from any thread, even after sd_close():
// the backends' frame pools are reference-counted. *pic is emptied; the
// returned copy stays valid until sd_free_detached().
SdPicture* sd_detach_picture(SdDecoder* d, SdPicture* pic);
void sd_free_detached(SdPicture* detached);
void sd_flush(SdDecoder* d);
void sd_close(SdDecoder* d);
const char* sd_last_error(SdDecoder* d);
const char* sd_version(int codec);
// Version of the decoder actually in use (the helper's, for remote decoders).
const char* sd_backend_version(SdDecoder* d);
int sd_is_remote(SdDecoder* d);

#ifdef __cplusplus
}
#endif

#endif  // HDRTUBE_SOFTDEC_H
