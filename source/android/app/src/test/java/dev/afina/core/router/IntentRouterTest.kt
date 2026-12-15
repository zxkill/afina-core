package dev.afina.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class IntentRouterTest {
    @Test
    fun routesBuiltInAndroidCommandsWithoutCompanion() {
        val router = IntentRouter()
        val timer = router.route("таймер на минуту")
        assertEquals("android-device", timer.skillId)
        assertEquals("timer.set", timer.intent)
        assertEquals("60", timer.params["seconds"])
        assertEquals("contacts.find", router.route("найди контакт Алексей").intent)
        assertEquals("settings.open", router.route("открой настройки Wi-Fi").intent)
        assertEquals("battery.get", router.route("сколько осталось заряда").intent)
    }
    private val router = IntentRouter()

    @Test fun timeAndDate() {
        assertEquals("time.now", router.route("который час").intent)
        assertEquals("time.now", router.route("который сейчас час").intent)
        assertEquals("time.city", router.route("сколько времени в Лондоне").intent)
        assertEquals("Europe/London", router.route("сколько времени в Лондоне").params["zone"])
        assertEquals("date.today", router.route("какое сегодня число").intent)
        assertEquals("date.weekday", router.route("какой сегодня день").intent)
    }

    @Test fun capabilitiesAndIdentityAreDifferentSmallTalkIntents() {
        assertEquals("smalltalk.help", router.route("что ты умеешь").intent)
        assertEquals("smalltalk.help", router.route("твои возможности").intent)
        assertEquals("smalltalk.identity", router.route("кто ты").intent)
        assertEquals("smalltalk.identity", router.route("как тебя зовут").intent)
    }

    @Test fun memoryPhrasesComeFromTheModuleNotTheCoreRouter() {
        val routed = router.route("запомни, что я люблю чай")
        assertTrue(routed.skillId != "memory")
        assertTrue(routed.intent != "memory.remember")
    }

    @Test fun manifestTriggersRouteToModule() {
        val triggerRouter = IntentRouter()
        triggerRouter.updateTriggers(listOf(
            ModuleTrigger("weather", "weather.now", listOf("погода", "прогноз")),
        ))
        val weather = triggerRouter.route("Какая сегодня погода?")
        assertEquals("weather.now", weather.intent)
        assertEquals("weather", weather.skillId)
    }

    @Test fun manifestTriggersPreferTheMostSpecificPhrase() {
        val triggerRouter = IntentRouter()
        triggerRouter.updateTriggers(listOf(
            ModuleTrigger("dev.afina.email", "email.summary", listOf("письма")),
            ModuleTrigger("dev.afina.email", "email.list", listOf("последние письма")),
        ))
        val mail = triggerRouter.route("покажи последние письма")
        assertEquals("email.list", mail.intent)
        assertEquals("dev.afina.email", mail.skillId)
    }

    @Test fun deviceCommandsRouteToAndroidModule() {
        val alarm = router.route("поставь будильник на 7:30")
        assertEquals("alarm.set", alarm.intent)
        assertEquals("android-device", alarm.skillId)
        assertEquals("7", alarm.params["hour"])
        assertEquals("30", alarm.params["minute"])

        val evening = router.route("поставь будильник на 7 вечера")
        assertEquals("19", evening.params["hour"])

        val timer = router.route("поставь таймер на 10 минут")
        assertEquals("timer.set", timer.intent)
        assertEquals("600", timer.params["seconds"])

        val light = router.route("включи фонарик")
        assertEquals("flashlight.set", light.intent)
        assertEquals("true", light.params["on"])

        val off = router.route("выключи фонарик")
        assertEquals("false", off.params["on"])

        val list = router.route("какие события сегодня")
        assertEquals("calendar.list", list.intent)
        assertEquals("android-device", list.skillId)
        assertEquals("calendar.list", router.route("у меня сегодня есть какие-то встречи").intent)
        assertEquals("calendar.list", router.route("какие у меня встречи завтра").intent)
        assertEquals("calendar.list", router.route("планы на сегодня").intent)
        assertEquals("calendar.list", router.route("что у меня на завтра").intent)

        val create = router.route("создай встречу с врачом завтра в 15:00")
        assertEquals("calendar.create", create.intent)
        assertTrue(create.params["title"]!!.contains("врач", ignoreCase = true))
        assertNotNull(create.params["startEpochMs"])
        assertNotNull(create.params["endEpochMs"])
    }

    @Test fun calculatorAndBlocked() {
        assertEquals("calc.eval", router.route("посчитай 18 процентов от 500").intent)
        assertEquals("calc.eval", router.route("корень из 81").intent)
        val blocked = router.route("выполни команду ls")
        assertEquals("blocked", blocked.intent)
        assertTrue(blocked.blocked)
        assertEquals("blocked", router.route("удали все данные").intent)
    }

    @Test fun ambiguityDoesNotBecomeAction() {
        val r = router.route("громче тише")
        assertEquals("clarify", r.intent)
        assertEquals("clarify", router.route("сделай").intent)
    }

    @Test fun explicitToolAndPersonalStatementsReachCloud() {
        assertEquals("llm.dialog", router.route("вызови инструмент device_status и калькулятор").intent)
        assertEquals("llm.dialog", router.route("меня зовут Алекс, я работаю инженером").intent)
        assertEquals("llm.dialog", router.route("я переехал в Москву").intent)
        assertEquals("llm.dialog", router.route("Найди в интернете свежую информацию о Qwen").intent)
    }

    @Test fun heldOutRoutingAccuracy() {
        val candidates = listOf(
            File("src/main/assets/routing_dataset.jsonl"),
            File("app/src/main/assets/routing_dataset.jsonl"),
            File("../../datasets/routing_dataset.jsonl"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("routing dataset not found", file)
        val result = RoutingEvaluator.evaluate(router, file!!.readLines(), "test")
        val dev = RoutingEvaluator.evaluate(router, file.readLines(), "dev")
        println("ROUTING dev: total=${dev.total} intent=${dev.intentCorrect} params=${dev.paramCorrect}")
        dev.details.forEach { println("DEVMISS ${it["expected"]} != ${it["actual"]} :: ${it["text"]}") }
        val intentAccuracy = if (result.total == 0) 0.0 else result.intentCorrect.toDouble() / result.total
        val paramAccuracy = if (result.total == 0) 0.0 else result.paramCorrect.toDouble() / result.total
        println("ROUTING test: total=${result.total} intent=${result.intentCorrect} " +
            "params=${result.paramCorrect} falseActions=${result.falseActionRate} " +
            "refusal=${result.correctRefusalRate} cloud=${result.cloudRate}")
        result.details.take(12).forEach { println("MISS ${it["expected"]} != ${it["actual"]} :: ${it["text"]} :: ${it["actualParams"]} vs ${it["expectedParams"]}") }
        assertTrue(result.total >= 90)
        assertTrue("intent accuracy $intentAccuracy < 0.95", intentAccuracy >= 0.95)
        assertTrue("param accuracy $paramAccuracy < 0.92", paramAccuracy >= 0.92)
        assertEquals(0.0, result.falseActionRate, 1e-9)
    }
}
