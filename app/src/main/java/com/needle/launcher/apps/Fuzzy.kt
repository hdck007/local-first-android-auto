package com.needle.launcher.apps

/**
 * Small, deterministic text matching shared by app search and on-screen targets.
 *
 * Speech recognisers split and join words unpredictably ("whats app", "WhatsApp",
 * "what's app"), so every comparison is done twice: with spaces and without.
 */
object Fuzzy {
    private val nonWord = Regex("[^\\p{L}\\p{N} ]")
    private val spaces = Regex("\\s+")

    fun normalize(s: String): String =
        s.lowercase().replace(nonWord, " ").replace(spaces, " ").trim()

    /** 0.0 (no match) .. 1.0 (exact). Both inputs are normalized here. */
    fun score(query: String, target: String): Double {
        val q = normalize(query)
        val t = normalize(target)
        if (q.isEmpty() || t.isEmpty()) return 0.0
        return maxOf(scoreNormalized(q, t), scoreNormalized(q.replace(" ", ""), t.replace(" ", "")))
    }

    private fun scoreNormalized(q: String, t: String): Double {
        if (q.isEmpty() || t.isEmpty()) return 0.0
        if (t == q) return 1.0
        if (t.startsWith(q)) return 0.9 + 0.09 * q.length / t.length
        if (t.split(' ').any { it.startsWith(q) }) return 0.82
        if (t.contains(q)) return 0.72
        val sim = 1.0 - levenshtein(q, t).toDouble() / maxOf(q.length, t.length)
        return sim * 0.8
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}
