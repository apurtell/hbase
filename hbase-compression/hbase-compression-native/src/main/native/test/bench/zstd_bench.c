/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Development only: a kernel benchmark of Zstandard one-shot compression and
 * decompression over the benchmark module's inputs, exported to files by
 * ExportInputs. It compares the vendored Zstandard, linked in statically, with
 * other builds of the library loaded with dlopen (the copy inside zstd-jni, a
 * system libzstd), calling the same ZSTD_* functions of each. Never part of
 * the shipped library or of ctest.
 *
 *   zstd_bench <corpus-dir> [--ref name=path]... [--class C]... [--op d|c1|c3]...
 *              [--dsrc name:level] [--reps n] [--min-ms ms]
 *   zstd_bench <corpus-dir> [--ref name=path]... --profile impl class op seconds
 *
 * Every record is compressed or decompressed on its own with a reused context,
 * as HBase does: a whole data block or RPC cell block, or each WAL value.
 * Decompression input is the output of one compressor (--dsrc, default the
 * first --ref at level 3, else ours), so every decoder sees the same frames.
 * Results are user-space cycles and instructions per uncompressed byte from
 * perf counters (Linux), the median of the repetitions with the range, which
 * interleave the implementations.
 */

#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#ifdef __linux__
#include <linux/perf_event.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#endif

#include "zstd.h"
#include "hbcn_zstd.h"

#define MAX_IMPLS 12
#define MAX_VARIANTS 16
#define MAX_OPS 8
#define MAX_CLASSES 16

typedef struct {
  const char *name;
  ZSTD_CCtx *(*createCCtx)(void);
  size_t (*freeCCtx)(ZSTD_CCtx *);
  ZSTD_DCtx *(*createDCtx)(void);
  size_t (*freeDCtx)(ZSTD_DCtx *);
  size_t (*compressCCtx)(ZSTD_CCtx *, void *, size_t, const void *, size_t, int);
  size_t (*decompressDCtx)(ZSTD_DCtx *, void *, size_t, const void *, size_t);
  size_t (*compressBound)(size_t);
  unsigned (*isError)(size_t);
  const char *(*getErrorName)(size_t);
  const char *(*versionString)(void);
  ZSTD_CCtx *cctx;
  ZSTD_DCtx *dctx;
} impl_t;

typedef struct {
  unsigned char *data;
  size_t size;
  size_t *bounds; /* nrec + 1 offsets */
  size_t nrec;
  /* per record: frames for decompression */
  unsigned char **frame;
  size_t *fsize;
} variant_t;

typedef struct {
  char name[32];
  variant_t v[MAX_VARIANTS];
  int nv;
  size_t total;
  size_t maxrec;
} class_t;

static impl_t impls[MAX_IMPLS];
static int nimpls;
static unsigned char *scratch;
static size_t scratch_cap;

static void die(const char *fmt, const char *arg) {
  fprintf(stderr, fmt, arg);
  fputc('\n', stderr);
  exit(1);
}

static void *xmalloc(size_t n) {
  void *p = malloc(n ? n : 1);
  if (!p) {
    die("out of memory%s", "");
  }
  return p;
}

static void *sym(void *h, const char *lib, const char *name) {
  void *p = dlsym(h, name);
  if (!p) {
    fprintf(stderr, "%s: no symbol %s\n", lib, name);
    exit(1);
  }
  return p;
}

static void add_ours(void) {
  impl_t *im = &impls[nimpls++];
  im->name = "ours";
  im->createCCtx = ZSTD_createCCtx;
  im->freeCCtx = ZSTD_freeCCtx;
  im->createDCtx = ZSTD_createDCtx;
  im->freeDCtx = ZSTD_freeDCtx;
  im->compressCCtx = ZSTD_compressCCtx;
  im->decompressDCtx = ZSTD_decompressDCtx;
  im->compressBound = ZSTD_compressBound;
  im->isError = ZSTD_isError;
  im->getErrorName = ZSTD_getErrorName;
  im->versionString = ZSTD_versionString;
}

/* The binding's C core, with its per-thread contexts: the cctx and dctx arguments are unused. */
static size_t core_compress(ZSTD_CCtx *cctx, void *dst, size_t cap, const void *src, size_t len,
                            int level) {
  (void) cctx;
  int32_t n = hbcn_zstd_compress(src, (int64_t) len, 0, (int64_t) len, dst, (int64_t) cap, 0,
                                 (int64_t) cap, level, 0);
  return n < 0 ? (size_t) -1 : (size_t) n;
}

static size_t core_decompress(ZSTD_DCtx *dctx, void *dst, size_t cap, const void *src,
                              size_t len) {
  (void) dctx;
  int32_t n = hbcn_zstd_decompress(src, (int64_t) len, 0, (int64_t) len, dst, (int64_t) cap, 0,
                                   (int64_t) cap);
  return n < 0 ? (size_t) -1 : (size_t) n;
}

/* ZSTD_compress2 with the parameters the binding sets, set again only when the level changes. */
static int c2_level = -1000000;

static size_t c2_compress(ZSTD_CCtx *cctx, void *dst, size_t cap, const void *src, size_t len,
                          int level) {
  if (level != c2_level) {
    ZSTD_CCtx_reset(cctx, ZSTD_reset_session_and_parameters);
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, level);
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_checksumFlag, 0);
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_contentSizeFlag, 1);
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_dictIDFlag, 0);
    c2_level = level;
  }
  return ZSTD_compress2(cctx, dst, cap, src, len);
}

static void add_variant(const char *name, size_t (*c)(ZSTD_CCtx *, void *, size_t, const void *,
                                                      size_t, int),
                        size_t (*d)(ZSTD_DCtx *, void *, size_t, const void *, size_t)) {
  impl_t *im = &impls[nimpls];
  add_ours();
  im->name = name;
  im->compressCCtx = c;
  im->decompressDCtx = d;
}

/* name=path; RTLD_LOCAL so each library's calls stay inside it. */
static void add_ref(const char *spec) {
  const char *eq = strchr(spec, '=');
  if (!eq || nimpls >= MAX_IMPLS) {
    die("bad --ref %s", spec);
  }
  impl_t *im = &impls[nimpls++];
  char *name = strndup(spec, (size_t)(eq - spec));
  const char *path = eq + 1;
  void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!h) {
    die("dlopen: %s", dlerror());
  }
  im->name = name;
  im->createCCtx = (__typeof__(im->createCCtx))sym(h, path, "ZSTD_createCCtx");
  im->freeCCtx = (__typeof__(im->freeCCtx))sym(h, path, "ZSTD_freeCCtx");
  im->createDCtx = (__typeof__(im->createDCtx))sym(h, path, "ZSTD_createDCtx");
  im->freeDCtx = (__typeof__(im->freeDCtx))sym(h, path, "ZSTD_freeDCtx");
  im->compressCCtx = (__typeof__(im->compressCCtx))sym(h, path, "ZSTD_compressCCtx");
  im->decompressDCtx = (__typeof__(im->decompressDCtx))sym(h, path, "ZSTD_decompressDCtx");
  im->compressBound = (__typeof__(im->compressBound))sym(h, path, "ZSTD_compressBound");
  im->isError = (__typeof__(im->isError))sym(h, path, "ZSTD_isError");
  im->getErrorName = (__typeof__(im->getErrorName))sym(h, path, "ZSTD_getErrorName");
  im->versionString = (__typeof__(im->versionString))sym(h, path, "ZSTD_versionString");
}

static impl_t *find_impl(const char *name) {
  for (int i = 0; i < nimpls; i++) {
    if (strcmp(impls[i].name, name) == 0) {
      return &impls[i];
    }
  }
  die("no implementation %s", name);
  return NULL;
}

/* Bytes past a 64-byte boundary at which input data starts (--src-shift), and the output. */
static size_t src_shift;
static size_t dst_shift;

static unsigned char *read_file(const char *path, size_t *size) {
  FILE *f = fopen(path, "rb");
  if (!f) {
    return NULL;
  }
  fseek(f, 0, SEEK_END);
  long n = ftell(f);
  fseek(f, 0, SEEK_SET);
  unsigned char *b = xmalloc((size_t)n);
  if (fread(b, 1, (size_t)n, f) != (size_t)n) {
    die("short read %s", path);
  }
  fclose(f);
  *size = (size_t)n;
  return b;
}

static void load_class(const char *dir, class_t *c) {
  char path[4096];
  c->nv = 0;
  c->total = 0;
  c->maxrec = 0;
  for (int i = 0; i < MAX_VARIANTS; i++) {
    variant_t *v = &c->v[i];
    snprintf(path, sizeof(path), "%s/%s.%d.bin", dir, c->name, i);
    v->data = read_file(path, &v->size);
    if (v->data != NULL) {
      unsigned char *a = NULL;
      if (posix_memalign((void **) &a, 64, v->size + 64) != 0) {
        die("out of memory%s", "");
      }
      memcpy(a + src_shift, v->data, v->size);
      free(v->data);
      v->data = a + src_shift;
    }
    if (!v->data) {
      break;
    }
    snprintf(path, sizeof(path), "%s/%s.%d.bounds", dir, c->name, i);
    size_t bsz;
    char *txt = (char *)read_file(path, &bsz);
    if (!txt) {
      die("missing %s", path);
    }
    size_t n = 0;
    for (size_t k = 0; k < bsz; k++) {
      n += txt[k] == '\n';
    }
    v->bounds = xmalloc(n * sizeof(size_t));
    char *p = txt;
    for (size_t k = 0; k < n; k++) {
      v->bounds[k] = strtoul(p, &p, 10);
    }
    free(txt);
    v->nrec = n - 1;
    /* Data blocks and RPC cell blocks are compressed whole; WAL values one by one. */
    if (strcmp(c->name, "WAL_VALUES") != 0) {
      v->bounds[1] = v->bounds[n - 1];
      v->nrec = 1;
    }
    for (size_t r = 0; r < v->nrec; r++) {
      size_t len = v->bounds[r + 1] - v->bounds[r];
      if (len > c->maxrec) {
        c->maxrec = len;
      }
    }
    v->frame = xmalloc(v->nrec * sizeof(*v->frame));
    v->fsize = xmalloc(v->nrec * sizeof(*v->fsize));
    c->total += v->size;
    c->nv++;
  }
  if (c->nv == 0) {
    die("no inputs for class %s", c->name);
  }
}

static void check(impl_t *im, size_t r, const char *what) {
  if (im->isError(r)) {
    fprintf(stderr, "%s %s: %s\n", im->name, what, im->getErrorName(r));
    exit(1);
  }
}

/* Frames used by every decoder: the output of src at level. */
static size_t make_frames(class_t *c, impl_t *src, int level) {
  size_t total = 0;
  for (int i = 0; i < c->nv; i++) {
    variant_t *v = &c->v[i];
    for (size_t r = 0; r < v->nrec; r++) {
      size_t len = v->bounds[r + 1] - v->bounds[r];
      size_t cap = src->compressBound(len);
      unsigned char *f = xmalloc(cap);
      size_t n = src->compressCCtx(src->cctx, f, cap, v->data + v->bounds[r], len, level);
      check(src, n, "compress");
      v->frame[r] = f;
      v->fsize[r] = n;
      total += n;
    }
  }
  return total;
}

/* ---- counters ---- */

static int perf_fd = -1, perf_fd2 = -1;

static void counters_open(void) {
#ifdef __linux__
  struct perf_event_attr a;
  memset(&a, 0, sizeof(a));
  a.size = sizeof(a);
  a.type = PERF_TYPE_HARDWARE;
  a.config = PERF_COUNT_HW_CPU_CYCLES;
  a.disabled = 1;
  a.exclude_kernel = 1;
  a.exclude_hv = 1;
  a.read_format = PERF_FORMAT_GROUP;
  perf_fd = (int)syscall(SYS_perf_event_open, &a, 0, -1, -1, 0);
  if (perf_fd < 0) {
    fprintf(stderr, "perf_event_open: %s; reporting time only\n", strerror(errno));
    return;
  }
  a.config = PERF_COUNT_HW_INSTRUCTIONS;
  a.disabled = 0;
  perf_fd2 = (int)syscall(SYS_perf_event_open, &a, 0, -1, perf_fd, 0);
#endif
}

typedef struct {
  uint64_t cycles, instructions, ns;
} sample_t;

static uint64_t now_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void counters_start(void) {
#ifdef __linux__
  if (perf_fd >= 0) {
    ioctl(perf_fd, PERF_EVENT_IOC_RESET, PERF_IOC_FLAG_GROUP);
    ioctl(perf_fd, PERF_EVENT_IOC_ENABLE, PERF_IOC_FLAG_GROUP);
  }
#endif
}

static void counters_stop(sample_t *s) {
  s->cycles = s->instructions = 0;
#ifdef __linux__
  if (perf_fd >= 0) {
    uint64_t buf[3] = { 0, 0, 0 };
    ioctl(perf_fd, PERF_EVENT_IOC_DISABLE, PERF_IOC_FLAG_GROUP);
    if (read(perf_fd, buf, sizeof(buf)) > 0) {
      s->cycles = buf[1];
      s->instructions = buf[0] > 1 ? buf[2] : 0;
    }
  }
#endif
}

/* ---- kernels ---- */

static volatile size_t sink;

static void run_once(impl_t *im, class_t *c, int op) {
  for (int i = 0; i < c->nv; i++) {
    variant_t *v = &c->v[i];
    for (size_t r = 0; r < v->nrec; r++) {
      size_t len = v->bounds[r + 1] - v->bounds[r];
      size_t n;
      if (op == 0) {
        n = im->decompressDCtx(im->dctx, scratch, len, v->frame[r], v->fsize[r]);
      } else {
        n = im->compressCCtx(im->cctx, scratch, scratch_cap, v->data + v->bounds[r], len, op);
      }
      if (im->isError(n)) {
        check(im, n, op == 0 ? "decompress" : "compress");
      }
      sink += n;
    }
  }
}

static void verify(impl_t *im, class_t *c, int op, size_t *csize) {
  *csize = 0;
  for (int i = 0; i < c->nv; i++) {
    variant_t *v = &c->v[i];
    for (size_t r = 0; r < v->nrec; r++) {
      size_t len = v->bounds[r + 1] - v->bounds[r];
      if (op == 0) {
        size_t n = im->decompressDCtx(im->dctx, scratch, len, v->frame[r], v->fsize[r]);
        check(im, n, "decompress");
        if (n != len || memcmp(scratch, v->data + v->bounds[r], len) != 0) {
          die("%s: decompressed data differs", im->name);
        }
      } else {
        size_t n =
          im->compressCCtx(im->cctx, scratch, scratch_cap, v->data + v->bounds[r], len, op);
        check(im, n, "compress");
        *csize += n;
        /* Round trip through ours. */
        unsigned char *back = xmalloc(len);
        size_t m = impls[0].decompressDCtx(impls[0].dctx, back, len, scratch, n);
        check(&impls[0], m, "round trip");
        if (m != len || memcmp(back, v->data + v->bounds[r], len) != 0) {
          die("%s: round trip differs", im->name);
        }
        free(back);
      }
    }
  }
}

static int cmp_double(const void *a, const void *b) {
  double x = *(const double *)a, y = *(const double *)b;
  return x < y ? -1 : x > y;
}

static const char *op_name(int op) {
  static char buf[8];
  if (op == 0) {
    return "d";
  }
  snprintf(buf, sizeof(buf), "c%d", op);
  return buf;
}

int main(int argc, char **argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: %s <corpus-dir> [options]\n", argv[0]);
    return 2;
  }
  const char *dir = argv[1];
  class_t classes[MAX_CLASSES];
  int nclasses = 0;
  int ops[MAX_OPS];
  int nops = 0;
  int reps = 7;
  double min_ms = 200;
  const char *dsrc = NULL;
  const char *prof_impl = NULL, *prof_class = NULL;
  int prof_op = 0;
  double prof_secs = 0;
  add_ours();
  for (int i = 2; i < argc; i++) {
    if (!strcmp(argv[i], "--ref") && i + 1 < argc) {
      add_ref(argv[++i]);
    } else if (!strcmp(argv[i], "--src-shift") && i + 1 < argc) {
      src_shift = (size_t) atoi(argv[++i]) % 64;
    } else if (!strcmp(argv[i], "--dst-shift") && i + 1 < argc) {
      dst_shift = (size_t) atoi(argv[++i]) % 64;
    } else if (!strcmp(argv[i], "--core")) {
      add_variant("core", core_compress, core_decompress);
      add_variant("c2", c2_compress, ZSTD_decompressDCtx);
    } else if (!strcmp(argv[i], "--class") && i + 1 < argc && nclasses < MAX_CLASSES) {
      snprintf(classes[nclasses++].name, sizeof(classes[0].name), "%s", argv[++i]);
    } else if (!strcmp(argv[i], "--op") && i + 1 < argc && nops < MAX_OPS) {
      const char *o = argv[++i];
      ops[nops++] = o[0] == 'd' ? 0 : atoi(o + 1);
    } else if (!strcmp(argv[i], "--dsrc") && i + 1 < argc) {
      dsrc = argv[++i];
    } else if (!strcmp(argv[i], "--reps") && i + 1 < argc) {
      reps = atoi(argv[++i]);
    } else if (!strcmp(argv[i], "--min-ms") && i + 1 < argc) {
      min_ms = atof(argv[++i]);
    } else if (!strcmp(argv[i], "--profile") && i + 4 < argc) {
      prof_impl = argv[++i];
      prof_class = argv[++i];
      const char *o = argv[++i];
      prof_op = o[0] == 'd' ? 0 : atoi(o + 1);
      prof_secs = atof(argv[++i]);
    } else {
      die("bad argument %s", argv[i]);
    }
  }
  if (prof_class) {
    nclasses = 1;
    snprintf(classes[0].name, sizeof(classes[0].name), "%s", prof_class);
    nops = 1;
    ops[0] = prof_op;
  }
  if (nclasses == 0) {
    const char *def[] = { "BLOCK_KV", "BLOCK_FAST_DIFF", "RPC_CELL_BLOCK", "WAL_VALUES" };
    for (int i = 0; i < 4; i++) {
      snprintf(classes[nclasses++].name, sizeof(classes[0].name), "%s", def[i]);
    }
  }
  if (nops == 0) {
    ops[nops++] = 0;
    ops[nops++] = 1;
    ops[nops++] = 3;
  }
  for (int i = 0; i < nimpls; i++) {
    impls[i].cctx = impls[i].createCCtx();
    impls[i].dctx = impls[i].createDCtx();
    printf("# impl %s: zstd %s\n", impls[i].name, impls[i].versionString());
  }
  char dname[32] = "";
  int dlevel = 3;
  if (dsrc) {
    const char *colon = strchr(dsrc, ':');
    snprintf(dname, sizeof(dname), "%.*s", colon ? (int)(colon - dsrc) : (int)strlen(dsrc), dsrc);
    if (colon) {
      dlevel = atoi(colon + 1);
    }
  } else {
    snprintf(dname, sizeof(dname), "%s", impls[nimpls > 1 ? 1 : 0].name);
  }
  impl_t *src = find_impl(dname);
  size_t maxrec = 0;
  for (int k = 0; k < nclasses; k++) {
    load_class(dir, &classes[k]);
    if (classes[k].maxrec > maxrec) {
      maxrec = classes[k].maxrec;
    }
  }
  scratch_cap = ZSTD_compressBound(maxrec) + 1024;
  unsigned char *sa = NULL;
  if (posix_memalign((void **) &sa, 64, scratch_cap + 64) != 0) {
    die("out of memory%s", "");
  }
  scratch = sa + dst_shift;
  counters_open();

  if (prof_class) {
    impl_t *im = find_impl(prof_impl);
    make_frames(&classes[0], src, dlevel);
    uint64_t end = now_ns() + (uint64_t)(prof_secs * 1e9);
    long loops = 0;
    while (now_ns() < end) {
      for (int k = 0; k < 16; k++) {
        run_once(im, &classes[0], prof_op);
      }
      loops += 16;
    }
    printf("# profile %s %s %s: %ld passes\n", im->name, prof_class, op_name(prof_op), loops);
    return 0;
  }

  printf("# decompression frames from %s at level %d; %d reps, %.0f ms each\n", src->name, dlevel,
         reps, min_ms);
  printf("%-16s %-3s %-12s %10s %8s %8s %8s %7s %9s %9s\n", "class", "op", "impl", "bytes", "cyc/B",
         "min", "max", "ins/B", "MB/s", "ratio");
  for (int k = 0; k < nclasses; k++) {
    class_t *c = &classes[k];
    size_t fbytes = make_frames(c, src, dlevel);
    for (int oi = 0; oi < nops; oi++) {
      int op = ops[oi];
      long iters[MAX_IMPLS];
      size_t csize[MAX_IMPLS];
      double cpb[MAX_IMPLS][64], ipb[MAX_IMPLS][64], mbs[MAX_IMPLS][64];
      for (int i = 0; i < nimpls; i++) {
        verify(&impls[i], c, op, &csize[i]);
        /* Warm up and size the repetition. */
        uint64_t t0 = now_ns();
        long it = 0;
        while (now_ns() - t0 < 50000000ull || it < 2) {
          run_once(&impls[i], c, op);
          it++;
        }
        double per = (double)(now_ns() - t0) / (double)it;
        iters[i] = (long)(min_ms * 1e6 / per) + 1;
      }
      int nr = reps > 64 ? 64 : reps;
      for (int r = 0; r < nr; r++) {
        for (int i = 0; i < nimpls; i++) {
          sample_t s;
          uint64_t t0 = now_ns();
          counters_start();
          for (long it = 0; it < iters[i]; it++) {
            run_once(&impls[i], c, op);
          }
          counters_stop(&s);
          s.ns = now_ns() - t0;
          double bytes = (double)c->total * (double)iters[i];
          cpb[i][r] = (double)s.cycles / bytes;
          ipb[i][r] = (double)s.instructions / bytes;
          mbs[i][r] = bytes / ((double)s.ns / 1e9) / 1e6;
        }
      }
      for (int i = 0; i < nimpls; i++) {
        double sorted[64], isorted[64], msorted[64];
        memcpy(sorted, cpb[i], sizeof(double) * (size_t)nr);
        memcpy(isorted, ipb[i], sizeof(double) * (size_t)nr);
        memcpy(msorted, mbs[i], sizeof(double) * (size_t)nr);
        qsort(sorted, (size_t)nr, sizeof(double), cmp_double);
        qsort(isorted, (size_t)nr, sizeof(double), cmp_double);
        qsort(msorted, (size_t)nr, sizeof(double), cmp_double);
        double ratio = op == 0 ? (double)c->total / (double)fbytes
                               : (double)c->total / (double)csize[i];
        printf("%-16s %-3s %-12s %10zu %8.4f %8.4f %8.4f %7.3f %9.1f %9.4f\n", c->name, op_name(op),
               impls[i].name, c->total, sorted[nr / 2], sorted[0], sorted[nr - 1], isorted[nr / 2],
               msorted[nr / 2], ratio);
      }
      fflush(stdout);
    }
  }
  for (int i = 0; i < nimpls; i++) {
    impls[i].freeCCtx(impls[i].cctx);
    impls[i].freeDCtx(impls[i].dctx);
  }
  return 0;
}
