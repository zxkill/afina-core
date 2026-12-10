package dev.afina.core.wake

/**
 * Which spoken commands need a PIN on the screen before execution.
 *
 * Time, weather, calculator and small talk stay hands-free. Personal data,
 * reminders, devices and destructive/admin actions are gated. The list is
 * deliberately broad: a false positive costs one PIN dialog, a false negative
 * could expose personal data.
 */
object WakePolicy {
    private val sensitiveStems = listOf(
        "письм", "почт", "gmail", "email", "емейл",
        "календар", "встреч", "событи",
        "памят", "заметк", "запомн", "вспомн", "истори",
        "напомн", "список дел",
        "удал", "пароль", "ключ", "пользовател", "устройств", "настрой",
        "деньг", "платеж", "перевод", "позвони", "sms", "контакт",
        "свет", "ламп", "розетк", "двер", "замок",
    )

    fun isSensitive(command: String): Boolean {
        val text = command.lowercase().replace('ё', 'е')
        return sensitiveStems.any { text.contains(it) }
    }
}
