package com.baophan.epram

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end check on a real Android runtime: the native library loads, memory is
 * really allocated, the controls work and the foreground service starts.
 * Screenshots are stored under files/shots so CI can pull them.
 */
@RunWith(AndroidJUnit4::class)
class SmokeTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val mb = FillEngine.MB

    private fun shot(name: String) {
        rule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefix = InstrumentationRegistry.getArguments().getString("shotPrefix") ?: ""
        val dir = File(instrumentation.targetContext.filesDir, "shots")
        dir.mkdirs()
        // Whole-screen capture; unlike the Compose capture API it also works before Android 8.
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(dir, "$prefix$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // Generous: CI emulators render in software, and one job runs the ARM build through binary translation.
    private fun waitFor(timeoutMs: Long = 120_000, condition: () -> Boolean) {
        rule.waitUntil(timeoutMs) { condition() }
    }

    private fun tap(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test
    fun fillHoldRelease() {
        waitFor { FillEngine.snapshot.memTotal > 0 }
        val historyBefore = FillEngine.history.size
        assertEquals(0L, FillEngine.snapshot.filled)
        assertEquals(SpeedMode.AUTO, FillEngine.settings.speed)
        assertEquals(DataMode.RANDOM, FillEngine.settings.data)
        val rssBefore = FillEngine.snapshot.selfRss
        assertTrue("rss should be known: $rssBefore", rssBefore > 0)
        shot("01_idle")

        // Fixed amount with the default settings.
        tap("btn_add_100")
        waitFor { FillEngine.snapshot.filled == 100 * mb && !FillEngine.snapshot.running }
        val rssHeld = FillEngine.snapshot.selfRss
        assertTrue("random pages must be resident: before=$rssBefore held=$rssHeld", rssHeld - rssBefore > 90 * mb)
        shot("02_holding_100mb")

        // Change every setting through the UI, then fill slowly at a fixed rate so there is time to interrupt it.
        tap("speed_2")
        tap("data_1")
        tap("threads_0")
        rule.runOnUiThread { FillEngine.setManualMbps(32) }
        assertEquals(SpeedMode.MANUAL, FillEngine.settings.speed)
        assertEquals(DataMode.TOUCH, FillEngine.settings.data)
        assertEquals(1, FillEngine.settings.threads)
        tap("btn_add_500")
        waitFor { FillEngine.snapshot.running && FillEngine.snapshot.filled > 150 * mb }
        assertEquals(32 * mb, FillEngine.snapshot.limitBps)
        shot("03_running_manual")

        // Stop in the middle, then add a fixed amount at full speed on top.
        tap("btn_stop")
        waitFor { !FillEngine.snapshot.running && !FillEngine.busy }
        val stoppedAt = FillEngine.snapshot.filled
        assertTrue("stopped at $stoppedAt", stoppedAt in (150 * mb) until (600 * mb))
        tap("speed_1")
        tap("btn_add_100")
        waitFor { FillEngine.snapshot.filled == stoppedAt + 100 * mb && !FillEngine.snapshot.running }
        val held = FillEngine.snapshot.filled
        val rssHolding = FillEngine.snapshot.selfRss
        shot("04_holding_after_stop")

        // Give everything back: most of the held memory must leave the process.
        tap("btn_release")
        waitFor { FillEngine.snapshot.filled == 0L && !FillEngine.busy }
        waitFor { rssHolding - FillEngine.snapshot.selfRss > held / 2 }
        assertEquals(historyBefore + 1, FillEngine.history.size)
        assertFalse(FillEngine.history.first().killed)
        assertEquals(held, FillEngine.history.first().bytes)

        // Back to the defaults for whatever runs next.
        tap("speed_0")
        tap("data_0")
        tap("threads_${threadOptionCount() - 1}")
        assertEquals(SpeedMode.AUTO, FillEngine.settings.speed)
        assertEquals(DataMode.RANDOM, FillEngine.settings.data)
        assertEquals(0, FillEngine.settings.threads)
        shot("05_released")
    }

    /** Renders the launcher icon the system would show: adaptive on Android 8+, the plain vector before that. */
    private fun saveLauncherIcon() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val icon = context.packageManager.getApplicationIcon(context.packageName)
        assertTrue("icon has no size", icon.intrinsicWidth > 0 && icon.intrinsicHeight > 0)
        val size = 192
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, size, size)
        icon.draw(Canvas(bitmap))
        val prefix = InstrumentationRegistry.getArguments().getString("shotPrefix") ?: ""
        val dir = File(context.filesDir, "shots")
        dir.mkdirs()
        File(dir, "${prefix}icon.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Layout check only; used for the second pass at phone size. */
    @Test
    fun screenshotOnly() {
        waitFor { FillEngine.snapshot.memTotal > 0 }
        saveLauncherIcon()
        shot("01_idle")
        tap("speed_2")
        shot("02_manual_slider")
        tap("speed_0")
        rule.onNodeWithTag("btn_copy").performScrollTo()
        shot("03_history")
    }

    private fun threadOptionCount(): Int = listOf(1, 2, 4).count { it < FillEngine.cpuCount } + 1
}
