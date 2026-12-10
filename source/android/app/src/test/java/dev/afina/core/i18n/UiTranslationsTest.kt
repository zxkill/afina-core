package dev.afina.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Test

class UiTranslationsTest {
    @Test
    fun englishCoversNavigationAndMainScreens() {
        AppLanguage.init("en")
        assertEquals("Features", AppLanguage.translate("Возможности"))
        assertEquals("Overview", AppLanguage.translate("Обзор"))
        assertEquals("Devices", AppLanguage.translate("Устройства"))
        assertEquals("Journal", AppLanguage.translate("Журнал"))
        assertEquals("Command test", AppLanguage.translate("Проверка команды"))
        assertEquals("Language models", AppLanguage.translate("Языковые модели"))
        assertEquals("Module catalog", AppLanguage.translate("Каталог модулей"))
        assertEquals("Interface language", AppLanguage.translate("Язык интерфейса"))
        assertEquals("Running with warnings", AppLanguage.translate("Работает с замечаниями"))
        assertEquals("READY", AppLanguage.translate("ГОТОВ"))
        assertEquals("Afina", AppLanguage.translate("Афина"))
    }

    @Test
    fun russianRemainsUnchanged() {
        AppLanguage.init("ru")
        assertEquals("Возможности", AppLanguage.translate("Возможности"))
        assertEquals("ГОТОВ", AppLanguage.translate("ГОТОВ"))
    }

    @Test
    fun unknownUserTextIsNotRewritten() {
        AppLanguage.init("en")
        assertEquals("Привет, Иван!", AppLanguage.translate("Привет, Иван!"))
        assertEquals("hello", AppLanguage.translate("hello"))
    }
}
