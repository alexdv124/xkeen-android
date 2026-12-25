package com.xkeen.android.data.remote

/** Labels supplied by the provider, not the destination country of a routing rule.
 * Use Unicode letters as boundaries so RU01 matches but Peru, Brussels and Belarus don't.
 * Keep the equivalent Python expression in xk-xray-sub.py in sync. */
internal object RussianNodes {
    const val PATTERN = """(?i:🇷🇺|(?:^|[^\p{L}])(?:ru|rus|russia|russian|россия|рф|москва|moscow|msk|спб|spb|санкт[ -]?петербург|(?:st\.?|saint)[ -]?petersburg)(?:$|[^\p{L}]))"""
    private val regex = Regex(PATTERN, RegexOption.IGNORE_CASE)
    fun matches(name: String) = regex.containsMatchIn(name)

    fun emptySource(names: List<String>, dual: Boolean): Boolean {
        val remaining = names.filterNot { it == "COMPATIBLE" || matches(it) }
        if (remaining.isEmpty()) return true
        // Mihomo rejects a provider if every node was excluded, even in dual mode.
        return dual && (1..2).any { slot -> remaining.none { it.startsWith("[$slot] ") } }
    }

    fun enabled(filter: String) = filter == PATTERN || filter.endsWith("|$PATTERN")
    fun edit(filter: String, exclude: Boolean): String {
        val original = if (filter == PATTERN) "" else filter.removeSuffix("|$PATTERN")
        return when {
            !exclude -> original
            original.isEmpty() -> PATTERN
            else -> "$original|$PATTERN"
        }
    }
}
