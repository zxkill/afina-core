package dev.afina.core.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopPhraseTest {
    @Test fun bareStopWordsMatch() {
        for (text in listOf(
            "стоп", "Стоп!", "стоп-стоп", "остановись", "Остановите",
            "хватит", "замолчи", "тихо", "прекрати", "отмена", "stop",
        )) {
            assertTrue(text, StopPhrase.matches(text))
        }
    }

    @Test fun wakePrefixAndFillersMatch() {
        for (text in listOf(
            "Афина, стоп", "Эй Афина, остановись", "стоп, пожалуйста",
            "Афина хватит", "стоп афина", "и стоп", "ну стоп",
        )) {
            assertTrue(text, StopPhrase.matches(text))
        }
    }

    @Test fun normalSpeechIsNotAStopCommand() {
        for (text in listOf(
            "сейчас узнаю погоду на завтра",
            "Афина включи музыку",
            "Афина, останови таймер",
            "пожалуйста останови таймер",
            "не стоп",
            "стоп это не то",
            "",
            "   ",
        )) {
            assertFalse(text, StopPhrase.matches(text))
        }
    }

    @Test fun answerEchoIsRejected() {
        val answer = "Сейчас узнаю погоду на завтра"
        assertTrue(StopPhrase.isEcho("погоду", answer))
        assertTrue(StopPhrase.isEcho("сейчас узнаю погоду", answer))
        assertFalse(StopPhrase.matches("стоп", "Чтобы остановиться, скажите стоп"))
        assertFalse(StopPhrase.matches("погоду", answer))
        assertTrue(StopPhrase.matches("погоду стоп", answer))
    }

    @Test fun mixedEchoStillAllowsAUserStop() {
        val answer = "Сейчас узнаю погоду на завтра"
        assertTrue(StopPhrase.matches("и стоп", answer))
        assertTrue(StopPhrase.matches("погоду стоп", answer))
        assertTrue(StopPhrase.matches("узнаю погоду стоп на завтра", answer))
        assertTrue(StopPhrase.matches("погоду на завтра стоп", answer))
        assertFalse(StopPhrase.matches("погоду на завтра", answer))
        assertFalse(StopPhrase.matches("узнаю стоп таймер", answer))
    }

    @Test fun stopInTheMiddleIsNotACommand() {
        assertFalse(StopPhrase.matches("пожалуйста останови таймер"))
        assertFalse(StopPhrase.matches("Афина, останови таймер"))
        assertFalse(StopPhrase.matches("сейчас стоп потом"))
        assertTrue(StopPhrase.matches("Афина, пожалуйста остановись"))
    }

    @Test fun longEchoCannotUseOneStopWord() {
        assertFalse(StopPhrase.matches("чтобы остановить скажи стоп"))
        assertFalse(StopPhrase.matches("стоп это слово встречается в ответе Афины"))
    }
}
