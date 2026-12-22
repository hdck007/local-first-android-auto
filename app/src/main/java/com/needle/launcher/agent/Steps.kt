package com.needle.launcher.agent

/**
 * Splits a compound command into single steps, deterministically: a one-shot
 * model cannot plan, so the harness does.
 *
 *   "open whatsapp and search mom then send hello there"
 *     -> ["open whatsapp", "search mom", "type hello there", "tap send"]
 *
 * A connective only splits when an action verb follows it, so the message in
 * "type salt and pepper" stays whole.
 */
object Steps {
    private const val VERBS =
        "hold|long press|double tap|zoom|clear|erase|open|launch|start|close|quit|exit|kill|lock|show|pull|take|tap|click|press|hit|select|choose|type|write|enter|search|find|look|scroll|swipe|go|send|call|message"

    private val split = Regex(
        "\\s*(?:,\\s*|\\s+)(?:and then|and|then|after that)\\s+(?=(?:$VERBS)\\b)|\\s*,\\s*(?=(?:$VERBS)\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val sendWithText = Regex("^send\\s+(?!it\\b|message\\b|button\\b)(.+)$", RegexOption.IGNORE_CASE)
    private val bareSend = Regex("^send(\\s+(it|message|button))?$", RegexOption.IGNORE_CASE)

    /** "open calendar click on the arrow": a new verb right after the app name starts the next step, no "and" needed. */
    private val afterOpen = Regex(
        "^((?:please\\s+)?(?:open|launch|start)\\s+(?:\\S+\\s+){0,2}?\\S+)\\s+(?=(?:tap|click|press|hit|select|type|write|scroll|swipe|search for|go back|go home|long press|double tap)\\b)",
        RegexOption.IGNORE_CASE,
    )

    fun split(command: String): List<String> {
        val parts = command.trim().trimEnd('.', '!', '?').split(split)
            .flatMap { it.trim().replace(afterOpen, "$1\u0000").split('\u0000') }.map { strip(it.trim()) }.filter { it.isNotEmpty() }
        return parts.flatMap { expand(it) }
    }

    private val lead = Regex(
        "^(?:(?:please|pls|ok(?:ay)?|hey|so|now|yeah|yes|just|and|then|um+|uh+|(?:can|could) you(?!\\s+(?:see|tell|hear|find)\\b)|would you|will you|" +
            "i want you to|i want to|i need you to|you need to|you should|let'?s|go ahead and|go and|try to|try and)[,]?\\s+)+",
        RegexOption.IGNORE_CASE,
    )
    private val tail = Regex("(?:[,]?\\s+(?:please|for me|now|thanks|thank you))+$", RegexOption.IGNORE_CASE)

    /** "can you please tap search for me" -> "tap search": politeness never reaches the routers. */
    fun strip(step: String): String = step.trim().trim('.', '!', '?', ',').replace(lead, "").replace(tail, "").trim()

    /** "send hello" is two primitives: type it, then tap Send. */
    private fun expand(step: String): List<String> {
        sendWithText.matchEntire(step)?.let { return listOf("type ${it.groupValues[1]}", "tap send") }
        if (bareSend.matches(step)) return listOf("tap send")
        return listOf(step)
    }
}
