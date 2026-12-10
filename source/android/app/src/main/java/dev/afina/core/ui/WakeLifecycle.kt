package dev.afina.core.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.afina.core.app.AssistantService
import dev.afina.core.app.CoreApp
import dev.afina.core.wake.WakeState
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

internal fun ComponentActivity.observeWake() {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val runtime = CoreApp.runtime
            val visible = WeakReference<android.app.Activity>(this@observeWake)
            runtime.visibleActivity = visible
            try {
                runtime.speechPreparation.collect {
                    if (runtime.hasAdmin()) syncWake()
                }
            } finally {
                if (runtime.visibleActivity === visible) runtime.visibleActivity = null
            }
        }
    }
}

internal fun Context.syncWake() {
    val runtime = CoreApp.runtime
    if (!runtime.hasAdmin() || runtime.manualCaptureActive) return
    val enabled = runtime.settings.getBool("wake_enabled")
    val permitted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    val speech = runtime.speech.status()
    if (!enabled) {
        if (runtime.wakeState.value.state != WakeState.OFF) stopWake()
    } else if (permitted && speech.asrLoaded && speech.vadLoaded) {
        val intent = Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_WAKE_START)
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }
}

internal fun Context.stopWake() {
    runCatching {
        startService(Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_WAKE_STOP))
    }
}
