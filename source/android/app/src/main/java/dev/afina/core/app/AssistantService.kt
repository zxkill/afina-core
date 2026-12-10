package dev.afina.core.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.afina.core.wake.WakeController

class AssistantService : Service() {
    companion object {
        const val CHANNEL_ID = "core_service"
        const val CHANNEL_REMINDERS = "core_reminders"
        const val CHANNEL_PAIRING = "core_pairing"
        const val NOTIFICATION_ID = 4101
        const val PAIRING_NOTIFICATION_ID = 4102
        const val ACTION_START = "dev.afina.core.START"
        const val ACTION_STOP = "dev.afina.core.STOP"
        const val ACTION_PAIR = "dev.afina.core.PAIR"
        const val ACTION_WAKE_START = "dev.afina.core.WAKE_START"
        const val ACTION_WAKE_STOP = "dev.afina.core.WAKE_STOP"
        const val ACTION_WAKE_MUTE = "dev.afina.core.WAKE_MUTE"
        const val ACTION_WAKE_REFRESH = "dev.afina.core.WAKE_REFRESH"

        private const val NORMAL_TYPES = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        private const val WAKE_TYPES =
            NORMAL_TYPES or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    }

    private lateinit var runtime: AssistantRuntime
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wakeController: WakeController? = null
    private var wakeActive = false
    private var foregroundTypes = NORMAL_TYPES

    override fun onCreate() {
        super.onCreate()
        runtime = CoreApp.runtime
        createChannels()
        runtime.notifier = { title, body -> notifyReminder(title, body) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            wakeController?.release()
            wakeController = null
            wakeActive = false
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_WAKE_START) {
            startWakeForeground()
            return START_STICKY
        }
        if (intent?.action == ACTION_WAKE_STOP) {
            stopWake()
            return START_STICKY
        }
        if (intent?.action == ACTION_WAKE_MUTE) {
            val muted = !runtime.settings.getBool("wake_mute")
            runtime.settings.setBool("wake_mute", muted)
            wakeController?.refreshMute()
            updateNotification(
                when {
                    muted -> "Сервер работает • микрофон выключен"
                    wakeActive -> "Сервер работает • слушаю"
                    else -> "Сервер работает"
                },
            )
            return START_STICKY
        }
        if (intent?.action == ACTION_WAKE_REFRESH) {
            wakeController?.refreshMute()
            updateNotification(if (wakeActive) "Сервер работает • слушаю" else "Сервер работает")
            return START_STICKY
        }
        if (intent?.action == ACTION_PAIR) {
            if (runtime.isServerRunning()) {
                showPairingNotification(runtime.auth.newPairingCode())
            } else {
                updateNotification("Сервер остановлен. Сначала запустите сервер.")
            }
            return START_STICKY
        }
        try {
            startForegroundWithTypes(
                if (wakeActive) WAKE_TYPES else foregroundTypes,
                "Запуск цифрового ядра…",
            )
        } catch (e: Exception) {
            // Android 12+ can auto-restart a crashed foreground service while the
            // app is in the background, where startForeground() is forbidden.
            // Fail quietly instead of showing a crash loop to the user.
            runtime.log.warn("foreground_start_not_allowed", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            stopSelf()
            return START_NOT_STICKY
        }
        Thread {
            try {
                runtime.initializeLocalDevice()
                runtime.startBackground()
                runtime.startServer()
                if (runtime.isServerRunning()) advertise()
                updateNotification(
                    if (runtime.isServerRunning())
                        if (wakeActive) "Сервер работает • слушаю: ${runtime.boundAddress}:8443"
                        else "Сервер работает: ${runtime.boundAddress}:8443"
                    else "Сервер не запустился. Проверьте журнал."
                )
            } catch (e: Throwable) {
                runtime.log.error("service_start_failed", e)
                updateNotification("Ошибка запуска: ${e.message}")
            }
        }.start()
        return START_STICKY
    }

    private fun startWakeForeground() {
        val speech = runtime.speech.status()
        if (!runtime.hasAdmin() || runtime.manualCaptureActive ||
            !runtime.settings.getBool("wake_enabled") || !speech.asrLoaded || !speech.vadLoaded
        ) return
        if (wakeActive) {
            wakeController?.refreshMute()
            return
        }
        try {
            startForegroundWithTypes(WAKE_TYPES, "Сервер работает • слушаю")
            wakeActive = true
        } catch (e: Throwable) {
            wakeActive = false
            runtime.log.warn("wake_foreground_denied", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            runCatching { startForegroundWithTypes(NORMAL_TYPES, "Сервер работает") }
            updateNotification("Микрофон недоступен: откройте приложение")
            return
        }
        val controller = wakeController ?: WakeController(this, runtime).also { wakeController = it }
        val ok = controller.start()
        if (!ok) {
            wakeActive = false
            stopWake()
            return
        }
        updateNotification(if (runtime.settings.getBool("wake_mute")) "Сервер работает • микрофон выключен" else "Сервер работает • слушаю")
    }

    private fun stopWake() {
        wakeController?.stop()
        wakeActive = false
        runCatching { startForegroundWithTypes(NORMAL_TYPES, "Сервер работает") }
        updateNotification("Сервер работает")
    }

    private fun startForegroundWithTypes(types: Int, text: String) {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), types)
        foregroundTypes = types
    }

    override fun onDestroy() {
        wakeController?.release()
        wakeController = null
        unadvertise()
        try { runtime.stopServer() } catch (_: Throwable) {}
        super.onDestroy()
    }

    /** Advertises the phone server as _jarvis._tcp so desktop clients can find it. */
    private fun advertise() {
        try {
            val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "Jarvis Core"
                serviceType = "_jarvis._tcp."
                port = 8443
                setAttribute("version", runtime.version)
                setAttribute("fingerprint", runtime.tlsFingerprint)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    runtime.log.info("mdns_registered", mapOf("name" to info.serviceName))
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    runtime.log.warn("mdns_registration_failed", mapOf("code" to errorCode))
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = nsd
            nsdListener = listener
        } catch (e: Throwable) {
            runtime.log.warn("mdns_unavailable", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
    }

    private fun unadvertise() {
        val manager = nsdManager ?: return
        val listener = nsdListener ?: return
        try { manager.unregisterService(listener) } catch (_: Throwable) {}
        nsdManager = null
        nsdListener = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun shutdown() {
        runtime.stopPreparation()
        runtime.stopServer()
        runtime.scheduler.stop()
        runtime.speech.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, "Сервер помощника", NotificationManager.IMPORTANCE_LOW,
        ))
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_REMINDERS, "Напоминания", NotificationManager.IMPORTANCE_HIGH,
        ))
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_PAIRING, "Коды сопряжения", NotificationManager.IMPORTANCE_HIGH,
        ))
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, dev.afina.core.ui.ProductActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pairIntent = Intent(this, AssistantService::class.java).setAction(ACTION_PAIR)
        val pairPending = PendingIntent.getService(this, 2, pairIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val dashboardIntent = Intent(this, dev.afina.core.ui.DashboardActivity::class.java)
        val dashboardPending = PendingIntent.getActivity(this, 4, dashboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val muteIntent = Intent(this, AssistantService::class.java).setAction(ACTION_WAKE_MUTE)
        val mutePending = PendingIntent.getService(this, 5, muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Jarvis Core")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_view, "Дашборд", dashboardPending)
            .addAction(
                if (runtime.settings.getBool("wake_mute")) android.R.drawable.ic_lock_silent_mode
                else android.R.drawable.ic_btn_speak_now,
                if (runtime.settings.getBool("wake_mute")) "Включить микрофон" else "Выключить микрофон",
                mutePending,
            )
            .addAction(android.R.drawable.ic_menu_add, "Сопрячь клиент", pairPending)
            .build()
    }

    private fun showPairingNotification(pairing: dev.afina.core.security.PairingCode) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val grouped = pairing.code.chunked(3).joinToString(" ")
        val intent = Intent(this, dev.afina.core.ui.ProductActivity::class.java)
        val pending = PendingIntent.getActivity(this, 3, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL_PAIRING)
            .setContentTitle("Код сопряжения Companion")
            .setContentText("$grouped • действует 2 минуты")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$grouped\n\nВведите эти 6 цифр в Companion Client. Код одноразовый и действует 2 минуты.",
            ))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setTimeoutAfter(120_000L)
            .setContentIntent(pending)
            .build()
        nm.notify(PAIRING_NOTIFICATION_ID, notification)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun notifyReminder(title: String, body: String): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return false
        val intent = Intent(this, dev.afina.core.ui.ProductActivity::class.java)
        val pending = PendingIntent.getActivity(this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL_REMINDERS)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        return true
    }
}
