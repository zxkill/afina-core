package dev.afina.core.skills

import dev.afina.core.model.Risk
import dev.afina.core.model.SkillContext
import dev.afina.core.model.SkillMetadata
import dev.afina.core.model.SkillOutcome
import dev.afina.core.model.SkillParameter
import dev.afina.core.model.Skill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Fast local weather lookup. It deliberately does not use the LLM or generic
 * web search: one geocoding call (cached) and one Open-Meteo forecast call.
 * The result is a short spoken sentence, similar to the time skill.
 */
class WeatherSkill : Skill {
    private data class Place(val name: String, val latitude: Double, val longitude: Double)
    private data class Cached(val at: Long, val snapshot: WeatherSnapshot)

    data class WeatherSnapshot(
        val city: String,
        val temperature: Int,
        val feelsLike: Int?,
        val condition: String,
        val windMs: Int?,
        val minToday: Int?,
        val maxToday: Int?,
        val precipitationChance: Int?,
        val updatedAt: Long,
        val latitude: Double,
        val longitude: Double,
        val text: String,
    )

    private val cache = ConcurrentHashMap<String, Cached>()
    private val cityIn = mapOf(
        "Магнитогорск" to "Магнитогорске",
        "Москва" to "Москве",
        "Санкт-Петербург" to "Санкт-Петербурге",
        "Казань" to "Казани",
        "Екатеринбург" to "Екатеринбурге",
        "Новосибирск" to "Новосибирске",
        "Владивосток" to "Владивостоке",
        "Краснодар" to "Краснодаре",
        "Самара" to "Самаре",
        "Уфа" to "Уфе",
        "Челябинск" to "Челябинске",
        "Омск" to "Омске",
        "Красноярск" to "Красноярске",
        "Иркутск" to "Иркутске",
        "Якутск" to "Якутске",
        "Сочи" to "Сочи",
    )

    override val metadata = SkillMetadata(
        id = "weather",
        name = "Погода",
        version = "1.0",
        description = "Короткий текущий прогноз через Open-Meteo без LLM и поиска.",
        examples = listOf("Какая сегодня погода?", "Погода в Магнитогорске", "Сколько градусов на улице?"),
        parameters = listOf(SkillParameter("city", "string", false, "Город")),
        resultSchema = "text",
        permissions = listOf("public"),
        risk = Risk.LOW,
    )

    override suspend fun execute(context: SkillContext): SkillOutcome = withContext(Dispatchers.IO) {
        val requested = context.params["city"]?.trim().orEmpty()
        val city = requested.ifBlank { "Магнитогорск" }
        try {
            val snapshot = snapshot(city)
            SkillOutcome(snapshot.text, data = buildJsonObject {
                put("city", snapshot.city)
                put("source", "open-meteo")
                put("latitude", snapshot.latitude)
                put("longitude", snapshot.longitude)
            })
        } catch (e: Throwable) {
            SkillOutcome(
                "Не удалось получить погоду для «$city». Проверьте интернет на телефоне и попробуйте ещё раз.",
                data = buildJsonObject {
                    put("city", city)
                    put("error", (e.message ?: e.javaClass.simpleName).take(200))
                },
            )
        }
    }

    /**
     * Structured weather for the desk dashboard. The same 10-minute cache is
     * shared with voice questions, so the dashboard never doubles the network
     * traffic. On a network error the last known value is returned when one is
     * available; the dashboard shows its age.
     */
    suspend fun snapshot(city: String = "Магнитогорск"): WeatherSnapshot = withContext(Dispatchers.IO) {
        val key = city.trim().ifBlank { "Магнитогорск" }.lowercase(Locale("ru", "RU"))
        val cached = cache[key]
        if (cached != null && System.currentTimeMillis() - cached.at < 10 * 60_000L) {
            return@withContext cached.snapshot
        }
        try {
            val place = geocode(city)
            val fresh = forecast(place)
            cache[key] = Cached(System.currentTimeMillis(), fresh)
            fresh
        } catch (e: Throwable) {
            cached?.snapshot ?: throw e
        }
    }

    private fun geocode(city: String): Place {
        if (city.contains("магнитогорск", ignoreCase = true)) {
            // Known home city; avoids a geocoding request on every cold start.
            return Place("Магнитогорск", 53.4186, 59.0472)
        }
        val encoded = URLEncoder.encode(city, "UTF-8")
        val root = getJson(
            "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=ru&format=json",
        ).jsonObject
        val first = root["results"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw IllegalStateException("город не найден")
        val name = first["name"]?.jsonPrimitive?.contentOrNull ?: city
        val lat = first["latitude"]?.jsonPrimitive?.doubleOrNull ?: throw IllegalStateException("нет координат")
        val lon = first["longitude"]?.jsonPrimitive?.doubleOrNull ?: throw IllegalStateException("нет координат")
        return Place(name, lat, lon)
    }

    private fun forecast(place: Place): WeatherSnapshot {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${place.latitude}&longitude=${place.longitude}" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=1&wind_speed_unit=ms"
        val root = getJson(url).jsonObject
        val current = root["current"]?.jsonObject ?: throw IllegalStateException("нет current")
        val daily = root["daily"]?.jsonObject
        val temp = current["temperature_2m"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
            ?: throw IllegalStateException("нет температуры")
        val feels = current["apparent_temperature"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
        val code = current["weather_code"]?.jsonPrimitive?.intOrNull ?: -1
        val wind = current["wind_speed_10m"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
        val max = daily?.get("temperature_2m_max")?.jsonArray?.firstOrNull()?.jsonPrimitive?.doubleOrNull?.roundToInt()
        val min = daily?.get("temperature_2m_min")?.jsonArray?.firstOrNull()?.jsonPrimitive?.doubleOrNull?.roundToInt()
        val precipitation = daily?.get("precipitation_probability_max")?.jsonArray?.firstOrNull()
            ?.jsonPrimitive?.intOrNull

        val text = StringBuilder()
        val where = cityIn[place.name]?.let { "в $it" } ?: "в городе ${place.name}"
        text.append("Сейчас $where: ${signed(temp)}°")
        if (feels != null) text.append(", ощущается как ${signed(feels)}°")
        text.append(". ${weatherText(code)}")
        if (wind != null) text.append(", ветер ${wind} м/с")
        text.append(".")
        if (min != null && max != null) text.append(" Сегодня ${signed(min)}…${signed(max)}°")
        if (precipitation != null) text.append(", вероятность осадков $precipitation%")
        if (min != null || precipitation != null) text.append(".")

        return WeatherSnapshot(
            city = place.name,
            temperature = temp,
            feelsLike = feels,
            condition = weatherText(code),
            windMs = wind,
            minToday = min,
            maxToday = max,
            precipitationChance = precipitation,
            updatedAt = System.currentTimeMillis(),
            latitude = place.latitude,
            longitude = place.longitude,
            text = text.toString(),
        )
    }

    private fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    private fun weatherText(code: Int): String = when (code) {
        0 -> "Ясно"
        1 -> "Преимущественно ясно"
        2 -> "Переменная облачность"
        3 -> "Пасмурно"
        45, 48 -> "Туман"
        51, 53, 55 -> "Морось"
        56, 57 -> "Ледяная морось"
        61 -> "Небольшой дождь"
        63 -> "Дождь"
        65 -> "Сильный дождь"
        66, 67 -> "Ледяной дождь"
        71 -> "Небольшой снег"
        73 -> "Снег"
        75 -> "Сильный снег"
        77 -> "Снежные зёрна"
        80 -> "Небольшие ливни"
        81 -> "Ливни"
        82 -> "Сильные ливни"
        85, 86 -> "Снежные ливни"
        95 -> "Гроза"
        96, 99 -> "Гроза с градом"
        else -> "Облачно"
    }

    private fun getJson(url: String): JsonElement {
        val conn = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 6_000
        conn.readTimeout = 6_000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "AfinaPersonalAssistant/2.4")
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            Json.parseToJsonElement(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
