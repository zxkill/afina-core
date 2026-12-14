package dev.afina.core.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDateTime

enum class SettingType { BOOL, INT, FLOAT, ENUM, TIME, STRING }

enum class SettingGroup(val title: String) {
    PROFILE("Профиль"),
    BRIGHTNESS("Яркость"),
    MODES("Режимы и таймауты"),
    NIGHT("Ночное окно"),
    MOTION("Пиксельный сдвиг"),
    POWER("Энергия"),
    WAKE("Голосовая активация"),
}

/**
 * One declaration per setting. The UI, the OLED state machine and the wake
 * controller all read the same definition, so a number cannot drift between
 * the slider and the code that uses it.
 */
data class SettingDef(
    val key: String,
    val group: SettingGroup,
    val type: SettingType,
    val title: String,
    val hint: String = "",
    val default: String,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val choices: List<String> = emptyList(),
    val unit: String = "",
)

/**
 * Typed settings over the existing settings table. Values are stored as text;
 * this class owns validation, ranges, defaults and profile application.
 *
 * New keys live only here. Old keys such as dashboard_on_start keep working
 * through [CoreStore.getSetting].
 */
class SettingsRegistry(private val store: CoreStore) {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun all(): List<SettingDef> = DEFS
    fun def(key: String): SettingDef =
        DEFS.firstOrNull { it.key == key } ?: error("unknown setting: $key")
    fun group(group: SettingGroup): List<SettingDef> = DEFS.filter { it.group == group }

    fun raw(key: String): String {
        val d = def(key)
        return store.getSetting(key) ?: d.default
    }

    fun getBool(key: String): Boolean = parseBool(raw(key)) ?: (def(key).default == "1")

    fun getInt(key: String): Int {
        val d = def(key)
        val v = raw(key).toDoubleOrNull() ?: d.default.toDoubleOrNull() ?: 0.0
        return clamp(v, d).toInt()
    }

    fun getFloat(key: String): Float {
        val d = def(key)
        val v = raw(key).toDoubleOrNull() ?: d.default.toDoubleOrNull() ?: 0.0
        return clamp(v, d).toFloat()
    }

    fun getEnum(key: String): String {
        val d = def(key)
        val v = raw(key)
        return if (v in d.choices) v else d.default
    }

    fun getString(key: String): String = raw(key)

    fun wakePhrases(): List<String> {
        val raw = getString("wake_phrases")
        return try {
            val array = json.parseToJsonElement(raw).jsonArray
            array.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf("афина", "эй афина") }
        } catch (_: Throwable) {
            listOf("афина", "эй афина")
        }
    }

    fun setWakePhrases(phrases: List<String>) {
        val clean = phrases.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
        set("wake_phrases", buildJsonArray { for (p in clean) add(kotlinx.serialization.json.JsonPrimitive(p)) }.toString())
    }

    /** Minutes since midnight for a TIME setting. */
    fun getTimeMinutes(key: String): Int = parseTime(raw(key)) ?: (parseTime(def(key).default) ?: 0)

    fun timeLabel(key: String): String = formatMinutes(getTimeMinutes(key))

    fun set(key: String, value: String, markCustom: Boolean = true) {
        if (key == "oled_profile") {
            setProfile(value)
            return
        }
        val d = def(key)
        val normalized = normalize(d, value) ?: return
        store.setSetting(key, normalized)
        if (markCustom && key in PROFILE_KEYS) {
            store.setSetting("oled_profile", "custom")
        }
    }

    fun setBool(key: String, value: Boolean) = set(key, if (value) "1" else "0")
    fun setInt(key: String, value: Int) = set(key, value.toString())
    fun setFloat(key: String, value: Float) = set(key, value.toString())
    fun setEnum(key: String, value: String) = set(key, value)
    fun setTime(key: String, hour: Int, minute: Int) =
        set(key, String.format(java.util.Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59)))

    fun setProfile(profile: String) {
        if (profile == "custom") {
            store.setSetting("oled_profile", "custom")
            return
        }
        val values = PROFILES[profile] ?: return
        for ((k, v) in values) set(k, v, markCustom = false)
        store.setSetting("oled_profile", profile)
    }

    fun resetAll() {
        for (d in DEFS) store.setSetting(d.key, d.default)
    }

    fun isNight(now: LocalDateTime = LocalDateTime.now()): Boolean {
        val start = getTimeMinutes("night_start")
        val end = getTimeMinutes("night_end")
        val m = now.hour * 60 + now.minute
        if (start == end) return false
        return if (start < end) m in start until end else m >= start || m < end
    }

    fun exportJson(): String {
        val root = buildJsonObject {
            put("schema", 1)
            put("exportedAt", System.currentTimeMillis())
            put("dashboard_on_start", store.getSetting("dashboard_on_start") ?: "1")
            for (d in DEFS) put(d.key, raw(d.key))
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }

    /** Applies only known keys; unknown keys and invalid values are ignored. */
    fun importJson(text: String): Int {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (_: Throwable) {
            return 0
        }
        var applied = 0
        val dash = root["dashboard_on_start"]?.jsonPrimitive?.contentOrNull
        if (dash == "0" || dash == "1") {
            store.setSetting("dashboard_on_start", dash)
            applied++
        }
        for (d in DEFS) {
            val value = root[d.key]?.jsonPrimitive?.contentOrNull ?: continue
            val normalized = normalize(d, value) ?: continue
            if (d.key == "oled_profile") {
                if (normalized in PROFILES || normalized == "custom") {
                    store.setSetting(d.key, normalized)
                    applied++
                }
            } else {
                store.setSetting(d.key, normalized)
                applied++
            }
        }
        return applied
    }

    fun label(d: SettingDef): String = when (d.type) {
        SettingType.BOOL -> if (getBool(d.key)) "вкл" else "выкл"
        SettingType.INT -> "${getInt(d.key)}${if (d.unit.isBlank()) "" else " ${d.unit}"}"
        SettingType.FLOAT -> String.format(java.util.Locale.US, "%.3f", getFloat(d.key))
        SettingType.ENUM -> getEnum(d.key)
        SettingType.TIME -> timeLabel(d.key)
        SettingType.STRING -> raw(d.key)
    }

    private fun normalize(d: SettingDef, value: String): String? = when (d.type) {
        SettingType.BOOL -> parseBool(value)?.let { if (it) "1" else "0" }
        SettingType.INT -> value.toDoubleOrNull()?.let { clamp(it, d).toInt().toString() }
        SettingType.FLOAT -> value.toDoubleOrNull()?.let { clamp(it, d).toString() }
        SettingType.ENUM -> value.takeIf { it in d.choices }
        SettingType.TIME -> parseTime(value)?.let { formatMinutes(it) }
        SettingType.STRING -> value.takeIf { it.length <= 4096 }
    }

    private fun clamp(value: Double, d: SettingDef): Double {
        var v = value
        if (d.min != null) v = v.coerceAtLeast(d.min)
        if (d.max != null) v = v.coerceAtMost(d.max)
        return v
    }

    companion object {
        private val PROFILE_KEYS = setOf(
            "brightness_active", "brightness_idle", "brightness_night",
            "idle_after_s", "poll_active_ms", "poll_idle_ms", "pixel_shift_px",
        )

        private val PROFILES: Map<String, Map<String, String>> = mapOf(
            "economy" to mapOf(
                "brightness_active" to "0.25",
                "brightness_idle" to "0.03",
                "brightness_night" to "0.015",
                "idle_after_s" to "45",
                "poll_active_ms" to "7000",
                "poll_idle_ms" to "20000",
                "pixel_shift_px" to "10",
            ),
            "balanced" to mapOf(
                "brightness_active" to "0.35",
                "brightness_idle" to "0.05",
                "brightness_night" to "0.02",
                "idle_after_s" to "60",
                "poll_active_ms" to "5000",
                "poll_idle_ms" to "15000",
                "pixel_shift_px" to "8",
            ),
            "bright" to mapOf(
                "brightness_active" to "0.55",
                "brightness_idle" to "0.10",
                "brightness_night" to "0.03",
                "idle_after_s" to "90",
                "poll_active_ms" to "3000",
                "poll_idle_ms" to "10000",
                "pixel_shift_px" to "6",
            ),
        )

        private fun parseBool(v: String): Boolean? = when (v.trim().lowercase()) {
            "1", "true", "yes", "on", "вкл" -> true
            "0", "false", "no", "off", "выкл" -> false
            else -> null
        }

        private fun parseTime(v: String): Int? {
            val t = v.trim()
            if (t.isEmpty()) return null
            if (t.contains(":")) {
                val parts = t.split(":")
                if (parts.size != 2) return null
                val h = parts[0].toIntOrNull() ?: return null
                val m = parts[1].toIntOrNull() ?: return null
                if (h !in 0..23 || m !in 0..59) return null
                return h * 60 + m
            }
            return t.toIntOrNull()?.takeIf { it in 0..1439 }
        }

        private fun formatMinutes(minutes: Int): String {
            val m = minutes.coerceIn(0, 1439)
            return String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60)
        }

        private val DEFS: List<SettingDef> = listOf(
            SettingDef(
                "oled_profile", SettingGroup.PROFILE, SettingType.ENUM, "Профиль",
                "Меняет только яркости и частоты опроса. Любое ручное изменение переводит профиль в custom.",
                "balanced", choices = listOf("economy", "balanced", "bright", "custom"),
            ),
            SettingDef(
                "brightness_active", SettingGroup.BRIGHTNESS, SettingType.FLOAT, "Яркость Active",
                "Когда есть касание, запрос или ответ. Панель, не системная яркость.",
                "0.35", min = 0.20, max = 0.60, step = 0.01,
            ),
            SettingDef(
                "brightness_idle", SettingGroup.BRIGHTNESS, SettingType.FLOAT, "Яркость Idle",
                "Днём, через idle_after_s после последнего события.", "0.05", min = 0.02, max = 0.15, step = 0.005,
            ),
            SettingDef(
                "brightness_night", SettingGroup.BRIGHTNESS, SettingType.FLOAT, "Яркость Night",
                "В ночном окне. Экран не гаснет, только минимальная подсветка.", "0.02", min = 0.01, max = 0.05, step = 0.005,
            ),
            SettingDef(
                "idle_after_s", SettingGroup.MODES, SettingType.INT, "Уйти в Idle через",
                "Секунды без касаний, запросов и ответов.", "60", min = 30.0, max = 600.0, step = 5.0, unit = "с",
            ),
            SettingDef(
                "clock_seconds", SettingGroup.MODES, SettingType.BOOL, "Секунды в часах",
                "Только в Active. В Idle и Night часы обновляются раз в минуту.", "1",
            ),
            SettingDef(
                "idle_alpha", SettingGroup.MODES, SettingType.FLOAT, "Яркость текста в Idle",
                "Множитель прозрачности всего содержимого в Idle.", "0.50", min = 0.20, max = 1.0, step = 0.05,
            ),
            SettingDef(
                "idle_dim_after_s", SettingGroup.MODES, SettingType.INT, "Первое диммирование через",
                "Ещё один порог после ухода в Idle.", "300", min = 60.0, max = 1800.0, step = 30.0, unit = "с",
            ),
            SettingDef(
                "idle_dim_alpha", SettingGroup.MODES, SettingType.FLOAT, "Текст после первого диммирования",
                "", "0.50", min = 0.10, max = 1.0, step = 0.05,
            ),
            SettingDef(
                "idle_dim2_after_s", SettingGroup.MODES, SettingType.INT, "Второе диммирование через",
                "", "600", min = 120.0, max = 3600.0, step = 30.0, unit = "с",
            ),
            SettingDef(
                "idle_dim2_alpha", SettingGroup.MODES, SettingType.FLOAT, "Текст после второго диммирования",
                "", "0.35", min = 0.05, max = 1.0, step = 0.05,
            ),
            SettingDef(
                "poll_active_ms", SettingGroup.MODES, SettingType.INT, "Опрос статуса в Active",
                "Как часто читать TTS, трассы и настройки.", "5000", min = 1000.0, max = 15000.0, step = 500.0, unit = "мс",
            ),
            SettingDef(
                "poll_idle_ms", SettingGroup.MODES, SettingType.INT, "Опрос статуса в Idle",
                "", "15000", min = 5000.0, max = 60000.0, step = 1000.0, unit = "мс",
            ),
            SettingDef(
                "poll_night_ms", SettingGroup.MODES, SettingType.INT, "Опрос статуса в Night",
                "Ночью статус не показывается, опрос нужен только для служебных данных.", "60000", min = 30000.0, max = 300000.0, step = 10000.0, unit = "мс",
            ),
            SettingDef(
                "weather_refresh_min", SettingGroup.MODES, SettingType.INT, "Обновлять погоду",
                "В Night погода не обновляется.", "10", min = 5.0, max = 60.0, step = 1.0, unit = "мин",
            ),
            SettingDef(
                "night_start", SettingGroup.NIGHT, SettingType.TIME, "Начало ночного окна",
                "По умолчанию полночь.", "00:00",
            ),
            SettingDef(
                "night_end", SettingGroup.NIGHT, SettingType.TIME, "Конец ночного окна",
                "По умолчанию восемь утра.", "08:00",
            ),
            SettingDef(
                "night_layout", SettingGroup.NIGHT, SettingType.ENUM, "Ночной вид",
                "minimal — только часы и точка; full — полный дашборд при ночной яркости.",
                "minimal", choices = listOf("minimal", "full"),
            ),
            SettingDef(
                "night_show_clock", SettingGroup.NIGHT, SettingType.BOOL, "Показывать часы ночью",
                "", "1",
            ),
            SettingDef(
                "night_alpha", SettingGroup.NIGHT, SettingType.FLOAT, "Яркость текста в Night",
                "Множитель прозрачности ночного содержимого.", "0.25", min = 0.05, max = 0.60, step = 0.05,
            ),
            SettingDef(
                "pixel_shift_enabled", SettingGroup.MOTION, SettingType.BOOL, "Пиксельный сдвиг",
                "Медленно двигает всё содержимое, чтобы не выжечь статичные зоны.", "1",
            ),
            SettingDef(
                "pixel_shift_px", SettingGroup.MOTION, SettingType.INT, "Сдвиг в Active",
                "Максимальное смещение по каждой оси.", "8", min = 0.0, max = 20.0, step = 1.0, unit = "px",
            ),
            SettingDef(
                "pixel_shift_idle_px", SettingGroup.MOTION, SettingType.INT, "Сдвиг в Idle и Night",
                "", "12", min = 0.0, max = 24.0, step = 1.0, unit = "px",
            ),
            SettingDef(
                "pixel_shift_period_s", SettingGroup.MOTION, SettingType.INT, "Менять сдвиг каждые",
                "", "60", min = 30.0, max = 300.0, step = 10.0, unit = "с",
            ),
            SettingDef(
                "idle_anchor_rotate", SettingGroup.MOTION, SettingType.BOOL, "Переезд часов в Idle",
                "Часы меняют одну из трёх позиций. Выключено по умолчанию.", "0",
            ),
            SettingDef(
                "idle_anchor_period_s", SettingGroup.MOTION, SettingType.INT, "Период переезда часов",
                "", "1800", min = 600.0, max = 3600.0, step = 60.0, unit = "с",
            ),
            SettingDef(
                "screen_off_enabled", SettingGroup.POWER, SettingType.BOOL, "Гасить экран при простое",
                "По умолчанию выключено: политика владельца — минимальная подсветка, но экран не гаснет.",
                "0",
            ),
            SettingDef(
                "screen_off_after_s", SettingGroup.POWER, SettingType.INT, "Гасить экран через",
                "Работает только при включённом гашении.", "900", min = 300.0, max = 3600.0, step = 60.0, unit = "с",
            ),
            SettingDef(
                "screen_test_s", SettingGroup.POWER, SettingType.INT, "Длительность проверки экрана",
                "Равномерный серый 50 % на весь экран.", "30", min = 10.0, max = 120.0, step = 5.0, unit = "с",
            ),

            SettingDef(
                "wake_enabled", SettingGroup.WAKE, SettingType.BOOL, "Голосовая активация",
                "Срабатывает на «Афина» и «Эй, Афина» после разрешения микрофона и загрузки моделей.", "1",
            ),
            SettingDef(
                "wake_phrases", SettingGroup.WAKE, SettingType.STRING, "Фразы активации",
                "JSON-массив, например [\"афина\",\"эй афина\"].",
                "[\"афина\",\"эй афина\"]",
            ),
            SettingDef(
                "wake_sensitivity", SettingGroup.WAKE, SettingType.FLOAT, "Чувствительность VAD",
                "Порог Silero VAD.", "0.5", min = 0.3, max = 0.8, step = 0.05,
            ),
            SettingDef(
                "wake_end_silence_ms", SettingGroup.WAKE, SettingType.INT, "Пауза до конца мысли",
                "Сколько тишины ждать, прежде чем начать выполнение. Короткие паузы внутри фразы не обрывают команду.",
                "1200", min = 500.0, max = 3000.0, step = 100.0, unit = "мс",
            ),
            SettingDef(
                "wake_trigger_max_ms", SettingGroup.WAKE, SettingType.INT, "Слушать для триггера",
                "Сколько первых миллисекунд сегмента отдавать в CTC до решения.", "3500", min = 1500.0, max = 5000.0, step = 100.0, unit = "мс",
            ),
            SettingDef(
                "wake_max_segment_ms", SettingGroup.WAKE, SettingType.INT, "Максимальный сегмент",
                "Страховка от бесконечной речи; не обрывает обычную фразу.", "30000", min = 20000.0, max = 30000.0, step = 1000.0, unit = "мс",
            ),
            SettingDef(
                "wake_preroll_ms", SettingGroup.WAKE, SettingType.INT, "Pre-roll",
                "Сколько аудио до начала речи сохранить.", "300", min = 0.0, max = 1000.0, step = 50.0, unit = "мс",
            ),
            SettingDef(
                "wake_followup_ms", SettingGroup.WAKE, SettingType.INT, "Окно уточнения",
                "Сколько ждать команду без повторной фразы.", "12000", min = 10000.0, max = 30000.0, step = 1000.0, unit = "мс",
            ),
            SettingDef(
                "wake_chime", SettingGroup.WAKE, SettingType.BOOL, "Сигнал",
                "Короткий chime после уверенной идентификации.", "1",
            ),
            SettingDef(
                "wake_chime_volume", SettingGroup.WAKE, SettingType.INT, "Громкость сигнала",
                "", "40", min = 0.0, max = 100.0, step = 5.0, unit = "%",
            ),
            SettingDef(
                "wake_strict_voice", SettingGroup.WAKE, SettingType.BOOL, "Только знакомые голоса",
                "Выключено: при открытом замке Афина выполняет команды любому голосу. Включено: личные команды только распознанному владельцу.",
                "0",
            ),
            SettingDef(
                "wake_min_id_speech_ms", SettingGroup.WAKE, SettingType.INT, "Минимум речи для ID",
                "Короткие сегменты дают FOLLOW_UP без сигнала.", "1200", min = 500.0, max = 3000.0, step = 100.0, unit = "мс",
            ),
            SettingDef(
                "wake_phrase_threshold", SettingGroup.WAKE, SettingType.FLOAT, "Порог совпадения фразы",
                "0–1, выше — строже.", "0.75", min = 0.5, max = 1.0, step = 0.05,
            ),
            SettingDef(
                "wake_id_threshold_short", SettingGroup.WAKE, SettingType.FLOAT, "Порог голоса, короткие фразы",
                "Z-score для фраз короче 1.5 с. Ниже — мягче.", "-0.05", min = -0.40, max = 0.10, step = 0.01,
            ),
            SettingDef(
                "wake_id_threshold_long", SettingGroup.WAKE, SettingType.FLOAT, "Порог голоса, длинные фразы",
                "Z-score для фраз длиннее 1.5 с. Ниже — мягче.", "-0.15", min = -0.40, max = 0.10, step = 0.01,
            ),
            SettingDef(
                "wake_stop_voice", SettingGroup.WAKE, SettingType.BOOL, "Остановка голосом",
                "Сказать «стоп», «хватит» или «Афина, стоп» во время ответа, чтобы прервать речь и текущую задачу.",
                "1",
            ),
            SettingDef(
                "wake_source", SettingGroup.WAKE, SettingType.ENUM, "Источник микрофона",
                "", "VOICE_RECOGNITION", choices = listOf("VOICE_RECOGNITION", "MIC", "UNPROCESSED", "VOICE_COMMUNICATION"),
            ),
            SettingDef(
                "wake_aec", SettingGroup.WAKE, SettingType.BOOL, "Подавление эха",
                "Системный AEC: не даёт Афине услышать собственную речь как команду «стоп».",
                "1",
            ),
            SettingDef(
                "wake_agc", SettingGroup.WAKE, SettingType.BOOL, "Автогромкость микрофона",
                "AGC поднимает тихий голос из дальнего конца комнаты для распознавания «стоп».",
                "1",
            ),
            SettingDef(
                "wake_flash_screen", SettingGroup.WAKE, SettingType.BOOL, "Поднимать подсветку после ID",
                "", "1",
            ),
            SettingDef(
                "wake_mute", SettingGroup.WAKE, SettingType.BOOL, "Микрофон выключен",
                "Закрывает AudioRecord и меняет строку уведомления.", "0",
            ),
        )
    }
}
