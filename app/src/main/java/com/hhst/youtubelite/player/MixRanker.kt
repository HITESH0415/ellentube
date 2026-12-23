package com.hhst.youtubelite.player

import java.util.Locale

data class MixSignals(
    val recentIds: List<String> = emptyList(),
    val authorCounts: Map<String, Int> = emptyMap(),
) {
    fun record(videoId: String, author: String?): MixSignals {
        val cleanId = videoId.trim()
        val updatedRecent = if (cleanId.isEmpty()) {
            recentIds
        } else {
            (listOf(cleanId) + recentIds.filterNot { it == cleanId }).take(MAX_RECENT)
        }
        val authorKey = normalizeAuthor(author)
        val updatedAuthors = if (authorKey.isEmpty()) {
            authorCounts
        } else {
            val next = authorCounts.toMutableMap()
            next[authorKey] = (next[authorKey] ?: 0) + 1
            if (next.size > MAX_AUTHORS) {
                next.entries.sortedByDescending { it.value }.take(MAX_AUTHORS).associate { it.key to it.value }
            } else {
                next
            }
        }
        return MixSignals(updatedRecent, updatedAuthors)
    }

    fun encode(): String = buildString {
        append("R:")
        append(recentIds.joinToString(","))
        authorCounts.entries
            .sortedByDescending { it.value }
            .take(MAX_AUTHORS)
            .forEach { (author, count) ->
                append('\n')
                append("A:")
                append(count)
                append(':')
                append(author)
            }
    }

    companion object {
        private const val MAX_RECENT = 60
        private const val MAX_AUTHORS = 80

        internal fun normalizeAuthor(author: String?): String =
            author.orEmpty()
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\t', ' ')
                .trim()
                .lowercase(Locale.ROOT)

        fun decode(raw: String?): MixSignals {
            if (raw.isNullOrBlank()) return MixSignals()
            var recent = emptyList<String>()
            val authors = LinkedHashMap<String, Int>()
            raw.lineSequence().forEach { line ->
                when {
                    line.startsWith("R:") -> {
                        recent = line.removePrefix("R:")
                            .split(',')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                            .take(MAX_RECENT)
                    }
                    line.startsWith("A:") -> {
                        val rest = line.removePrefix("A:")
                        val sep = rest.indexOf(':')
                        if (sep > 0) {
                            val count = rest.substring(0, sep).toIntOrNull()
                            val author = normalizeAuthor(rest.substring(sep + 1))
                            if (count != null && count > 0 && author.isNotEmpty()) {
                                authors[author] = count
                            }
                        }
                    }
                }
            }
            return MixSignals(recent, authors)
        }
    }
}

object MixRanker {
    private const val MAX_ITEMS = 50
    private val TOKEN_SPLIT = Regex("[^a-z0-9]+")
    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "from", "this", "that", "you", "your",
        "are", "was", "have", "has", "not", "but", "all", "new", "out",
    )

    fun rank(
        seedId: String,
        seedTitle: String,
        seedAuthor: String?,
        candidates: List<QueueItem>,
        signals: MixSignals = MixSignals(),
        maxItems: Int = MAX_ITEMS,
    ): List<QueueItem> {
        val seen = HashSet<String>()
        seen.add(seedId)
        val unique = ArrayList<QueueItem>(candidates.size)
        for (item in candidates) {
            val id = item.videoId.trim()
            if (id.isNotEmpty() && seen.add(id)) {
                unique.add(item.copy(videoId = id))
            }
        }
        if (unique.isEmpty()) return emptyList()

        val seedAuthorKey = MixSignals.normalizeAuthor(seedAuthor)
        val seedTokens = tokenize(seedTitle)
        val recentSet = signals.recentIds.toHashSet()

        val scored = unique.mapIndexed { index, item ->
            val authorKey = MixSignals.normalizeAuthor(item.author)
            var score = (2.5 - index * 0.08).coerceAtLeast(0.0)
            if (seedAuthorKey.isNotEmpty() && authorKey == seedAuthorKey) score += 4.0
            if (seedTokens.isNotEmpty()) {
                val overlap = tokenize(item.title).count { it in seedTokens }
                score += (overlap * 1.5).coerceAtMost(6.0)
            }
            if (authorKey.isNotEmpty()) {
                score += (signals.authorCounts[authorKey] ?: 0).coerceAtMost(10) * 0.8
            }
            if (item.videoId in recentSet) score -= 5.0
            item to score
        }.sortedByDescending { it.second }
            .map { it.first }

        val remaining = scored.toMutableList()
        val out = ArrayList<QueueItem>(minOf(scored.size, maxItems))
        while (remaining.isNotEmpty() && out.size < maxItems) {
            val lastTwoSame = if (out.size >= 2) {
                val a1 = MixSignals.normalizeAuthor(out[out.size - 1].author)
                val a2 = MixSignals.normalizeAuthor(out[out.size - 2].author)
                a1.isNotEmpty() && a1 == a2
            } else false
            if (lastTwoSame) {
                val blockedAuthor = MixSignals.normalizeAuthor(out.last().author)
                val pickIdx = remaining.indexOfFirst { MixSignals.normalizeAuthor(it.author) != blockedAuthor }
                if (pickIdx > 0) {
                    out.add(remaining.removeAt(pickIdx))
                    continue
                }
            }
            out.add(remaining.removeAt(0))
        }
        return out
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase(Locale.ROOT)
            .split(TOKEN_SPLIT)
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .toHashSet()
}
