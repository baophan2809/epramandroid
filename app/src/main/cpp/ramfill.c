/*
 * ramfill - multi-threaded memory filler core.
 *
 * Worker threads map anonymous memory in fixed-size chunks and write to every
 * page so the kernel has to back it with real RAM. A shared pacer limits the
 * write rate; in auto mode the limit follows MemAvailable so the system gets
 * time to reclaim memory once free RAM runs low.
 *
 * The amount filled so far is mirrored to a small progress file. The process
 * is expected to be killed by the low memory killer, and the file is how the
 * next launch learns how far the previous run got.
 */
#define _GNU_SOURCE
#include "ramfill.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define RF_MAX_THREADS 16
#define RF_MB ((int64_t)1 << 20)
#define RF_CHUNK_BYTES (16 * RF_MB)
#define RF_SLICE_BYTES ((size_t)256 << 10)
#define RF_NS_PER_S 1000000000LL

/* Auto mode tuning. Thresholds are compared against MemAvailable. */
#define RF_AUTO_MIN_BPS (96 * RF_MB)
#define RF_AUTO_MAX_BPS (1024 * RF_MB)
#define RF_AUTO_FALLBACK_BPS (256 * RF_MB)
#define RF_AUTO_HIGH_PCT 12
#define RF_AUTO_HIGH_FLOOR (1024 * RF_MB)
#define RF_AUTO_LOW_PCT 4
#define RF_AUTO_LOW_FLOOR (300 * RF_MB)

#define RF_RATE_PERIOD_S 0.05
#define RF_MONITOR_PERIOD_NS (100 * 1000000LL)
#define RF_LOG_PERIOD_NS (250 * 1000000LL)

typedef struct {
    uint8_t *p;
    size_t len;
} rf_chunk;

static pthread_mutex_t g_ctl = PTHREAD_MUTEX_INITIALIZER;      /* start / stop / free */
static pthread_mutex_t g_chunk_mu = PTHREAD_MUTEX_INITIALIZER; /* chunk table */
static pthread_mutex_t g_pace_mu = PTHREAD_MUTEX_INITIALIZER;  /* pacer state */
static pthread_mutex_t g_file_mu = PTHREAD_MUTEX_INITIALIZER;  /* progress file writes */
static pthread_mutex_t g_mon_mu = PTHREAD_MUTEX_INITIALIZER;   /* monitor wake-up */
static pthread_cond_t g_mon_cv;
static pthread_once_t g_mon_once = PTHREAD_ONCE_INIT;

static rf_chunk *g_chunks;
static size_t g_nchunks, g_capchunks;

static atomic_llong g_filled;
static atomic_llong g_reserved;
static atomic_llong g_target;
static atomic_llong g_active_ns;
static atomic_llong g_limit_bps;
static atomic_llong g_hint_avail = -1;
static atomic_llong g_hint_total = -1;
static atomic_int g_cancel;
static atomic_int g_workers_alive;
static atomic_int g_alloc_failed;

static int g_speed_mode = RF_SPEED_AUTO;
static int g_data_mode = RF_DATA_RANDOM;
static int64_t g_manual_bps = 256 * RF_MB;
static double g_vt;       /* pacer virtual time, seconds */
static double g_last_ctl; /* last time the limit was recomputed */

static pthread_t g_threads[RF_MAX_THREADS];
static pthread_t g_monitor;
static int g_nthreads;
static int g_have_monitor;

static size_t g_page = 4096;

/*
 * A 32-bit process can run out of address space long before the device runs out
 * of memory. A block of address space (no memory behind it) is set aside up
 * front and handed back the moment a mapping fails, so the rest of the app still
 * has room for thread stacks and heap growth.
 */
#define RF_VA_RESERVE_BYTES ((size_t)192 << 20)
static pthread_mutex_t g_reserve_mu = PTHREAD_MUTEX_INITIALIZER;
static void *g_va_reserve = MAP_FAILED;
static int g_meminfo_fd = -1;
static int g_progress_fd = -1;
static int g_log_fd = -1;
static char g_progress_path[PATH_MAX];
static char g_log_path[PATH_MAX];

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * RF_NS_PER_S + ts.tv_nsec;
}

static void sleep_ns(int64_t ns) {
    if (ns <= 0) return;
    struct timespec ts = {(time_t)(ns / RF_NS_PER_S), (long)(ns % RF_NS_PER_S)};
    nanosleep(&ts, NULL);
}

/* ---------- /proc/meminfo ---------- */

static int64_t meminfo_field(const char *buf, const char *key) {
    const char *p = strstr(buf, key);
    if (!p) return -1;
    return strtoll(p + strlen(key), NULL, 10) * 1024;
}

typedef struct {
    int64_t total, avail, swap_total, swap_free;
} rf_meminfo;

/*
 * Fills *m from the text of /proc/meminfo. Kernels older than 3.14 have no
 * MemAvailable line, so it is approximated there as free memory plus page cache.
 */
static void parse_meminfo(const char *buf, rf_meminfo *m) {
    m->total = meminfo_field(buf, "MemTotal:");
    m->avail = meminfo_field(buf, "MemAvailable:");
    m->swap_total = meminfo_field(buf, "SwapTotal:");
    m->swap_free = meminfo_field(buf, "SwapFree:");
    if (m->avail < 0) {
        int64_t free_kb = meminfo_field(buf, "MemFree:");
        int64_t cached = meminfo_field(buf, "\nCached:");
        int64_t buffers = meminfo_field(buf, "Buffers:");
        if (free_kb >= 0) m->avail = free_kb + (cached > 0 ? cached : 0) + (buffers > 0 ? buffers : 0);
    }
}

static void read_meminfo(rf_meminfo *m) {
    char buf[4096];
    m->total = m->avail = m->swap_total = m->swap_free = -1;
    if (g_meminfo_fd >= 0) {
        ssize_t n = pread(g_meminfo_fd, buf, sizeof(buf) - 1, 0);
        if (n > 0) {
            buf[n] = 0;
            parse_meminfo(buf, m);
        }
    }
    if (m->total <= 0) m->total = atomic_load(&g_hint_total);
    if (m->avail < 0) m->avail = atomic_load(&g_hint_avail);
}

/* Resident and swapped-out size of this process, from /proc/self/status. */
static void read_self(int64_t *rss, int64_t *swap) {
    char buf[4096];
    *rss = *swap = -1;
    int fd = open("/proc/self/status", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return;
    buf[n] = 0;
    *rss = meminfo_field(buf, "VmRSS:");
    *swap = meminfo_field(buf, "VmSwap:");
}

/* ---------- rate control ---------- */

int64_t rf_auto_limit(int64_t mem_total, int64_t mem_available) {
    if (mem_total <= 0 || mem_available < 0) return RF_AUTO_FALLBACK_BPS;
    int64_t high = mem_total / 100 * RF_AUTO_HIGH_PCT;
    int64_t low = mem_total / 100 * RF_AUTO_LOW_PCT;
    if (high < RF_AUTO_HIGH_FLOOR) high = RF_AUTO_HIGH_FLOOR;
    if (low < RF_AUTO_LOW_FLOOR) low = RF_AUTO_LOW_FLOOR;
    if (high > mem_total / 2) high = mem_total / 2;
    if (low > high / 2) low = high / 2;
    if (mem_available >= high) return 0;
    if (mem_available <= low) return RF_AUTO_MIN_BPS;
    double f = (double)(mem_available - low) / (double)(high - low);
    return RF_AUTO_MIN_BPS + (int64_t)(f * (double)(RF_AUTO_MAX_BPS - RF_AUTO_MIN_BPS));
}

/* Caller holds g_pace_mu. */
static void update_limit_locked(void) {
    int64_t limit;
    if (g_speed_mode == RF_SPEED_FULL) {
        limit = 0;
    } else if (g_speed_mode == RF_SPEED_MANUAL) {
        limit = g_manual_bps;
    } else {
        rf_meminfo m;
        read_meminfo(&m);
        limit = rf_auto_limit(m.total, m.avail);
    }
    atomic_store(&g_limit_bps, limit);
}

/*
 * Blocks until the calling worker may write n more bytes. All workers share
 * one virtual clock, so the limit applies to their combined rate.
 */
static void pace(size_t n) {
    for (;;) {
        if (atomic_load(&g_cancel)) return;
        pthread_mutex_lock(&g_pace_mu);
        double now = (double)now_ns() / 1e9;
        if (now - g_last_ctl >= RF_RATE_PERIOD_S) {
            update_limit_locked();
            g_last_ctl = now;
        }
        int64_t bps = atomic_load(&g_limit_bps);
        if (bps <= 0) {
            g_vt = now;
            pthread_mutex_unlock(&g_pace_mu);
            return;
        }
        if (g_vt < now) g_vt = now;
        double wait = g_vt - now;
        if (wait > 0.1) {
            /* Too far ahead: wait a little and look again, the limit may change. */
            pthread_mutex_unlock(&g_pace_mu);
            sleep_ns(50 * 1000000LL);
            continue;
        }
        g_vt += (double)n / (double)bps;
        pthread_mutex_unlock(&g_pace_mu);
        sleep_ns((int64_t)(wait * 1e9));
        return;
    }
}

/* ---------- address-space reserve (32-bit only) ---------- */

static void va_reserve_acquire(void) {
    if (sizeof(void *) > 4) return;
    pthread_mutex_lock(&g_reserve_mu);
    if (g_va_reserve == MAP_FAILED) {
        g_va_reserve = mmap(NULL, RF_VA_RESERVE_BYTES, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    }
    pthread_mutex_unlock(&g_reserve_mu);
}

static void va_reserve_release(void) {
    pthread_mutex_lock(&g_reserve_mu);
    if (g_va_reserve != MAP_FAILED) {
        munmap(g_va_reserve, RF_VA_RESERVE_BYTES);
        g_va_reserve = MAP_FAILED;
    }
    pthread_mutex_unlock(&g_reserve_mu);
}

static void log_line(const char *s);

/* Called by a worker when the kernel refuses a mapping. */
static void on_alloc_failed(void) {
    if (atomic_exchange(&g_alloc_failed, 1) == 0) {
        log_line(sizeof(void *) > 4 ? "# mapping refused by the kernel\n" : "# out of 32-bit address space\n");
    }
    va_reserve_release();
}

/* ---------- filling ---------- */

static inline void fill_random(uint8_t *p, size_t n, uint64_t *state) {
    uint64_t x = *state;
    uint64_t *q = (uint64_t *)(void *)p;
    size_t words = n / sizeof(uint64_t);
    for (size_t i = 0; i < words; i++) {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        q[i] = x;
    }
    *state = x;
}

static inline void fill_touch(uint8_t *p, size_t n, uint64_t *state) {
    uint64_t x = *state;
    for (size_t off = 0; off < n; off += g_page) {
        *(uint64_t *)(void *)(p + off) = ++x;
    }
    *state = x;
}

static long add_chunk(uint8_t *p, size_t len) {
    long idx = -1;
    pthread_mutex_lock(&g_chunk_mu);
    if (g_nchunks == g_capchunks) {
        size_t cap = g_capchunks ? g_capchunks * 2 : 256;
        rf_chunk *nc = realloc(g_chunks, cap * sizeof(rf_chunk));
        if (nc) {
            g_chunks = nc;
            g_capchunks = cap;
        }
    }
    if (g_nchunks < g_capchunks) {
        g_chunks[g_nchunks].p = p;
        g_chunks[g_nchunks].len = len;
        idx = (long)g_nchunks++;
    }
    pthread_mutex_unlock(&g_chunk_mu);
    return idx;
}

static void *worker(void *arg) {
    long id = (long)(intptr_t)arg;
    char name[16];
    snprintf(name, sizeof(name), "ramfill-%ld", id);
    pthread_setname_np(pthread_self(), name);
    /*
     * Outside full speed mode, run below normal priority so the UI and the kernel's
     * reclaim threads win whenever they compete with the fill for a core.
     */
    if (g_speed_mode != RF_SPEED_FULL) setpriority(PRIO_PROCESS, (id_t)syscall(SYS_gettid), 10);

    uint64_t rng = ((uint64_t)now_ns() * 0x9E3779B97F4A7C15ULL) ^ ((uint64_t)(id + 1) * 0xD1B54A32D192ED03ULL);
    if (rng == 0) rng = 0x2545F4914F6CDD1DULL;
    const int64_t target = atomic_load(&g_target);

    while (!atomic_load(&g_cancel)) {
        int64_t start = atomic_fetch_add(&g_reserved, RF_CHUNK_BYTES);
        if (start >= target) {
            atomic_fetch_sub(&g_reserved, RF_CHUNK_BYTES);
            break;
        }
        int64_t want = RF_CHUNK_BYTES;
        if (start + want > target) {
            atomic_fetch_sub(&g_reserved, start + want - target);
            want = target - start;
        }
        uint8_t *p = mmap(NULL, (size_t)want, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) {
            atomic_fetch_sub(&g_reserved, want);
            on_alloc_failed();
            break;
        }
        long idx = add_chunk(p, (size_t)want);
        if (idx < 0) {
            munmap(p, (size_t)want);
            atomic_fetch_sub(&g_reserved, want);
            on_alloc_failed();
            break;
        }

        size_t done = 0;
        while (done < (size_t)want && !atomic_load(&g_cancel)) {
            size_t n = (size_t)want - done;
            if (n > RF_SLICE_BYTES) n = RF_SLICE_BYTES;
            pace(n);
            if (atomic_load(&g_cancel)) break;
            if (g_data_mode == RF_DATA_TOUCH) {
                fill_touch(p + done, n, &rng);
            } else {
                fill_random(p + done, n, &rng);
            }
            done += n;
            atomic_fetch_add(&g_filled, (long long)n);
        }
        if (done < (size_t)want) {
            /* Cancelled mid-chunk: give back the part that was never written. */
            munmap(p + done, (size_t)want - done);
            pthread_mutex_lock(&g_chunk_mu);
            g_chunks[idx].len = done;
            pthread_mutex_unlock(&g_chunk_mu);
            atomic_fetch_sub(&g_reserved, want - (int64_t)done);
            break;
        }
    }
    atomic_fetch_sub(&g_workers_alive, 1);
    pthread_mutex_lock(&g_mon_mu);
    pthread_cond_broadcast(&g_mon_cv);
    pthread_mutex_unlock(&g_mon_mu);
    return NULL;
}

/* ---------- progress and log files ---------- */

static void write_progress(void) {
    char line[64];
    pthread_mutex_lock(&g_file_mu);
    if (g_progress_fd >= 0) {
        int n = snprintf(line, sizeof(line), "%020lld %012lld\n", (long long)atomic_load(&g_filled),
                         (long long)(atomic_load(&g_active_ns) / 1000000));
        if (n > 0) {
            ssize_t r = pwrite(g_progress_fd, line, (size_t)n, 0);
            (void)r;
        }
    }
    pthread_mutex_unlock(&g_file_mu);
}

static void log_line(const char *s) {
    if (g_log_fd < 0) return;
    ssize_t r = write(g_log_fd, s, strlen(s));
    (void)r;
}

static void log_sample(void) {
    if (g_log_fd < 0) return;
    rf_meminfo m;
    int64_t rss, swap;
    read_meminfo(&m);
    read_self(&rss, &swap);
    char line[160];
    snprintf(line, sizeof(line), "%lld %lld %lld %lld %lld %lld %lld\n", (long long)(atomic_load(&g_active_ns) / 1000000),
             (long long)(atomic_load(&g_filled) / RF_MB), (long long)(m.avail < 0 ? -1 : m.avail / RF_MB),
             (long long)(m.swap_free < 0 ? -1 : m.swap_free / RF_MB), (long long)(atomic_load(&g_limit_bps) / RF_MB),
             (long long)(rss < 0 ? -1 : rss / RF_MB), (long long)(swap < 0 ? -1 : swap / RF_MB));
    log_line(line);
}

static void *monitor(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "ramfill-mon");
    int64_t last = now_ns();
    int64_t last_log = 0;
    for (;;) {
        int done = atomic_load(&g_workers_alive) <= 0;
        int64_t now = now_ns();
        atomic_fetch_add(&g_active_ns, now - last);
        last = now;
        write_progress();
        if (done || now - last_log >= RF_LOG_PERIOD_NS) {
            log_sample();
            last_log = now;
        }
        if (done) break;
        struct timespec until;
        clock_gettime(CLOCK_MONOTONIC, &until);
        until.tv_nsec += RF_MONITOR_PERIOD_NS;
        if (until.tv_nsec >= RF_NS_PER_S) {
            until.tv_sec += 1;
            until.tv_nsec -= RF_NS_PER_S;
        }
        pthread_mutex_lock(&g_mon_mu);
        if (atomic_load(&g_workers_alive) > 0) pthread_cond_timedwait(&g_mon_cv, &g_mon_mu, &until);
        pthread_mutex_unlock(&g_mon_mu);
    }
    return NULL;
}

static void init_monitor_cv(void) {
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_mon_cv, &attr);
    pthread_condattr_destroy(&attr);
}

static void open_session_files(int fresh_session) {
    if (g_progress_path[0] && g_progress_fd < 0) {
        g_progress_fd = open(g_progress_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    }
    if (g_log_path[0] && g_log_fd < 0) {
        int flags = O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC;
        if (fresh_session) flags |= O_TRUNC;
        g_log_fd = open(g_log_path, flags, 0600);
    }
}

/* ---------- control ---------- */

/* Caller holds g_ctl. */
static void join_threads_locked(void) {
    for (int i = 0; i < g_nthreads; i++) pthread_join(g_threads[i], NULL);
    g_nthreads = 0;
    if (g_have_monitor) {
        pthread_join(g_monitor, NULL);
        g_have_monitor = 0;
    }
}

int rf_init(const char *state_dir) {
    pthread_once(&g_mon_once, init_monitor_cv);
    pthread_mutex_lock(&g_ctl);
    long page = sysconf(_SC_PAGESIZE);
    if (page > 0) g_page = (size_t)page;
    if (g_meminfo_fd < 0) g_meminfo_fd = open("/proc/meminfo", O_RDONLY | O_CLOEXEC);
    if (state_dir && state_dir[0]) {
        snprintf(g_progress_path, sizeof(g_progress_path), "%s/session.progress", state_dir);
        snprintf(g_log_path, sizeof(g_log_path), "%s/session.log", state_dir);
    }
    pthread_mutex_unlock(&g_ctl);
    return 0;
}

int rf_start(int64_t add_bytes, int speed_mode, int64_t manual_bps, int data_mode, int threads) {
    pthread_once(&g_mon_once, init_monitor_cv);
    pthread_mutex_lock(&g_ctl);
    if (atomic_load(&g_workers_alive) > 0) {
        pthread_mutex_unlock(&g_ctl);
        return -1;
    }
    join_threads_locked();

    if (threads < 1) threads = 1;
    if (threads > RF_MAX_THREADS) threads = RF_MAX_THREADS;
    if (manual_bps < RF_MB) manual_bps = RF_MB;

    int64_t filled = atomic_load(&g_filled);
    int64_t target = INT64_MAX;
    if (add_bytes >= 0) {
        int64_t page = (int64_t)g_page;
        target = filled + (add_bytes + page - 1) / page * page;
    }
    atomic_store(&g_reserved, filled);
    atomic_store(&g_target, target);
    atomic_store(&g_cancel, 0);
    atomic_store(&g_alloc_failed, 0);
    va_reserve_acquire();

    pthread_mutex_lock(&g_pace_mu);
    g_speed_mode = speed_mode;
    g_data_mode = data_mode;
    g_manual_bps = manual_bps;
    g_vt = 0;
    g_last_ctl = (double)now_ns() / 1e9;
    update_limit_locked();
    pthread_mutex_unlock(&g_pace_mu);

    open_session_files(filled == 0);
    write_progress();
    {
        rf_meminfo m;
        read_meminfo(&m);
        char line[192];
        snprintf(line, sizeof(line), "# start filled=%lldMB add=%lldMB speed=%d manual=%lldMBps data=%d threads=%d total=%lldMB swap=%lldMB\n",
                 (long long)(filled / RF_MB), (long long)(add_bytes < 0 ? -1 : add_bytes / RF_MB), speed_mode,
                 (long long)(manual_bps / RF_MB), data_mode, threads, (long long)(m.total < 0 ? -1 : m.total / RF_MB),
                 (long long)(m.swap_total < 0 ? -1 : m.swap_total / RF_MB));
        log_line(line);
    }

    atomic_store(&g_workers_alive, threads);
    int created = 0;
    for (int i = 0; i < threads; i++) {
        if (pthread_create(&g_threads[created], NULL, worker, (void *)(intptr_t)i) == 0) {
            created++;
        } else {
            atomic_fetch_sub(&g_workers_alive, 1);
        }
    }
    g_nthreads = created;
    if (created == 0) {
        pthread_mutex_unlock(&g_ctl);
        return -2;
    }
    g_have_monitor = pthread_create(&g_monitor, NULL, monitor, NULL) == 0;
    pthread_mutex_unlock(&g_ctl);
    return 0;
}

void rf_stop(void) {
    pthread_mutex_lock(&g_ctl);
    atomic_store(&g_cancel, 1);
    join_threads_locked();
    atomic_store(&g_cancel, 0);
    write_progress();
    pthread_mutex_unlock(&g_ctl);
}

void rf_free_all(void) {
    pthread_mutex_lock(&g_ctl);
    atomic_store(&g_cancel, 1);
    join_threads_locked();
    atomic_store(&g_cancel, 0);

    pthread_mutex_lock(&g_chunk_mu);
    for (size_t i = 0; i < g_nchunks; i++) {
        if (g_chunks[i].len) munmap(g_chunks[i].p, g_chunks[i].len);
    }
    free(g_chunks);
    g_chunks = NULL;
    g_nchunks = g_capchunks = 0;
    pthread_mutex_unlock(&g_chunk_mu);

    atomic_store(&g_filled, 0);
    atomic_store(&g_reserved, 0);
    atomic_store(&g_target, 0);
    atomic_store(&g_active_ns, 0);
    atomic_store(&g_alloc_failed, 0);

    pthread_mutex_lock(&g_file_mu);
    if (g_progress_fd >= 0) {
        close(g_progress_fd);
        g_progress_fd = -1;
    }
    pthread_mutex_unlock(&g_file_mu);
    if (g_progress_path[0]) unlink(g_progress_path);
    if (g_log_fd >= 0) {
        log_line("# released\n");
        close(g_log_fd);
        g_log_fd = -1;
    }
    pthread_mutex_unlock(&g_ctl);
}

void rf_get_stats(rf_stats *out) {
    rf_meminfo m;
    read_meminfo(&m);
    int64_t target = atomic_load(&g_target);
    out->filled_bytes = atomic_load(&g_filled);
    out->running = atomic_load(&g_workers_alive) > 0;
    out->limit_bps = atomic_load(&g_limit_bps);
    out->mem_total = m.total;
    out->mem_available = m.avail;
    out->swap_total = m.swap_total;
    out->swap_free = m.swap_free;
    out->active_ms = atomic_load(&g_active_ns) / 1000000;
    out->alloc_failed = atomic_load(&g_alloc_failed);
    out->target_bytes = target == INT64_MAX ? -1 : target;
    read_self(&out->self_rss, &out->self_swap);
}

void rf_set_avail_hint(int64_t avail_bytes, int64_t total_bytes) {
    atomic_store(&g_hint_avail, avail_bytes);
    atomic_store(&g_hint_total, total_bytes);
}

#ifdef RAMFILL_TESTING
/* Test hook: runs the /proc/meminfo parser on a caller-supplied buffer. */
void rf_test_parse_meminfo(const char *buf, int64_t *total, int64_t *avail, int64_t *swap_total, int64_t *swap_free) {
    rf_meminfo m;
    parse_meminfo(buf, &m);
    *total = m.total;
    *avail = m.avail;
    *swap_total = m.swap_total;
    *swap_free = m.swap_free;
}

/* Test hook: exposes a chunk so the harness can inspect what was written. */
const uint8_t *rf_test_chunk(size_t index, size_t *len) {
    const uint8_t *p = NULL;
    pthread_mutex_lock(&g_chunk_mu);
    if (index < g_nchunks) {
        p = g_chunks[index].p;
        *len = g_chunks[index].len;
    }
    pthread_mutex_unlock(&g_chunk_mu);
    return p;
}
#endif
