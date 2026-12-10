package dev.afina.core.web

import kotlinx.serialization.Serializable

@Serializable
data class SearchProviderConfig(
    val id: String,
    val name: String = "",
    val type: String = "searxng", // brave|tavily|searxng|duckduckgo|mock
    val baseUrl: String = "",
    val apiKey: String = "",
    val headers: Map<String, String> = emptyMap(),
    val maxResults: Int = 5,
    val timeoutMs: Int = 20_000,
    val enabled: Boolean = true,
)

@Serializable
data class WebConfig(
    val enabled: Boolean = true,
    val profiles: List<SearchProviderConfig> = emptyList(),
    val defaultProviderId: String? = null,
    val fallbackProviderId: String? = null,
    val maxResults: Int = 5,
    val maxFetchBytes: Int = 2 * 1024 * 1024,
)

data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String,
    val publishedAt: String? = null,
    val source: String = "",
)

data class SearchResult(
    val providerId: String,
    val query: String,
    val hits: List<SearchHit>,
    val warnings: List<String> = emptyList(),
)

data class FetchedPage(
    val url: String,
    val finalUrl: String,
    val title: String,
    val text: String,
    val publishedAt: String? = null,
    val contentType: String = "",
    val bytes: Int = 0,
)

class WebUnavailable(message: String) : RuntimeException(message)
class WebFetchException(message: String) : RuntimeException(message)
