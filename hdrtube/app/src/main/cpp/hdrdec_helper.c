// hdrdec_helper: decoder process for softdec's remote backend (see sdproto.h).
//
// Built as a static executable so it needs nothing from the device's
// userspace: on the Shield TV 2019 it is a 64-bit program started by the
// 32-bit app. It serves one decoder over the socket on fd 3 (argv[1]) and
// exits when the socket closes.
//   hdrdec_helper <socket-fd>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

#include "sdproto.h"
#include "softdec.h"

SDP_CHECK_LAYOUT();

static int g_sock = 3;

static int read_all(void* buf, size_t n) {
  uint8_t* p = buf;
  while (n > 0) {
    ssize_t r = recv(g_sock, p, n, 0);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    p += r;
    n -= (size_t)r;
  }
  return 0;
}

static int write_all(const void* buf, size_t n) {
  const uint8_t* p = buf;
  while (n > 0) {
    ssize_t w = send(g_sock, p, n, MSG_NOSIGNAL);
    if (w < 0 && errno == EINTR) continue;
    if (w <= 0) return -1;
    p += w;
    n -= (size_t)w;
  }
  return 0;
}

static int reply(uint32_t type, const void* payload, size_t n) {
  SdpHeader h = {type, (uint32_t)n};
  if (write_all(&h, sizeof h) != 0) return -1;
  return n ? write_all(payload, n) : 0;
}

static int reply_status(int code, const char* text) {
  SdpStatus s;
  memset(&s, 0, sizeof s);
  s.code = code;
  if (text) snprintf(s.text, sizeof s.text, "%s", text);
  return reply(SDP_STATUS, &s, sizeof s);
}

// Reads a header; if an fd came with it (SCM_RIGHTS), stores it in *fd.
static int read_header(SdpHeader* h, int* fd) {
  *fd = -1;
  struct iovec iov = {h, sizeof *h};
  char cbuf[CMSG_SPACE(sizeof(int))];
  struct msghdr m;
  memset(&m, 0, sizeof m);
  m.msg_iov = &iov;
  m.msg_iovlen = 1;
  m.msg_control = cbuf;
  m.msg_controllen = sizeof cbuf;
  ssize_t r;
  do r = recvmsg(g_sock, &m, MSG_CMSG_CLOEXEC); while (r < 0 && errno == EINTR);
  if (r <= 0) return -1;
  for (struct cmsghdr* cm = CMSG_FIRSTHDR(&m); cm; cm = CMSG_NXTHDR(&m, cm)) {
    if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) memcpy(fd, CMSG_DATA(cm), sizeof(int));
  }
  if ((size_t)r < sizeof *h) return read_all((uint8_t*)h + r, sizeof *h - (size_t)r);
  return 0;
}

typedef struct {
  uint32_t id;
  uint8_t* base;
  size_t size;
  uint64_t slot_size;
  uint32_t slot_count;
  uint8_t used[SDP_SLOTS];
} Pool;

static void copy_rows(uint8_t* dst, uint64_t dst_stride, const uint8_t* src, ptrdiff_t src_stride,
                      size_t row_bytes, int rows) {
  for (int y = 0; y < rows; y++) memcpy(dst + (size_t)y * dst_stride, src + y * src_stride, row_bytes);
}

int main(int argc, char** argv) {
  if (argc > 1) g_sock = atoi(argv[1]);
  SdDecoder* dec = NULL;
  Pool pool;
  memset(&pool, 0, sizeof pool);
  SdPicture pending;  // pulled from the decoder but not delivered yet
  int has_pending = 0;
  uint8_t* buf = NULL;
  size_t buf_size = 0;

  for (;;) {
    SdpHeader h;
    int fd;
    if (read_header(&h, &fd) != 0) break;
    if (h.size > buf_size) {
      uint8_t* nb = realloc(buf, h.size);
      if (!nb) break;
      buf = nb;
      buf_size = h.size;
    }
    if (h.size && read_all(buf, h.size) != 0) break;

    switch (h.type) {
      case SDP_OPEN: {
        const SdpOpen* o = (const SdpOpen*)buf;
        if (h.size < sizeof *o || o->protocol != SDP_VERSION) {
          reply_status(SD_ERROR, "decoder process protocol mismatch");
          break;
        }
        SdOptions opt = {o->threads, o->max_frame_delay, o->apply_film_grain, o->skip_filters, NULL};
        char err[256] = {0};
        dec = sd_open(o->codec, &opt, err, sizeof err);
        if (!dec) {
          reply_status(SD_ERROR, err);
        } else {
          char v[200];
          snprintf(v, sizeof v, "%s (%d-bit process)", sd_version(o->codec), (int)(sizeof(void*) * 8));
          reply_status(SD_OK, v);
        }
        break;
      }
      case SDP_SEND: {
        if (!dec || h.size < sizeof(SdpSend)) { reply_status(SD_ERROR, "not open"); break; }
        const SdpSend* s = (const SdpSend*)buf;
        int r = sd_send(dec, buf + sizeof *s, h.size - sizeof *s, s->pts);
        reply_status(r, r < 0 ? sd_last_error(dec) : NULL);
        break;
      }
      case SDP_DRAIN: {
        int r = dec ? sd_drain(dec) : SD_ERROR;
        reply_status(r, r < 0 && dec ? sd_last_error(dec) : NULL);
        break;
      }
      case SDP_RECEIVE: {
        if (!dec) { reply_status(SD_ERROR, "not open"); break; }
        if (!has_pending) {
          int r = sd_receive(dec, &pending);
          if (r != SD_OK) { reply_status(r, r < 0 ? sd_last_error(dec) : NULL); break; }
          has_pending = 1;
        }
        uint64_t need = sdp_picture_bytes(pending.width, pending.height, pending.bit_depth);
        if (!pool.base || need > pool.slot_size) {
          SdpNeedPool np = {need, SDP_SLOTS, 0};
          reply(SDP_NEED_POOL, &np, sizeof np);
          break;
        }
        int slot = -1;
        for (uint32_t i = 0; i < pool.slot_count; i++) if (!pool.used[i]) { slot = (int)i; break; }
        if (slot < 0) { reply_status(SD_AGAIN, NULL); break; }  // app still holds every slot

        const SdPicture* p = &pending;
        const int cw = (p->width + 1) / 2, ch = (p->height + 1) / 2;
        const int bpp = p->bit_depth > 8 ? 2 : 1;
        SdpPicture out;
        memset(&out, 0, sizeof out);
        out.pool_id = pool.id;
        out.slot = (uint32_t)slot;
        out.width = p->width;
        out.height = p->height;
        out.bit_depth = p->bit_depth;
        out.chroma_420 = p->chroma_420;
        out.strides[0] = (int64_t)sdp_row_bytes(p->width, p->bit_depth);
        out.strides[1] = out.strides[2] = (int64_t)sdp_row_bytes(cw, p->bit_depth);
        out.offsets[0] = 0;
        out.offsets[1] = (uint64_t)out.strides[0] * p->height;
        out.offsets[2] = out.offsets[1] + (uint64_t)out.strides[1] * ch;
        uint8_t* dst = pool.base + (size_t)(slot * pool.slot_size);
        copy_rows(dst, out.strides[0], p->planes[0], p->strides[0], (size_t)p->width * bpp, p->height);
        copy_rows(dst + out.offsets[1], out.strides[1], p->planes[1], p->strides[1], (size_t)cw * bpp, ch);
        copy_rows(dst + out.offsets[2], out.strides[2], p->planes[2], p->strides[2], (size_t)cw * bpp, ch);
        out.pts = p->pts;
        out.primaries = p->primaries;
        out.transfer = p->transfer;
        out.matrix = p->matrix;
        out.full_range = p->full_range;
        out.hdr = p->hdr;
        sd_release_picture(dec, &pending);
        has_pending = 0;
        pool.used[slot] = 1;
        reply(SDP_PICTURE, &out, sizeof out);
        break;
      }
      case SDP_POOL: {
        const SdpPool* sp = (const SdpPool*)buf;
        if (fd < 0 || h.size < sizeof *sp || sp->slot_count > SDP_SLOTS) {
          if (fd >= 0) close(fd);
          break;
        }
        size_t size = (size_t)(sp->slot_size * sp->slot_count);
        void* base = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        close(fd);
        if (base == MAP_FAILED) break;  // the next RECEIVE asks again
        if (pool.base) munmap(pool.base, pool.size);
        memset(&pool, 0, sizeof pool);
        pool.id = sp->pool_id;
        pool.base = base;
        pool.size = size;
        pool.slot_size = sp->slot_size;
        pool.slot_count = sp->slot_count;
        break;
      }
      case SDP_RELEASE: {
        const SdpRelease* rl = (const SdpRelease*)buf;
        if (h.size >= sizeof *rl && rl->pool_id == pool.id && rl->slot < pool.slot_count) pool.used[rl->slot] = 0;
        break;
      }
      case SDP_FLUSH:
        if (has_pending) {
          sd_release_picture(dec, &pending);
          has_pending = 0;
        }
        if (dec) sd_flush(dec);
        reply_status(SD_OK, NULL);
        break;
      case SDP_CLOSE:
        goto done;
      default:
        if (fd >= 0) close(fd);
        reply_status(SD_ERROR, "unknown request");
        break;
    }
  }
done:
  if (has_pending) sd_release_picture(dec, &pending);
  sd_close(dec);
  return 0;
}
