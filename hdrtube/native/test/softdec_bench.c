// Throughput benchmark: decodes an IVF clip from memory through softdec,
// repeating it until at least `seconds` have passed, and prints frames/s.
//   softdec_bench <av1|vp9> clip.ivf [threads=4] [seconds=10] [framedelay=0] [copy=0] [skip_filters=0] [helper]
// copy=1 also copies every picture once (what the JNI layer does per frame).
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/resource.h>
#include "../../app/src/main/cpp/softdec.h"

static double cpu(void) {
  struct rusage u;
  getrusage(RUSAGE_SELF, &u);
  return u.ru_utime.tv_sec + u.ru_utime.tv_usec * 1e-6 + u.ru_stime.tv_sec + u.ru_stime.tv_usec * 1e-6;
}

static double now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec + t.tv_nsec * 1e-9;
}

typedef struct { uint8_t* data; uint32_t size; } Pkt;

int main(int argc, char** argv) {
  if (argc < 3) { fprintf(stderr, "usage: %s <av1|vp9> clip.ivf [threads] [seconds] [framedelay] [copy]\n", argv[0]); return 2; }
  int codec = strcmp(argv[1], "av1") == 0 ? SD_CODEC_AV1 : SD_CODEC_VP9;
  int threads = argc > 3 ? atoi(argv[3]) : 4;
  double seconds = argc > 4 ? atof(argv[4]) : 10;
  int framedelay = argc > 5 ? atoi(argv[5]) : 0;
  int copy = argc > 6 ? atoi(argv[6]) : 0;
  int skip = argc > 7 ? atoi(argv[7]) : 0;
  const char* helper = argc > 8 ? argv[8] : NULL;

  FILE* in = fopen(argv[2], "rb");
  if (!in) { perror(argv[2]); return 1; }
  uint8_t hdr[32];
  if (fread(hdr, 1, 32, in) != 32) return 1;
  Pkt* pk = NULL; int n = 0, cap = 0;
  for (;;) {
    uint8_t fh[12];
    if (fread(fh, 1, 12, in) != 12) break;
    uint32_t sz = fh[0] | fh[1] << 8 | fh[2] << 16 | (uint32_t)fh[3] << 24;
    if (n == cap) { cap = cap ? cap * 2 : 256; pk = realloc(pk, cap * sizeof *pk); }
    pk[n].data = malloc(sz); pk[n].size = sz;
    if (fread(pk[n].data, 1, sz, in) != sz) break;
    n++;
  }
  fclose(in);

  uint8_t* dst = copy ? malloc(64 << 20) : NULL;
  long frames = 0; int runs = 0;
  double t0 = now(), c0 = cpu();
  while (now() - t0 < seconds) {
    SdOptions opt = {threads, framedelay, 1, skip, helper};
    char err[256];
    SdDecoder* d = sd_open(codec, &opt, err, sizeof err);
    if (!d) { fprintf(stderr, "open: %s\n", err); return 1; }
    SdPicture p;
    for (int i = 0; i < n; i++) {
      while (sd_send(d, pk[i].data, pk[i].size, i) == SD_AGAIN) {
        if (sd_receive(d, &p) == SD_OK) {
          if (copy) for (int pl = 0; pl < 3; pl++) memcpy(dst, p.planes[pl], (size_t)p.strides[pl] * (pl ? (p.height + 1) / 2 : p.height));
          sd_release_picture(d, &p); frames++;
        }
      }
      while (sd_receive(d, &p) == SD_OK) {
        if (copy) for (int pl = 0; pl < 3; pl++) memcpy(dst, p.planes[pl], (size_t)p.strides[pl] * (pl ? (p.height + 1) / 2 : p.height));
        sd_release_picture(d, &p); frames++;
      }
    }
    sd_drain(d);
    while (sd_receive(d, &p) == SD_OK) { sd_release_picture(d, &p); frames++; }
    sd_close(d);
    runs++;
  }
  double el = now() - t0, cel = cpu() - c0;
  printf("%s %s%s threads=%d delay=%d copy=%d skip=%d: %.1f fps, %.2f ms CPU/frame (%ld frames, %d runs, %.1fs)\n",
         argv[1], sd_version(codec), helper ? " via helper" : "", threads, framedelay, copy, skip, frames / el, cel * 1000 / frames, frames, runs, el);
  return 0;
}
