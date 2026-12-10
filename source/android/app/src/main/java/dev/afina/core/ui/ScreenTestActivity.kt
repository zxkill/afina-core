package dev.afina.core.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.afina.core.app.CoreApp

/**
 * Uniform 50 % grey for the owner's burn-in check. It writes nothing and logs
 * nothing; it only fills the panel for a short, configurable time.
 */
class ScreenTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val seconds = CoreApp.runtime.settings.getInt("screen_test_s").coerceIn(10, 120)
        setContent {
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxSize().background(Color(0xFF808080)),
            )
        }
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, seconds * 1000L)
    }
}
