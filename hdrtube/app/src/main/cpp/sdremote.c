// softdec's remote backend: runs the decoder in hdrdec_helper (a separate,
// typically 64-bit, process) and maps its decoded pictures from shared memory.
// See sdproto.h for the protocol and the reasoning.
#include "sdremote.h"

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <pthread.h>

#ifdef __ANDROID__
#include <dlfcn.h>
#endif

#include "sdproto.h"

SDP_CHECK_LAYOUT();

extern char** environ;

// A shared-memory pool mapped in this process. Referenced by the connection
// while current and by every picture that lives in it.
typedef struct Pool {
  uint32_t id;
  uint8_t* base;
  size_t size;
  uint64_t slot_size;
  int refs;
} Pool;

// The socket to the helper. Referenced by SdRemote and by every outstanding
// picture (which sends RELEASE through it), so pictures can outlive close.
typedef struct Conn {
  pthread_mutex_t write_lock;
  int sock;  // -1 once closed
  int refs;
} Conn;

struct SdRemote {
  Conn* conn;
  pid_t pid;
  Pool* pool;
  uint32_t next_pool_id;
  char version[256];
  char error[256];
  uint8_t* scratch;
  size_t scratch_size;
};

// Reference held by one received picture.
typedef struct SdRemoteRef {
  Conn* conn;
  Pool* pool;
  uint32_t slot;
} SdRemoteRef;

static int atomic_add(int* p, int v) { return __atomic_add_fetch(p, v, __ATOMIC_ACQ_REL); }

static void pool_unref(Pool* p) {
  if (p && atomic_add(&p->refs, -1) == 0) {
    munmap(p->base, p->size);
    free(p);
  }
}

static void conn_unref(Conn* c) {
  if (c && atomic_add(&c->refs, -1) == 0) {
    if (c->sock >= 0) close(c->sock);
    pthread_mutex_destroy(&c->write_lock);
    free(c);
  }
}

static void set_err(SdRemote* r, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(r->error, sizeof r->error, fmt, ap);
  va_end(ap);
}

// ---- I/O --------------------------------------------------------------------

static int write_all(int fd, const void* buf, size_t n) {
  const uint8_t* p = buf;
  while (n > 0) {
    ssize_t w = send(fd, p, n, MSG_NOSIGNAL);
    if (w < 0 && errno == EINTR) continue;
    if (w <= 0) return -1;
    p += w;
    n -= (size_t)w;
  }
  return 0;
}

static int read_all(int fd, void* buf, size_t n) {
  uint8_t* p = buf;
  while (n > 0) {
    ssize_t r = recv(fd, p, n, 0);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    p += r;
    n -= (size_t)r;
  }
  return 0;
}

// Sends one message (header + up to two payload parts), optionally with an fd.
static int send_msg(Conn* c, uint32_t type, const void* a, size_t an, const void* b, size_t bn,
                    int pass_fd) {
  SdpHeader h = {type, (uint32_t)(an + bn)};
  pthread_mutex_lock(&c->write_lock);
  int ok = c->sock >= 0;
  if (ok) {
    struct iovec iov[3] = {{&h, sizeof h}, {(void*)a, an}, {(void*)b, bn}};
    struct msghdr m;
    memset(&m, 0, sizeof m);
    m.msg_iov = iov;
    m.msg_iovlen = 3;
    char cbuf[CMSG_SPACE(sizeof(int))];
    if (pass_fd >= 0) {
      memset(cbuf, 0, sizeof cbuf);
      m.msg_control = cbuf;
      m.msg_controllen = sizeof cbuf;
      struct cmsghdr* cm = CMSG_FIRSTHDR(&m);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int));
      memcpy(CMSG_DATA(cm), &pass_fd, sizeof(int));
    }
    size_t total = sizeof h + an + bn;
    ssize_t w;
    do w = sendmsg(c->sock, &m, MSG_NOSIGNAL); while (w < 0 && errno == EINTR);
    ok = w >= 0;
    if (ok && (size_t)w < total) {
      // Finish a partial write (fd already went with the first byte).
      size_t done = (size_t)w;
      for (int i = 0; i < 3 && ok; i++) {
        size_t len = iov[i].iov_len;
        if (done >= len) { done -= len; continue; }
        ok = write_all(c->sock, (uint8_t*)iov[i].iov_base + done, len - done) == 0;
        done = 0;
      }
    }
  }
  pthread_mutex_unlock(&c->write_lock);
  return ok ? 0 : -1;
}

// Reads one reply. Payload goes to r->scratch.
static int read_reply(SdRemote* r, SdpHeader* h) {
  if (read_all(r->conn->sock, h, sizeof *h) != 0) {
    set_err(r, "decoder process stopped");
    return -1;
  }
  if (h->size > r->scratch_size) {
    uint8_t* s = realloc(r->scratch, h->size);
    if (!s) return -1;
    r->scratch = s;
    r->scratch_size = h->size;
  }
  if (h->size && read_all(r->conn->sock, r->scratch, h->size) != 0) {
    set_err(r, "decoder process stopped");
    return -1;
  }
  return 0;
}

// Sends a request and returns the status code of its STATUS reply.
static int request_status(SdRemote* r, uint32_t type, const void* a, size_t an, const void* b,
                          size_t bn) {
  if (send_msg(r->conn, type, a, an, b, bn, -1) != 0) {
    set_err(r, "decoder process stopped");
    return SD_ERROR;
  }
  SdpHeader h;
  if (read_reply(r, &h) != 0) return SD_ERROR;
  if (h.type != SDP_STATUS || h.size < sizeof(SdpStatus)) {
    set_err(r, "protocol error (reply %u)", h.type);
    return SD_ERROR;
  }
  const SdpStatus* st = (const SdpStatus*)r->scratch;
  if (st->code < 0) set_err(r, "%.*s", (int)sizeof st->text, st->text);
  return st->code;
}

// ---- Shared memory ----------------------------------------------------------

static int create_shm(size_t size) {
#ifdef __ANDROID__
  // ASharedMemory (API 26+) is the supported way for apps to make shared memory.
  typedef int (*create_fn)(const char*, size_t);
  static create_fn create;
  if (!create) {
    void* lib = dlopen("libandroid.so", RTLD_NOW);
    if (lib) create = (create_fn)dlsym(lib, "ASharedMemory_create");
  }
  if (create) return create("hdrtube-frames", size);
#endif
#ifdef SYS_memfd_create
  int fd = (int)syscall(SYS_memfd_create, "hdrtube-frames", 1 /* MFD_CLOEXEC */);
  if (fd >= 0 && ftruncate(fd, (off_t)size) != 0) {
    close(fd);
    return -1;
  }
  return fd;
#else
  return -1;
#endif
}

static int install_pool(SdRemote* r, uint64_t slot_size, uint32_t slot_count) {
  size_t size = (size_t)(slot_size * slot_count);
  int fd = create_shm(size);
  if (fd < 0) {
    set_err(r, "shared memory: %s", strerror(errno));
    return -1;
  }
  void* base = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
  if (base == MAP_FAILED) {
    close(fd);
    set_err(r, "mmap %zu bytes: %s", size, strerror(errno));
    return -1;
  }
  Pool* p = calloc(1, sizeof *p);
  if (!p) {
    munmap(base, size);
    close(fd);
    return -1;
  }
  p->id = ++r->next_pool_id;
  p->base = base;
  p->size = size;
  p->slot_size = slot_size;
  p->refs = 1;  // held by r->pool
  SdpPool msg = {slot_size, slot_count, p->id};
  int rc = send_msg(r->conn, SDP_POOL, &msg, sizeof msg, NULL, 0, fd);
  close(fd);  // the mappings keep the memory alive
  if (rc != 0) {
    pool_unref(p);
    set_err(r, "decoder process stopped");
    return -1;
  }
  pool_unref(r->pool);
  r->pool = p;
  return 0;
}

// ---- Public -----------------------------------------------------------------

SdRemote* sdr_open(const char* helper, int codec, const SdOptions* o, char* err, size_t err_len) {
  SdRemote* r = calloc(1, sizeof *r);
  Conn* c = calloc(1, sizeof *c);
  if (!r || !c) {
    free(r);
    free(c);
    return NULL;
  }
  pthread_mutex_init(&c->write_lock, NULL);
  c->sock = -1;
  c->refs = 1;
  r->conn = c;
  r->pid = -1;

  int sv[2];
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) != 0) {
    set_err(r, "socketpair: %s", strerror(errno));
    goto fail;
  }
  // fork + exec: only async-signal-safe calls in the child before exec.
  char* argv[] = {(char*)helper, (char*)"3", NULL};
  pid_t pid = fork();
  if (pid == 0) {
    if (dup2(sv[1], 3) < 0) _exit(126);  // dup2 clears close-on-exec
    execve(helper, argv, environ);
    _exit(127);
  }
  close(sv[1]);
  if (pid < 0) {
    close(sv[0]);
    set_err(r, "fork: %s", strerror(errno));
    goto fail;
  }
  r->pid = pid;
  c->sock = sv[0];

  SdpOpen msg = {SDP_VERSION, codec, o->threads, o->max_frame_delay, o->apply_film_grain,
                 o->skip_filters};
  if (request_status(r, SDP_OPEN, &msg, sizeof msg, NULL, 0) != SD_OK) {
    if (!r->error[0]) set_err(r, "decoder process failed to start");
    goto fail;
  }
  const SdpStatus* st = (const SdpStatus*)r->scratch;
  snprintf(r->version, sizeof r->version, "%.*s", (int)sizeof st->text, st->text);
  return r;

fail:
  if (err) snprintf(err, err_len, "%s", r->error);
  sdr_close(r);
  return NULL;
}

int sdr_send(SdRemote* r, const uint8_t* data, size_t size, int64_t pts) {
  SdpSend s = {pts};
  return request_status(r, SDP_SEND, &s, sizeof s, data, size);
}

int sdr_drain(SdRemote* r) { return request_status(r, SDP_DRAIN, NULL, 0, NULL, 0); }

int sdr_receive(SdRemote* r, SdPicture* out) {
  for (int attempt = 0; attempt < 3; attempt++) {
    if (send_msg(r->conn, SDP_RECEIVE, NULL, 0, NULL, 0, -1) != 0) {
      set_err(r, "decoder process stopped");
      return SD_ERROR;
    }
    SdpHeader h;
    if (read_reply(r, &h) != 0) return SD_ERROR;
    if (h.type == SDP_STATUS && h.size >= sizeof(SdpStatus)) {
      const SdpStatus* st = (const SdpStatus*)r->scratch;
      if (st->code < 0) set_err(r, "%.*s", (int)sizeof st->text, st->text);
      return st->code;
    }
    if (h.type == SDP_NEED_POOL && h.size >= sizeof(SdpNeedPool)) {
      const SdpNeedPool* np = (const SdpNeedPool*)r->scratch;
      if (install_pool(r, np->slot_size, np->slot_count) != 0) return SD_ERROR;
      continue;  // ask again: the helper kept the picture
    }
    if (h.type == SDP_PICTURE && h.size >= sizeof(SdpPicture)) {
      const SdpPicture* p = (const SdpPicture*)r->scratch;
      Pool* pool = r->pool;
      if (!pool || p->pool_id != pool->id || (uint64_t)(p->slot + 1) * pool->slot_size > pool->size) {
        set_err(r, "protocol error (bad slot)");
        return SD_ERROR;
      }
      SdRemoteRef* ref = malloc(sizeof *ref);
      if (!ref) return SD_ERROR;
      atomic_add(&pool->refs, 1);
      atomic_add(&r->conn->refs, 1);
      ref->conn = r->conn;
      ref->pool = pool;
      ref->slot = p->slot;
      memset(out, 0, sizeof *out);
      out->width = p->width;
      out->height = p->height;
      out->bit_depth = p->bit_depth;
      out->chroma_420 = p->chroma_420;
      const uint8_t* slot = pool->base + (size_t)(p->slot * pool->slot_size);
      for (int i = 0; i < 3; i++) {
        out->planes[i] = slot + p->offsets[i];
        out->strides[i] = (ptrdiff_t)p->strides[i];
      }
      out->pts = p->pts;
      out->primaries = p->primaries;
      out->transfer = p->transfer;
      out->matrix = p->matrix;
      out->full_range = p->full_range;
      out->hdr = p->hdr;
      out->opaque = ref;
      return SD_OK;
    }
    set_err(r, "protocol error (reply %u)", h.type);
    return SD_ERROR;
  }
  set_err(r, "decoder process kept asking for memory");
  return SD_ERROR;
}

void sdr_release_ref(void* opaque) {
  SdRemoteRef* ref = opaque;
  if (!ref) return;
  SdpRelease m = {ref->pool->id, ref->slot};
  send_msg(ref->conn, SDP_RELEASE, &m, sizeof m, NULL, 0, -1);  // fails harmlessly after close
  pool_unref(ref->pool);
  conn_unref(ref->conn);
  free(ref);
}

void sdr_flush(SdRemote* r) { request_status(r, SDP_FLUSH, NULL, 0, NULL, 0); }

void sdr_close(SdRemote* r) {
  if (!r) return;
  Conn* c = r->conn;
  if (c && c->sock >= 0) {
    send_msg(c, SDP_CLOSE, NULL, 0, NULL, 0, -1);
    pthread_mutex_lock(&c->write_lock);
    close(c->sock);
    c->sock = -1;
    pthread_mutex_unlock(&c->write_lock);
  }
  if (r->pid > 0) {
    // Give it a moment to exit by itself, then make sure.
    for (int i = 0; i < 50; i++) {
      if (waitpid(r->pid, NULL, WNOHANG) != 0) { r->pid = -1; break; }
      struct timespec ts = {0, 2 * 1000 * 1000};
      nanosleep(&ts, NULL);
    }
    if (r->pid > 0) {
      kill(r->pid, SIGKILL);
      waitpid(r->pid, NULL, 0);
    }
  }
  pool_unref(r->pool);
  conn_unref(c);
  free(r->scratch);
  free(r);
}

const char* sdr_last_error(SdRemote* r) { return r->error; }
const char* sdr_version(SdRemote* r) { return r->version; }
