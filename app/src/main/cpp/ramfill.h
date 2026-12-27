/*
 * ramfill - multi-threaded memory filler core.
 *
 * Plain C11 + POSIX so the same file builds for Android (via JNI glue) and for
 * a desktop Linux test harness.
 */
#ifndef RAMFILL_H
#define RAMFILL_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Speed modes. */
enum {
    RF_SPEED_AUTO = 0,   /* full speed while memory is plentiful, throttled when it gets tight */
    RF_SPEED_FULL = 1,   /* never throttled */
    RF_SPEED_MANUAL = 2  /* fixed limit chosen by the user */
};

/* What gets written into the allocated pages. */
enum {
    RF_DATA_RANDOM = 0,  /* random words: pages cannot be compressed by zRAM */
    RF_DATA_TOUCH = 1    /* one word per page: fastest, but compresses to almost nothing */
};

typedef struct {
    int64_t filled_bytes;   /* bytes currently held */
    int64_t running;        /* 1 while fill threads are active */
    int64_t limit_bps;      /* current rate limit in bytes/s, 0 = unlimited */
    int64_t mem_total;      /* /proc/meminfo values in bytes, -1 when unknown */
    int64_t mem_available;
    int64_t swap_total;
    int64_t swap_free;
    int64_t active_ms;      /* time spent filling since the last full release */
    int64_t alloc_failed;   /* 1 when the kernel refused a mapping */
    int64_t target_bytes;   /* absolute target for the current run, -1 = until killed */
    int64_t self_rss;       /* this process: resident memory in bytes, -1 when unknown */
    int64_t self_swap;      /* this process: memory moved to swap in bytes, -1 when unknown */
} rf_stats;

/* Sets the directory used for the progress and log files. Safe to call more than once. */
int rf_init(const char *state_dir);

/*
 * Starts filling. add_bytes < 0 means "until the process is killed".
 * Returns 0 on success, -1 if a run is already active, -2 on thread creation failure.
 */
int rf_start(int64_t add_bytes, int speed_mode, int64_t manual_bps, int data_mode, int threads);

/* Stops the fill threads; memory already filled stays allocated. */
void rf_stop(void);

/* Stops and releases everything. */
void rf_free_all(void);

void rf_get_stats(rf_stats *out);

/* Fallback for platforms where /proc/meminfo is not readable. */
void rf_set_avail_hint(int64_t avail_bytes, int64_t total_bytes);

/* Pure helper, exposed for tests: rate limit for RF_SPEED_AUTO (0 = unlimited). */
int64_t rf_auto_limit(int64_t mem_total, int64_t mem_available);

#ifdef __cplusplus
}
#endif

#endif /* RAMFILL_H */
