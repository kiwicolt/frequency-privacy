// Software decoder backends: dav1d (AV1) and FFmpeg ffvp9 (VP9).
// See softdec.h for the contract.
#include "softdec.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <dav1d/dav1d.h>
#include <libavcodec/avcodec.h>
#include <libavutil/mastering_display_metadata.h>
#include <libavutil/pixdesc.h>

#ifndef SD_NO_REMOTE
#include "sdremote.h"
#else
typedef struct SdRemote SdRemote;
#endif

struct SdDecoder {
  int codec;
  SdRemote* remote;  // non-NULL: decoding happens in the helper process
  int draining;
  char error[256];

  // dav1d
  Dav1dContext* dav1d;
  Dav1dData pending;  // data dav1d has not fully consumed yet
  Dav1dPicture dav1d_pic;

  // ffmpeg
  AVCodecContext* av;
  AVPacket* pending_pkt;  // packet rejected with EAGAIN, to resend
  int has_pending_pkt;
  AVFrame* frame;
};

static void set_error(SdDecoder* d, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(d->error, sizeof(d->error), fmt, ap);
  va_end(ap);
}

const char* sd_last_error(SdDecoder* d) {
  if (!d) return "no decoder";
#ifndef SD_NO_REMOTE
  if (d->remote) return sdr_last_error(d->remote);
#endif
  return d->error;
}

const char* sd_backend_version(SdDecoder* d) {
#ifndef SD_NO_REMOTE
  if (d && d->remote) return sdr_version(d->remote);
#endif
  return sd_version(d ? d->codec : SD_CODEC_AV1);
}

int sd_is_remote(SdDecoder* d) { return d && d->remote != NULL; }

const char* sd_version(int codec) {
  if (codec == SD_CODEC_AV1) return dav1d_version();
  return av_version_info();
}

// ---------------------------------------------------------------------------
// dav1d
// ---------------------------------------------------------------------------

static int dav1d_open_impl(SdDecoder* d, const SdOptions* o) {
  Dav1dSettings s;
  dav1d_default_settings(&s);
  s.n_threads = o->threads > 0 ? o->threads : 0;
  s.max_frame_delay = o->max_frame_delay > 0 ? o->max_frame_delay : 0;
  s.apply_grain = o->apply_film_grain ? 1 : 0;
  s.all_layers = 0;
  s.output_invisible_frames = 0;
  if (o->skip_filters >= 2) s.inloop_filters = DAV1D_INLOOPFILTER_NONE;
  else if (o->skip_filters == 1) s.inloop_filters = DAV1D_INLOOPFILTER_DEBLOCK | DAV1D_INLOOPFILTER_CDEF;
  int r = dav1d_open(&d->dav1d, &s);
  if (r < 0) {
    set_error(d, "dav1d_open failed: %d", r);
    return SD_ERROR;
  }
  return SD_OK;
}

// Pushes d->pending into dav1d. Returns SD_OK when fully consumed, SD_AGAIN
// when dav1d needs pictures pulled first, SD_ERROR otherwise.
static int dav1d_push_pending(SdDecoder* d) {
  while (d->pending.sz > 0) {
    int r = dav1d_send_data(d->dav1d, &d->pending);
    if (r == DAV1D_ERR(EAGAIN)) return SD_AGAIN;
    if (r < 0) {
      dav1d_data_unref(&d->pending);
      set_error(d, "dav1d_send_data failed: %d", r);
      return SD_ERROR;
    }
  }
  if (d->pending.ref) dav1d_data_unref(&d->pending);
  return SD_OK;
}

static int dav1d_send_impl(SdDecoder* d, const uint8_t* data, size_t size, int64_t pts) {
  if (d->pending.sz > 0) {
    int r = dav1d_push_pending(d);
    if (r != SD_OK) return r;
  }
  uint8_t* buf = dav1d_data_create(&d->pending, size);
  if (!buf) {
    set_error(d, "dav1d_data_create(%zu) failed", size);
    return SD_ERROR;
  }
  memcpy(buf, data, size);
  d->pending.m.timestamp = pts;
  int r = dav1d_push_pending(d);
  // A partially consumed buffer stays pending; the input itself is accepted.
  return r == SD_ERROR ? SD_ERROR : SD_OK;
}

static void fill_from_dav1d(SdPicture* out, const Dav1dPicture* p) {
  memset(out, 0, sizeof(*out));
  out->width = p->p.w;
  out->height = p->p.h;
  out->bit_depth = p->p.bpc;
  out->chroma_420 = p->p.layout == DAV1D_PIXEL_LAYOUT_I420;
  for (int i = 0; i < 3; i++) out->planes[i] = (const uint8_t*)p->data[i];
  out->strides[0] = p->stride[0];
  out->strides[1] = p->stride[1];
  out->strides[2] = p->stride[1];
  out->pts = p->m.timestamp;
  out->primaries = p->seq_hdr ? (int)p->seq_hdr->pri : -1;
  out->transfer = p->seq_hdr ? (int)p->seq_hdr->trc : -1;
  out->matrix = p->seq_hdr ? (int)p->seq_hdr->mtrx : -1;
  out->full_range = p->seq_hdr ? p->seq_hdr->color_range : 0;
  if (p->mastering_display) {
    const Dav1dMasteringDisplay* m = p->mastering_display;
    out->hdr.has_mdcv = 1;
    // 0.16 fixed point -> 0.00002 units
    for (int i = 0; i < 3; i++)
      for (int j = 0; j < 2; j++)
        out->hdr.primaries[i][j] = (int)(((int64_t)m->primaries[i][j] * 50000 + 32768) >> 16);
    out->hdr.white_point[0] = (int)(((int64_t)m->white_point[0] * 50000 + 32768) >> 16);
    out->hdr.white_point[1] = (int)(((int64_t)m->white_point[1] * 50000 + 32768) >> 16);
    // 24.8 -> 0.0001 cd/m2 ; 18.14 -> 0.0001 cd/m2
    out->hdr.max_luminance = (int)(((int64_t)m->max_luminance * 10000) >> 8);
    out->hdr.min_luminance = (int)(((int64_t)m->min_luminance * 10000) >> 14);
  }
  if (p->content_light) {
    out->hdr.has_cll = 1;
    out->hdr.max_cll = p->content_light->max_content_light_level;
    out->hdr.max_fall = p->content_light->max_frame_average_light_level;
  }
}

static int dav1d_receive_impl(SdDecoder* d, SdPicture* out) {
  if (d->pending.sz > 0) {
    if (dav1d_push_pending(d) == SD_ERROR) return SD_ERROR;
  }
  memset(&d->dav1d_pic, 0, sizeof(d->dav1d_pic));
  int r = dav1d_get_picture(d->dav1d, &d->dav1d_pic);
  if (r == DAV1D_ERR(EAGAIN)) {
    // With no more input coming, EAGAIN means fully drained.
    return (d->draining && d->pending.sz == 0) ? SD_EOF : SD_AGAIN;
  }
  if (r < 0) {
    set_error(d, "dav1d_get_picture failed: %d", r);
    return SD_ERROR;
  }
  fill_from_dav1d(out, &d->dav1d_pic);
  out->opaque = &d->dav1d_pic;
  return SD_OK;
}

// ---------------------------------------------------------------------------
// FFmpeg VP9
// ---------------------------------------------------------------------------

static int ffvp9_open_impl(SdDecoder* d, const SdOptions* o) {
  const AVCodec* codec = avcodec_find_decoder(AV_CODEC_ID_VP9);
  if (!codec) {
    set_error(d, "ffvp9 decoder not compiled in");
    return SD_ERROR;
  }
  d->av = avcodec_alloc_context3(codec);
  d->frame = av_frame_alloc();
  d->pending_pkt = av_packet_alloc();
  if (!d->av || !d->frame || !d->pending_pkt) {
    set_error(d, "out of memory");
    return SD_ERROR;
  }
  d->av->thread_count = o->threads > 0 ? o->threads : 0;
  // Frame threading scales best; slice (tile) threading helps on top of it.
  d->av->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
  if (o->skip_filters >= 1) d->av->skip_loop_filter = AVDISCARD_NONKEY;
  int r = avcodec_open2(d->av, codec, NULL);
  if (r < 0) {
    set_error(d, "avcodec_open2 failed: %s", av_err2str(r));
    return SD_ERROR;
  }
  return SD_OK;
}

static int ffvp9_resend_pending(SdDecoder* d) {
  if (!d->has_pending_pkt) return SD_OK;
  int r = avcodec_send_packet(d->av, d->pending_pkt);
  if (r == AVERROR(EAGAIN)) return SD_AGAIN;
  av_packet_unref(d->pending_pkt);
  d->has_pending_pkt = 0;
  if (r < 0 && r != AVERROR_EOF) {
    set_error(d, "avcodec_send_packet failed: %s", av_err2str(r));
    return SD_ERROR;
  }
  return SD_OK;
}

static int ffvp9_send_impl(SdDecoder* d, const uint8_t* data, size_t size, int64_t pts) {
  int r = ffvp9_resend_pending(d);
  if (r != SD_OK) return r;
  if (av_new_packet(d->pending_pkt, (int)size) < 0) {
    set_error(d, "av_new_packet(%zu) failed", size);
    return SD_ERROR;
  }
  memcpy(d->pending_pkt->data, data, size);
  d->pending_pkt->pts = pts;
  d->has_pending_pkt = 1;
  r = ffvp9_resend_pending(d);
  return r == SD_ERROR ? SD_ERROR : SD_OK;  // EAGAIN: kept pending, accepted
}

static int map_trc_ff(int trc) {
  return trc == AVCOL_TRC_UNSPECIFIED ? -1 : trc;
}

static int ffvp9_receive_impl(SdDecoder* d, SdPicture* out) {
  if (ffvp9_resend_pending(d) == SD_ERROR) return SD_ERROR;
  int r = avcodec_receive_frame(d->av, d->frame);
  if (r == AVERROR(EAGAIN)) return SD_AGAIN;
  if (r == AVERROR_EOF) return SD_EOF;
  if (r < 0) {
    set_error(d, "avcodec_receive_frame failed: %s", av_err2str(r));
    return SD_ERROR;
  }
  AVFrame* f = d->frame;
  memset(out, 0, sizeof(*out));
  const AVPixFmtDescriptor* desc = av_pix_fmt_desc_get((enum AVPixelFormat)f->format);
  out->width = f->width;
  out->height = f->height;
  out->bit_depth = desc ? desc->comp[0].depth : 8;
  out->chroma_420 = desc && desc->log2_chroma_w == 1 && desc->log2_chroma_h == 1 &&
                    !(desc->flags & AV_PIX_FMT_FLAG_RGB) && desc->nb_components == 3;
  for (int i = 0; i < 3; i++) {
    out->planes[i] = f->data[i];
    out->strides[i] = f->linesize[i];
  }
  out->pts = f->pts != AV_NOPTS_VALUE ? f->pts : f->best_effort_timestamp;
  out->primaries = f->color_primaries == AVCOL_PRI_UNSPECIFIED ? -1 : (int)f->color_primaries;
  out->transfer = map_trc_ff(f->color_trc);  // VP9 bitstreams never carry this
  out->matrix = f->colorspace == AVCOL_SPC_UNSPECIFIED ? -1 : (int)f->colorspace;
  out->full_range = f->color_range == AVCOL_RANGE_JPEG;
  AVFrameSideData* sd = av_frame_get_side_data(f, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA);
  if (sd) {
    const AVMasteringDisplayMetadata* m = (const AVMasteringDisplayMetadata*)sd->data;
    if (m->has_primaries) {
      out->hdr.has_mdcv = 1;
      for (int i = 0; i < 3; i++)
        for (int j = 0; j < 2; j++)
          out->hdr.primaries[i][j] = (int)(av_q2d(m->display_primaries[i][j]) * 50000 + 0.5);
      out->hdr.white_point[0] = (int)(av_q2d(m->white_point[0]) * 50000 + 0.5);
      out->hdr.white_point[1] = (int)(av_q2d(m->white_point[1]) * 50000 + 0.5);
    }
    if (m->has_luminance) {
      out->hdr.max_luminance = (int)(av_q2d(m->max_luminance) * 10000 + 0.5);
      out->hdr.min_luminance = (int)(av_q2d(m->min_luminance) * 10000 + 0.5);
    }
  }
  sd = av_frame_get_side_data(f, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL);
  if (sd) {
    const AVContentLightMetadata* c = (const AVContentLightMetadata*)sd->data;
    out->hdr.has_cll = 1;
    out->hdr.max_cll = (int)c->MaxCLL;
    out->hdr.max_fall = (int)c->MaxFALL;
  }
  out->opaque = f;
  return SD_OK;
}

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

SdDecoder* sd_open(int codec, const SdOptions* options, char* err, size_t err_len) {
  SdDecoder* d = (SdDecoder*)calloc(1, sizeof(SdDecoder));
  if (!d) return NULL;
  d->codec = codec;
  SdOptions defaults = {0, 0, 1, 0, NULL};
  if (!options) options = &defaults;
#ifndef SD_NO_REMOTE
  if (options->helper_path) {
    d->remote = sdr_open(options->helper_path, codec, options, err, err_len);
    if (!d->remote) {
      free(d);
      return NULL;
    }
    return d;
  }
#endif
  int r = SD_ERROR;
  if (codec == SD_CODEC_AV1) r = dav1d_open_impl(d, options);
  else if (codec == SD_CODEC_VP9) r = ffvp9_open_impl(d, options);
  else set_error(d, "unknown codec %d", codec);
  if (r != SD_OK) {
    if (err) snprintf(err, err_len, "%s", d->error);
    sd_close(d);
    return NULL;
  }
  return d;
}

int sd_send(SdDecoder* d, const uint8_t* data, size_t size, int64_t pts) {
  if (d->draining) return SD_ERROR;
#ifndef SD_NO_REMOTE
  if (d->remote) return sdr_send(d->remote, data, size, pts);
#endif
  return d->codec == SD_CODEC_AV1 ? dav1d_send_impl(d, data, size, pts)
                                  : ffvp9_send_impl(d, data, size, pts);
}

int sd_drain(SdDecoder* d) {
  d->draining = 1;
#ifndef SD_NO_REMOTE
  if (d->remote) return sdr_drain(d->remote);
#endif
  if (d->codec == SD_CODEC_VP9) {
    // The pending packet must go in before the flush packet.
    while (d->has_pending_pkt) {
      int r = ffvp9_resend_pending(d);
      if (r == SD_ERROR) return SD_ERROR;
      if (r == SD_AGAIN) return SD_OK;  // receive() keeps pushing it
    }
    avcodec_send_packet(d->av, NULL);
  }
  return SD_OK;
}

int sd_receive(SdDecoder* d, SdPicture* out) {
#ifndef SD_NO_REMOTE
  if (d->remote) return sdr_receive(d->remote, out);
#endif
  if (d->codec == SD_CODEC_AV1) return dav1d_receive_impl(d, out);
  if (d->draining && d->has_pending_pkt) {
    int r = ffvp9_resend_pending(d);
    if (r == SD_ERROR) return SD_ERROR;
    if (r == SD_OK) avcodec_send_packet(d->av, NULL);
  }
  return ffvp9_receive_impl(d, out);
}

void sd_release_picture(SdDecoder* d, SdPicture* pic) {
  if (!pic || !pic->opaque) return;
#ifndef SD_NO_REMOTE
  if (d->remote) {
    sdr_release_ref(pic->opaque);
    pic->opaque = NULL;
    return;
  }
#endif
  if (d->codec == SD_CODEC_AV1) dav1d_picture_unref((Dav1dPicture*)pic->opaque);
  else av_frame_unref((AVFrame*)pic->opaque);
  pic->opaque = NULL;
}

typedef struct SdDetached {
  SdPicture pic;  // first member: SdPicture* <-> SdDetached*
  int codec;
  Dav1dPicture dav1d;
  AVFrame* av;
} SdDetached;

SdPicture* sd_detach_picture(SdDecoder* d, SdPicture* pic) {
  if (!pic || !pic->opaque) return NULL;
  SdDetached* h = calloc(1, sizeof(*h));
  if (!h) return NULL;
  h->pic = *pic;
  h->codec = d->codec;
  if (d->remote) {
    h->codec = 0;  // remote: opaque is an SdRemoteRef, moved as is
  } else if (d->codec == SD_CODEC_AV1) {
    h->dav1d = *(Dav1dPicture*)pic->opaque;  // takes over the reference
    memset(pic->opaque, 0, sizeof(Dav1dPicture));
    h->pic.opaque = &h->dav1d;
  } else {
    h->av = av_frame_alloc();
    if (!h->av) {
      free(h);
      return NULL;
    }
    av_frame_move_ref(h->av, (AVFrame*)pic->opaque);
    h->pic.opaque = h->av;
  }
  pic->opaque = NULL;
  return &h->pic;
}

void sd_free_detached(SdPicture* detached) {
  if (!detached) return;
  SdDetached* h = (SdDetached*)detached;
#ifndef SD_NO_REMOTE
  if (h->codec == 0) sdr_release_ref(h->pic.opaque);
  else
#endif
  if (h->codec == SD_CODEC_AV1) dav1d_picture_unref(&h->dav1d);
  else av_frame_free(&h->av);
  free(h);
}

void sd_flush(SdDecoder* d) {
  d->draining = 0;
#ifndef SD_NO_REMOTE
  if (d->remote) {
    sdr_flush(d->remote);
    return;
  }
#endif
  if (d->codec == SD_CODEC_AV1) {
    if (d->pending.ref) dav1d_data_unref(&d->pending);
    memset(&d->pending, 0, sizeof(d->pending));
    dav1d_flush(d->dav1d);
  } else {
    if (d->has_pending_pkt) av_packet_unref(d->pending_pkt);
    d->has_pending_pkt = 0;
    avcodec_flush_buffers(d->av);
  }
}

void sd_close(SdDecoder* d) {
  if (!d) return;
#ifndef SD_NO_REMOTE
  if (d->remote) sdr_close(d->remote);
#endif
  if (d->dav1d) {
    if (d->pending.ref) dav1d_data_unref(&d->pending);
    dav1d_close(&d->dav1d);
  }
  if (d->av) avcodec_free_context(&d->av);
  if (d->frame) av_frame_free(&d->frame);
  if (d->pending_pkt) av_packet_free(&d->pending_pkt);
  free(d);
}
