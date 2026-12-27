package com.baophan.epram

/** JNI bridge to the native fill core (see app/src/main/cpp). */
object Native {
    const val STATS_FIELDS = 12

    // Indices into the array filled by [stats].
    const val FILLED = 0
    const val RUNNING = 1
    const val LIMIT_BPS = 2
    const val MEM_TOTAL = 3
    const val MEM_AVAILABLE = 4
    const val SWAP_TOTAL = 5
    const val SWAP_FREE = 6
    const val ACTIVE_MS = 7
    const val ALLOC_FAILED = 8
    const val TARGET = 9
    const val SELF_RSS = 10
    const val SELF_SWAP = 11

    init {
        System.loadLibrary("ramfill")
    }

    external fun init(stateDir: String)

    /** [addBytes] below zero means "until the process is killed". Returns 0 on success. */
    external fun start(addBytes: Long, speedMode: Int, manualBps: Long, dataMode: Int, threads: Int): Int

    external fun stop()

    external fun freeAll()

    external fun stats(out: LongArray)

    external fun setAvailHint(avail: Long, total: Long)
}
