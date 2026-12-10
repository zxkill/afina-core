package dev.afina.core.web

import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class SearchQuery(
    val query: String,
    val language: String = "ru",
    val region: String = "",
    val maxResults: Int = 5,
    val dateRange: String? = null,
    val allowedDomains: List<String> = emptyList(),
    val excludedDomains: List<String> = emptyList(),
)

/**
 * Server-side search and page retrieval. Search keys remain encrypted in the
 * app-private settings store and are never returned to clients. Pages are
 * untrusted data; callers must keep them out of system instructions.
 */
class WebService(
    private val store: CoreStore,
    private val metrics: MetricsRegistry,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val http = PinnedHttpClient()
    @Volatile private var config: WebConfig = load()
    @Volatile private var lastSearchAt: Long = 0
    @Volatile private var lastSearchOk: Boolean = false
    @Volatile private var lastSearchMs: Long = 0
    @Volatile private var lastSearchProvider: String = ""
    @Volatile private var lastSearchError: String = ""

    private fun load(): WebConfig = try {
        store.loadWebConfig()?.let { json.decodeFromString<WebConfig>(it) } ?: WebConfig()
    } catch (_: Throwable) { WebConfig() }

    fun currentConfig(): WebConfig = config

    fun reload() { config = load() }

    /**
     * One-time migration away from the PC-only SearXNG profile. The keyless
     * DuckDuckGo HTML endpoint is the zero-cost default; a local SearXNG stays
     * as an explicit fallback when it is reachable.
     */
    fun ensureStandaloneDefault() {
        if (store.getSetting("web_standalone_seeded") == "1") return
        val existing = config.profiles.firstOrNull { it.type == "duckduckgo" }
        val ddg = existing ?: SearchProviderConfig(
            id = "duckduckgo", name = "DuckDuckGo (no key)", type = "duckduckgo",
            baseUrl = "https://lite.duckduckgo.com/lite", maxResults = 5, timeoutMs = 15_000,
        )
        val local = config.fallbackProviderId
            ?: config.profiles.firstOrNull { it.type == "searxng" }?.id
        val profiles = if (existing == null) config.profiles + ddg else config.profiles
        // Do not overwrite an owner-chosen Brave/Tavily provider. Only replace a
        // missing or PC-local SearXNG default with the standalone option.
        val current = config.defaultProviderId?.let { id -> config.profiles.firstOrNull { it.id == id } }
        val newDefault = if (current != null && current.type != "searxng") current.id else ddg.id
        updateConfig(config.copy(profiles = profiles, defaultProviderId = newDefault, fallbackProviderId = local))
        store.setSetting("web_standalone_seeded", "1")
        metrics.inc("web.standalone_seeded")
    }

    fun runtimeStatus(): Map<String, Any?> = linkedMapOf(
        "lastSearchAt" to lastSearchAt,
        "lastSearchOk" to lastSearchOk,
        "lastSearchMs" to lastSearchMs,
        "lastSearchProvider" to lastSearchProvider,
        "lastSearchError" to lastSearchError,
    )

    fun publicConfig(): JsonObject = buildJsonObject {
        put("enabled", config.enabled)
        put("defaultProviderId", config.defaultProviderId)
        put("fallbackProviderId", config.fallbackProviderId)
        put("maxResults", config.maxResults)
        put("maxFetchBytes", config.maxFetchBytes)
        put("profiles", buildJsonArray {
            for (p in config.profiles) add(buildJsonObject {
                put("id", p.id); put("name", p.name); put("type", p.type); put("baseUrl", p.baseUrl)
                put("apiKeyConfigured", p.apiKey.isNotBlank()); put("enabled", p.enabled)
                put("maxResults", p.maxResults); put("timeoutMs", p.timeoutMs)
                put("headerNames", buildJsonArray { p.headers.keys.forEach { add(JsonPrimitive(it)) } })
            })
        })
    }

    fun updateConfig(next: WebConfig) {
        require(next.profiles.map { it.id }.toSet().size == next.profiles.size) { "duplicate search profile id" }
        require(next.profiles.all { it.type in setOf("brave", "tavily", "searxng", "duckduckgo", "mock") }) { "unsupported search provider" }
        require(next.maxResults in 1..20) { "maxResults out of range" }
        require(next.maxFetchBytes in 64_000..8_000_000) { "maxFetchBytes out of range" }
        config = next.copy(
            maxResults = next.maxResults.coerceIn(1, 20),
            maxFetchBytes = next.maxFetchBytes.coerceIn(64_000, 8_000_000),
        )
        store.saveWebConfig(json.encodeToString(config))
        metrics.inc("web.config_updates")
    }

    fun addProfile(profile: SearchProviderConfig): SearchProviderConfig {
        require(config.profiles.none { it.id == profile.id }) { "search profile id already exists" }
        val saved = validate(profile)
        updateConfig(config.copy(profiles = config.profiles + saved))
        return saved
    }

    fun updateProfile(id: String, incoming: SearchProviderConfig): SearchProviderConfig {
        val old = config.profiles.firstOrNull { it.id == id } ?: error("search profile not found")
        val key = if (incoming.apiKey.isNotBlank()) incoming.apiKey
        else if (incoming.baseUrl.trimEnd('/') == old.baseUrl.trimEnd('/')) old.apiKey else ""
        val saved = validate(incoming.copy(id = id, apiKey = key))
        updateConfig(config.copy(profiles = config.profiles.map { if (it.id == id) saved else it }))
        return saved
    }

    fun deleteProfile(id: String) {
        val rest = config.profiles.filterNot { it.id == id }
        val def = config.defaultProviderId?.takeIf { it != id && rest.any { p -> p.id == it } }
        val fb = config.fallbackProviderId?.takeIf { it != id && rest.any { p -> p.id == it } }
        updateConfig(config.copy(profiles = rest, defaultProviderId = def, fallbackProviderId = fb))
    }

    fun selectDefault(id: String?) {
        if (id != null) require(config.profiles.any { it.id == id }) { "search profile not found" }
        updateConfig(config.copy(defaultProviderId = id))
    }

    fun selectFallback(id: String?) {
        if (id != null) require(config.profiles.any { it.id == id }) { "search profile not found" }
        updateConfig(config.copy(fallbackProviderId = id))
    }

    suspend fun search(query: SearchQuery): SearchResult = withContext(Dispatchers.IO) {
        if (!config.enabled) throw WebUnavailable("web_search_disabled")
        val primary = pick(config.defaultProviderId)
        if (primary == null) throw WebUnavailable("web_search_not_configured")
        val t0 = System.nanoTime()
        try {
            val result = try {
                runProvider(primary, query)
            } catch (e: Throwable) {
                metrics.inc("web.search_failures")
                val fb = pick(config.fallbackProviderId)
                if (fb != null && fb.id != primary.id) runProvider(fb, query) else throw e
            }
            metrics.inc("web.searches")
            lastSearchAt = System.currentTimeMillis()
            lastSearchMs = (System.nanoTime() - t0) / 1_000_000
            lastSearchOk = true
            lastSearchProvider = result.providerId
            lastSearchError = ""
            result.copy(hits = filterDomains(result.hits, query).take(query.maxResults.coerceIn(1, 20)))
        } catch (e: Throwable) {
            lastSearchAt = System.currentTimeMillis()
            lastSearchMs = (System.nanoTime() - t0) / 1_000_000
            lastSearchOk = false
            lastSearchProvider = primary.id
            lastSearchError = (e.message ?: e.javaClass.simpleName).take(200)
            throw e
        }
    }

    suspend fun fetch(rawUrl: String): FetchedPage = withContext(Dispatchers.IO) {
        val response = http.get(rawUrl, config.maxFetchBytes)
        val type = (response.headers["content-type"] ?: "").lowercase()
        if (!(type.contains("text/html") || type.contains("application/xhtml") || type.contains("text/plain"))) {
            throw WebFetchException("unsupported_content_type")
        }
        val body = response.body.toString(StandardCharsets.UTF_8)
        val title = if (type.contains("html")) extractTitle(body) else ""
        val text = if (type.contains("html")) htmlToText(body) else body.trim()
        if (text.isBlank()) throw WebFetchException("empty_page")
        metrics.inc("web.fetches")
        FetchedPage(
            url = rawUrl, finalUrl = response.finalUrl, title = title.take(300),
            text = text.take(20_000), publishedAt = extractPublished(body).take(40),
            contentType = type, bytes = response.body.size,
        )
    }

    suspend fun testProfile(id: String): Map<String, Any?> {
        val p = config.profiles.firstOrNull { it.id == id } ?: return mapOf("ok" to false, "error" to "not_found")
        val t0 = System.nanoTime()
        return try {
            val r = runProvider(p, SearchQuery("Fold 5 personal assistant test", maxResults = 3))
            mapOf("ok" to true, "latencyMs" to (System.nanoTime() - t0) / 1e6, "hits" to r.hits.size,
                "provider" to p.id)
        } catch (e: Throwable) {
            mapOf("ok" to false, "latencyMs" to (System.nanoTime() - t0) / 1e6,
                "error" to (e.message ?: e.javaClass.simpleName).take(200))
        }
    }

    private fun pick(id: String?): SearchProviderConfig? =
        id?.let { pid -> config.profiles.firstOrNull { it.id == pid && it.enabled } }

    private fun validate(p: SearchProviderConfig): SearchProviderConfig {
        require(p.id.isNotBlank()) { "search id required" }
        require(p.type in setOf("brave", "tavily", "searxng", "duckduckgo", "mock")) { "unsupported search provider" }
        if (p.type == "searxng" || p.type == "tavily" || p.type == "brave" || p.type == "duckduckgo") {
            require(p.baseUrl.startsWith("https://") || p.baseUrl.startsWith("http://")) { "search base URL must be http(s)" }
        }
        return p.copy(name = p.name.ifBlank { p.id }, maxResults = p.maxResults.coerceIn(1, 20),
            timeoutMs = p.timeoutMs.coerceIn(3_000, 60_000))
    }

    private fun runProvider(p: SearchProviderConfig, q: SearchQuery): SearchResult = when (p.type) {
        "mock" -> mock(p, q)
        "brave" -> brave(p, q)
        "tavily" -> tavily(p, q)
        "searxng" -> searxng(p, q)
        "duckduckgo" -> duckduckgo(p, q)
        else -> throw WebUnavailable("unsupported_search_provider")
    }

    private fun mock(p: SearchProviderConfig, q: SearchQuery): SearchResult {
        val base = q.query.ifBlank { "test" }
        return SearchResult(p.id, q.query, listOf(
            SearchHit("Mock result for $base", "https://example.com/mock", "Synthetic search result used for protocol tests.", null, "example.com"),
            SearchHit("Second mock result", "https://example.org/mock2", "No real web request was made.", null, "example.org"),
        ).take(q.maxResults.coerceIn(1, 5)))
    }

    private fun brave(p: SearchProviderConfig, q: SearchQuery): SearchResult {
        val url = URL(p.baseUrl.trimEnd('/') + "/res/v1/web/search?q=" + enc(q.query) +
            "&count=" + q.maxResults.coerceIn(1, 20) + (if (q.language.isNotBlank()) "&search_lang=" + enc(q.language) else ""))
        val conn = open(url, p, "GET", null)
        val root = parse(conn)
        val results = root["web"]?.jsonObject?.get("results")?.jsonArray.orEmpty()
        val hits = results.mapNotNull { el ->
            val o = el.jsonObject
            val link = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SearchHit(o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(), link,
                o["description"]?.jsonPrimitive?.contentOrNull.orEmpty(), null,
                o["meta_url"]?.jsonObject?.get("hostname")?.jsonPrimitive?.contentOrNull ?: host(link))
        }
        return SearchResult(p.id, q.query, hits)
    }

    private fun tavily(p: SearchProviderConfig, q: SearchQuery): SearchResult {
        val body = buildJsonObject {
            put("api_key", p.apiKey); put("query", q.query); put("max_results", q.maxResults.coerceIn(1, 20))
            put("include_answer", false); put("search_depth", "basic")
        }.toString()
        val conn = open(URL(p.baseUrl.trimEnd('/') + "/search"), p, "POST", body)
        val root = parse(conn)
        val hits = root["results"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el.jsonObject
            val link = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SearchHit(o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(), link,
                o["content"]?.jsonPrimitive?.contentOrNull.orEmpty(), null, host(link))
        }
        return SearchResult(p.id, q.query, hits)
    }

    private fun searxng(p: SearchProviderConfig, q: SearchQuery): SearchResult {
        val url = URL(p.baseUrl.trimEnd('/') + "/search?q=" + enc(q.query) + "&format=json" +
            "&language=" + enc(q.language.ifBlank { "ru" }) +
            (q.dateRange?.let { "&time_range=" + enc(it) } ?: ""))
        val root = parse(open(url, p, "GET", null))
        val hits = root["results"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el.jsonObject
            val link = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SearchHit(o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(), link,
                o["content"]?.jsonPrimitive?.contentOrNull ?: o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                o["publishedDate"]?.jsonPrimitive?.contentOrNull, o["engine"]?.jsonPrimitive?.contentOrNull ?: host(link))
        }
        return SearchResult(p.id, q.query, hits)
    }

    /**
     * Keyless DuckDuckGo lite endpoint. It returns ordinary HTML; no API key or
     * PC service is involved. The parser is deliberately small and skips any
     * result that does not resolve to an absolute http(s) URL.
     */
    private fun duckduckgo(p: SearchProviderConfig, q: SearchQuery): SearchResult {
        val base = p.baseUrl.trimEnd('/').ifBlank { "https://lite.duckduckgo.com/lite" }
        val searchUrl = if (base.endsWith("/lite")) "$base/?q=" + enc(q.query)
        else "$base/lite/?q=" + enc(q.query)
        val html = open(URL(searchUrl), p, "GET", null).body.toString(StandardCharsets.UTF_8)
        val links = Regex(
            "(?is)<a[^>]+href=[\"']([^\"']+)[\"'][^>]*class=['\"]result-link['\"][^>]*>(.*?)</a>",
        ).findAll(html).toList()
        val snippets = Regex(
            "(?is)<td[^>]*class=['\"]result-snippet['\"][^>]*>(.*?)</td>",
        ).findAll(html).map { htmlToText(it.groupValues[1]) }.toList()
        val hits = links.mapIndexedNotNull { index, m ->
            val raw = decode(m.groupValues[1])
            val real = if (raw.contains("uddg=")) {
                runCatching {
                    URLDecoder.decode(raw.substringAfter("uddg=").substringBefore("&"), "UTF-8")
                }.getOrNull()
            } else raw
            if (real == null || !real.startsWith("http://") && !real.startsWith("https://")) {
                return@mapIndexedNotNull null
            }
            SearchHit(
                title = htmlToText(m.groupValues[2]).take(300),
                url = real,
                snippet = snippets.getOrElse(index) { "" }.take(500),
                source = host(real),
            )
        }.take(q.maxResults.coerceIn(1, 20))
        if (hits.isEmpty()) throw WebUnavailable("duckduckgo_no_results")
        return SearchResult(p.id, q.query, hits)
    }

    private fun open(url: URL, p: SearchProviderConfig, method: String, body: String?): SafeResponse {
        val headers = linkedMapOf<String, String>()
        headers["Accept"] = if (p.type == "duckduckgo") "text/html" else "application/json"
        for ((k, v) in p.headers) if (k.lowercase() !in setOf("authorization", "user-agent", "content-type")) headers[k] = v
        when (p.type) {
            "brave" -> headers["X-Subscription-Token"] = p.apiKey
            "searxng" -> if (p.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${p.apiKey}"
        }
        if (!body.isNullOrBlank()) headers["Content-Type"] = "application/json"
        val response = http.request(
            method = method,
            rawUrl = url.toString(),
            headers = headers,
            body = body?.toByteArray(StandardCharsets.UTF_8),
            maxBytes = 2_000_000,
            allowPrivateLan = p.type == "searxng",
        )
        if (response.status !in 200..299) {
            throw WebUnavailable("search_http_${response.status}: ${response.body.toString(StandardCharsets.UTF_8).take(200)}")
        }
        return response
    }

    private fun parse(response: SafeResponse): JsonObject = try {
        json.parseToJsonElement(response.body.toString(StandardCharsets.UTF_8).take(2_000_000)).jsonObject
    } catch (e: Throwable) {
        throw WebUnavailable("search_bad_json:${(e.message ?: "parse").take(120)}")
    }

    private fun filterDomains(hits: List<SearchHit>, q: SearchQuery): List<SearchHit> {
        val allowed = q.allowedDomains.map { it.lowercase() }
        val excluded = q.excludedDomains.map { it.lowercase() }
        return hits.filter { h ->
            val host = host(h.url).lowercase()
            (allowed.isEmpty() || allowed.any { host == it || host.endsWith(".$it") }) &&
                excluded.none { host == it || host.endsWith(".$it") }
        }
    }

    private fun extractTitle(html: String): String =
        Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)?.let(::decode).orEmpty().trim()

    private fun extractPublished(html: String): String =
        Regex("(?is)<meta[^>]+(?:property|name)=[\"'](?:article:published_time|datePublished|pubdate)[\"'][^>]+content=[\"']([^\"']+)")
            .find(html)?.groupValues?.get(1)
            ?: Regex("(?is)<time[^>]+datetime=[\"']([^\"']+)").find(html)?.groupValues?.get(1) ?: ""

    private fun htmlToText(html: String): String {
        var s = html.replace(Regex("(?is)<(script|style|noscript|svg|template)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("(?i)</(p|div|li|h[1-6]|tr)>"), "\n")
        s = s.replace(Regex("(?s)<[^>]+>"), " ")
        s = decode(s)
        return s.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").replace(Regex("\\n\\s*\\n+"), "\n\n").trim()
    }

    private fun decode(s: String): String {
        var out = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
        out = Regex("&#(\\d{2,6});").replace(out) { m ->
            try { String(Character.toChars(m.groupValues[1].toInt())) } catch (_: Throwable) { m.value }
        }
        return out
    }

    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8.name())
    private fun host(u: String) = try { URL(u).host } catch (_: Throwable) { "" }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
