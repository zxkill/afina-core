package dev.afina.core.integrations

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.PermissionDecision
import dev.afina.core.model.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Capabilities of the device running Afina, independent of client pairing. */
internal class AndroidSystemTools(
    private val context: Context,
    private val visibleActivity: () -> Activity?,
) {
    fun authorize(call: ToolCallContext, tool: String): PermissionDecision {
        val personal = tool.startsWith("calendar.") || tool.startsWith("contacts.") || tool == "reminder.set"
        val ownerRequired = personal || tool == "settings.open"
        val authenticated = call.principal.role != Role.GUEST &&
            call.principal.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG)
        val allowed = (!ownerRequired || authenticated) && (!personal || !call.cloudTarget)
        return PermissionDecision(allowed, false, if (allowed) "local_device" else "local_user_required")
    }

    suspend fun execute(call: ToolCallContext, tool: String): ToolCallResult = withContext(Dispatchers.IO) {
        val args = call.args
        val label = args.stringArg("label")?.take(100) ?: "Афина"
        when (tool) {
            "alarm.set" -> {
                val hour = args.int("hour")?.takeIf { it in 0..23 } ?: return@withContext invalid()
                val minute = args.int("minute")?.takeIf { it in 0..59 } ?: return@withContext invalid()
                open(Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, args.bool("skipUi") ?: true),
                    "Передал будильник приложению «Часы».", "Установите приложение «Часы» с поддержкой будильников.")
            }
            "timer.set" -> {
                val seconds = args.int("seconds")?.takeIf { it in 1..86_400 } ?: return@withContext invalid()
                open(Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, args.bool("skipUi") ?: true),
                    "Передал таймер приложению «Часы».", "Установите приложение «Часы» с поддержкой таймеров.")
            }
            "alarm.show" -> open(Intent(AlarmClock.ACTION_SHOW_ALARMS), "Открыл будильники.")
            "calendar.list" -> calendar(args)
            "calendar.create", "reminder.set" -> {
                val reminder = tool == "reminder.set"
                val start = args.long(if (reminder) "atEpochMs" else "startEpochMs") ?: return@withContext invalid()
                val end = if (reminder) start + TimeUnit.MINUTES.toMillis(15) else args.long("endEpochMs")
                val title = args.stringArg(if (reminder) "text" else "title")?.take(200).orEmpty()
                if (start <= 0 || end == null || end <= start || title.isBlank()) return@withContext invalid()
                open(Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                    .putExtra(CalendarContract.Events.TITLE, title)
                    .putExtra(CalendarContract.Events.EVENT_LOCATION, args.stringArg("location")?.take(200)),
                    "Открыл черновик в календаре. Проверьте и сохраните событие на телефоне.")
            }
            "calendar.open" -> open(Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build()),
                "Открыл календарь.")
            "contacts.open" -> open(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI), "Открыл контакты.")
            "contacts.find" -> contacts(args)
            "settings.open" -> {
                val action = when (args.stringArg("section")) {
                    "wifi" -> Settings.ACTION_WIFI_SETTINGS
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    "display" -> Settings.ACTION_DISPLAY_SETTINGS
                    "sound" -> Settings.ACTION_SOUND_SETTINGS
                    null, "general" -> Settings.ACTION_SETTINGS
                    else -> return@withContext invalid()
                }
                open(Intent(action), "Открыл настройки Android.")
            }
            "battery.get" -> {
                val percent = context.getSystemService(BatteryManager::class.java)
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (percent in 0..100) ToolCallResult(true, "Заряд батареи $percent%.")
                else ToolCallResult.failure("battery_unavailable", "Android не вернул уровень заряда.")
            }
            "volume.set" -> {
                val audio = context.getSystemService(AudioManager::class.java)
                val stream = AudioManager.STREAM_MUSIC
                val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
                val current = audio.getStreamVolume(stream) * 100 / max
                val percent = (args.int("level") ?: args.int("delta")?.let { current + it.coerceIn(-100, 100) }
                    ?: return@withContext invalid()).coerceIn(0, 100)
                audio.setStreamVolume(stream, (percent * max + 50) / 100, 0)
                ToolCallResult(true, "Громкость медиа ${audio.getStreamVolume(stream) * 100 / max}%.")
            }
            "flashlight.set" -> {
                val on = args.bool("on") ?: return@withContext invalid()
                val cameras = context.getSystemService(CameraManager::class.java)
                val camera = cameras.cameraIdList.firstOrNull {
                    cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return@withContext ToolCallResult.failure("flashlight_unavailable", "На телефоне нет доступного фонарика.")
                try {
                    cameras.setTorchMode(camera, on)
                    ToolCallResult(true, if (on) "Фонарик включён." else "Фонарик выключен.")
                } catch (_: SecurityException) {
                    permission("камере")
                } catch (_: android.hardware.camera2.CameraAccessException) {
                    ToolCallResult.failure("flashlight_unavailable", "Фонарик недоступен. Возможно, камера занята.")
                }
            }
            else -> ToolCallResult.failure("unknown_tool", "Системное действие недоступно.")
        }
    }

    private suspend fun open(
        intent: Intent,
        success: String,
        unavailable: String = "На телефоне нет приложения для этого действия.",
    ): ToolCallResult = withContext(Dispatchers.Main) {
        val activity = visibleActivity()
            ?: return@withContext ToolCallResult.failure("activity_required", "Откройте Афину на телефоне и повторите команду.")
        try {
            activity.startActivity(intent)
            ToolCallResult(true, success)
        } catch (_: android.content.ActivityNotFoundException) {
            ToolCallResult.failure("activity_not_found", unavailable)
        } catch (_: SecurityException) {
            ToolCallResult.failure("activity_not_allowed", "Android не разрешил открыть это действие.")
        }
    }

    private fun calendar(args: JsonObject): ToolCallResult {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return permission("календарю")
        val from = args.long("fromEpochMs")?.takeIf { it >= 0 } ?: return invalid()
        val to = args.long("toEpochMs")?.takeIf { it > from && it - from <= TimeUnit.DAYS.toMillis(366) }
            ?: return invalid()
        val limit = args.int("limit")?.coerceIn(1, 50) ?: 10
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .also { ContentUris.appendId(it, from); ContentUris.appendId(it, to) }.build()
        val projection = arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY)
        val format = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault())
        val events: List<String> = context.contentResolver.query(uri, projection, null, null, CalendarContract.Instances.BEGIN)
            ?.use { cursor ->
                buildList<String> {
                    while (size < limit && cursor.moveToNext()) {
                        val date = if (cursor.getInt(2) != 0) "весь день" else format.format(Instant.ofEpochMilli(cursor.getLong(1)))
                        add("$date · ${cursor.getString(0).orEmpty().take(100)}")
                    }
                }
            } ?: return ToolCallResult.failure("calendar_unavailable", "Календарь на телефоне недоступен.")
        return ToolCallResult(true, events.joinToString("\n").ifBlank { "Событий на этот период нет." })
    }

    private fun contacts(args: JsonObject): ToolCallResult {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return permission("контактам")
        val query = args.stringArg("query")?.trim()?.take(100)?.takeIf { it.length >= 2 } ?: return invalid()
        val uri = ContactsContract.Contacts.CONTENT_FILTER_URI.buildUpon().appendPath(query).build()
        val matches = context.contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)?.use { cursor ->
            buildList { while (size < 5 && cursor.moveToNext()) add(cursor.getString(0).orEmpty().take(100)) }
        }.orEmpty()
        return ToolCallResult(true, matches.distinct().joinToString(", ").ifBlank { "Подходящих контактов нет." })
    }

    private fun hasPermission(name: String) = ContextCompat.checkSelfPermission(context, name) == PackageManager.PERMISSION_GRANTED
    private fun permission(subject: String) = ToolCallResult.failure("permission_required",
        "Откройте «Возможности → Функции телефона» и разрешите доступ к $subject.")
    private fun invalid() = ToolCallResult.failure("invalid_args", "Уточните параметры системной команды.")
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
}
