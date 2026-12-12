package dev.afina.core.llm

/**
 * Ready-to-use connection templates. A template is never an active connection
 * until the administrator supplies a key and explicitly saves/selects it.
 */
object ProviderTemplates {
    private fun p(
        id: String, name: String, vendor: String, baseUrl: String, model: String,
        maxOutput: Int = 1200, tools: Boolean = true, streaming: Boolean = true,
        structured: Boolean = false, usageUrl: String = "", note: String = "",
        requiresApiKey: Boolean = true,
    ) = mapOf(
        "id" to id, "name" to name, "vendor" to vendor, "type" to "openai",
        "baseUrl" to baseUrl, "model" to model, "maxOutputTokens" to maxOutput,
        "supportsTools" to tools, "supportsStreaming" to streaming,
        "supportsStructuredOutput" to structured, "usageUrl" to usageUrl,
        "requiresApiKey" to requiresApiKey, "note" to note,
    )

    fun all(): List<Map<String, Any>> = listOf(
        p("kilo-free", "Kilo Auto Free", "kilo", "https://api.kilo.ai/api/gateway", "kilo-auto/free",
            2048, true, true, false, "",
            "Бесплатный маршрутизатор Kilo без ключа и регистрации; автоматически выбирает доступную free-модель. Встроен по умолчанию.",
            requiresApiKey = false),
        p("pollinations-free", "Pollinations Free", "pollinations", "https://text.pollinations.ai/openai/v1", "openai-fast",
            2048, true, true, false, "",
            "Бесплатный OpenAI-compatible шлюз без ключа. Используется как fallback, если Kilo недоступен из сети.",
            requiresApiKey = false),
        p("groq", "Groq", "groq", "https://api.groq.com/openai/v1", "openai/gpt-oss-20b",
            1024, true, true, false, "",
            "Быстрые ответы и вызов инструментов. Нужен бесплатный API-ключ Groq; лимиты зависят от аккаунта."),
        p("openrouter-free", "OpenRouter Free", "openrouter", "https://openrouter.ai/api/v1", "openrouter/free",
            1200, true, true, false, "",
            "Бесплатный роутер OpenRouter сам выбирает доступную free-модель. Нужен API-ключ; качество может меняться."),
        p("opencode-go", "OpenCode Go / DeepSeek", "opencode_go",
            "https://opencode.ai/inference/go/openai/v1", "deepseek-v4.1-flash",
            4000, true, true, false, "https://opencode.ai/inference/go/v1/usage",
            "OpenCode documentation describes Go for coding-agent traffic; universal assistant use must be confirmed by the owner/terms."),
        p("opencode", "OpenCode Zen", "opencode",
            "https://opencode.ai/zen/v1", "deepseek-v4.1-flash",
            2048, true, true, false, "",
            "Платный OpenAI-совместимый шлюз OpenCode Zen, оплата по токенам. Один ключ работает для Zen и Go; добавьте его и выберите профиль основным."),
        p("deepseek", "DeepSeek API", "deepseek", "https://api.deepseek.com/v1", "deepseek-chat"),
        p("openai", "OpenAI", "openai", "https://api.openai.com/v1", "gpt-4o-mini"),
        p("openrouter", "OpenRouter", "openrouter", "https://openrouter.ai/api/v1", "openrouter/auto"),
        p("anthropic-openai", "Anthropic (OpenAI-compatible gateway)", "anthropic",
            "https://api.anthropic.com/v1", "claude-sonnet-4", note = "Native Anthropic Messages protocol is not implemented; use an OpenAI-compatible gateway URL."),
        p("gemini", "Google Gemini (OpenAI compatibility)", "gemini",
            "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"),
        p("custom", "Custom OpenAI-compatible server", "custom", "https://example.com/v1", "model-id"),
    )
}
