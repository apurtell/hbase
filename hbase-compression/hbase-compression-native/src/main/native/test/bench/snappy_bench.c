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
 * Development only: a kernel benchmark of Snappy block compression and
 * decompression over the benchmark module's inputs, exported to files by
 * ExportInputs. It compares HBase's Snappy block functions, linked in
 * statically, with other Snappy libraries loaded with dlopen:
 *  - a library with the C API of the reference implementation
 *    (snappy_compress, snappy_uncompress), such as a system libsnappy;
 *  - snappy-java's native library, which exports only its JNI functions: the
 *    raw address forms (rawCompress and rawUncompress taking three longs) are
 *    called with no JNI environment, which they use only to report an error;
 *  - another build of HBase's block functions (hbcn_snappy_block_compress and
 *    hbcn_snappy_block_decompress exported), to compare variants.
 * Never part of the shipped library or of ctest.
 *
 *   snappy_bench <corpus-dir> [--ref name=path]... [--class C]... [--op d|c]...
 *                [--dsrc name] [--reps n] [--min-ms ms]
 *   snappy_bench <corpus-dir> [--ref name=path]... --profile impl class op seconds
 *
 * Every record is compressed or decompressed on its own, as HBase does: a
 * whole data block or RPC cell block, or each WAL value. Decompression input
 * is the output of one compressor (--dsrc, default the first --ref, else
 * ours), so every decoder sees the same blocks. Results are user-space cycles
 * and instructions per uncompressed byte from perf counters (Linux), the
 * median of the repetitions with the range; repetitions interleave the
 * implementations.
 */

#define _GNU_SOURCE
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

#include "hbcn_snappy_block.h"

#define MAX_IMPLS 12
#define MAX_VARIANTS 16
#define MAX_OPS 4
#define MAX_CLASSES 16

typedef long long (*jni_raw_fn)(void *env, void *self, long long src, long long len,
                                long long dst);
typedef int (*c_compress_fn)(const char *, size_t, char *, size_t *);
typedef int (*c_uncompress_fn)(const char *, size_t, char *, size_t *);
typedef int32_t (*hb_compress_fn)(hbcn_snappy_cstate *, const uint8_t *, size_t, uint8_t *,
                                  size_t);
typedef int32_t (*hb_decompress_fn)(const uint8_t *, size_t, uint8_t *, size_t);

enum kind { OURS, C_API, JNI_RAW, HBCN };

typedef struct {
  const char *name;
  enum kind kind;
  c_compress_fn c_compress;
  c_uncompress_fn c_uncompress;
  jni_raw_fn jni_compress;
  jni_raw_fn jni_uncompress;
  hb_compress_fn hb_compress;
  hb_decompress_fn hb_decompress;
} impl_t;

typedef struct {
  unsigned char *data;
  size_t size;
  size_t *bounds;
  size_t nrec;
  unsigned char **block;
  size_t *bsize;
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
static hbcn_snappy_cstate cstate;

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

static size_t max_compressed(size_t n) {
  return 32 + n + n / 6;
}

/* Compresses or decompresses one record; returns the output length or (size_t) -1. */
static size_t compress1(impl_t *im, const unsigned char *src, size_t len, unsigned char *dst,
                        size_t cap) {
  switch (im->kind) {
    case C_API: {
      size_t n = cap;
      return im->c_compress((const char *) src, len, (char *) dst, &n) == 0 ? n : (size_t) -1;
    }
    case JNI_RAW:
      return (size_t) im->jni_compress(NULL, NULL, (long long) (uintptr_t) src, (long long) len,
                                       (long long) (uintptr_t) dst);
    case HBCN: {
      int32_t n = im->hb_compress(&cstate, src, len, dst, cap);
      return n < 0 ? (size_t) -1 : (size_t) n;
    }
    default: {
      int32_t n = hbcn_snappy_block_compress(&cstate, src, len, dst, cap);
      return n < 0 ? (size_t) -1 : (size_t) n;
    }
  }
}

static size_t decompress1(impl_t *im, const unsigned char *src, size_t len, unsigned char *dst,
                          size_t cap) {
  switch (im->kind) {
    case C_API: {
      size_t n = cap;
      return im->c_uncompress((const char *) src, len, (char *) dst, &n) == 0 ? n : (size_t) -1;
    }
    case JNI_RAW:
      return (size_t) im->jni_uncompress(NULL, NULL, (long long) (uintptr_t) src,
                                         (long long) len, (long long) (uintptr_t) dst);
    case HBCN: {
      int32_t n = im->hb_decompress(src, len, dst, cap);
      return n < 0 ? (size_t) -1 : (size_t) n;
    }
    default: {
      int32_t n = hbcn_snappy_block_decompress(src, len, dst, cap);
      return n < 0 ? (size_t) -1 : (size_t) n;
    }
  }
}

/* name=path; RTLD_LOCAL so each library's calls stay inside it. */
static void add_ref(const char *spec) {
  const char *eq = strchr(spec, '=');
  if (!eq || nimpls >= MAX_IMPLS) {
    die("bad --ref %s", spec);
  }
  impl_t *im = &impls[nimpls++];
  im->name = strndup(spec, (size_t) (eq - spec));
  const char *path = eq + 1;
  void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!h) {
    die("dlopen: %s", dlerror());
  }
  if ((im->c_uncompress = (c_uncompress_fn) dlsym(h, "snappy_uncompress")) != NULL) {
    im->kind = C_API;
    im->c_compress = (c_compress_fn) dlsym(h, "snappy_compress");
  } else if ((im->jni_uncompress = (jni_raw_fn) dlsym(
                h, "Java_org_xerial_snappy_SnappyNative_rawUncompress__JJJ")) != NULL) {
    im->kind = JNI_RAW;
    im->jni_compress =
        (jni_raw_fn) dlsym(h, "Java_org_xerial_snappy_SnappyNative_rawCompress__JJJ");
  } else if ((im->hb_decompress =
                (hb_decompress_fn) dlsym(h, "hbcn_snappy_block_decompress")) != NULL) {
    im->kind = HBCN;
    im->hb_compress = (hb_compress_fn) dlsym(h, "hbcn_snappy_block_compress");
  } else {
    die("%s: no known Snappy entry points", path);
  }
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

static unsigned char *read_file(const char *path, size_t *size) {
  FILE *f = fopen(path, "rb");
  if (!f) {
    return NULL;
  }
  fseek(f, 0, SEEK_END);
  long n = ftell(f);
  fseek(f, 0, SEEK_SET);
  unsigned char *b = xmalloc((size_t) n);
  if (fread(b, 1, (size_t) n, f) != (size_t) n) {
    die("short read %s", path);
  }
  fclose(f);
  *size = (size_t) n;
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
    if (!v->data) {
      break;
    }
    snprintf(path, sizeof(path), "%s/%s.%d.bounds", dir, c->name, i);
    size_t bsz;
    char *txt = (char *) read_file(path, &bsz);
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
    v->block = xmalloc(v->nrec * sizeof(*v->block));
    v->bsize = xmalloc(v->nrec * sizeof(*v->bsize));
    c->total += v->size;
    c->nv++;
  }
  if (c->nv == 0) {
    die("no inputs for class %s", c->name);
  }
}

/* Blocks used by every decoder: the output of src. */
static size_t make_blocks(class_t *c, impl_t *src) {
  size_t total = 0;
  for (int i = 0; i < c->nv; i++) {
    variant_t *v = &c->v[i];
    for (size_t r = 0; r < v->nrec; r++) {
      size_t len = v->bounds[r + 1] - v->bounds[r];
      size_t cap = max_compressed(len);
      unsigned char *b = xmalloc(cap);
      size_t n = compress1(src, v->data + v->bounds[r], len, b, cap);
      if (n == (size_t) -1 || n > cap) {
        die("%s: compression failed", src->name);
      }
      v->block[r] = b;
      v->bsize[r] = n;
      total += n;
    }
  }
  return total;
}

/* ---- counters ---- */

static int perf_fd = -1;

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
  perf_fd = (int) syscall(SYS_perf_event_open, &a, 0, -1, -1, 0);
  if (perf_fd < 0) {
    fprintf(stderr, "perf_event_open: %s; reporting time only\n", strerror(errno));
    return;
  }
  a.config = PERF_COUNT_HW_INSTRUCTIONS;
  a.disabled = 0;
  if (syscall(SYS_perf_event_open, &a, 0, -1, perf_fd, 0) < 0) {
    fprintf(stderr, "perf_event_open (instructions): %s\n", strerror(errno));
  }
#endif
}

typedef struct {
  uint64_t cycles, instructions, ns;
} sample_t;

static uint64_t now_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (uint64_t) ts.tv_sec * 1000000000ull + (uint64_t) ts.tv_nsec;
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
      size_t n = op == 0 ? decompress1(im, v->block[r], v->bsize[r], scratch, len)
                         : compress1(im, v->data + v->bounds[r], len, scratch, scratch_cap);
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
        size_t n = decompress1(im, v->block[r], v->bsize[r], scratch, len);
        if (n != len || memcmp(scratch, v->data + v->bounds[r], len) != 0) {
          die("%s: decompressed data differs", im->name);
        }
      } else {
        size_t n = compress1(im, v->data + v->bounds[r], len, scratch, scratch_cap);
        if (n == (size_t) -1 || n > max_compressed(len)) {
          die("%s: compression failed", im->name);
        }
        *csize += n;
        /* Round trip through ours. */
        unsigned char *back = xmalloc(len);
        int32_t m = hbcn_snappy_block_decompress(scratch, n, back, len);
        if (m != (int32_t) len || memcmp(back, v->data + v->bounds[r], len) != 0) {
          die("%s: round trip differs", im->name);
        }
        free(back);
      }
    }
  }
}

static int cmp_double(const void *a, const void *b) {
  double x = *(const double *) a, y = *(const double *) b;
  return x < y ? -1 : x > y;
}

int main(int argc, char **argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: %s <corpus-dir> [options]\n", argv[0]);
    return 2;
  }
  const char *dir = argv[1];
  class_t *classes = xmalloc(sizeof(class_t) * MAX_CLASSES);
  int nclasses = 0;
  int ops[MAX_OPS];
  int nops = 0;
  int reps = 7;
  double min_ms = 200;
  const char *dsrc = NULL;
  const char *prof_impl = NULL, *prof_class = NULL;
  int prof_op = 0;
  double prof_secs = 0;
  impls[nimpls].name = "ours";
  impls[nimpls++].kind = OURS;
  for (int i = 2; i < argc; i++) {
    if (!strcmp(argv[i], "--ref") && i + 1 < argc) {
      add_ref(argv[++i]);
    } else if (!strcmp(argv[i], "--class") && i + 1 < argc && nclasses < MAX_CLASSES) {
      snprintf(classes[nclasses++].name, sizeof(classes[0].name), "%s", argv[++i]);
    } else if (!strcmp(argv[i], "--op") && i + 1 < argc && nops < MAX_OPS) {
      ops[nops++] = argv[++i][0] == 'd' ? 0 : 1;
    } else if (!strcmp(argv[i], "--dsrc") && i + 1 < argc) {
      dsrc = argv[++i];
    } else if (!strcmp(argv[i], "--reps") && i + 1 < argc) {
      reps = atoi(argv[++i]);
    } else if (!strcmp(argv[i], "--min-ms") && i + 1 < argc) {
      min_ms = atof(argv[++i]);
    } else if (!strcmp(argv[i], "--profile") && i + 4 < argc) {
      prof_impl = argv[++i];
      prof_class = argv[++i];
      prof_op = argv[++i][0] == 'd' ? 0 : 1;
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
  }
  impl_t *src = find_impl(dsrc ? dsrc : impls[nimpls > 1 ? 1 : 0].name);
  size_t maxrec = 0;
  for (int k = 0; k < nclasses; k++) {
    load_class(dir, &classes[k]);
    if (classes[k].maxrec > maxrec) {
      maxrec = classes[k].maxrec;
    }
  }
  scratch_cap = max_compressed(maxrec) + 1024;
  unsigned char *sa = NULL;
  if (posix_memalign((void **) &sa, 64, scratch_cap + 64) != 0) {
    die("out of memory%s", "");
  }
  scratch = sa;
  counters_open();
  for (int i = 0; i < nimpls; i++) {
    static const char *kinds[] = { "linked", "C API", "snappy-java JNI raw", "HBase variant" };
    printf("# impl %s: %s\n", impls[i].name, kinds[impls[i].kind]);
  }

  if (prof_class) {
    impl_t *im = find_impl(prof_impl);
    make_blocks(&classes[0], src);
    uint64_t end = now_ns() + (uint64_t) (prof_secs * 1e9);
    long loops = 0;
    while (now_ns() < end) {
      for (int k = 0; k < 16; k++) {
        run_once(im, &classes[0], prof_op);
      }
      loops += 16;
    }
    printf("# profile %s %s %s: %ld passes\n", im->name, prof_class, prof_op ? "c" : "d", loops);
    return 0;
  }

  printf("# decompression input from %s; %d reps, %.0f ms each\n", src->name, reps, min_ms);
  printf("%-16s %-2s %-12s %10s %8s %8s %8s %7s %9s %9s\n", "class", "op", "impl", "bytes", "cyc/B",
         "min", "max", "ins/B", "MB/s", "csize");
  for (int k = 0; k < nclasses; k++) {
    class_t *c = &classes[k];
    size_t bbytes = make_blocks(c, src);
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
        double per = (double) (now_ns() - t0) / (double) it;
        iters[i] = (long) (min_ms * 1e6 / per) + 1;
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
          double bytes = (double) c->total * (double) iters[i];
          cpb[i][r] = (double) s.cycles / bytes;
          ipb[i][r] = (double) s.instructions / bytes;
          mbs[i][r] = bytes / ((double) s.ns / 1e9) / 1e6;
        }
      }
      for (int i = 0; i < nimpls; i++) {
        double sorted[64], isorted[64], msorted[64];
        memcpy(sorted, cpb[i], sizeof(double) * (size_t) nr);
        memcpy(isorted, ipb[i], sizeof(double) * (size_t) nr);
        memcpy(msorted, mbs[i], sizeof(double) * (size_t) nr);
        qsort(sorted, (size_t) nr, sizeof(double), cmp_double);
        qsort(isorted, (size_t) nr, sizeof(double), cmp_double);
        qsort(msorted, (size_t) nr, sizeof(double), cmp_double);
        printf("%-16s %-2s %-12s %10zu %8.4f %8.4f %8.4f %7.3f %9.1f %9zu\n", c->name,
               op ? "c" : "d", impls[i].name, c->total, sorted[nr / 2], sorted[0], sorted[nr - 1],
               isorted[nr / 2], msorted[nr / 2], op ? csize[i] : bbytes);
      }
      fflush(stdout);
    }
  }
  return 0;
}
