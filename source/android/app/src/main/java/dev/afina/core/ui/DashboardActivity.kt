package dev.afina.core.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.afina.core.app.AssistantService
import dev.afina.core.app.CoreApp

/**
 * Full-screen desk dashboard. It keeps the panel awake while visible and
 * shows over the keyguard, so a folded-out phone on a charger behaves like a
 * small always-on appliance. No secrets (tokens, PINs, keys) are displayed.
 *
 * The display mode, brightness and anti-burn-in shift are owned by
 * [OledController]; this activity only wires the window to it.
 */
class DashboardActivity : ComponentActivity() {
    private lateinit var oled: OledController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        oled = OledController(
            settings = CoreApp.runtime.settings,
            events = CoreApp.runtime.events.events,
            onBrightness = { value ->
                window.attributes = window.attributes.apply {
                    screenBrightness = value.coerceIn(0f, 1f)
                }
            },
            onKeepScreenOn = { keep ->
                if (keep) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            },
        )
        oled.start()

        setContent {
            CompanionTheme(darkTheme = true) {
                DashboardScreen(
                    runtime = CoreApp.runtime,
                    oled = oled,
                    onOpenPanel = { section, page -> openApp(section, page) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::oled.isInitialized) oled.onResume()
        // A microphone FGS may only be started while the app is visible. The
        // dashboard is the desk appliance's visible activity, so this is the
        // only place that enables wake listening.
        val enabled = CoreApp.runtime.settings.getBool("wake_enabled")
        val intent = Intent(this, AssistantService::class.java)
            .setAction(if (enabled) AssistantService.ACTION_WAKE_START else AssistantService.ACTION_WAKE_STOP)
        runCatching {
            if (enabled) ContextCompat.startForegroundService(this, intent) else startService(intent)
        }
    }

    override fun onDestroy() {
        if (::oled.isInitialized) oled.stop()
        super.onDestroy()
    }

    private fun openApp(section: String? = null, page: String? = null) {
        startActivity(
            Intent(this, ProductActivity::class.java).apply {
                putExtra("skip_dashboard", true)
                if (!section.isNullOrBlank()) putExtra("open_section", section)
                if (!page.isNullOrBlank()) putExtra("open_page", page)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
        )
        finish()
    }
}
