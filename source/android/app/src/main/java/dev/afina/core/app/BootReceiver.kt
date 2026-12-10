package dev.afina.core.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.afina.core.ui.DashboardActivity

/**
 * Restores the desk appliance after a reboot: the server always starts, and
 * the dashboard is opened when the owner enabled it. Some vendors require the
 * app's "Autostart" permission for the activity part; the foreground service
 * still starts without it.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            val service = Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_START)
            ContextCompat.startForegroundService(context, service)
        }
        val openDashboard = runCatching {
            CoreApp.runtime.store.getSetting("dashboard_on_start") == "1"
        }.getOrDefault(false)
        if (openDashboard) {
            runCatching {
                context.startActivity(
                    Intent(context, DashboardActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
