// softdec's remote backend (internal to softdec.c). See sdproto.h.
#ifndef HDRTUBE_SDREMOTE_H
#define HDRTUBE_SDREMOTE_H

#include "softdec.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct SdRemote SdRemote;

SdRemote* sdr_open(const char* helper_path, int codec, const SdOptions* o, char* err, size_t err_len);
int sdr_send(SdRemote* r, const uint8_t* data, size_t size, int64_t pts);
int sdr_drain(SdRemote* r);
// On SD_OK the picture's opaque is a reference for sdr_release_ref().
int sdr_receive(SdRemote* r, SdPicture* out);
// Releases a picture reference; thread-safe, valid after sdr_close().
void sdr_release_ref(void* opaque);
void sdr_flush(SdRemote* r);
void sdr_close(SdRemote* r);
const char* sdr_last_error(SdRemote* r);
const char* sdr_version(SdRemote* r);

#ifdef __cplusplus
}
#endif

#endif  // HDRTUBE_SDREMOTE_H
