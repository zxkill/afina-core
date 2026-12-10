package dev.afina.core.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.afina.core.i18n.AppLanguage
import dev.afina.core.i18n.UiLanguage
import dev.afina.core.ui.DashboardActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Non-exported debug hook used by adb to open the desk dashboard without
 * unlocking the phone. It cannot be triggered by other apps.
 */
class DashboardOpenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_OPEN -> runCatching {
                context.startActivity(
                    Intent(context, DashboardActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            ACTION_SET_AUTO -> runCatching {
                CoreApp.runtime.store.setSetting(
                    "dashboard_on_start",
                    if (intent.getBooleanExtra("enabled", true)) "1" else "0",
                )
            }
            ACTION_SET_LANGUAGE -> runCatching {
                val code = intent.getStringExtra("language") ?: "ru"
                CoreApp.runtime.store.setSetting("ui_language", code)
                AppLanguage.set(UiLanguage.from(code))
            }
            ACTION_SET_TTS -> {
                val engine = intent.getStringExtra("engine") ?: "silero"
                val voice = intent.getStringExtra("voice")
                    ?: if (engine == "silero-local") "kseniya-local" else "kseniya-ru"
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching {
                        val gateway = CoreApp.runtime.speech.ttsGateway
                        gateway.updateConfig(gateway.currentConfig().copy(engine = engine, voice = voice))
                    }
                    pending.finish()
                }
            }
        }
    }

    companion object {
        const val ACTION_OPEN = "dev.afina.core.OPEN_DASHBOARD"
        const val ACTION_SET_AUTO = "dev.afina.core.SET_DASHBOARD_ON_START"
        const val ACTION_SET_LANGUAGE = "dev.afina.core.SET_LANGUAGE"
        const val ACTION_SET_TTS = "dev.afina.core.SET_TTS_ENGINE"
    }
}
