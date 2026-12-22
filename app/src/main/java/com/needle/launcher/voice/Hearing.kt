package com.needle.launcher.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Turns what the recogniser offers into the command the user most likely said.
 *
 * Google returns up to five guesses, best first. The top guess is often a
 * near-miss for short commands ("school down" for "scroll down"), while a
 * lower guess is right. So: fix known mishearings in every guess, then take
 * the first guess that is a command we understand exactly, else the first
 * that sounds like a command, else Google's top guess.
 */
object Hearing {

    /** Words the recogniser confuses with our command words, by position. */
    private val SCROLL = Regex("^(?:please\\s+)?(?:scroll|scrolled|scrolling|school|schools|stroll|scrawl|crawl|scroll'd|squirrel|skull|scold|scroller|screw|scrub|control|call|scroll's|scrolls|sports|sport|spots|scores|score|store)\\s+(down|dawn|done|don|town|doun|downe|damn|up|op|upp|app|ups)((?:\\s+(?:a bit|a little|more|again|please|the page|to the (?:top|bottom)|all the way|now))?)$", RegexOption.IGNORE_CASE)
    private val DIR = mapOf("dawn" to "down", "done" to "down", "don" to "down", "town" to "down", "doun" to "down", "downe" to "down", "damn" to "down",
        "op" to "up", "upp" to "up", "app" to "up", "ups" to "up")
    private val ALONE = mapOf("done" to "down", "don" to "down", "town" to "down", "dawn" to "down",
        "op" to "up", "app" to "up", "lift" to "left", "laughed" to "left", "write" to "right", "bag" to "back",
        "go bag" to "go back", "go hum" to "go home", "go phone" to "go home", "call home" to "go home",
        // One-word repeats, as Google mishears them.
        "moore" to "more", "mohr" to "more", "mor" to "more", "mower" to "more", "moor" to "more", "nore" to "more",
        "a gain" to "again", "agin" to "again", "a game" to "again", "one more" to "one more time")
    private val GO_DIR = Regex("^(?:go|move|page)\\s+(dawn|done|don|town|op|upp)\\b", RegexOption.IGNORE_CASE)

    /** A known verb at the start: the phrase already says what to do. */
    private val VERB = Regex("^(?:please\\s+)?(?:tap|click|press|hit|select|open|launch|start|go|scroll|swipe|type|write|enter|search|find|clear|close|quit|exit|long|hold|double|zoom|pinch|show|hide|stop|cancel|submit|back|home|up|down|left|right|refresh|reload)\\b", RegexOption.IGNORE_CASE)

    /**
     * Google often loses a short first word: "click the first link of YouTube"
     * comes back as "you got the first link of YouTube" in all five guesses.
     * A phrase with no verb that clearly names a link/result/option is a tap.
     */
    private val POINTED = Regex("^(?:[\\w']+\\s+){1,3}?((?:on\\s+)?the\\s+(?:(?:first|second|third|fourth|fifth|last|top|next)\\s+)?(?:[\\w.']+\\s+){0,3}?(?:link|result|option|video|button|tab|icon)\\b.*)$", RegexOption.IGNORE_CASE)

    private val QUESTION = Regex("^(?:can|could|did|do|does|is|are|where|what|which|see|have|has)\\b", RegexOption.IGNORE_CASE)

    /** Repeat words as they are misheard. */
    private val REPEAT_WORD = mapOf("again" to "again", "agai" to "again", "agin" to "again", "agan" to "again", "agen" to "again",
        "more" to "more", "moore" to "more", "mohr" to "more", "mor" to "more", "mower" to "more", "moor" to "more", "nore" to "more")

    /** "again agai again" -> "again again again": every word of a run of repeats is kept, so each one counts. */
    private fun repeatRun(t: String): String? {
        val w = t.lowercase().split(Regex("[\\s,.!]+")).filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        var units = 0
        var i = 0
        while (i < w.size) {
            when {
                w[i] == "keep" && w.getOrNull(i + 1) == "going" -> { out += "keep going"; units++; i += 2; continue }
                w[i] in REPEAT_WORD -> { out += REPEAT_WORD.getValue(w[i]); units++ }
                w[i] == "and" || w[i] == "please" -> out += w[i]
                else -> return null
            }
            i++
        }
        return if (units >= 2) out.joinToString(" ") else null
    }

    fun snap(raw: String): String {
        val t = raw.trim().trim('.', '!', '?', ',', ' ').replace(Regex("\\s+"), " ")
        ALONE[t.lowercase()]?.let { return it }
        repeatRun(t)?.let { return it }
        SCROLL.matchEntire(t)?.let { m ->
            val dir = m.groupValues[1].lowercase().let { DIR[it] ?: it }
            return "scroll $dir${m.groupValues[2]}"
        }
        GO_DIR.find(t)?.let { m -> return t.replaceRange(m.groups[1]!!.range, DIR[m.groupValues[1].lowercase()] ?: m.groupValues[1]) }
        // A question ("can you see the YouTube link") is never turned into a tap.
        if (!VERB.containsMatchIn(t) && !QUESTION.containsMatchIn(t)) POINTED.matchEntire(t)?.let { return "click " + it.groupValues[1].removePrefix("on ") }
        return t
    }

    /** Choose among Google's guesses. [exact] = a rule understands it fully; [plausible] = sounds like a command. */
    fun choose(alternatives: List<String>, exact: (String) -> Boolean, plausible: (String) -> Boolean): String {
        val snapped = alternatives.map(::snap).filter { it.isNotBlank() }
        return snapped.firstOrNull(exact) ?: snapped.firstOrNull(plausible) ?: snapped.firstOrNull().orEmpty()
    }

    /** Every recognition, with all guesses and the pick, for tuning. files/heard.jsonl, last ~500. */
    fun record(ctx: Context, alternatives: List<String>, confidences: FloatArray?, picked: String) {
        runCatching {
            val f = File(ctx.filesDir, "heard.jsonl")
            if (f.length() > 200_000) f.writeText(f.readLines().takeLast(250).joinToString("\n", postfix = "\n"))
            f.appendText(JSONObject()
                .put("t", System.currentTimeMillis())
                .put("alts", JSONArray(alternatives))
                .put("conf", JSONArray(confidences?.toList() ?: emptyList<Float>()))
                .put("picked", picked).toString() + "\n")
        }
    }
}
