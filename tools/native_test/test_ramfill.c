/*
 * Desktop Linux test harness for the ramfill core.
 * Build and run with tools/native_test/run.sh.
 */
#define _GNU_SOURCE
#include <math.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "ramfill.h"

const uint8_t *rf_test_chunk(size_t index, size_t *len);
void rf_test_parse_meminfo(const char *buf, int64_t *total, int64_t *avail, int64_t *swap_total, int64_t *swap_free);

#define MB ((int64_t)1 << 20)

static int g_failed, g_checks;
static char g_dir[256];

#define CHECK(cond, ...)                                  \
    do {                                                  \
        g_checks++;                                       \
        if (!(cond)) {                                    \
            g_failed++;                                   \
            printf("  FAIL %s:%d: ", __FILE__, __LINE__); \
            printf(__VA_ARGS__);                          \
            printf("\n");                                 \
        }                                                 \
    } while (0)

static double now_s(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

static void msleep(int ms) {
    struct timespec ts = {ms / 1000, (ms % 1000) * 1000000L};
    nanosleep(&ts, NULL);
}

static int64_t rss_bytes(void) {
    long pages = 0, resident = 0;
    FILE *f = fopen("/proc/self/statm", "r");
    if (!f) return -1;
    if (fscanf(f, "%ld %ld", &pages, &resident) != 2) resident = -1;
    fclose(f);
    return (int64_t)resident * sysconf(_SC_PAGESIZE);
}

/* ThreadSanitizer keeps shadow memory for every byte written, which makes RSS useless as a measure. */
#ifdef RF_SKIP_RSS
#define RSS_NEAR(delta, expected, tol) ((void)(delta), 1)
#else
#define RSS_NEAR(delta, expected, tol) (llabs((delta) - (expected)) < (tol))
#endif

static rf_stats stats(void) {
    rf_stats s;
    rf_get_stats(&s);
    return s;
}

/* Waits for the run to finish, then joins its threads so the files are final. */
static void wait_idle(double timeout_s) {
    double t0 = now_s();
    while (stats().running && now_s() - t0 < timeout_s) msleep(5);
    if (!stats().running) rf_stop();
}

static int read_progress(long long *bytes, long long *ms) {
    char path[300];
    snprintf(path, sizeof(path), "%s/session.progress", g_dir);
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    int n = fscanf(f, "%lld %lld", bytes, ms);
    fclose(f);
    return n == 2 ? 0 : -1;
}

static double byte_entropy(const uint8_t *p, size_t n) {
    size_t hist[256] = {0};
    for (size_t i = 0; i < n; i++) hist[p[i]]++;
    double h = 0;
    for (int i = 0; i < 256; i++) {
        if (!hist[i]) continue;
        double q = (double)hist[i] / (double)n;
        h -= q * log2(q);
    }
    return h;
}

static void test_auto_limit(void) {
    printf("auto limit curve\n");
    int64_t total = 8 * 1024 * MB;
    CHECK(rf_auto_limit(total, 4096 * MB) == 0, "plenty of memory should be unlimited");
    CHECK(rf_auto_limit(total, 1024 * MB) == 0, "at the high mark should be unlimited");
    CHECK(rf_auto_limit(total, 100 * MB) == 96 * MB, "below the low mark should be the floor");
    CHECK(rf_auto_limit(total, 327 * MB) == 96 * MB, "at the low mark should be the floor");
    int64_t mid = rf_auto_limit(total, 676 * MB);
    CHECK(mid > 400 * MB && mid < 700 * MB, "mid band got %lld MB/s", (long long)(mid / MB));
    int64_t prev = 0;
    int monotonic = 1;
    for (int64_t a = 0; a <= 1023 * MB; a += 16 * MB) {
        int64_t l = rf_auto_limit(total, a);
        if (l < prev) monotonic = 0;
        prev = l;
    }
    CHECK(monotonic, "limit must not decrease as memory grows");
    CHECK(rf_auto_limit(-1, -1) == 256 * MB, "unknown memory should use the fallback");
    CHECK(rf_auto_limit(2048 * MB, 900 * MB) > 0, "2 GB device at 900 MB free should throttle");
    CHECK(rf_auto_limit(12 * 1024 * MB, 1300 * MB) > 0, "12 GB device below 12%% should throttle");
    CHECK(rf_auto_limit(12 * 1024 * MB, 1600 * MB) == 0, "12 GB device above 12%% should be unlimited");
}

static void test_meminfo_parser(void) {
    printf("meminfo parser\n");
    int64_t total, avail, st, sf;
    const char *modern =
        "MemTotal:        7654321 kB\nMemFree:          123456 kB\nMemAvailable:    2345678 kB\nBuffers:            1111 kB\n"
        "Cached:          1000000 kB\nSwapCached:        22222 kB\nSwapTotal:       4194300 kB\nSwapFree:        3000000 kB\n";
    rf_test_parse_meminfo(modern, &total, &avail, &st, &sf);
    CHECK(total == 7654321LL * 1024, "total %lld", (long long)total);
    CHECK(avail == 2345678LL * 1024, "avail %lld", (long long)avail);
    CHECK(st == 4194300LL * 1024 && sf == 3000000LL * 1024, "swap %lld %lld", (long long)st, (long long)sf);

    /* Pre-3.14 kernels: no MemAvailable, and SwapCached must not be mistaken for Cached. */
    const char *old =
        "MemTotal:        2000000 kB\nMemFree:          300000 kB\nBuffers:           10000 kB\n"
        "Cached:           500000 kB\nSwapCached:        77777 kB\nSwapTotal:             0 kB\nSwapFree:              0 kB\n";
    rf_test_parse_meminfo(old, &total, &avail, &st, &sf);
    CHECK(avail == (300000LL + 500000 + 10000) * 1024, "fallback avail %lld", (long long)avail);
    CHECK(st == 0 && sf == 0, "swap %lld %lld", (long long)st, (long long)sf);

    rf_test_parse_meminfo("garbage", &total, &avail, &st, &sf);
    CHECK(total == -1 && avail == -1, "garbage should stay unknown");
}

static void test_fill_exact(int64_t base_rss) {
    printf("fixed amount, full speed, random data\n");
    double t0 = now_s();
    CHECK(rf_start(256 * MB, RF_SPEED_FULL, 0, RF_DATA_RANDOM, 4) == 0, "start failed");
    CHECK(rf_start(16 * MB, RF_SPEED_FULL, 0, RF_DATA_RANDOM, 4) == -1, "second start should be refused while running");
    wait_idle(30);
    double dt = now_s() - t0;
    rf_stats s = stats();
    CHECK(!s.running, "still running");
    CHECK(s.filled_bytes == 256 * MB, "filled %lld", (long long)s.filled_bytes);
    int64_t d = rss_bytes() - base_rss;
    CHECK(RSS_NEAR(d, 256 * MB, 8 * MB), "rss delta %lld MB", (long long)(d / MB));
    printf("  256 MB random in %.3f s = %.0f MB/s (4 threads)\n", dt, 256 / dt);
    long long pb = 0, pms = 0;
    CHECK(read_progress(&pb, &pms) == 0 && pb == 256 * MB, "progress file says %lld", pb);
    CHECK(s.mem_total > 0 && s.mem_available > 0, "meminfo not parsed: total=%lld avail=%lld", (long long)s.mem_total,
          (long long)s.mem_available);
    CHECK(RSS_NEAR(s.self_rss - base_rss, 256 * MB, 8 * MB), "self_rss %lld MB", (long long)(s.self_rss / MB));
    CHECK(s.self_swap >= 0, "self_swap %lld", (long long)s.self_swap);

    size_t len = 0;
    const uint8_t *p = rf_test_chunk(0, &len);
    CHECK(p && len >= 4096, "no chunk");
    if (p) {
        double h = byte_entropy(p, 1 << 20);
        CHECK(h > 7.99, "random data entropy %.4f bits/byte", h);
        int same = 0;
        for (size_t off = 0; off + 8192 <= len && off < (64 << 20); off += 4096) {
            if (memcmp(p + off, p + off + 4096, 4096) == 0) same++;
        }
        CHECK(same == 0, "%d identical neighbouring pages", same);
    }
}

static void test_touch_add(int64_t base_rss) {
    printf("add on top, touch mode\n");
    double t0 = now_s();
    CHECK(rf_start(100 * MB, RF_SPEED_FULL, 0, RF_DATA_TOUCH, 2) == 0, "start failed");
    wait_idle(30);
    double dt = now_s() - t0;
    rf_stats s = stats();
    CHECK(s.filled_bytes == 356 * MB, "filled %lld", (long long)s.filled_bytes);
    int64_t d = rss_bytes() - base_rss;
    CHECK(RSS_NEAR(d, 356 * MB, 8 * MB), "rss delta %lld MB", (long long)(d / MB));
    printf("  100 MB touch in %.3f s = %.0f MB/s (2 threads)\n", dt, 100 / dt);
}

static void test_manual_rate(void) {
    printf("manual rate limit\n");
    int64_t before = stats().filled_bytes;
    double t0 = now_s();
    CHECK(rf_start(-1, RF_SPEED_MANUAL, 100 * MB, RF_DATA_RANDOM, 4) == 0, "start failed");
    msleep(2000);
    rf_stats mid = stats();
    CHECK(mid.running, "should still be running");
    CHECK(mid.limit_bps == 100 * MB, "limit %lld", (long long)mid.limit_bps);
    CHECK(mid.target_bytes == -1, "target %lld", (long long)mid.target_bytes);
    rf_stop();
    double dt = now_s() - t0;
    rf_stats s = stats();
    double got = (double)(s.filled_bytes - before) / MB;
    printf("  %.1f MB in %.2f s = %.1f MB/s (limit 100)\n", got, dt, got / dt);
    CHECK(!s.running, "still running after stop");
    CHECK(got / dt > 80 && got / dt < 115, "rate off: %.1f MB/s", got / dt);

    /* After a stop the bookkeeping must be exact again. */
    int64_t at = s.filled_bytes;
    CHECK(rf_start(32 * MB, RF_SPEED_FULL, 0, RF_DATA_RANDOM, 3) == 0, "start failed");
    wait_idle(30);
    CHECK(stats().filled_bytes == at + 32 * MB, "after stop+add: %lld vs %lld", (long long)stats().filled_bytes,
          (long long)(at + 32 * MB));
}

static void test_slow_rate(void) {
    printf("very low manual rate\n");
    int64_t before = stats().filled_bytes;
    CHECK(rf_start(-1, RF_SPEED_MANUAL, 2 * MB, RF_DATA_RANDOM, 4) == 0, "start failed");
    msleep(3000);
    double t0 = now_s();
    rf_stop();
    double stop_ms = (now_s() - t0) * 1000;
    double got = (double)(stats().filled_bytes - before) / MB;
    printf("  %.2f MB in 3 s at 2 MB/s, stop took %.0f ms\n", got, stop_ms);
    CHECK(got > 4 && got < 10, "low rate off: %.2f MB", got);
    CHECK(stop_ms < 400, "stop too slow: %.0f ms", stop_ms);
}

static void test_stop_midway(int64_t base_rss) {
    printf("stop in the middle of a full speed run\n");
    CHECK(rf_start(-1, RF_SPEED_FULL, 0, RF_DATA_RANDOM, 4) == 0, "start failed");
    msleep(120);
    rf_stop();
    rf_stats s = stats();
    int64_t d = rss_bytes() - base_rss;
    CHECK(!s.running, "still running");
    CHECK(RSS_NEAR(d, s.filled_bytes, 8 * MB), "rss delta %lld MB vs filled %lld MB", (long long)(d / MB),
          (long long)(s.filled_bytes / MB));
    printf("  held %lld MB, rss delta %lld MB\n", (long long)(s.filled_bytes / MB), (long long)(d / MB));
}

static void test_free(int64_t base_rss) {
    printf("free everything\n");
    rf_free_all();
    rf_stats s = stats();
    CHECK(s.filled_bytes == 0 && !s.running && s.active_ms == 0, "state not reset");
    int64_t d = rss_bytes() - base_rss;
    CHECK(RSS_NEAR(d, 0, 8 * MB), "rss not back to baseline: %lld MB", (long long)(d / MB));
    long long pb, pms;
    CHECK(read_progress(&pb, &pms) != 0, "progress file should be gone after free");
    char path[300], buf[4096];
    snprintf(path, sizeof(path), "%s/session.log", g_dir);
    FILE *f = fopen(path, "r");
    CHECK(f != NULL, "log file missing");
    if (f) {
        size_t n = fread(buf, 1, sizeof(buf) - 1, f);
        buf[n] = 0;
        fseek(f, 0, SEEK_END);
        long size = ftell(f);
        fclose(f);
        CHECK(strncmp(buf, "# start", 7) == 0, "log should begin with a start line");
        printf("  log is %ld bytes, first line: %.*s\n", size, (int)strcspn(buf, "\n"), buf);
    }
}

static void test_auto_runs(int64_t base_rss) {
    printf("auto mode on this machine\n");
    rf_stats s0 = stats();
    CHECK(rf_start(200 * MB, RF_SPEED_AUTO, 0, RF_DATA_RANDOM, 2) == 0, "start failed");
    wait_idle(30);
    rf_stats s = stats();
    CHECK(s.filled_bytes == 200 * MB, "filled %lld", (long long)s.filled_bytes);
    printf("  avail before %lld MB, limit seen %lld MB/s, took %lld ms\n", (long long)(s0.mem_available / MB),
           (long long)(s.limit_bps / MB), (long long)s.active_ms);
    rf_free_all();
    CHECK(RSS_NEAR(rss_bytes() - base_rss, 0, 8 * MB), "rss not back to baseline");
}

static void *stress_thread_noop(void *arg) {
    return arg;
}

static void *stress_thread(void *arg) {
    unsigned seed = (unsigned)(uintptr_t)arg;
    double t0 = now_s();
    while (now_s() - t0 < 3.0) {
        switch (rand_r(&seed) % 6) {
        case 0:
        case 1:
            rf_start((int64_t)(rand_r(&seed) % 48) * MB, rand_r(&seed) % 3, (int64_t)(8 + rand_r(&seed) % 512) * MB,
                     rand_r(&seed) % 2, 1 + rand_r(&seed) % 6);
            break;
        case 2:
            rf_start(-1, RF_SPEED_MANUAL, (int64_t)(8 + rand_r(&seed) % 256) * MB, rand_r(&seed) % 2, 1 + rand_r(&seed) % 6);
            break;
        case 3:
            rf_stop();
            break;
        case 4:
            rf_free_all();
            break;
        default: {
            rf_stats s;
            rf_get_stats(&s);
            break;
        }
        }
        msleep(rand_r(&seed) % 25);
    }
    return NULL;
}

static void test_stress(int64_t base_rss) {
    printf("concurrent start/stop/free\n");
    pthread_t t[3];
    for (int i = 0; i < 3; i++) pthread_create(&t[i], NULL, stress_thread, (void *)(uintptr_t)(i * 7919 + 13));
    for (int i = 0; i < 3; i++) pthread_join(t[i], NULL);
    rf_stop();
    rf_stats s = stats();
    int64_t d = rss_bytes() - base_rss;
    CHECK(RSS_NEAR(d, s.filled_bytes, 12 * MB), "rss delta %lld MB vs filled %lld MB", (long long)(d / MB),
          (long long)(s.filled_bytes / MB));
    rf_free_all();
    d = rss_bytes() - base_rss;
    CHECK(RSS_NEAR(d, 0, 12 * MB), "rss not back to baseline: %lld MB", (long long)(d / MB));
    CHECK(stats().filled_bytes == 0, "filled not zero");
}

/*
 * 32-bit builds only: fill until the address space is gone. The run must stop on
 * its own, report the failure, and leave enough room to keep working afterwards.
 */
static void test_address_space_limit(int64_t base_rss) {
    if (sizeof(void *) != 4) return;
    printf("32-bit address space limit\n");
    CHECK(rf_start(-1, RF_SPEED_FULL, 0, RF_DATA_TOUCH, 2) == 0, "start failed");
    double t0 = now_s();
    while (stats().running && now_s() - t0 < 120) msleep(20);
    rf_stop();
    rf_stats s = stats();
    printf("  stopped at %lld MB, alloc_failed=%lld\n", (long long)(s.filled_bytes / MB), (long long)s.alloc_failed);
    CHECK(!s.running, "still running");
    CHECK(s.alloc_failed == 1, "alloc_failed should be set");
    CHECK(s.filled_bytes > 1024 * MB && s.filled_bytes < 4096 * MB, "filled %lld MB", (long long)(s.filled_bytes / MB));
    /* The reserve was handed back, so ordinary allocations and new threads still work. */
    void *room = malloc(64 * MB);
    CHECK(room != NULL, "no address space left for the rest of the process");
    free(room);
    pthread_t th;
    int rc = pthread_create(&th, NULL, stress_thread_noop, NULL);
    CHECK(rc == 0, "cannot create a thread after the limit");
    if (rc == 0) pthread_join(th, NULL);
    rf_free_all();
    CHECK(stats().filled_bytes == 0, "filled not zero");
    CHECK(RSS_NEAR(rss_bytes() - base_rss, 0, 16 * MB), "rss not back to baseline");
    /* A second run must work again after the release. */
    CHECK(rf_start(64 * MB, RF_SPEED_FULL, 0, RF_DATA_RANDOM, 2) == 0, "restart failed");
    wait_idle(30);
    CHECK(stats().filled_bytes == 64 * MB && !stats().alloc_failed, "restart did not fill");
    rf_free_all();
}

/* A child fills until it is killed with SIGKILL; the progress file must reflect how far it got. */
static void test_killed_progress(void) {
    printf("progress file survives SIGKILL\n");
    fflush(stdout);
    pid_t pid = fork();
    if (pid == 0) {
        rf_init(g_dir);
        rf_start(-1, RF_SPEED_MANUAL, 200 * MB, RF_DATA_RANDOM, 4);
        for (;;) pause();
    }
    msleep(1500);
    kill(pid, SIGKILL);
    int status = 0;
    waitpid(pid, &status, 0);
    long long pb = 0, pms = 0;
    CHECK(read_progress(&pb, &pms) == 0, "no progress file after kill");
    double mb = (double)pb / MB;
    printf("  killed after ~1.5 s at 200 MB/s: file says %.0f MB, %lld ms active\n", mb, pms);
    CHECK(mb > 200 && mb < 400, "progress %.0f MB out of range", mb);
    CHECK(pms > 1000 && pms < 2000, "active time %lld ms out of range", pms);
    char path[300];
    snprintf(path, sizeof(path), "%s/session.progress", g_dir);
    unlink(path);
}

int main(void) {
    snprintf(g_dir, sizeof(g_dir), "/tmp/ramfill_test_%d", (int)getpid());
    mkdir(g_dir, 0700);
    rf_init(g_dir);

    test_auto_limit();
    test_meminfo_parser();
    test_killed_progress();

    int64_t base = rss_bytes();
    test_fill_exact(base);
    test_touch_add(base);
    test_manual_rate();
    test_slow_rate();
    test_stop_midway(base);
    test_free(base);
    test_auto_runs(base);
    test_stress(base);
    test_address_space_limit(base);

    printf("\n%d checks, %d failed\n", g_checks, g_failed);
    return g_failed ? 1 : 0;
}
