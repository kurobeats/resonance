package com.resonance.music.playback

import java.io.File

/**
 * Caps the provider-side artwork copy in the cache directory.
 *
 * Expired covers go first — they are deleted whether or not the cache is over its size
 * cap, and because they are gone their bytes are no longer part of the total. Whatever is
 * left is then trimmed oldest-first until it fits, so the cap holds as covers keep being
 * written and not only on the first run.
 *
 * Returns how many files were deleted.
 */
internal fun pruneArtwork(
    directory: File,
    now: Long = System.currentTimeMillis(),
    maxAgeMs: Long,
    maxBytes: Long
): Int {
    val files = directory.listFiles()?.filter { it.isFile } ?: return 0
    var removed = 0
    val cutoff = now - maxAgeMs
    files.filter { it.lastModified() < cutoff }.forEach { if (it.delete()) removed++ }

    val remaining = files.filter { it.exists() }.sortedBy { it.lastModified() }
    var total = remaining.sumOf { it.length() }
    for (file in remaining) {
        if (total <= maxBytes) break
        val size = file.length()
        if (file.delete()) {
            total -= size
            removed++
        }
    }
    return removed
}
