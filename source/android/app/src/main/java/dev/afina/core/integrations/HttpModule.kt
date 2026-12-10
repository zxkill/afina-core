package dev.afina.core.integrations

import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder

/**
 * Third-party HTTP module. There is no native code: every tool is a declared
 * HTTP request to an explicitly allowed host. Settings and secrets are per-user.
 */
class HttpModule(private val manifestDefinition: ModuleManifest) : BuiltinModule {

    override val manifest: ModuleManifest get() = manifestDefinition

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val base = (context.settings?.stringArg("baseUrl")
            ?: manifest.endpoints?.baseUrl)
            ?.trim()
            ?.trimEnd('/')
            .orEmpty()
        if (base.isBlank()) return ToolCallResult.failure("not_configured", "Укажите baseUrl модуля в настройках.")
        val baseUrl = try { URL(base) } catch (_: Throwable) {
            return ToolCallResult.failure("not_configured", "Некорректный baseUrl модуля.")
        }
        val allowed = manifest.endpoints?.allowedHosts.orEmpty()
        if (allowed.isNotEmpty() && baseUrl.host !in allowed) {
            return ToolCallResult.failure("permission_denied", "Хост ${baseUrl.host} не разрешён манифестом.")
        }
        if (baseUrl.protocol != "https" && allowed.isEmpty()) {
            return ToolCallResult.failure("permission_denied", "HTTP-модуль требует https или явный allowedHosts.")
        }

        val http = tool.http
        val method = (http?.stringArg("method") ?: "POST").uppercase()
        val path = http?.stringArg("path") ?: "/tools/${tool.name}"
        val url = URL(if (path.startsWith("http")) path else base + if (path.startsWith("/")) path else "/$path")
        if (allowed.isNotEmpty() && url.host !in allowed) {
            return ToolCallResult.failure("permission_denied", "Хост ${url.host} не разрешён манифестом.")
        }

        val apiKey = context.settings?.stringArg("apiKey")
            ?: context.secrets?.stringArg("apiKey")
            ?: context.secrets?.stringArg("token")
        val conn = try {
            url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        } catch (e: Throwable) {
            return ToolCallResult.failure("module_error", "Не удалось открыть ${url.host}.")
        }
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = (tool.timeoutMs ?: 10_000).toInt().coerceIn(1_000, 30_000)
        conn.setRequestProperty("Accept", "application/json")
        if (!apiKey.isNullOrBlank()) conn.setRequestProperty("X-API-Key", apiKey)
        val hasBody = method in setOf("POST", "PUT", "PATCH")
        if (hasBody) {
            val body = context.args.toString()
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        if (!hasBody && context.args.isNotEmpty()) {
            val query = context.args.entries.joinToString("&") {
                "${enc(it.key)}=${enc(it.value.jsonPrimitive.contentOrNull ?: it.value.toString())}"
            }
            val withQuery = URL(url.toString() + (if (url.query == null) "?" else "&") + query)
            conn.disconnect()
            val next = withQuery.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            next.requestMethod = method
            next.connectTimeout = 5_000
            next.readTimeout = conn.readTimeout
            next.setRequestProperty("Accept", "application/json")
            if (!apiKey.isNullOrBlank()) next.setRequestProperty("X-API-Key", apiKey)
            return respond(next, tool)
        }
        return respond(conn, tool)
    }

    private fun respond(conn: HttpURLConnection, tool: ToolManifest): ToolCallResult {
        val code = try { conn.responseCode } catch (e: Throwable) {
            return ToolCallResult.failure("network", "Модуль недоступен: ${e.message ?: "сеть"}")
        }
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val message = runCatching {
                (ModuleManifests.json.parseToJsonElement(text) as? JsonObject)
                    ?.get("error")?.jsonPrimitive?.contentOrNull
            }.getOrNull() ?: text.take(200)
            return ToolCallResult.failure("http_$code", message.ifBlank { "HTTP $code" })
        }
        val json = runCatching { ModuleManifests.json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val resultText = json?.stringArg("text")
            ?: json?.stringArg("message")
            ?: text.take(2000).ifBlank { "Готово." }
        return ToolCallResult(true, resultText, json)
    }

    override suspend fun health(): ToolCallResult {
        val base = manifest.endpoints?.baseUrl?.trimEnd('/')
            ?: return ToolCallResult(true, "Настраивается пользователем")
        val path = manifest.health?.path ?: "/health"
        return try {
            val conn = URL(base + if (path.startsWith("/")) path else "/$path")
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 4_000
            conn.readTimeout = (manifest.health?.timeoutMs ?: 3000).toInt()
            val ok = conn.responseCode in 200..299
            ToolCallResult(ok, if (ok) "HTTP ${conn.responseCode}" else "HTTP ${conn.responseCode}")
        } catch (e: Throwable) {
            ToolCallResult(false, "Недоступен: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun JsonObject.stringArg(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
