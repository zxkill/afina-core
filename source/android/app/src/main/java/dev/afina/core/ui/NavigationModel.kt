package dev.afina.core.ui

/** Internal settings-page value that opens the quick-access hub (after login too). */
const val QUICK_CAPABILITIES_PAGE = "quick_access"

/** One navigable screen inside the main app shell. */
data class ProductDestination(
    val tab: Int = 0,
    val page: String? = null,
    val chatDraft: String? = null,
)

/** Navigation request carried by a cold or warm ProductActivity intent. */
data class ProductNavRequest(
    val destination: ProductDestination = ProductDestination(),
    val forceLogin: Boolean = false,
    val revision: Int = 0,
)

/**
 * Maps the existing intent extras to a destination. Unknown sections fall
 * back to overview; a page stays a page even when the tab is overview.
 */
fun parseProductNavigation(
    section: String?,
    page: String?,
    draft: String?,
    forceLogin: Boolean = false,
    revision: Int = 0,
): ProductNavRequest {
    val cleanPage = page?.trim()?.takeIf { it.isNotEmpty() }
    val cleanDraft = draft?.trim()?.take(4_000)?.takeIf { it.isNotEmpty() }
    return ProductNavRequest(
        destination = ProductDestination(
            tab = sectionTab(section),
            page = cleanPage,
            chatDraft = if (cleanPage == "chat") cleanDraft else null,
        ),
        forceLogin = forceLogin,
        revision = revision,
    )
}

fun sectionTab(section: String?): Int = when (section?.trim()?.lowercase()) {
    "journal" -> 3
    "devices" -> 1
    "capabilities" -> 2
    "presence" -> 4
    else -> 0
}

/**
 * Back history for warm navigation requests. Opening another destination
 * pushes the previous one; Back restores it. Ordinary tab taps do not push.
 */
data class ProductNavHistory(
    val current: ProductDestination = ProductDestination(),
    val backStack: List<ProductDestination> = emptyList(),
) {
    fun open(next: ProductDestination): ProductNavHistory =
        if (next == current) this
        else copy(backStack = (backStack + current).takeLast(20), current = next)

    fun back(): ProductNavHistory? {
        val previous = backStack.lastOrNull() ?: return null
        return copy(backStack = backStack.dropLast(1), current = previous)
    }
}
