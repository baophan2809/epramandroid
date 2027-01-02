package com.baophan.epram

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

enum class SpeedMode(val id: Int, val label: String) {
    AUTO(0, "Tự điều tốc"),
    FULL(1, "Hết ga"),
    MANUAL(2, "Tự chọn");

    companion object {
        fun of(id: Int): SpeedMode = SpeedMode.entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class DataMode(val id: Int, val label: String) {
    RANDOM(0, "Ngẫu nhiên"),
    TOUCH(1, "Chạm trang");

    companion object {
        fun of(id: Int): DataMode = DataMode.entries.firstOrNull { it.id == id } ?: RANDOM
    }
}

/** [threads] = 0 means "all CPU cores". */
data class Settings(
    val speed: SpeedMode = SpeedMode.AUTO,
    val manualMbps: Int = 256,
    val data: DataMode = DataMode.RANDOM,
    val threads: Int = 0,
)

data class Snapshot(
    val filled: Long = 0,
    val running: Boolean = false,
    val limitBps: Long = 0,
    val memTotal: Long = -1,
    val memAvail: Long = -1,
    val swapTotal: Long = -1,
    val swapFree: Long = -1,
    val activeMs: Long = 0,
    val allocFailed: Boolean = false,
    val target: Long = -1,
    val selfRss: Long = -1,
    val selfSwap: Long = -1,
    val speedBps: Long = 0,
)

data class RunRecord(
    val endedAt: Long,
    val bytes: Long,
    val activeMs: Long,
    val speed: SpeedMode,
    val manualMbps: Int,
    val data: DataMode,
    val threads: Int,
    val killed: Boolean,
    val reason: String,
)

/**
 * Owns the fill state for the whole process. All public members are meant to be
 * used from the main thread; native calls that can block run on a worker thread.
 */
object FillEngine {
    const val MB = 1L shl 20
    private const val HISTORY_LIMIT = 30
    private const val POLL_MS = 200L

    val cpuCount: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)

    /** Whether this process is 64-bit. A 32-bit build can only address about 3 GB, whatever the device has. */
    val is64Bit: Boolean = if (Build.VERSION.SDK_INT >= 23) {
        android.os.Process.is64Bit()
    } else {
        (System.getProperty("os.arch") ?: "").contains("64")
    }

    /** Name of the native library folder in use (arm64, arm, x86_64, x86). */
    var abiName: String = ""
        private set

    var snapshot by mutableStateOf(Snapshot())
        private set
    var settings by mutableStateOf(Settings())
        private set
    var history by mutableStateOf(listOf<RunRecord>())
        private set
    var busy by mutableStateOf(false)
        private set

    private lateinit var app: Context
    private lateinit var stateDir: File
    private var initialized = false

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val raw = LongArray(Native.STATS_FIELDS)
    private var lastFilled = 0L
    private var lastPollAt = 0L
    private var speedEma = 0.0
    private var ticking = false
    private var frameworkMem = false
    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking) return
            poll()
            main.postDelayed(this, POLL_MS)
        }
    }

    private val progressFile get() = File(stateDir, "session.progress")
    private val metaFile get() = File(stateDir, "session.meta")
    private val logFile get() = File(stateDir, "session.log")
    private val historyFile get() = File(stateDir, "history.tsv")

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        app = context.applicationContext
        stateDir = File(app.filesDir, "state").apply { mkdirs() }
        abiName = runCatching { File(app.applicationInfo.nativeLibraryDir).name }.getOrDefault("")
        settings = loadSettings()
        history = loadHistory()
        recoverKilledSession()
        Native.init(stateDir.absolutePath)
        poll()
    }

    /** Starts or stops the periodic refresh that feeds the UI. */
    fun setUiVisible(visible: Boolean) {
        if (visible == ticking) return
        ticking = visible
        main.removeCallbacks(ticker)
        if (visible) main.post(ticker)
    }

    fun effectiveThreads(s: Settings = settings): Int = if (s.threads <= 0) cpuCount else s.threads.coerceIn(1, 16)

    /** Fills [addBytes] more, or until the system kills the app when [addBytes] is negative. */
    fun fill(addBytes: Long) {
        if (!initialized || busy || snapshot.running) return
        val s = settings
        val threads = effectiveThreads(s)
        writeMeta(s, threads)
        busy = true
        FillService.start(app)
        worker.execute {
            Native.start(addBytes, s.speed.id, s.manualMbps.toLong() * MB, s.data.id, threads)
            main.post {
                busy = false
                poll()
            }
        }
    }

    /** Stops filling but keeps what is already held. */
    fun stop() {
        if (!initialized || busy) return
        busy = true
        worker.execute {
            Native.stop()
            main.post {
                busy = false
                poll()
            }
        }
    }

    /** Stops and returns all memory to the system. */
    fun release() {
        if (!initialized || busy) return
        busy = true
        worker.execute {
            Native.stop()
            val arr = LongArray(Native.STATS_FIELDS)
            Native.stats(arr)
            val meta = readMeta()
            Native.freeAll()
            main.post {
                if (arr[Native.FILLED] > 0) {
                    addRecord(
                        RunRecord(
                            endedAt = System.currentTimeMillis(),
                            bytes = arr[Native.FILLED],
                            activeMs = arr[Native.ACTIVE_MS],
                            speed = meta.first.speed,
                            manualMbps = meta.first.manualMbps,
                            data = meta.first.data,
                            threads = meta.second,
                            killed = false,
                            reason = "",
                        )
                    )
                }
                metaFile.delete()
                busy = false
                poll()
                FillService.stop(app)
            }
        }
    }

    fun poll() {
        if (!initialized) return
        Native.stats(raw)
        var total = raw[Native.MEM_TOTAL]
        var avail = raw[Native.MEM_AVAILABLE]
        if (frameworkMem || total <= 0 || avail < 0) {
            // /proc/meminfo was not readable: fall back to the framework numbers and keep feeding them to the pacer.
            frameworkMem = true
            val info = ActivityManager.MemoryInfo()
            (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            total = info.totalMem
            avail = info.availMem
            Native.setAvailHint(avail, total)
        }
        val now = SystemClock.elapsedRealtime()
        val filled = raw[Native.FILLED]
        val running = raw[Native.RUNNING] != 0L
        val dt = now - lastPollAt
        if (!running) {
            speedEma = 0.0
        } else if (lastPollAt != 0L && dt > 0) {
            val instant = (filled - lastFilled).coerceAtLeast(0) * 1000.0 / dt
            speedEma = if (speedEma <= 0.0) instant else speedEma * 0.5 + instant * 0.5
        }
        lastFilled = filled
        lastPollAt = now

        val next = Snapshot(
            filled = filled,
            running = running,
            limitBps = raw[Native.LIMIT_BPS],
            memTotal = total,
            memAvail = avail,
            swapTotal = raw[Native.SWAP_TOTAL],
            swapFree = raw[Native.SWAP_FREE],
            activeMs = raw[Native.ACTIVE_MS],
            allocFailed = raw[Native.ALLOC_FAILED] != 0L,
            target = raw[Native.TARGET],
            selfRss = raw[Native.SELF_RSS],
            selfSwap = raw[Native.SELF_SWAP],
            speedBps = speedEma.toLong(),
        )
        if (next != snapshot) snapshot = next
    }

    // ---- settings ----

    fun setSpeed(mode: SpeedMode) = updateSettings(settings.copy(speed = mode))

    fun setManualMbps(mbps: Int) = updateSettings(settings.copy(manualMbps = mbps.coerceIn(1, 16384)))

    fun setData(mode: DataMode) = updateSettings(settings.copy(data = mode))

    fun setThreads(threads: Int) = updateSettings(settings.copy(threads = threads.coerceIn(0, 16)))

    private fun updateSettings(next: Settings) {
        if (next == settings) return
        settings = next
        prefs().edit()
            .putInt("speed", next.speed.id)
            .putInt("manualMbps", next.manualMbps)
            .putInt("data", next.data.id)
            .putInt("threads", next.threads)
            .apply()
    }

    private fun prefs() = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun loadSettings(): Settings {
        val p = prefs()
        return Settings(
            speed = SpeedMode.of(p.getInt("speed", SpeedMode.AUTO.id)),
            manualMbps = p.getInt("manualMbps", 256).coerceIn(1, 16384),
            data = DataMode.of(p.getInt("data", DataMode.RANDOM.id)),
            threads = p.getInt("threads", 0).coerceIn(0, 16),
        )
    }

    // ---- session bookkeeping ----

    private fun writeMeta(s: Settings, threads: Int) {
        runCatching { metaFile.writeText("${s.speed.id} ${s.manualMbps} ${s.data.id} $threads\n") }
    }

    private fun readMeta(): Pair<Settings, Int> {
        val parts = runCatching { metaFile.readText().trim().split(Regex("\\s+")) }.getOrDefault(emptyList())
        val s = Settings(
            speed = SpeedMode.of(parts.getOrNull(0)?.toIntOrNull() ?: settings.speed.id),
            manualMbps = parts.getOrNull(1)?.toIntOrNull() ?: settings.manualMbps,
            data = DataMode.of(parts.getOrNull(2)?.toIntOrNull() ?: settings.data.id),
        )
        val threads = parts.getOrNull(3)?.toIntOrNull() ?: effectiveThreads()
        return s to threads
    }

    /**
     * A progress file left behind means the previous process died while holding memory.
     * Turn it into a history entry so the user can see how far that run got.
     */
    private fun recoverKilledSession() {
        val file = progressFile
        if (!file.exists()) return
        val parts = runCatching { file.readText().trim().split(Regex("\\s+")) }.getOrDefault(emptyList())
        val bytes = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val activeMs = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val diedAt = file.lastModified()
        if (bytes > 0) {
            val meta = readMeta()
            addRecord(
                RunRecord(
                    endedAt = diedAt,
                    bytes = bytes,
                    activeMs = activeMs,
                    speed = meta.first.speed,
                    manualMbps = meta.first.manualMbps,
                    data = meta.first.data,
                    threads = meta.second,
                    killed = true,
                    reason = exitReasonNear(diedAt),
                )
            )
        }
        file.delete()
        metaFile.delete()
    }

    private fun exitReasonNear(timeMs: Long): String {
        if (Build.VERSION.SDK_INT < 30) return ""
        return try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = am.getHistoricalProcessExitReasons(null, 0, 5)
                .firstOrNull { abs(it.timestamp - timeMs) < 20_000 } ?: return ""
            when (info.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "hệ thống tắt vì thiếu RAM"
                ApplicationExitInfo.REASON_SIGNALED ->
                    if (info.status == 9) "bị hệ thống tắt (SIGKILL)" else "bị tắt bằng tín hiệu ${info.status}"
                ApplicationExitInfo.REASON_USER_REQUESTED,
                ApplicationExitInfo.REASON_USER_STOPPED -> "người dùng tắt app"
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "app gặp lỗi"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "dùng quá nhiều tài nguyên"
                else -> (info.description ?: "").replace(Regex("[\\t\\n\\r]+"), " ").take(80)
            }
        } catch (e: Exception) {
            ""
        }
    }

    /** Raw exit records from the system, for diagnosing why a run ended. */
    private fun recentExits(): List<String> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        return try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getHistoricalProcessExitReasons(null, 0, 4).map {
                val desc = (it.description ?: "").replace(Regex("[\\t\\n\\r]+"), " ").take(120)
                "${Fmt.time(it.timestamp)} reason=${it.reason} status=${it.status} importance=${it.importance} " +
                    "rss=${Fmt.size(it.rss * 1024)} $desc"
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---- history ----

    private fun addRecord(r: RunRecord) {
        val next = (listOf(r) + history).take(HISTORY_LIMIT)
        history = next
        runCatching {
            historyFile.writeText(
                next.joinToString("") {
                    listOf(
                        it.endedAt, it.bytes, it.activeMs, it.speed.id, it.manualMbps, it.data.id, it.threads,
                        if (it.killed) 1 else 0, it.reason,
                    ).joinToString("\t") + "\n"
                }
            )
        }
    }

    private fun loadHistory(): List<RunRecord> {
        val lines = runCatching { historyFile.readLines() }.getOrDefault(emptyList())
        return lines.mapNotNull { line ->
            val f = line.split("\t")
            if (f.size < 8) return@mapNotNull null
            runCatching {
                RunRecord(
                    endedAt = f[0].toLong(),
                    bytes = f[1].toLong(),
                    activeMs = f[2].toLong(),
                    speed = SpeedMode.of(f[3].toInt()),
                    manualMbps = f[4].toInt(),
                    data = DataMode.of(f[5].toInt()),
                    threads = f[6].toInt(),
                    killed = f[7] == "1",
                    reason = f.getOrElse(8) { "" },
                )
            }.getOrNull()
        }.take(HISTORY_LIMIT)
    }

    fun describe(r: RunRecord): String {
        val speed = if (r.speed == SpeedMode.MANUAL) "${r.speed.label} ${r.manualMbps} MB/s" else r.speed.label
        return "${Fmt.duration(r.activeMs)} · $speed · ${r.data.label} · ${r.threads} luồng"
    }

    fun bitsLabel(): String {
        val bits = if (is64Bit) "64-bit" else "32-bit"
        return if (abiName.isEmpty()) bits else "$bits ($abiName)"
    }

    /** Plain text dump for sharing: device, settings, recent runs and the timeline of the last session. */
    fun buildReport(): String {
        val s = snapshot
        val sb = StringBuilder()
        sb.append("Ép RAM ${BuildConfig.VERSION_NAME}\n")
        sb.append("Máy: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $cpuCount nhân · ${bitsLabel()}\n")
        sb.append("RAM: ${Fmt.size(s.memTotal)} · trống ${Fmt.size(s.memAvail)} · swap ${Fmt.size(s.swapTotal)} (còn ${Fmt.size(s.swapFree)})\n")
        val cur = settings
        sb.append("Cài đặt: ${cur.speed.label}")
        if (cur.speed == SpeedMode.MANUAL) sb.append(" ${cur.manualMbps} MB/s")
        sb.append(" · ${cur.data.label} · ${effectiveThreads(cur)} luồng\n")
        sb.append("\nCác lần ép gần đây:\n")
        if (history.isEmpty()) sb.append("(chưa có)\n")
        history.take(10).forEach { r ->
            val end = if (r.killed) "văng" + (if (r.reason.isNotEmpty()) " (${r.reason})" else "") else "giải phóng"
            sb.append("${Fmt.time(r.endedAt)} · ${Fmt.size(r.bytes)} · ${describe(r)} · $end\n")
        }
        val exits = recentExits()
        if (exits.isNotEmpty()) {
            sb.append("\nLý do hệ thống ghi nhận cho các lần app bị tắt gần đây:\n")
            exits.forEach { sb.append(it).append('\n') }
        }
        val log = runCatching { logFile.readLines() }.getOrDefault(emptyList())
        if (log.isNotEmpty()) {
            sb.append("\nNhật ký lần ép cuối (ms, đã ép MB, RAM trống MB, swap trống MB, giới hạn MB/s [0 = không giới hạn], app trong RAM MB, app trong swap MB):\n")
            log.takeLast(400).forEach { sb.append(it).append('\n') }
        }
        return sb.toString()
    }
}
