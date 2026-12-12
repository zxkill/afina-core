package dev.afina.core.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopPhraseTest {
    @Test fun bareStopWordsMatch() {
        for (text in listOf(
            "стоп", "Стоп!", "стоп-стоп", "остановись", "Остановите",
            "хватит", "замолчи", "тихо", "прекрати", "отмена",
        )) {
            assertTrue(text, StopPhrase.matches(text))
        }
    }

    @Test fun wakePrefixAndFillersMatch() {
        for (text in listOf(
            "Афина, стоп", "Эй Афина, остановись", "стоп, пожалуйста",
            "Афина хватит", "стоп афина",
        )) {
            assertTrue(text, StopPhrase.matches(text))
        }
    }

    @Test fun normalSpeechIsNotAStopCommand() {
        for (text in listOf(
            "сейчас узнаю погоду на завтра",
            "Афина включи музыку",
            "Афина, останови таймер",
            "не стоп",
            "стоп это не то",
            "",
            "   ",
        )) {
            assertFalse(text, StopPhrase.matches(text))
        }
    }

    @Test fun longEchoCannotUseOneStopWord() {
        assertFalse(StopPhrase.matches("стоп это слово встречается в ответе Афины"))
        assertFalse(StopPhrase.matches("чтобы остановить скажи стоп"))
    }
}
