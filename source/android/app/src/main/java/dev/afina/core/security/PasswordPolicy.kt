package dev.afina.core.security

/** Password/PIN policy for owner and user accounts. */
object PasswordPolicy {
    const val MIN_LENGTH = 8
    const val MAX_LENGTH = 128

    fun validate(password: String): String? {
        if (password.length < MIN_LENGTH) return "Пароль должен содержать минимум $MIN_LENGTH символов."
        if (password.length > MAX_LENGTH) return "Пароль слишком длинный."
        if (!password.any { it.isLetter() } || !password.any { it.isDigit() }) {
            return "Пароль должен содержать хотя бы одну букву и одну цифру."
        }
        if (password.all { it.isDigit() }) return "Пароль не должен состоять только из цифр."
        return null
    }
}
