package com.needle.launcher.agent

import android.content.Context
import android.os.SystemClock
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.a11y.Direction
import com.needle.launcher.a11y.Screen
import com.needle.launcher.apps.AppIndex
import com.needle.launcher.apps.Fuzzy
import com.needle.launcher.ui.Prefs
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Where the agent reports. Called from the worker thread: implementations post to the main thread. */
interface AgentUi {
    fun status(text: String)
    /** The agent searched for an app: show it in the spotlight, as if typed. */
    fun spotlight(query: String) {}
    /** Ask before an irreversible tap. Call [answer] exactly once. */
    fun confirm(question: String, answer: (Boolean) -> Unit)
    fun done(ok: Boolean, text: String)
    /**
     * The phrase wasn't a command we understand (always-on listening hears
     * plenty of those). Default: report it; the voice bar overrides this to
     * go back to listening silently.
     */
    fun ignored(reason: String) = done(false, reason)
    /** A written answer to a question about the screen ("Yes — “Wi-Fi”, top left"). */
    fun answer(text: String) = status(text)
    /** Briefly outline what an answer refers to. */
    fun highlight(bounds: android.graphics.Rect) {}
}

/**
 * The loop, one step at a time:
 *
 *   split → observe → route (rules, then Needle) → gate → [confirm] → act → verify
 *
 * Every primitive has a deterministic postcondition. A wrong guess fails an
 * assertion and stops the run instead of silently tapping on.
 */
object Agent {
    private const val CHROME = "com.android.chrome"
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var cancelled = false

    // ------------------------------------------------------------ speculation
    //
    // Needle decides on the live words while the user is still speaking. When the
    // final words and the screen match, that decision is used and the command acts
    // at once; otherwise it is routed again as usual. Needle still decides every
    // command: this only moves the decision earlier. It also keeps the model warm.

    private class Guess(val key: String, val future: java.util.concurrent.Future<Triple<ToolCall?, String, Int>>)
    private val guesser = Executors.newSingleThreadExecutor()
    @Volatile private var guess: Guess? = null
    @Volatile private var guessing = false
    @Volatile private var nextGuess: String? = null

    /** The live words have paused: decide on their first step now. Cheap to call repeatedly. */
    fun speculate(svc: AgentService, words: String) {
        if (running) return
        val step = Steps.split(words).firstOrNull() ?: return
        val key = Fuzzy.normalize(step)
        if (key.isEmpty() || guess?.key == key) return
        if (guessing) { nextGuess = words; return } // one at a time: the newest words win
        guessing = true
        val f = guesser.submit<Triple<ToolCall?, String, Int>> {
            try {
                val screen = svc.screen()
                val c = router.route(step, screen)
                Triple(c, (router as? NeedleFirstRouter)?.lastDecision ?: "", screen.signature)
            } finally {
                guessing = false
                nextGuess?.let { w -> nextGuess = null; speculate(svc, w) }
            }
        }
        guess = Guess(key, f)
    }

    /** The early decision for [step] on [screen], if the words and the screen are unchanged. */
    private fun guessed(step: String, screen: Screen): Pair<ToolCall?, String>? {
        val g = guess ?: return null
        guess = null
        if (g.key != Fuzzy.normalize(step)) return null
        val r = runCatching { g.future.get(3, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() ?: return null
        return if (r.third == screen.signature) r.first to r.second else null
    }
    /** Needle first; the deterministic rules only when Needle refuses or disagrees with the words. */
    val router: Router = NeedleFirstRouter(NeedleRouter(), RuleRouter())

    private val irreversible = Regex(
        "\\b(send|call|dial|pay|delete|remove|post|submit|buy|purchase|order|block|report|uninstall)\\b",
        RegexOption.IGNORE_CASE,
    )

    val running: Boolean get() = busy.get()

    fun cancel() { cancelled = true }

    /** Runs [command] in the background. Returns false if a run is already going. */
    /** Pin this screen's context into Needle ahead of a command (cheap when unchanged). */
    fun prewarm(screen: Screen) {
        (router as? NeedleFirstRouter)?.prewarm(screen)
    }

    private val commandWords = Regex(
        "\\b(open|launch|start|close|quit|exit|kill|shut|lock|show|pull|take|tap|click|press|hit|select|choose|type|write|enter|" +
            "search|find|look|scroll|swipe|flick|flip|slide|page|go|move|send|call|message|back|previous|home|up|down|left|right|" +
            "clear|erase|wipe|empty|delete|remove|keyboard|hide|dismiss|enter|submit|hold|double|zoom|pinch|" +
            "lower|higher|top|bottom|recent|recents|notifications?|screenshot|stop|cancel)\\b",
    )

    /**
     * Cheap filter in front of everything: is this utterance plausibly a
     * command at all? Background talk ("i am going to the market", a TV)
     * fails here and is dropped without touching the UI or the model.
     */
    /** "five five five one two" -> "55512", "twenty five" -> "25": speech gives number words, fields want digits.
     *  Only when every word is a number, so "type one more thing" stays text. */
    internal fun spokenDigits(text: String): String {
        val words = text.trim().lowercase().replace("-", " ").split(Regex("\\s+")).filter { it.isNotEmpty() && it != "and" }
        if (words.isEmpty()) return text
        val ones = TAG_WORDS.take(20)
        val tens = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
        val out = StringBuilder()
        var i = 0
        while (i < words.size) {
            val w = words[i]
            when {
                w.all { it.isDigit() } -> out.append(w)
                w == "oh" || w == "o" -> out.append('0')
                w in ones -> out.append(ones.indexOf(w))
                w in tens -> {
                    val t = (tens.indexOf(w) + 2) * 10
                    val next = words.getOrNull(i + 1)?.let { ones.indexOf(it) }?.takeIf { it in 1..9 }
                    if (next != null) { out.append(t + next); i++ } else out.append(t)
                }
                w == "hundred" && out.isNotEmpty() -> out.append("00")
                w == "double" || w == "triple" -> {
                    val d = words.getOrNull(i + 1)?.let { n -> n.toIntOrNull()?.takeIf { it < 10 } ?: (if (n == "oh" || n == "o") 0 else ones.indexOf(n).takeIf { it in 0..9 }) } ?: return text
                    repeat(if (w == "double") 2 else 3) { out.append(d) }; i++
                }
                else -> return text
            }
            i++
        }
        return out.toString()
    }

    private val TAG_WORDS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")
    private val ONLY_REPEATS = Regex("^(?:(?:more|again|and|please|one|time|keep|going)\\s*)+$")
    private val REPEAT_WORDS = Regex("\\b(again|more|repeat|twice|once|times|keep going)\\b")
    private val QUESTION = Regex("^(?:(?:can|could) you |please )?(?:is there|are there|do (?:we|you|i) (?:have|see)|(?:can|could) (?:you|i|we) see|see |where(?: is| s|s| are)|what(?: is| s|s) (?:on|this|here)|what (?:do|can) you see|what am i looking at|describe|read (?:the|this) (?:screen|page))")

    fun looksLikeCommand(text: String, screen: Screen? = null): Boolean {
        val words = Fuzzy.normalize(text)
        if (words.isEmpty()) return false
        val n = words.split(' ').size
        if (n > 24) return false
        if (commandWords.containsMatchIn(words)) return true
        // "again", "more", "twice": only as a short phrase. In conversation they are everywhere.
        if ((n <= 4 || ONLY_REPEATS.matches(words)) && REPEAT_WORDS.containsMatchIn(words)) return true
        // Questions about the screen.
        if (QUESTION.containsMatchIn(words)) return true
        if (n <= 3) {
            val app = AppIndex.best(words)
            if (app != null && app.score >= 0.88) return true
            val hit = screen?.find(words)
            if (hit != null && hit.score >= 0.88) return true
        }
        return false
    }

    fun run(ctx: Context, command: String, ui: AgentUi): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        com.needle.launcher.vision.Vision.lastCommandAt = System.currentTimeMillis()
        cancelled = false
        val app = ctx.applicationContext
        worker.execute {
            try {
                execute(app, command, ui)
            } catch (t: Throwable) {
                ui.done(false, "Error: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                busy.set(false)
            }
        }
        return true
    }

    private fun execute(ctx: Context, command: String, ui: AgentUi) {
        val steps = Steps.split(command)
        if (steps.isEmpty()) return ui.done(false, "Nothing to do.")
        val svc = AgentService.instance

        for ((i, step) in steps.withIndex()) {
            if (cancelled) return ui.done(false, "Cancelled.")
            val tag = if (steps.size > 1) "[${i + 1}/${steps.size}] " else ""
            var t = android.os.SystemClock.uptimeMillis()
            fun lap(what: String) { val n = android.os.SystemClock.uptimeMillis(); android.util.Log.i("NeedleTiming", "$what ${n - t}ms"); t = n }
            val before = svc?.screen() ?: Screen.EMPTY
            lap("screen(${before.elements.size})")
            saveScreen(ctx, i + 1, before)
            lap("save")
            // Not understood: on the first step that means "not a command" -> ignore quietly.
            // Mid-sequence it means the command broke -> say so.
            val early = if (i == 0) guessed(step, before) else null
            val routed = early?.first ?: router.route(step, before)
            val decision = early?.let { "early ${it.second}" } ?: (router as? NeedleFirstRouter)?.lastDecision
            com.needle.launcher.ui.DebugLog.add("${tag}route \"$step\" → ${routed ?: "nothing"} [$decision${routed?.let { " %.2f".format(it.confidence) } ?: ""}]")
            lap("route $decision")
            if (routed == null) {
                log(ctx, step, null, "unrouted")
                return if (i == 0) ui.ignored("Not a command: \"$step\"") else ui.done(false, "${tag}I don't know how to \"$step\".")
            }
            val asked = groundDirection(routed, step)
            // "again", "more", "twice": the last action that worked, as many times as said, each on the screen as it is then.
            if (asked.name == Tools.REPEAT && lastDone == null) {
                log(ctx, step, asked, "nothing_to_repeat")
                return ui.done(false, "${tag}Nothing to repeat yet.")
            }
            val times = if (asked.name == Tools.REPEAT) repeatCount(asked.arg("times"), step) else 1
            val call = if (asked.name == Tools.REPEAT) lastDone!!.copy(source = asked.source, confidence = asked.confidence) else asked
            if (asked.name == Tools.REPEAT) com.needle.launcher.ui.DebugLog.add("${tag}repeat ×$times: ${call.name}(${call.args.values.joinToString()})")
            for (run in 1..times) {
            val before = if (run == 1) before else (svc?.screen() ?: Screen.EMPTY)
            if (cancelled) return ui.done(false, "Cancelled.")

            ui.status("$tag$step → $call")
            if (asked.name != Tools.REPEAT) gate(call, step, before, svc)?.let { why ->
                log(ctx, step, call, "gated: $why")
                com.needle.launcher.ui.DebugLog.add("${tag}refused: $why")
                return if (call.source == "needle" && i == 0) ui.ignored(why) else ui.done(false, "$tag$why")
            }

            if (call.name == Tools.CLICK && Prefs.confirmIrreversible(ctx)) {
                // Resolve once: the tap uses exactly the thing this check looked at.
                val target = call.arg("target")
                val spot = svc?.let { locate(it, target) }
                val label = spot?.label ?: target
                checked = null
                // Either what was said or what was found can be the risky one ("tap send" may resolve to "#3").
                if (irreversible.containsMatchIn(label) || irreversible.containsMatchIn(target)) {
                    val ask = if (label == target) "Tap \"$label\"?" else "Tap \"$label\" (you said \"$target\")?"
                    if (askConfirm(ui, ask)) checked = Checked(target, spot, svc?.screen()?.signature)
                    else {
                    log(ctx, step, call, "declined")
                    return ui.done(false, "Stopped before tapping \"$label\".")
                    }
                }
            }

            lap("gate")
            val result = act(ctx, call, before, svc, ui)
            lap("act ${call.name} ${result.outcome}")
            log(ctx, step, call, result.outcome)
            com.needle.launcher.ui.DebugLog.add("$tag${if (result.ok) "✓" else "✗"} ${result.message} (${result.outcome})")
            if (!result.ok) return ui.done(false, "$tag${result.message}")
            if (call.name != Tools.ON_SCREEN && call.name != Tools.DESCRIBE) lastDone = call
            ui.status("$tag${result.message}")
            }
        }
        ui.done(true, "Done.")
    }

    // ------------------------------------------------------------------ questions

    /** "top left", "middle", "bottom right": where on the display [r] sits. */
    private fun whereOn(svc: AgentService, r: android.graphics.Rect): String {
        val m = svc.resources.displayMetrics
        val v = when { r.exactCenterY() < m.heightPixels / 3f -> "top"; r.exactCenterY() > m.heightPixels * 2 / 3f -> "bottom"; else -> "middle" }
        val h = when { r.exactCenterX() < m.widthPixels / 3f -> " left"; r.exactCenterX() > m.widthPixels * 2 / 3f -> " right"; else -> "" }
        return if (v == "middle" && h.isEmpty()) "in the middle" else "at the $v$h"
    }

    private fun short(s: String, n: Int = 40) = s.substringBefore(" · ").trim().let { if (it.length > n) it.take(n - 1) + "…" else it }

    /**
     * "Is there a login button?" — from what is actually on screen: the tree
     * first (names, icons, positions, any text), Mirage when the tree has
     * nothing. Never taps.
     */
    private fun onScreen(svc: AgentService, thing: String, screen: Screen, ui: AgentUi): Result {
        val q = Fuzzy.normalize(thing).replace(Regex("\\b(on|in) (the |this )?(screen|page)\\b|\\bhere\\b|\\bvisible\\b|\\banywhere\\b"), "")
            // Needle sometimes passes the whole question: keep only the thing.
            .replace(Regex("^(where(?: is| s| are)|is there|are there|do (?:we|you|i) (?:have|see)|(?:can|could) (?:you|i|we) see|see|is|are)\\s+"), "")
            .replace(Regex("^(a|an|any|the|some|my)\\s+"), "").trim()
        if (q.isEmpty()) return Result(false, "Look for what?", "no_target")
        val words = q.split(' ').filter { it.length > 1 }
        // Asking for the box itself ("a search bar", "a text field"): any input on screen is it.
        if (Regex("^(?:search|address|url|text|input|type|message|chat)?\\s*(?:bar|box|field|input)$").matches(q))
            (screen.input() ?: screen.elements.firstOrNull { it.clickable && Regex("^search\\b").containsMatchIn(Fuzzy.normalize(it.label)) })?.let { box ->
                ui.highlight(box.bounds)
                val what = box.label.ifBlank { box.text }.ifBlank { "text box" }
                return answered(ui, "Yes — “${short(what, 60)}” ${whereOn(svc, box.bounds)}.")
            }
        // What's typed in a box, and the query chip, are not "on the screen".
        val content = screen.elements.filter { !it.editable && !it.label.trimEnd().endsWith("×") }
        val byText = content.filter { e ->
            val l = Fuzzy.normalize(e.label + " " + e.text)
            Fuzzy.score(q, e.label.substringBefore(" · ")) >= 0.8 || (words.isNotEmpty() && words.all { w -> Regex("\\b${Regex.escape(w)}").containsMatchIn(l) })
        }.fold(mutableListOf<com.needle.launcher.a11y.UiElement>()) { acc, e -> if (acc.none { it.bounds.contains(e.bounds) || e.bounds.contains(it.bounds) }) acc += e; acc }
        // Taps' own matching first (names, icons, links by their address), then any text that says it.
        val found = (screen.find(q) ?: screen.find("$q link"))?.element?.takeIf { e -> content.any { it === e } }
        val best = found ?: byText.firstOrNull()
        if (best != null) {
            ui.highlight(best.bounds)
            val more = if (byText.size > 1) " (${byText.size} matches)" else ""
            return answered(ui, "Yes — “${short(best.label.replace(" · ", " — "), 60)}” ${whereOn(svc, best.bounds)}$more.")
        }
        // The tree can't see canvases, images, games: ask Mirage what's drawn there.
        if (com.needle.launcher.vision.Vision.ready) {
            val seen = com.needle.launcher.vision.Vision.look(svc)
            com.needle.launcher.vision.Vision.match(seen, q)?.let { s ->
                val r = android.graphics.Rect(s.x.toInt() - 40, s.y.toInt() - 40, s.x.toInt() + 40, s.y.toInt() + 40)
                ui.highlight(r)
                return answered(ui, "Yes — “${short(s.label)}” ${whereOn(svc, r)} (seen in the picture).")
            }
        }
        return answered(ui, "No — I don't see “$q” on this screen.")
    }

    /** "What's on the screen?" — app, title, what's typed, headings, the main items and buttons. */
    private fun describe(ctx: Context, svc: AgentService, screen: Screen, ui: AgentUi): Result {
        val app = runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(screen.pkg, 0)).toString() }.getOrDefault(screen.pkg)
        val lines = mutableListOf<String>()
        val title = screen.elements.firstOrNull { it.scrollable && it.label.isNotBlank() && it.label != "list" }?.label
            ?.takeUnless { Regex("scrollable|container|recycler|list|layout", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        lines += if (title != null) "$app · ${short(title, 50)}" else app
        screen.elements.filter { it.editable }.forEach { f ->
            lines += if (f.text.isNotBlank()) "Text box “${short(f.label, 20)}”: “${short(f.text)}”" else "Empty text box: ${short(f.label, 30)}"
        }
        val headings = screen.elements.filter { it.role == "Heading" }.map { short(it.label) }.distinct().take(3)
        if (headings.isNotEmpty()) lines += "Headings: " + headings.joinToString(" · ")
        val links = screen.elements.filter { it.isLink }.map { short(it.label, 32) }.filter { it.isNotBlank() }.distinct()
        val items = screen.elements.filter { it.clickable && !it.editable && !it.isLink && it.role != "Button" && it.label.isNotBlank() && it.label != "list" &&
                !Regex("^(close|account avatar|navigate up|more options)$", RegexOption.IGNORE_CASE).matches(it.label.substringBefore(" · ")) }
            .map { short(it.label, 32) }.distinct()
        val buttons = screen.elements.filter { it.role == "Button" }.map { short(it.label, 24) }.filter { it.isNotBlank() }.distinct()
        if (links.isNotEmpty()) lines += "${links.size} links: " + links.take(4).joinToString(" · ") + if (links.size > 4) " …" else ""
        if (items.isNotEmpty()) lines += "${items.size} items: " + items.take(5).joinToString(" · ") + if (items.size > 5) " …" else ""
        if (buttons.isNotEmpty()) lines += "Buttons: " + buttons.take(5).joinToString(" · ")
        // Little in the tree (a game, a photo, a canvas): what Mirage reads and sees.
        if (screen.elements.count { it.label.isNotBlank() } < 6 && com.needle.launcher.vision.Vision.ready) {
            val seen = com.needle.launcher.vision.Vision.look(svc)
            val text = seen.filter { it.kind == "text" && it.score >= 0.5 && it.label.length >= 3 }.map { short(it.label, 30) }.distinct().take(6)
            val things = seen.filter { it.kind == "object" && it.score >= 0.4 }.map { it.label }.distinct().take(5)
            if (text.isNotEmpty()) lines += "Text: " + text.joinToString(" · ")
            if (things.isNotEmpty()) lines += "I see: " + things.joinToString(", ")
        }
        return answered(ui, lines.joinToString("\n"))
    }

    private fun answered(ui: AgentUi, text: String): Result { ui.answer(text); return Result(true, text, "answered") }

    /** The last action that worked: what "again" / "more" repeats. */
    @Volatile private var lastDone: ToolCall? = null

    private val NUM = mapOf("once" to 1, "one" to 1, "twice" to 2, "two" to 2, "thrice" to 3, "three" to 3, "four" to 4, "five" to 5)

    /** "twice", "3 more times", times="2": how many repeats, 1..5. The words win over the model's number. */
    internal fun repeatCount(arg: String, step: String): Int {
        val w = Fuzzy.normalize(step)
        val said = Regex("\\b(twice|thrice|(\\d|one|two|three|four|five)\\s+(?:more\\s+)?times)\\b").find(w)?.let { m ->
            m.groupValues[2].ifEmpty { m.groupValues[1] }.let { NUM[it] ?: it.toIntOrNull() }
        }
        // "more more more" = 3, "again and again" = 2, "keep going keep going" = 2: each one is a repeat.
        val words = Regex("\\b(more|again|keep going)\\b").findAll(w).count().takeIf { it > 1 }
        return (said ?: words ?: arg.trim().toIntOrNull() ?: NUM[arg.trim().lowercase()] ?: 1).coerceIn(1, 8)
    }

    // ------------------------------------------------------------------ gate

    /**
     * Refuse calls that cannot be right before touching the phone.
     *
     * Rule calls come from an exact phrasing, so only feasibility is checked.
     * Needle calls must also agree with the words: measured on Android 11,
     * Needle 2 answered "write hello there" with scroll(up) at confidence 1.0,
     * and always-on listening feeds it everyday speech. A Needle call whose
     * words don't support it is treated as "not a command" and ignored.
     */
    private fun gate(call: ToolCall, step: String, screen: Screen, svc: AgentService?): String? {
        if (call.name != Tools.OPEN_APP && svc == null) return "Turn on Needle in Accessibility settings so I can use the screen."
        feasible(call)?.let { return it }
        return if (call.source == "needle") disagrees(call, step, screen) else null
    }

    /** Can this call be carried out at all, whoever decided it? */
    private fun feasible(call: ToolCall): String? = when (call.name) {
        Tools.OPEN_APP -> {
            val m = AppIndex.best(call.arg("app"))
            if (m == null || m.score < 0.6) "No installed app matches \"${call.arg("app")}\"." else null
        }
        Tools.CLICK -> if (call.arg("target").isBlank()) "Tap what?" else null
        Tools.TYPE_TEXT -> if (call.arg("text").isBlank()) "Nothing to type." else null
        Tools.CLEAR_TEXT, Tools.SUBMIT -> null
        Tools.LONG_PRESS -> if (call.arg("target").isBlank()) "Hold what?" else null
        Tools.DOUBLE_TAP -> null
        Tools.REPEAT -> null
        Tools.DESCRIBE -> null
        Tools.ON_SCREEN -> if (call.arg("thing").isBlank()) "Look for what?" else null
        Tools.ZOOM -> if (call.arg("direction") !in listOf("in", "out")) "Zoom in or out?" else null
        Tools.SCROLL, Tools.SWIPE -> if (Direction.parse(call.arg("direction")) == null) "Which direction?" else null
        Tools.SYSTEM -> if (call.arg("action") !in Tools.SYSTEM_ACTIONS) "Unknown system action." else null
        Tools.SEARCH, Tools.GO_BACK, Tools.GO_HOME, Tools.CLOSE_APP -> null
        else -> "Unknown action ${call.name}."
    }

    /**
     * Does a MODEL call agree with the words? Null if it does, else why not.
     *
     * Measured: Needle 3 on Android 11 mapped "bring up the clock" to
     * go_back at 0.61, and Needle 2 mapped "write hello there" to scroll(up)
     * at 1.0. With always-on listening, everyday speech reaches the model, so
     * a call must be supported by what was said; a click target must be on
     * screen, an app must be installed.
     */
    fun disagrees(call: ToolCall, step: String, screen: Screen): String? {
        feasible(call)?.let { return it }
        val words = Fuzzy.normalize(step)
        fun says(vararg w: String) = w.any { Regex("\\b$it").containsMatchIn(words) }
        return when (call.name) {
            Tools.OPEN_APP -> null // feasible() already required a real installed app
            Tools.CLICK -> when {
                screen.find(call.arg("target")) != null -> null
                // Off the accessibility tree: vision can still find it, if this really was a tap request.
                com.needle.launcher.vision.Vision.ready && says("tap", "click", "press", "hit", "select", "choose", "open", "touch") -> null
                else -> "\"${call.arg("target")}\" isn't on screen."
            }
            Tools.TYPE_TEXT -> if (!says("type", "write", "enter", "input", "say", "put")) "Not a typing command." else null
            Tools.LONG_PRESS -> if (!says("long", "hold")) "Not a long press." else null
            Tools.ON_SCREEN -> if (!says("is there", "are there", "do we", "do you", "do i", "can you", "can i", "see", "where", "any", "have", "showing", "visible", "on screen", "on the screen")) "Not a question about the screen." else null
            Tools.DESCRIBE -> if (!says("screen", "see", "looking", "describe", "read", "page", "here", "what is this", "what's this")) "Not a question about the screen." else null
            Tools.REPEAT -> if (Fuzzy.normalize(step).split(' ').size > 4 && !ONLY_REPEATS.matches(Fuzzy.normalize(step))) "Too long for a repeat." else if (!says("again", "more", "repeat", "once", "keep going", "same", "twice", "thrice", "times")) "Not a repeat." else null
            Tools.DOUBLE_TAP -> if (!says("double")) "Not a double tap." else null
            Tools.ZOOM -> if (!says("zoom", "pinch", "bigger", "smaller")) "Not a zoom." else null
            Tools.SUBMIT -> if (!says("enter", "submit", "go", "return", "search it", "done")) "Not a submit command." else null
            Tools.CLEAR_TEXT -> if (!says("clear", "erase", "wipe", "empty", "delete", "remove")) "Not a clear command." else null
            Tools.SEARCH -> if (!says("search", "find", "look")) "Not a search command." else null
            Tools.SCROLL -> if (!says("scroll", "page down", "page up", "down", "up", "lower", "higher", "further", "more", "top", "bottom") ||
                says("refresh", "reload")) "Not a scroll command." else null
            Tools.SWIPE -> if (!says("swipe", "flick", "flip", "slide", "left", "right")) "Not a swipe command." else null
            Tools.GO_BACK -> if (!says("back", "previous", "return")) "Not a back command." else null
            Tools.GO_HOME -> if (!says("home", "main screen", "desktop")) "Not a home command." else null
            Tools.CLOSE_APP -> if (!says("close", "quit", "exit", "kill", "shut", "stop", "dismiss", "end")) "Not a close command." else null
            Tools.SYSTEM -> if (!says("recent", "switcher", "overview", "notification", "quick", "lock", "screenshot", "screen shot")) "Not a system command." else null
            else -> "Unknown action ${call.name}."
        }
    }

    /**
     * If the words name exactly one direction, that direction wins: Needle 2
     * answered "scroll a little lower" with scroll(up). Words are evidence;
     * the model's enum pick is a guess.
     */
    private fun groundDirection(call: ToolCall, step: String): ToolCall {
        if (call.name != Tools.SCROLL && call.name != Tools.SWIPE) return call
        val w = Fuzzy.normalize(step)
        val said = buildSet {
            if (Regex("\\b(down|lower|below|further|next|bottom)\\b").containsMatchIn(w)) add("down")
            if (Regex("\\b(up|higher|above|top|earlier)\\b").containsMatchIn(w)) add("up")
            if (call.name == Tools.SWIPE && Regex("\\bleft\\b").containsMatchIn(w)) add("left")
            if (call.name == Tools.SWIPE && Regex("\\bright\\b").containsMatchIn(w)) add("right")
        }
        val dir = said.singleOrNull() ?: return call
        return if (call.arg("direction") == dir) call else call.copy(args = call.args + ("direction" to dir))
    }

    // ------------------------------------------------------------------ act + verify

    private data class Result(val ok: Boolean, val message: String, val outcome: String)

    private fun act(ctx: Context, call: ToolCall, before: Screen, svc: AgentService?, ui: AgentUi): Result {
        return when (call.name) {
            Tools.OPEN_APP -> openApp(ctx, call.arg("app"), svc, ui)
            Tools.GO_HOME -> {
                if (!svc!!.home()) return Result(false, "Couldn't go home.", "action_failed")
                svc.waitForIdle(); Result(true, "Home.", "ok")
            }
            Tools.GO_BACK -> {
                if (!svc!!.back()) return Result(false, "Couldn't go back.", "action_failed")
                svc.waitForIdle(); Result(true, "Back.", "ok")
            }
            Tools.SYSTEM -> {
                val a = call.arg("action")
                if (!svc!!.system(a)) return Result(false, "Android refused \"$a\".", "action_failed")
                svc.waitForIdle(); Result(true, a.replace('_', ' ').replaceFirstChar { it.uppercase() } + ".", "ok")
            }
            Tools.CLOSE_APP -> closeApp(svc!!, call.arg("app"), before)
            Tools.CLICK -> click(svc!!, call.arg("target"))
            Tools.TYPE_TEXT -> type(svc!!, call.arg("text"), before)
            Tools.CLEAR_TEXT -> clearText(svc!!, before)
            Tools.SUBMIT -> submit(svc!!, before)
            Tools.ON_SCREEN -> onScreen(svc!!, call.arg("thing"), before, ui)
            Tools.DESCRIBE -> describe(ctx, svc!!, before, ui)
            Tools.LONG_PRESS -> {
                val spot = locate(svc!!, call.arg("target"))
                    ?: return Result(false, "Couldn't find \"${call.arg("target")}\" on screen.", "target_missing")
                val ok = spot.element?.let { svc.longPress(it) } ?: svc.longPressAt(spot.x, spot.y)
                if (ok) Result(true, "Held \"${spot.label}\".", "ok").also { svc.waitForIdle() }
                else Result(false, "Long press failed.", "action_failed")
            }
            Tools.DOUBLE_TAP -> {
                val m = svc!!.resources.displayMetrics
                val spot = call.arg("target").takeIf { it.isNotBlank() }?.let { locate(svc, it) }
                val x = spot?.x ?: (m.widthPixels / 2f)
                val y = spot?.y ?: (m.heightPixels / 2f)
                if (svc.doubleTap(x, y)) Result(true, "Double-tapped.", "ok").also { svc.waitForIdle() } else Result(false, "Double tap failed.", "action_failed")
            }
            Tools.ZOOM -> if (svc!!.pinch(call.arg("direction") == "in")) Result(true, "Zoomed ${call.arg("direction")}.", "ok").also { svc.waitForIdle() }
                else Result(false, "Pinch failed.", "action_failed")
            Tools.SEARCH -> search(svc!!, call.arg("query"), before)
            Tools.SCROLL -> move(svc!!, Direction.parse(call.arg("direction"))!!, before, scroll = true)
            Tools.SWIPE -> move(svc!!, Direction.parse(call.arg("direction"))!!, before, scroll = false)
            else -> Result(false, "Unknown action.", "unknown")
        }
    }

    /** Spotlight search, then click the first result. Verified by the foreground package. */
    private fun openApp(ctx: Context, name: String, svc: AgentService?, ui: AgentUi): Result {
        ui.spotlight(name)
        val m = AppIndex.best(name) ?: return Result(false, "No app called \"$name\".", "no_app")
        AppIndex.launch(svc ?: ctx, m.app)
        if (svc == null) return Result(true, "Opened ${m.app.label}.", "ok_unverified")
        val deadline = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < deadline) {
            if (svc.screen().pkg == m.app.pkg) { svc.waitForIdle(); return Result(true, "Opened ${m.app.label}.", "ok") }
            SystemClock.sleep(150)
        }
        return Result(false, "${m.app.label} didn't come to the front.", "verify_failed")
    }

    /**
     * Android has no public call to remove another app's task, so this is the
     * user's own gesture, driven by direct calls where they exist:
     *   Recents (global action) → swipe the app's card up → Home (global action)
     *   → killBackgroundProcesses(pkg), which ends the now-backgrounded process.
     */
    private fun closeApp(svc: AgentService, name: String, before: Screen): Result {
        val app = if (name.isNotBlank()) AppIndex.best(name)?.takeIf { it.score >= 0.6 }?.app
                  else AppIndex.byPackage(before.pkg)
        app ?: return Result(false, if (name.isBlank()) "No app is open." else "No app called \"$name\".", "no_app")
        // Never close ourselves: that would kill the listener.
        if (app.pkg == svc.packageName) return Result(false, "That's me; I stay open.", "self")

        if (!svc.system("recents")) return Result(false, "Couldn't open recent apps.", "action_failed")
        svc.waitForIdle(3000, 500)
        val wasCurrent = before.pkg == app.pkg

        // Find the app's card; the current app is the centred one. Older cards are to the left.
        var screen = svc.screen()
        var card = screen.find(app.label)?.element
        var swipes = 0
        while (card == null && !wasCurrent && swipes < 6) {
            svc.swipe(Direction.RIGHT); svc.waitForIdle(1500, 300)
            screen = svc.screen(); card = screen.find(app.label)?.element; swipes++
        }
        val m = svc.resources.displayMetrics
        val (x, y) = when {
            card != null -> card.bounds.exactCenterX() to card.bounds.exactCenterY()
            // Unlabelled card: the centred one is the current app, unless it's ours.
            wasCurrent && screen.find("Needle")?.element?.bounds?.contains(m.widthPixels / 2, m.heightPixels / 2) != true ->
                m.widthPixels / 2f to m.heightPixels / 2f
            wasCurrent -> { svc.home(); return Result(false, "Couldn't find ${app.label} in recent apps.", "not_found") }
            else -> { svc.home(); return Result(false, "${app.label} isn't in recent apps; it's not open.", "not_running") }
        }
        svc.fling(x, y, x, m.heightPixels * 0.04f)
        svc.waitForIdle(2000, 400)
        val gone = svc.screen().find(app.label)?.element?.let { it.bounds.centerY() < 0 } ?: true
        svc.home()
        svc.waitForIdle()
        svc.killBackground(app.pkg)
        return if (gone) Result(true, "Closed ${app.label}.", "ok")
        else Result(true, "Swiped ${app.label} away (couldn't confirm the card is gone).", "ok_unverified")
    }

    /** Find the target, scrolling down up to three times if it isn't visible yet. */
    /** Something on screen to act on: an accessibility element, or a point Mirage saw. */
    class Spot(val label: String, val x: Float, val y: Float, val element: com.needle.launcher.a11y.UiElement?, val via: String)

    /**
     * Accessibility + Mirage, in order of trust:
     *  1. the accessibility tree (text, icon names, positions like "first link", corners)
     *  2. the app's ⋮ menu
     *  3. further down the list (up to 3 scrolls)
     *  4. Mirage on a screenshot: written text and objects by how they look,
     *     each with coordinates, for canvases, games, web content and unlabeled icons.
     */
    fun locate(svc: AgentService, target: String): Spot? = locateInner(svc, target).also {
        com.needle.launcher.ui.DebugLog.add(it?.let { s -> "found \"${s.label.take(28)}\" via ${s.via} @${s.x.toInt()},${s.y.toInt()}" } ?: "not found: \"$target\" (tree, mirage, zoom)")
    }

    private fun locateInner(svc: AgentService, target: String): Spot? {
        if (com.needle.launcher.ui.Prefs.locator(svc) == "mirage") {
            // Experiment: vision first; tree only when Mirage can't see it.
            com.needle.launcher.vision.Vision.find(svc, target)?.let { return Spot(it.label, it.x, it.y, null, "mirage") }
        }
        // Look only, never act: no opening menus, no scrolling. If it isn't on
        // screen, say so; the user guides ("open the menu", "scroll down").
        // "tap 3" while the names are shown: the thing tagged #3.
        Regex("^(?:number\\s+|#\\s*)?(\\d{1,3}|[a-z]+)$").matchEntire(Fuzzy.normalize(target))?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: TAG_WORDS.indexOf(m.groupValues[1]).takeIf { it > 0 }
            n?.let { com.needle.launcher.ui.NameTags.numbered[it] }?.let { r ->
                return Spot("#$n", r.exactCenterX(), r.exactCenterY(), null, "tag")
            }
        }
        val screen = svc.screen()
        // A bare number ("5", "five") is a key or date named that number, never a phone number or
        // price that happens to contain the digit.
        Regex("^(?:number\\s+)?(\\d{1,4}|[a-z]+)$").matchEntire(Fuzzy.normalize(target))?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: TAG_WORDS.indexOf(m.groupValues[1]).takeIf { it >= 0 } ?: return@let
            // Keys are named "5", "5,JKL" or, on some phones, "five J K L".
            val word = TAG_WORDS.getOrNull(n)?.let { "|$it" } ?: ""
            val key = Regex("^\\s*(?:$n$word)(?:\\b|$)(?![.:/\\d])", RegexOption.IGNORE_CASE)
            fun name(e: com.needle.launcher.a11y.UiElement) = e.label.substringBefore(" · ").ifBlank { e.text }.trim()
            val hit = screen.elements.filter { it.clickable && name(it).length <= 16 && key.containsMatchIn(name(it)) }
                .minByOrNull { name(it).length } ?: return null
            return Spot(hit.label, hit.bounds.exactCenterX(), hit.bounds.exactCenterY(), hit, "tree")
        }
        screen.find(target)?.let { return Spot(it.element.label, it.element.bounds.exactCenterX(), it.element.bounds.exactCenterY(), it.element, "tree") }
        // A known icon: straight to the zoom pass (a full-screen look never sees icons; each pass costs ~0.5–2 s).
        if (!com.needle.launcher.vision.Vision.isIcon(target))
            com.needle.launcher.vision.Vision.find(svc, target)?.let { return Spot(it.label, it.x, it.y, null, "mirage") }
        com.needle.launcher.vision.Vision.zoomFind(svc, target, screen)?.let { return Spot(it.label, it.x, it.y, null, "mirage-zoom") }
        return null
    }

    /** What the user confirmed, on which screen: the click right after taps only that. */
    private class Checked(val target: String, val spot: Spot?, val signature: Int?)
    @Volatile private var checked: Checked? = null

    private fun click(svc: AgentService, target: String): Result {
        val before = svc.screen()
        val pre = checked?.takeIf { it.target == target }; checked = null
        val spot = when {
            pre == null -> locate(svc, target)
            // Same screen as when confirmed: tap exactly what was confirmed.
            before.signature == pre.signature -> pre.spot
            // The screen moved under the question: only the same thing, near the same place.
            else -> locate(svc, target)?.takeIf { now ->
                val was = pre.spot ?: return@takeIf false
                now.label == was.label && kotlin.math.abs(now.x - was.x) < 48 && kotlin.math.abs(now.y - was.y) < 48
            } ?: return Result(false, "The screen changed after you confirmed; not tapping.", "stale_confirm")
        } ?: return Result(false, "Couldn't find \"$target\" on screen.", "target_missing")
        val ok = spot.element?.let { svc.click(it) } ?: svc.tap(spot.x, spot.y)
        if (!ok) return Result(false, "Tapping \"${spot.label}\" failed.", "action_failed")
        svc.waitForIdle()
        val changed = svc.awaitChange(before.signature).signature != before.signature
        val where = if (spot.via == "mirage") " (seen at ${spot.x.toInt()},${spot.y.toInt()})" else ""
        // A toggle or a send can legitimately leave the visible labels unchanged: warn, don't fail.
        return Result(true, "Tapped \"${spot.label}\"$where" + if (changed) "." else " (screen looks the same).",
            if (changed) "ok" else "ok_nochange")
    }

    private fun submit(svc: AgentService, before: Screen): Result {
        val field = before.input() ?: return Result(false, "No text field on screen.", "no_input")
        if (!svc.submit(field)) return Result(false, "Couldn't press enter.", "action_failed")
        svc.waitForIdle()
        return Result(true, "Submitted.", "ok")
    }

    private fun clearText(svc: AgentService, before: Screen): Result {
        val field = before.input() ?: return Result(false, "No text field on screen.", "no_input")
        if (!svc.type(field, "")) return Result(false, "Couldn't clear \"${field.label}\".", "action_failed")
        svc.waitForIdle(800, 150)
        return Result(true, "Cleared.", "ok")
    }

    private fun type(svc: AgentService, said: String, before: Screen): Result {
        val text = spokenDigits(said)
        val field = before.input() ?: return Result(false, "No text field on screen.", "no_input")
        if (!svc.type(field, text)) {
            // Web pages often refuse typed text until the box has been tapped.
            svc.click(field); svc.waitForIdle(800, 150)
            val now = svc.screen().input() ?: field
            if (!svc.type(now, text)) return Result(false, "Couldn't type into \"${field.label}\".", "action_failed")
        }
        svc.waitForIdle(1500, 250)
        val landed = svc.screen().elements.any { it.editable && Fuzzy.normalize(it.text).contains(Fuzzy.normalize(text)) }
        return if (landed) Result(true, "Typed \"$text\".", "ok")
        else Result(false, "Typed, but the text didn't show up in the field.", "verify_failed")
    }

    /** Search = tap the app's search affordance (if the field isn't already there), then type. */
    private fun search(svc: AgentService, query: String, before: Screen): Result {
        // Chrome: open the results straight away, in the same tab each time. Its own address
        // bar hides on a results page, and the page's search box refuses typed text.
        if (before.pkg == CHROME) {
            val url = "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query, "UTF-8")
            val ok = runCatching {
                svc.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .setPackage(CHROME)
                    .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, svc.packageName)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (!ok) return Result(false, "Couldn't search in Chrome.", "action_failed")
            svc.waitForIdle(1500, 250)
            return Result(true, "Searched for \"$query\".", "ok")
        }
        var screen = before
        if (screen.input() == null) {
            val icon = screen.find("search") ?: return Result(false, "This screen has no search.", "no_search")
            svc.click(icon.element)
            svc.waitForIdle()
            screen = svc.screen()
        }
        val typed = type(svc, query, screen)
        if (!typed.ok) return typed
        // A search is typed AND submitted: "search for cats" shows results, not just a filled box.
        svc.screen().input()?.let { svc.submit(it); svc.waitForIdle() }
        return Result(true, "Searched for \"$query\".", "ok")
    }

    private fun move(svc: AgentService, dir: Direction, before: Screen, scroll: Boolean): Result {
        val ok = if (scroll) svc.scroll(dir, before.scrollable()) else svc.swipe(dir)
        if (!ok) return Result(false, "The ${if (scroll) "scroll" else "swipe"} didn't go through.", "action_failed")
        svc.waitForIdle()
        val moved = svc.awaitChange(before.signature).signature != before.signature
        val verb = if (scroll) "Scrolled" else "Swiped"
        return Result(true, if (moved) "$verb ${dir.name.lowercase()}." else "$verb ${dir.name.lowercase()} (nothing moved; end of list?).",
            if (moved) "ok" else "ok_nochange")
    }

    // ------------------------------------------------------------------ confirm + log

    /** The trimmed (≤1k token) hierarchy each step saw: files/screens/step-N.xml. */
    private fun saveScreen(ctx: Context, n: Int, screen: Screen) {
        runCatching {
            val dir = File(ctx.filesDir, "screens").apply { mkdirs() }
            if (n == 1) dir.listFiles()?.forEach { it.delete() }
            File(dir, "step-$n.xml").writeText(screen.toXml(1000))
        }
    }

    private fun askConfirm(ui: AgentUi, question: String): Boolean {
        val latch = CountDownLatch(1)
        var yes = false
        ui.confirm(question) { yes = it; latch.countDown() }
        // No answer in 20 s is a no.
        return latch.await(20, TimeUnit.SECONDS) && yes
    }

    /**
     * One JSON line per decision. With no cloud fallback the person is the
     * escalation target, so every declined or failed step is a labelled row for
     * fine-tuning Needle later (`needle finetune`).
     */
    private fun log(ctx: Context, step: String, call: ToolCall?, outcome: String) {
        runCatching {
            val line = JSONObject()
                .put("t", System.currentTimeMillis())
                .put("step", step)
                .put("tool", call?.name)
                // What was typed stays out of the log: it can be a message, an address, anything private.
                .put("args", call?.args?.let { a -> JSONObject(if (call.name == Tools.TYPE_TEXT) a.mapValues { "<${it.value.length} chars>" } else a) })
                .put("source", call?.source)
                .put("confidence", call?.confidence)
                .put("outcome", outcome)
            File(ctx.filesDir, "decisions.jsonl").appendText(line.toString() + "\n")
        }
    }
}
