package com.baophan.epram

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Number and time formatting for the Vietnamese UI. */
object Fmt {
    private const val MB = 1024.0 * 1024.0
    private const val GB = MB * 1024.0
    private val vi = Locale("vi", "VN")

    /** Bare gigabyte figure with a decimal comma, e.g. "3,42". */
    fun gbNumber(bytes: Long): String = String.format(vi, "%.2f", bytes.coerceAtLeast(0) / GB)

    /** "512 MB" below one gigabyte, "3,42 GB" above. */
    fun size(bytes: Long): String {
        if (bytes < 0) return "?"
        return if (bytes < GB) {
            String.format(vi, "%.0f MB", bytes / MB)
        } else {
            String.format(vi, "%.2f GB", bytes / GB)
        }
    }

    fun rate(bytesPerSecond: Long): String {
        val mb = bytesPerSecond.coerceAtLeast(0) / MB
        return if (mb < 10) String.format(vi, "%.1f MB/s", mb) else String.format(vi, "%.0f MB/s", mb)
    }

    fun duration(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        return when {
            t < 10_000 -> String.format(vi, "%.1f giây", t / 1000.0)
            t < 60_000 -> "${t / 1000} giây"
            else -> "${t / 60_000} phút ${(t % 60_000) / 1000} giây"
        }
    }

    /** Wall clock time, always shown in Vietnam time (UTC+7). */
    fun time(epochMs: Long): String {
        val f = SimpleDateFormat("dd/MM HH:mm", vi)
        f.timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        return f.format(Date(epochMs))
    }
}
