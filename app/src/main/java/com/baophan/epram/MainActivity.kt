package com.baophan.epram

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.baophan.epram.ui.EpRamTheme
import com.baophan.epram.ui.MainScreen

class MainActivity : ComponentActivity() {

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FillEngine.init(applicationContext)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            EpRamTheme {
                MainScreen()
            }
        }
        handleDebugIntent(intent, fresh = savedInstanceState == null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugIntent(intent, fresh = true)
    }

    override fun onStart() {
        super.onStart()
        FillEngine.setUiVisible(true)
    }

    override fun onStop() {
        FillEngine.setUiVisible(false)
        super.onStop()
    }

    /**
     * Lets the CI emulator start a run without touching the screen. Compiled out of release
     * builds, and ignored when the system recreates the activity from an old intent.
     */
    private fun handleDebugIntent(intent: Intent?, fresh: Boolean) {
        if (!BuildConfig.DEBUG || intent == null || !fresh) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (!intent.getBooleanExtra(EXTRA_DEBUG_FILL, false)) return
        intent.removeExtra(EXTRA_DEBUG_FILL)
        val speed = intent.getIntExtra(EXTRA_DEBUG_SPEED, -1)
        if (speed >= 0) FillEngine.setSpeed(SpeedMode.of(speed))
        FillEngine.fill(-1)
    }

    companion object {
        const val EXTRA_DEBUG_FILL = "debug_fill_until_killed"
        const val EXTRA_DEBUG_SPEED = "debug_speed"
    }
}
