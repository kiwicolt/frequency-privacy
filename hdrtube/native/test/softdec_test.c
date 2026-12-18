// Host test: decodes an IVF file through softdec with the same send/receive
// loop the Android decoder thread uses, and writes packed yuv420p16 frames.
//   softdec_test <av1|vp9> in.ivf out.yuv [threads]
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "../../app/src/main/cpp/softdec.h"

static int frames_out = 0;
static void write_pic(FILE* o, const SdPicture* p) {
  for (int pl = 0; pl < 3; pl++) {
    int w = pl ? (p->width + 1) / 2 : p->width, h = pl ? (p->height + 1) / 2 : p->height;
    for (int y = 0; y < h; y++) {
      const uint8_t* row = p->planes[pl] + y * p->strides[pl];
      if (p->bit_depth > 8) fwrite(row, 2, w, o);
      else for (int x = 0; x < w; x++) { uint16_t v = row[x]; fwrite(&v, 2, 1, o); }
    }
  }
  if (frames_out++ == 0)
    printf("first: %dx%d bd=%d 420=%d pri=%d trc=%d mtx=%d full=%d mdcv=%d maxlum=%d minlum=%d G=(%d,%d) cll=%d/%d/%d\n",
           p->width, p->height, p->bit_depth, p->chroma_420, p->primaries, p->transfer, p->matrix,
           p->full_range, p->hdr.has_mdcv, p->hdr.max_luminance, p->hdr.min_luminance,
           p->hdr.primaries[0][0], p->hdr.primaries[0][1], p->hdr.has_cll, p->hdr.max_cll, p->hdr.max_fall);
}

int main(int argc, char** argv) {
  int codec = strcmp(argv[1], "av1") == 0 ? SD_CODEC_AV1 : SD_CODEC_VP9;
  FILE* in = fopen(argv[2], "rb");
  FILE* out = fopen(argv[3], "wb");
  SdOptions opt = {argc > 4 ? atoi(argv[4]) : 4, 0, 1};
  char err[256];
  SdDecoder* d = sd_open(codec, &opt, err, sizeof err);
  if (!d) { fprintf(stderr, "open: %s\n", err); return 1; }
  printf("version %s\n", sd_version(codec));
  uint8_t hdr[32]; fread(hdr, 1, 32, in);
  uint8_t* buf = malloc(1 << 22);
  int64_t pts = 0, last_pts = -1, again = 0;
  for (;;) {
    uint8_t fh[12];
    if (fread(fh, 1, 12, in) != 12) break;
    uint32_t sz = fh[0] | fh[1] << 8 | fh[2] << 16 | (uint32_t)fh[3] << 24;
    fread(buf, 1, sz, in);
    for (;;) {
      int r = sd_send(d, buf, sz, pts);
      if (r == SD_OK) break;
      if (r != SD_AGAIN) { fprintf(stderr, "send: %s\n", sd_last_error(d)); return 1; }
      again++;
      SdPicture p;
      int rr = sd_receive(d, &p);
      if (rr == SD_OK) { if (p.pts <= last_pts) printf("PTS ORDER %lld\n", (long long)p.pts); last_pts = p.pts; write_pic(out, &p); sd_release_picture(d, &p); }
      else if (rr == SD_ERROR) { fprintf(stderr, "recv: %s\n", sd_last_error(d)); return 1; }
    }
    pts += 33333;
    SdPicture p;
    while (sd_receive(d, &p) == SD_OK) { if (p.pts <= last_pts) printf("PTS ORDER\n"); last_pts = p.pts; write_pic(out, &p); sd_release_picture(d, &p); }
  }
  sd_drain(d);
  for (;;) {
    SdPicture p;
    int r = sd_receive(d, &p);
    if (r == SD_EOF) break;
    if (r == SD_ERROR) { fprintf(stderr, "drain: %s\n", sd_last_error(d)); return 1; }
    if (r == SD_OK) { last_pts = p.pts; write_pic(out, &p); sd_release_picture(d, &p); }
  }
  sd_flush(d);
  sd_close(d);
  printf("frames=%d send_again=%lld\n", frames_out, (long long)again);
  return 0;
}
