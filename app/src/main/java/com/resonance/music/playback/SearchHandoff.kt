package com.resonance.music.playback

/**
 * Voice search asks twice for the same query in quick succession ([onSearch] then
 * [onGetSearchResult]). This hands the first answer to the second call instead of asking
 * the server twice.
 *
 * It is a handoff, not a cache: the answer is given out once, so repeating the same query
 * later goes to the server again and a library or connectivity change is picked up. The
 * entry also dies with the account and after [ttlMs] so a stale answer cannot outlive the
 * request that asked for it.
 */
internal class SearchHandoff<T>(
    private val ttlMs: Long = 10_000L,
    private val now: () -> Long = System::currentTimeMillis
) {
    private class Entry<T>(val key: String, val at: Long, val items: List<T>)

    @Volatile private var entry: Entry<T>? = null

    fun keep(query: String, generation: Long, items: List<T>) {
        entry = Entry(key(query, generation), now(), items)
    }

    /** The answer for this query, once. A later repeat gets null and asks the server. */
    fun take(query: String, generation: Long): List<T>? {
        val held = entry ?: return null
        entry = null
        if (held.key != key(query, generation)) return null
        if (now() - held.at > ttlMs) return null
        return held.items
    }

    private fun key(query: String, generation: Long) = "$generation\u0000$query"
}
