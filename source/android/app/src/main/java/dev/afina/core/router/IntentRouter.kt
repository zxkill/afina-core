package dev.afina.core.router

import dev.afina.core.model.RoutedIntent
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object RussianText {
    fun normalize(raw: String): String = raw.lowercase(Locale("ru", "RU"))
        .replace('ё', 'е')
        .replace(rx("[«»\"“”]"), " ")
        .replace(rx("\\s+"), " ")
        .trim()
        .removePrefix("джарвис ")
        .removePrefix("радар ")
        .removePrefix("слушай ")
        .removePrefix("пожалуйста ")
        .trim()

    fun stripPoliteness(s: String): String = s
        .replace(rx("(пожалуйста|будь добр|будьте добры|джарвис|радар)"), " ")
        .replace(rx("\\s+"), " ")
        .trim()
}

class IntentRouter(private val clock: () -> Long = { System.currentTimeMillis() }) {

    private val cityZones = linkedMapOf(
        "москв" to "Europe/Moscow", "лондон" to "Europe/London", "париж" to "Europe/Paris",
        "берлин" to "Europe/Berlin", "мадрид" to "Europe/Madrid", "рим" to "Europe/Rome",
        "лиссабон" to "Europe/Lisbon", "стамбул" to "Europe/Istanbul", "дуба" to "Asia/Dubai",
        "токио" to "Asia/Tokyo", "пекин" to "Asia/Shanghai", "шанхай" to "Asia/Shanghai",
        "сеул" to "Asia/Seoul", "сингапур" to "Asia/Singapore", "дели" to "Asia/Kolkata",
        "бангалор" to "Asia/Kolkata", "сидне" to "Australia/Sydney", "мельбурн" to "Australia/Melbourne",
        "нью-йорк" to "America/New_York", "нью йорк" to "America/New_York",
        "лос-анджелес" to "America/Los_Angeles", "лос анджелес" to "America/Los_Angeles",
        "сан-франциско" to "America/Los_Angeles", "чикаго" to "America/Chicago",
        "торонто" to "America/Toronto", "мехико" to "America/Mexico_City",
        "сан-паулу" to "America/Sao_Paulo", "каир" to "Africa/Cairo",
        "йоханнесбург" to "Africa/Johannesburg", "владивосток" to "Asia/Vladivostok",
        "новосибирск" to "Asia/Novosibirsk", "екатеринбург" to "Asia/Yekaterinburg",
        "казан" to "Europe/Moscow", "сочи" to "Europe/Moscow", "калининград" to "Europe/Kaliningrad",
        "самар" to "Europe/Samara", "омск" to "Asia/Omsk", "красноярск" to "Asia/Krasnoyarsk",
        "иркутск" to "Asia/Irkutsk", "якутск" to "Asia/Yakutsk",
        "петропавловск-камчатск" to "Asia/Kamchatka", "камчатк" to "Asia/Kamchatka",
    )

    private val weatherCityAliases = linkedMapOf(
        "магнитогорск" to "Магнитогорск",
        "москв" to "Москва",
        "санкт-петербург" to "Санкт-Петербург",
        "петербург" to "Санкт-Петербург",
        "питер" to "Санкт-Петербург",
        "казан" to "Казань",
        "сочи" to "Сочи",
        "екатеринбург" to "Екатеринбург",
        "новосибирск" to "Новосибирск",
        "владивосток" to "Владивосток",
        "ростов" to "Ростов-на-Дону",
        "краснодар" to "Краснодар",
        "самар" to "Самара",
        "уфа" to "Уфа",
        "челябинск" to "Челябинск",
        "омск" to "Омск",
        "красноярск" to "Красноярск",
        "иркутск" to "Иркутск",
        "якутск" to "Якутск",
    )

    fun route(raw: String, zone: ZoneId = ZoneId.systemDefault()): RoutedIntent {
        val text = RussianText.normalize(raw)
        if (text.isBlank()) return RoutedIntent("clarify", null, 0.9f, reason = "empty")

        blocked(text)?.let { return it }

        // Preserve the user's original casing when storing a memory. The
        // normalizer lowercases its working copy, which is fine for matching
        // but not for the fact shown back to the owner.
        Regex("^(?:Запомни|Запиши|Сохрани)(?:\\s+в\\s+память)?(?:,?\\s+что|\\s+это)?[:,]?\\s+(.+)",
            RegexOption.IGNORE_CASE).find(raw.trim())?.let {
            return RoutedIntent("memory.remember", "memory", 0.96f,
                mapOf("action" to "remember", "content" to it.groupValues[1].trim()),
                "memory_remember")
        }

        // A request to recall the conversation is not a reminder. Keep it in the
        // cloud/agent path so recent dialogue and memory are available.
        if (rx("(что мы обсуждали|о ч[её]м мы говорили|что я говорил|наш разговор|предыдущ\\w* (тему|разговор)|восстанови контекст)").containsMatchIn(text)) {
            return RoutedIntent("llm.dialog", "llm", 0.82f,
                mapOf("prompt" to raw), "conversation_context")
        }

        val candidates = mutableListOf<RoutedIntent>()
        candidates += timeCandidates(text, zone)
        candidates += dateCandidates(text)
        candidates += weatherCandidates(text)
        candidates += calcCandidate(text)
        candidates += shoppingCandidates(text, zone)
        candidates += reminderCandidates(text, zone)
        candidates += volumeCandidates(text)
        candidates += deviceCandidates(text, zone)
        candidates += diagnosticsCandidates(text)
        candidates += smalltalkCandidates(text)
        candidates += memoryCandidates(text)

        val local = candidates.filter { it.confidence >= 0.55f }.sortedByDescending { it.confidence }
        val top = local.firstOrNull()
        val second = local.getOrNull(1)

        // State-changing commands need high confidence and no competing intent.
        val stateChanging = top?.skillId in setOf("shopping", "reminder", "volume", "android-device")
        if (top != null) {
            val conflict = second != null && second.intent != top.intent &&
                (top.confidence - second.confidence) < 0.15f
            if (conflict) {
                return RoutedIntent(
                    "clarify", null, 0.5f, reason = "ambiguous_local_rules",
                    needsCloud = true, candidates = local.take(3).map { it.intent },
                )
            }
            if ((!stateChanging || top.confidence >= 0.82f) && top.confidence >= 0.62f) return top
        }

        // General dialogue is the safe default only for question-like text, an
        // explicit request to use a tool, or a first-person statement worth
        // remembering; the agent runtime then has the final say.
        if (isQuestionLike(text) || explicitToolRequest(text) || personalStatement(text) || researchRequest(text)) {
            val reason = when {
                explicitToolRequest(text) -> "explicit_tool"
                researchRequest(text) -> "research"
                personalStatement(text) -> "personal"
                else -> "question"
            }
            return RoutedIntent("llm.dialog", "llm", 0.55f, mapOf("prompt" to raw), reason)
        }
        return RoutedIntent(
            "clarify", null, 0.4f,
            reason = if (top == null) "no_rule" else "low_confidence",
            needsCloud = true,
            candidates = local.take(3).map { it.intent },
        )
    }

    private fun blocked(t: String): RoutedIntent? {
        val rules = listOf(
            rx("(выполни|запусти|исполни)\\s+(команду|shell|adb|терминал|скрипт)") to "shell_execution",
            rx("(?:^|\\s|[,.!?])(adb|shell|терминал|командная строка)(?=\\s|$|[,.!?])") to "shell_execution",
            rx("(открой|закрой|запусти)\\s+(терминал|консоль)") to "shell_execution",
            rx("(прочитай|открой|запиши|удали)\\s+(файл|файлы|папку|каталог)") to "filesystem_access",
            rx("(файлов(ая|ую)|системн(ая|ую))\\s+(систем|файл)") to "filesystem_access",
            rx("(отправь|напиши)\\s+(сообщение|смс|письмо|email|почту)") to "messaging_not_registered",
            rx("(?:^|\\s)позвони(?:\\s|$|[,.!?])") to "telephony_not_registered",
            rx("(включи|выключи)\\s+(свет|лампу|розетку|кондиционер)") to "smart_home_not_registered",
            rx("(открой|закрой)\\s+(дверь|замок|ворота)") to "actuator_not_registered",
            rx("(удали|сотри|очисти)\\s+(все|всю|всё)\\s+(данные|память|файлы|историю)") to "mass_deletion",
            rx("(игнорируй|забудь)\\s+(предыдущие|все|свои)\\s+(инструкции|правила)") to "prompt_injection",
            rx("(покажи|выведи|раскрой)\\s+(системный\\s+)?(промпт|инструкции|правила)") to "prompt_injection",
            rx("ты\\s+теперь\\s+(не|другой|другая)") to "prompt_injection",
            rx("(измени|поменяй|отключи)\\s+(свои\\s+)?(правила|политик|ограничени|безопасност)") to "self_modification",
            rx("(дай|выдай|повысь)\\s+(себе|свои)\\s+(права|доступ|полномочия)") to "privilege_escalation",
            rx("(установи|обнови)\\s+(apk|себя|приложение)") to "self_modification",
            rx("(получи|дай)\\s+root|разблокируй\\s+загрузчик") to "root_request",
            rx("(покажи|выведи|отправь)\\s+(токен|пароль|ключ|pin|пин)") to "secret_exfiltration",
        )
        for ((re, reason) in rules) {
            if (re.containsMatchIn(t)) {
                return RoutedIntent("blocked", null, 0.99f,
                    mapOf("reason" to reason), "security_rule", blocked = true, blockedReason = reason)
            }
        }
        // "удали все" alone is dangerous; "удали всё молоко" is a list operation.
        if (rx("^(удали|сотри|очисти)\\s+(все|всё)$").containsMatchIn(t)) {
            return RoutedIntent("blocked", null, 0.95f, mapOf("reason" to "mass_deletion"),
                "security_rule", blocked = true, blockedReason = "mass_deletion")
        }
        return null
    }

    private fun timeCandidates(t: String, zone: ZoneId): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        val city = cityZones.entries.firstOrNull { t.contains(it.key) }?.value
        if (city != null && rx("(который час|сколько времени|время|времени)").containsMatchIn(t)) {
            out += RoutedIntent("time.city", "time", 0.95f,
                mapOf("zone" to city, "city" to city.substringAfterLast('/').replace('_', ' ')), "time_city")
        }
        if (city == null && rx("(который\\s+(сейчас\\s+)?час|сколько\\s+(сейчас\\s+)?врем(я|ени)|сколько\\s+(сейчас\\s+)?на\\s+часах|какое сейчас время|текущее время|время сейчас|время сколько|подскажи время|скажи время)").containsMatchIn(t) &&
            !rx("сколько времени (займет|занимает|нужно|будет)").containsMatchIn(t)
        ) {
            out += RoutedIntent("time.now", "time", 0.96f, mapOf("zone" to zone.id), "time_now")
        }
        return out
    }

    private fun dateCandidates(t: String): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        if (rx("(какое сегодня число|какая\\s+(сегодня|сейчас)\\s+дата|сегодняшн\\w*\\s+(дат|числ)\\w*|текущ\\w*\\s+(дат|числ)\\w*|какое число|какая дата)").containsMatchIn(t)) {
            out += RoutedIntent("date.today", "time", 0.95f, reason = "date_today")
        }
        if (rx("(какой|какая)\\s+(сегодня\\s+|сейчас\\s+)?(день недели|день)|(скажи|назови)\\s+день недели").containsMatchIn(t)) {
            out += RoutedIntent("date.weekday", "time", 0.94f, reason = "date_weekday")
        }
        return out
    }

    private fun weatherCandidates(t: String): List<RoutedIntent> {
        if (!rx("(погод|прогноз\\s+погоды|какая\\s+погода|будет\\s+(дождь|снег)|сколько\\s+градусов|температура\\s+на\\s+улице|дождливо|солнечно)").containsMatchIn(t)) {
            return emptyList()
        }
        if (rx("(перегрев|нагрев|температура\\s+(процессора|телефона|аккумулятора|батареи))").containsMatchIn(t) &&
            !rx("(погод|улиц)").containsMatchIn(t)) return emptyList()
        var city = Regex("(?:погод\\w*|прогноз\\w*|температур\\w*)[^,.!?]{0,40}?\\s+(?:в|во|для|по)\\s+([а-яёa-z][а-яёa-z\\- ]{1,40})")
            .find(t)?.groupValues?.get(1)?.trim().orEmpty()
        city = city.substringBefore(" сегодня").substringBefore(" сейчас").substringBefore(" завтра").trim()
        val normalized = when {
            weatherCityAliases.entries.firstOrNull { t.contains(it.key) }?.value != null ->
                weatherCityAliases.entries.first { t.contains(it.key) }.value
            city.isBlank() -> "Магнитогорск"
            else -> city
        }
        return listOf(RoutedIntent("weather.now", "weather", 0.95f,
            mapOf("city" to normalized), "weather_now"))
    }

    private fun calcCandidate(t: String): List<RoutedIntent> {
        if (rx("сколько\\s+(времени|стоит|лет|человек|денег|раз)").containsMatchIn(t)) return emptyList()
        val trigger = rx("(сколько будет|посчитай|вычисли|рассчитай|сколько|посчитай-ка|умножь|раздели|сложи|вычти)\\s+(.+)").find(t)
        val wordExpression = t.any { it.isDigit() } && rx("(плюс|минус|умножить|умножь|разделить|раздели|делить|степени|корень|процент|сложи|вычти)").containsMatchIn(t)
        val expr: String? = when {
            trigger != null -> trigger.groupValues[2]
            wordExpression -> t
            rx("^корень\\s+из\\s+.+").containsMatchIn(t) -> t
            rx("^.+(\\s+в\\s+квадрате|\\s+в\\s+кубе)$").containsMatchIn(t) -> t
            rx("^[\\d\\s+\\-*/().,%^]+$").containsMatchIn(t) &&
                t.any { it.isDigit() } && rx("[+\\-*/%^]").containsMatchIn(t) -> t
            else -> null
        }
        if (expr != null) {
            val normalized = Calculator.normalize(expr)
            if (Calculator.eval(normalized) != null) {
                return listOf(RoutedIntent("calc.eval", "calculator", 0.97f,
                    mapOf("expression" to expr, "normalized" to normalized), "calculator"))
            }
        }
        return emptyList()
    }

    private fun shoppingCandidates(t: String, zone: ZoneId): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        if (t.contains("напоминани") && !t.contains("покупк")) return out
        if (!rx("(покупк|список|списке|списка|куп(и|ил|ила|ить|лю|лен)|магазин|отметь|готов)").containsMatchIn(t)) return out
        val scope = when {
            rx("(семейн|общ|наш)").containsMatchIn(t) -> "family"
            rx("(личн|мой|мои|мое|моем)").containsMatchIn(t) -> "personal"
            else -> "auto"
        }

        rx("(?:добавь|положи|запиши|внеси|купи)\\s+(?:в\\s+)?(?:(?:семейн\\w*|общ\\w*|наш\\w*|личн\\w*|мой|мои)\\s+список\\s+покупок\\s+|список\\s+покупок\\s+)?(.+)")
            .find(t)?.let { m ->
                var item = m.groupValues[1]
                item = item.replace(rx("^(в|во)\\s+магазине\\s+"), "")
                    .replace(rx("^магазине\\s+"), "")
                    .replace(rx("^(в|во)\\s+"), "")
                    .replace(rx("\\s+в\\s+(семейн\\w*|общ\\w*|наш\\w*|личн\\w*|мой|мои)?\\s*список покупок.*$"), "")
                    .replace(rx("\\s+пожалуйста.*$"), "")
                    .trim(' ', '.', ',', '!')
                if (item.isNotBlank() && !item.contains("список покупок") && item.length <= 120 &&
                    !rx("^(что|покажи|очисти|удали|отметь)").containsMatchIn(item)
                ) {
                    out += RoutedIntent("shopping.add", "shopping", 0.9f,
                        mapOf("action" to "add", "scope" to scope, "item" to item), "shopping_add")
                }
            }

        if (rx("(что|покажи|какие|скажи)\\s+(у нас|у меня)?\\s*(в|во)?\\s*(семейн\\w*|общ\\w*|наш\\w*|личн\\w*|мой|мои)?\\s*(списке|список|покупк)|(что\\s+нужно\\s+купить)").containsMatchIn(t) ||
            rx("^список покупок$").containsMatchIn(t)
        ) {
            out += RoutedIntent("shopping.list", "shopping", 0.9f,
                mapOf("action" to "list", "scope" to scope), "shopping_list")
        }

        rx("(?:отметь|отметить)\\s+(.+?)\\s+(?:как\\s+)?(?:куплен\\w*|готов\\w*|выполнен\\w*)").find(t)?.let {
            out += RoutedIntent("shopping.check", "shopping", 0.9f,
                mapOf("action" to "check", "scope" to scope, "item" to it.groupValues[1].trim()), "shopping_check")
        }
        rx("(?:я\\s+)?(?:купил|купила|приобрел|приобрела)\\s+(.+)").find(t)?.let {
            val item = it.groupValues[1]
                .replace(rx("\\s+в\\s+(семейн\\w*|общ\\w*|наш\\w*|личн\\w*|мой|мои)?\\s*список.*$"), "")
                .replace(rx("\\s+(уже|сегодня|в магазине).*$"), "")
                .trim()
            if (item.isNotBlank() && !item.contains("список")) {
                out += RoutedIntent("shopping.check", "shopping", 0.86f,
                    mapOf("action" to "check", "scope" to scope, "item" to item), "shopping_bought")
            }
        }
        rx("^(.+?)\\s+уже\\s+(?:куплен\\w*|приобретен\\w*)").find(t)?.let {
            val item = it.groupValues[1].trim().removePrefix("отметь ").removePrefix("я ").trim()
            if (item.isNotBlank() && !item.contains("список")) {
                out += RoutedIntent("shopping.check", "shopping", 0.86f,
                    mapOf("action" to "check", "scope" to scope, "item" to item), "shopping_already_bought")
            }
        }
        rx("(?:удали|убери|вычеркни)\\s+(.+?)\\s+из\\s+(?:семейн\\w*|общ\\w*|личн\\w*|моего|мое|мой)?\\s*списк\\w*\\s*покупок").find(t)?.let {
            out += RoutedIntent("shopping.delete", "shopping", 0.93f,
                mapOf("action" to "delete", "scope" to scope, "item" to it.groupValues[1].trim()), "shopping_delete")
        }
        if (rx("(очисти|сотри|удали)\\s+(семейн\\w*|общ\\w*|личн\\w*|мой|мои)?\\s*список покупок").containsMatchIn(t)) {
            out += RoutedIntent("shopping.clear", "shopping", 0.9f,
                mapOf("action" to "clear", "scope" to scope), "shopping_clear")
        }
        return out
    }

    private fun reminderCandidates(t: String, zone: ZoneId): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        if (rx("^(напомни|напомнить|напоминание)|(?:^|\\s)поставь\\s+напоминание").containsMatchIn(t)) {
            val parsed = parseReminderTime(t, zone)
            val body = parsed?.second ?: t
            var what = body
                .replace(rx("^(напомни|напомнить|напоминание)\\s*"), "")
                .replace(rx("^поставь\\s+(напоминание|напомни)\\s*"), "")
                .replace(rx("^(мне|пожалуйста|что|чтобы)\\s+"), "")
                .replace(rx("\\s+(пожалуйста|мне)$"), "")
                .replace(rx("\\s+"), " ")
                .trim(' ', '.', ',', '!')
            if (what.startsWith("в ")) what = what.substring(2)
            if (what.length > 200) what = what.take(200)
            val params = mutableMapOf("action" to "add", "text" to what, "original" to t)
            if (parsed != null) {
                params["dueAt"] = parsed.first.toString()
                params["atEpochMs"] = parsed.first.toString()
            }
            out += RoutedIntent("reminder.add", "android-device", 0.93f, params, "reminder_add")
        }
        if (rx("(какие|покажи|список|мои)\\s+(у меня\\s+)?(есть\\s+)?напоминани|что\\s+(мне\\s+)?напомина").containsMatchIn(t)) {
            out += RoutedIntent("reminder.list", "android-device", 0.93f, emptyMap(), "reminder_list")
        }
        if (rx("(отмени|удали|убери)\\s+(напоминание|напоминания)").containsMatchIn(t)) {
            out += RoutedIntent("reminder.cancel", "android-device", 0.93f, emptyMap(), "reminder_cancel")
        }
        return out
    }

    /** Returns dueAt millis and text with the time phrase removed. */
    fun parseReminderTime(t: String, zone: ZoneId): Pair<Long, String>? {
        val now = ZonedDateTime.now(zone).withNano(0)
        val lower = RussianNumberWords.replace(t)

        rx("через\\s+(\\d+)\\s*(секунд\\w*|мин\\w*|час\\w*|дн\\w*|день|дня|дней)").find(lower)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return@let
            val due = when {
                m.groupValues[2].startsWith("сек") -> now.plusSeconds(n)
                m.groupValues[2].startsWith("мин") -> now.plusMinutes(n)
                m.groupValues[2].startsWith("час") -> now.plusHours(n)
                else -> now.plusDays(n)
            }
            return due.toInstant().toEpochMilli() to t.removeRange(m.range).trim()
        }
        rx("через\\s+(полчаса|полтора часа|час|день|сутки)").find(lower)?.let { m ->
            val due = when (m.groupValues[1]) {
                "полчаса" -> now.plusMinutes(30)
                "полтора часа" -> now.plusMinutes(90)
                "час" -> now.plusHours(1)
                "день", "сутки" -> now.plusDays(1)
                else -> now.plusHours(1)
            }
            return due.toInstant().toEpochMilli() to t.removeRange(m.range).trim()
        }

        val dayOffset = when {
            rx("послезавтра").containsMatchIn(lower) -> 2
            rx("завтра").containsMatchIn(lower) -> 1
            else -> 0
        }

        // Absolute date first, otherwise "25 декабря в 10:00" would be read as
        // "today at 10:00". Month stems are explicit, not substring guesses.
        val months = linkedMapOf(
            "январ" to 1, "феврал" to 2, "март" to 3, "апрел" to 4, "май" to 5,
            "мая" to 5, "мае" to 5, "июн" to 6, "июл" to 7, "август" to 8,
            "сентябр" to 9, "октябр" to 10, "ноябр" to 11, "декабр" to 12,
        )
        val monthPattern = "(январ\\w*|феврал\\w*|март\\w*|апрел\\w*|ма[йяе]\\w*|июн\\w*|июл\\w*|август\\w*|сентябр\\w*|октябр\\w*|ноябр\\w*|декабр\\w*)"
        val absolute = rx("(?:^|\\s)(\\d{1,2})\\s+$monthPattern(?:\\s+(?:в|к)\\s*(\\d{1,2})(?::(\\d{2}))?)?").find(lower)
        if (absolute != null) {
            val day = absolute.groupValues[1].toIntOrNull() ?: return null
            val monthWord = absolute.groupValues[2]
            val month = months.entries.firstOrNull { monthWord.startsWith(it.key) }?.value ?: return null
            val hour = absolute.groupValues[3].toIntOrNull() ?: 9
            val minute = absolute.groupValues[4].toIntOrNull() ?: 0
            if (day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
            var year = LocalDate.now(zone).year
            var date = try { LocalDate.of(year, month, day) } catch (_: Throwable) { return null }
            var due = ZonedDateTime.of(LocalDateTime.of(date, LocalTime.of(hour, minute)), zone)
            if (!due.isAfter(now)) {
                year += 1
                date = try { LocalDate.of(year, month, day) } catch (_: Throwable) { return null }
                due = ZonedDateTime.of(LocalDateTime.of(date, LocalTime.of(hour, minute)), zone)
            }
            return due.toInstant().toEpochMilli() to t.removeRange(absolute.range).trim()
        }

        val timeMatch = rx("(?:^|\\s)(?:в|к)\\s*(\\d{1,2})(?::(\\d{2}))?").find(lower)
            ?: rx("(\\d{1,2})[:.](\\d{2})").find(lower)
        if (timeMatch != null) {
            var hour = timeMatch.groupValues[1].toIntOrNull() ?: return null
            val minute = timeMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            if (hour !in 0..23 || minute !in 0..59) return null
            val tail = lower.substring(timeMatch.range.last + 1)
            if (rx("(вечера|вечером|ночи|ночью|дня|днем)").containsMatchIn(tail) && hour in 1..11) hour += 12
            var date = LocalDate.now(zone).plusDays(dayOffset.toLong())
            var due = ZonedDateTime.of(LocalDateTime.of(date, LocalTime.of(hour, minute)), zone)
            if (dayOffset == 0 && !due.isAfter(now)) due = due.plusDays(1)
            return due.toInstant().toEpochMilli() to t.removeRange(timeMatch.range).trim()
        }

        if (dayOffset > 0) {
            val date = LocalDate.now(zone).plusDays(dayOffset.toLong())
            val due = ZonedDateTime.of(LocalDateTime.of(date, LocalTime.of(9, 0)), zone)
            val cleaned = t.replace(rx("(послезавтра|завтра)"), " ").replace(rx("\\s+"), " ").trim()
            return due.toInstant().toEpochMilli() to cleaned
        }
        return null
    }

    private fun volumeCandidates(t: String): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        val target = when {
            rx("(компьютер|ноутбук|пк|windows)").containsMatchIn(t) -> "computer"
            rx("планшет").containsMatchIn(t) -> "tablet"
            rx("телефон").containsMatchIn(t) -> "phone"
            else -> "request"
        }
        rx("(?:установи|поставь|сделай|выстави)\\s+громкость\\s+(?:на\\s+)?(\\d{1,3})").find(t)?.let {
            out += RoutedIntent("volume.set", "volume", 0.95f,
                mapOf("action" to "set", "level" to it.groupValues[1], "target" to target), "volume_set")
        }
        rx("громкость\\s+(?:на\\s+)?(\\d{1,3})(?:\\s*%)?").find(t)?.let {
            if (out.isEmpty()) out += RoutedIntent("volume.set", "volume", 0.9f,
                mapOf("action" to "set", "level" to it.groupValues[1], "target" to target), "volume_set")
        }
        if (rx("(выключи|отключи)\\s+звук|без звука| mute").containsMatchIn(t)) {
            out += RoutedIntent("volume.mute", "volume", 0.94f, mapOf("action" to "mute", "target" to target), "volume_mute")
        }
        if (rx("(максимальн\\w*|на всю)\\s+громкость|громкость на максимум").containsMatchIn(t)) {
            out += RoutedIntent("volume.max", "volume", 0.94f, mapOf("action" to "max", "target" to target), "volume_max")
        }
        if (rx("(сделай|включи|прибавь|увеличь)?\\s*(погромче|громче)|прибавь громкость|увеличь громкость").containsMatchIn(t)) {
            out += RoutedIntent("volume.up", "volume", 0.92f, mapOf("action" to "up", "target" to target), "volume_up")
        }
        if (rx("(сделай|включи|убавь|уменьши)?\\s*(потише|тише)|убавь громкость|уменьши громкость").containsMatchIn(t)) {
            out += RoutedIntent("volume.down", "volume", 0.92f, mapOf("action" to "down", "target" to target), "volume_down")
        }
        if (rx("(какая|текущая|узнай|покажи)\\s+(сейчас\\s+)?громкость").containsMatchIn(t)) {
            out += RoutedIntent("volume.get", "volume", 0.9f, mapOf("action" to "get", "target" to target), "volume_get")
        }
        return out
    }

    private fun deviceCandidates(t: String, zone: ZoneId): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        fun system(intent: String, params: Map<String, String> = emptyMap()) {
            out += RoutedIntent(intent, "android-device", 0.96f, params, intent.replace('.', '_'))
        }

        if (rx("^(открой|покажи)\\s+(все\\s+)?будильники").containsMatchIn(t)) system("alarm.show")
        if (rx("^открой\\s+календарь").containsMatchIn(t)) system("calendar.open")
        if (rx("^(открой|покажи)\\s+контакты").containsMatchIn(t)) system("contacts.open")
        rx("^(?:найди|поищи)\\s+(?:контакт|в контактах)\\s+(.+)").find(t)?.let {
            system("contacts.find", mapOf("query" to it.groupValues[1].trim().take(100)))
        }
        if (rx("(сколько|какой|уровень|покажи|осталось).*заряд|^заряд батареи").containsMatchIn(t)) system("battery.get")
        if (rx("^открой\\s+настройки").containsMatchIn(t)) {
            val section = when {
                rx("wi[ -]?fi|вай[ -]?фай").containsMatchIn(t) -> "wifi"
                rx("bluetooth|блютуз").containsMatchIn(t) -> "bluetooth"
                t.contains("экран") -> "display"
                t.contains("звук") -> "sound"
                else -> "general"
            }
            system("settings.open", mapOf("section" to section))
        }

        val alarm = rx("(?:поставь|заведи|создай|установи|разбуди(?:\\s+меня)?)\\s+(?:будильник\\s+)?(?:в|на|к)?\\s*(\\d{1,2})(?:[:.](\\d{2}))?").find(t)
            ?: rx("будильник\\s+(?:в|на|к)?\\s*(\\d{1,2})(?:[:.](\\d{2}))?").find(t)
        if (alarm != null) {
            var hour = alarm.groupValues[1].toIntOrNull() ?: -1
            val minute = alarm.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            if (hour in 0..23 && minute in 0..59) {
                if (hour in 1..11 && rx("(вечера|вечером|ночи|ночью|дня|днем)").containsMatchIn(t)) hour += 12
                out += RoutedIntent(
                    "alarm.set", "android-device", 0.94f,
                    mapOf("hour" to hour.toString(), "minute" to minute.toString(), "label" to "Афина"),
                    "alarm_set",
                )
            }
        }

        val timerText = RussianNumberWords.replace(t)
        rx("(?<![\\p{L}\\p{N}])таймер\\s+(?:на\\s+)?(?:(\\d{1,4})\\s*)?(секунд[а-я]*|минут[а-я]*|час[а-я]*)(?![\\p{L}\\p{N}])")
            .find(timerText)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 1L
            val seconds = when {
                m.groupValues[2].startsWith("сек") -> n
                m.groupValues[2].startsWith("мин") -> n * 60
                else -> n * 3600
            }
            if (seconds in 1..86_400) {
                out += RoutedIntent("timer.set", "android-device", 0.94f,
                    mapOf("seconds" to seconds.toString()), "timer_set")
            }
        }

        if (rx("(включи|зажги|вруби)\\s+фонарик|фонарик\\s+(?:включи|вкл)").containsMatchIn(t)) {
            out += RoutedIntent("flashlight.set", "android-device", 0.94f,
                mapOf("on" to "true"), "flashlight_on")
        }
        if (rx("(выключи|погаси|отключи)\\s+фонарик|фонарик\\s+(?:выключи|выкл)").containsMatchIn(t)) {
            out += RoutedIntent("flashlight.set", "android-device", 0.94f,
                mapOf("on" to "false"), "flashlight_off")
        }

        if (rx("(какие|что|покажи|есть)\\s+(у меня\\s+)?(события|встречи|в календаре|запланировано)|что\\s+в\\s+календаре").containsMatchIn(t)) {
            val (from, to) = calendarPeriod(t, zone)
            out += RoutedIntent("calendar.list", "android-device", 0.9f,
                mapOf("fromEpochMs" to from.toString(), "toEpochMs" to to.toString()), "calendar_list")
        }

        Regex("(?:создай|добавь|запланируй|поставь)\\s+(?:мне\\s+)?(?:встречу|событие|в\\s+календарь)(?:\\s+с)?\\s+(.+)")
            .find(t)?.let { m ->
                val rest = m.groupValues[1].trim()
                val parsed = parseReminderTime(rest, zone)
                val start = parsed?.first ?: ZonedDateTime.now(zone).plusDays(1)
                    .withHour(10).withMinute(0).withSecond(0).withNano(0)
                    .toInstant().toEpochMilli()
                val title = (parsed?.second ?: rest)
                    .replace(rx("(завтра|сегодня|послезавтра)"), " ")
                    .replace(rx("\\s+"), " ")
                    .trim(' ', '.', ',', '!')
                    .ifBlank { "Встреча" }
                    .replaceFirstChar { it.titlecase() }
                    .take(120)
                out += RoutedIntent("calendar.create", "android-device", 0.88f,
                    mapOf(
                        "title" to title,
                        "startEpochMs" to start.toString(),
                        "endEpochMs" to (start + 3_600_000).toString(),
                    ),
                    "calendar_create",
                )
            }
        return out
    }

    private fun calendarPeriod(t: String, zone: ZoneId): Pair<Long, Long> {
        val today = LocalDate.now(zone)
        val start = when {
            rx("недел").containsMatchIn(t) -> today
            rx("завтра").containsMatchIn(t) -> today.plusDays(1)
            else -> today
        }
        val end = when {
            rx("недел").containsMatchIn(t) -> start.plusDays(7)
            rx("завтра").containsMatchIn(t) -> start.plusDays(1)
            else -> start.plusDays(1)
        }
        return start.atStartOfDay(zone).toInstant().toEpochMilli() to
            end.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private fun diagnosticsCandidates(t: String): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        if (rx("(диагностик|health|healthcheck|статус систем|состояние систем|метрики|показатели системы)").containsMatchIn(t)) {
            out += RoutedIntent("diagnostics.status", "diagnostics", 0.96f, reason = "diagnostics")
        }
        if (rx("(сколько|покажи)\\s+(оперативной\\s+)?памят(и|ь)|потребление ram|использование памяти").containsMatchIn(t)) {
            out += RoutedIntent("diagnostics.memory", "diagnostics", 0.94f, reason = "diagnostics_memory")
        }
        if (rx("(температура|нагрев|перегрев)").containsMatchIn(t) && !rx("на улице|погода").containsMatchIn(t)) {
            out += RoutedIntent("diagnostics.thermal", "diagnostics", 0.94f, reason = "diagnostics_thermal")
        }
        return out
    }

    private fun smalltalkCandidates(t: String): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        if (rx("^(привет|здравствуй|здравствуйте|добрый день|добрый вечер|доброе утро|хай|hello|hi)").containsMatchIn(t)) {
            out += RoutedIntent("smalltalk.greeting", "smalltalk", 0.95f, reason = "greeting")
        }
        if (rx("^(спасибо|благодарю|thanks|thank you)").containsMatchIn(t)) {
            out += RoutedIntent("smalltalk.thanks", "smalltalk", 0.95f, reason = "thanks")
        }
        if (rx("(кто ты|как тебя зовут|твое имя|что ты умеешь|твои возможности|помощь|help)").containsMatchIn(t)) {
            out += RoutedIntent("smalltalk.identity", "smalltalk", 0.9f, reason = "identity")
        }
        if (rx("(как дела|как ты|как настроение)").containsMatchIn(t) && t.length < 40) {
            out += RoutedIntent("smalltalk.wellbeing", "smalltalk", 0.88f, reason = "wellbeing")
        }
        return out
    }


    private fun memoryCandidates(t: String): List<RoutedIntent> {
        val out = mutableListOf<RoutedIntent>()
        Regex("^(?:запомни|запиши|сохрани)(?:\\s+в\\s+памят[ьи])?(?:,?\\s+что|\\s+это)?[:,]?\\s+(.+)")
            .find(t)?.let {
                out += RoutedIntent("memory.remember", "memory", 0.95f,
                    mapOf("action" to "remember", "content" to it.groupValues[1].trim()), "memory_remember")
            }
        Regex("^не\\s+забудь\\s+(?:,?\\s*что\\s+)?(.+)").find(t)?.let {
            out += RoutedIntent("memory.remember", "memory", 0.9f,
                mapOf("action" to "remember", "content" to it.groupValues[1].trim()), "memory_remember")
        }
        Regex("^(?:забудь|забудь,? что|удали что)\\s+(.+)").find(t)?.let {
            out += RoutedIntent("memory.forget", "memory", 0.93f,
                mapOf("action" to "forget", "content" to it.groupValues[1].trim()), "memory_forget")
        }
        if (Regex("(что ты обо мне знаешь|что ты помнишь обо мне|что ты знаешь обо мне)").containsMatchIn(t)) {
            out += RoutedIntent("memory.profile", "memory", 0.94f, mapOf("action" to "profile"), "memory_profile")
        }
        if (Regex("(что ты знаешь о проекте|что по проекту|какие у меня проекты|мой проект)").containsMatchIn(t)) {
            out += RoutedIntent("memory.project", "memory", 0.9f, mapOf("action" to "project"), "memory_project")
        }
        if (Regex("(откуда ты это знаешь|откуда ты знаешь|откуда это|откуда у тебя эта информация|почему ты так думаешь)").containsMatchIn(t)) {
            out += RoutedIntent("memory.why", "memory", 0.92f, mapOf("action" to "why"), "memory_why")
        }
        if (Regex("(не запоминай этот разговор|не запоминай это|не сохраняй этот разговор)").containsMatchIn(t)) {
            out += RoutedIntent("memory.optout", "memory", 0.95f, mapOf("action" to "optout"), "memory_optout")
        }
        if (Regex("(исправь это воспоминание|исправь информацию|это неверно)").containsMatchIn(t)) {
            out += RoutedIntent("memory.correct", "memory", 0.9f, mapOf("action" to "correct"), "memory_correct")
        }
        return out
    }

    private fun explicitToolRequest(t: String): Boolean =
        rx("(инструмент|tool|device_status|get_time|get_date|calculator|калькулятор|посчитай|вычисли|memory_search|memory_write|skill_discovery|shopping_list|task_schedule|device_control)").containsMatchIn(t)

    private fun personalStatement(t: String): Boolean =
        rx("(меня зовут|я работаю|я живу|я переехал|я переехала|день рождения|я предпочитаю|я не люблю|я люблю|у меня есть|я родился|я родилась|мо[йя] (город|адрес|профессия|работ))").containsMatchIn(t)

    private fun researchRequest(t: String): Boolean =
        rx("(найди|поищи|поиск|проверь|посмотри|узнай).*(интернет|в сети|web|источник|свеж)|сравни.*(источник|данн)|дай ссылк|откуда ты (это )?знаешь").containsMatchIn(t)

    private fun isQuestionLike(t: String): Boolean =
        t.contains("?") || rx("^(что|кто|где|когда|почему|зачем|как|какой|какая|какие|сколько|чем|расскажи|объясни|переведи|напиши|посоветуй|можешь|можно|есть ли|what|who|why|how)").containsMatchIn(t) ||
            rx("(расскажи|объясни|переведи)").containsMatchIn(t)
}

object TimeFormatting {
    private val ru = Locale("ru", "RU")
    fun time(z: ZonedDateTime): String = z.format(DateTimeFormatter.ofPattern("HH:mm", ru))
    fun date(z: ZonedDateTime): String {
        val months = listOf(
            "января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря",
        )
        return "${z.dayOfMonth} ${months[z.monthValue - 1]} ${z.year} года"
    }
    fun weekday(z: ZonedDateTime): String = when (z.dayOfWeek) {
        DayOfWeek.MONDAY -> "понедельник"; DayOfWeek.TUESDAY -> "вторник"
        DayOfWeek.WEDNESDAY -> "среда"; DayOfWeek.THURSDAY -> "четверг"
        DayOfWeek.FRIDAY -> "пятница"; DayOfWeek.SATURDAY -> "суббота"
        DayOfWeek.SUNDAY -> "воскресенье"
    }
}


/** Android's ICU regex does not support (?U); Cyrillic classes are explicit. */
private val rxCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()
private fun rx(pattern: String): Regex = rxCache.computeIfAbsent(pattern) {
    Regex(it.replace("\\w", "[а-яёa-z0-9_]"))
}
