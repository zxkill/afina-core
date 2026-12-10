package dev.afina.core.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** Languages supported by the panel and the dashboard. */
enum class UiLanguage(val code: String, val locale: Locale) {
    RU("ru", Locale("ru", "RU")),
    EN("en", Locale.ENGLISH);

    companion object {
        fun from(code: String?): UiLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: systemDefault()

        /** New installs follow the phone language; the fallback is Russian. */
        fun systemDefault(): UiLanguage =
            if (Locale.getDefault().language.equals("en", ignoreCase = true)) EN else RU
    }
}

/**
 * Process-wide UI language. Compose reads [current] through [LocalUiLanguage];
 * non-Compose call sites (notifications, update messages) use [translate].
 */
object AppLanguage {
    private val state = MutableStateFlow(UiLanguage.RU)
    val current: StateFlow<UiLanguage> = state
    val value: UiLanguage get() = state.value

    fun init(code: String?) {
        state.value = UiLanguage.from(code)
    }

    fun set(language: UiLanguage) {
        state.value = language
    }

    fun translate(text: String): String =
        if (state.value == UiLanguage.EN) UiTranslations.translate(text) else text

    /** Explicit two-language choice for strings assembled in code. */
    fun t(ru: String, en: String): String =
        if (state.value == UiLanguage.EN) en else ru

    fun locale(): Locale = state.value.locale
}

val LocalUiLanguage = staticCompositionLocalOf { UiLanguage.RU }

@Composable
fun LocalizedContent(content: @Composable () -> Unit) {
    val language by AppLanguage.current.collectAsState()
    CompositionLocalProvider(LocalUiLanguage provides language) {
        content()
    }
}
