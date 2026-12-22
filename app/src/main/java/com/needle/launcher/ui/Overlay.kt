package com.needle.launcher.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.agent.Agent
import com.needle.launcher.agent.AgentUi
import com.needle.launcher.apps.Fuzzy
import com.needle.launcher.voice.Voice

/**
 * Say it, it happens. The only UI is [VoiceBar], pinned to the top of every
 * screen by the accessibility service (TYPE_ACCESSIBILITY_OVERLAY needs no
 * "draw over apps" permission).
 *
 * The microphone listens continuously while the bar is on. Every finished
 * phrase is a command, unless "require wake word" is set. While a command is
 * running, only "stop" / "cancel" and the answers to a confirmation count.
 *
 * Tap the bar: pause / resume listening. Long-press: type a command instead.
 */
class Overlay(private val svc: AgentService) {

    private val wm = svc.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val bar = VoiceBar(svc)
    private var attached = false
    private var paused = false
    private var pendingConfirm: ((Boolean) -> Unit)? = null

    private val google = Voice(
        svc,
        onPartial = ::partial,
        onFinal = ::final,
        onError = { msg -> if (!Agent.running) bar.done(false, msg) },
        onLevel = { bar.level(it) },
        onMissed = { missed("didn't catch that — say it again") },
    )
    private val whistle = com.needle.launcher.voice.WhistleVoice(svc, onPartial = ::partial, onFinal = ::final, onLevel = { bar.level(it) })

    /**
     * On-device Whistle only: no Google recogniser, so no beeps, no network,
     * no restarts. (The Google class is never started; constructing it only
     * gives back any sound an older build left muted.)
     */
    private val sherpa = com.needle.launcher.voice.SherpaVoice(svc, onPartial = ::partial, onFinal = ::final, onLevel = { bar.level(it) })
    private val voice: com.needle.launcher.voice.SpeechInput get() = sherpa

    init {
        // Whistle loads in the background: start listening the moment it's ready.
        com.needle.launcher.engine.NeedleEngine.onStateChange { main.post { if (Agent.running.not()) resume() } }
    }

    private val lp = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(4) }

    /** Debug strip under the bar: the last few things Needle did. Not touchable. */
    private val strip = android.widget.TextView(svc).apply {
        setTextColor(0xFFE6E6E6.toInt())
        textSize = 11f
        typeface = android.graphics.Typeface.MONOSPACE
        setPadding(dp(10), dp(6), dp(10), dp(6))
        maxWidth = (svc.resources.displayMetrics.widthPixels * 0.94).toInt()
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0xCC111111.toInt()) }
        text = "debug: waiting…"
    }
    /** The written answer to a question ("Yes — “Wi-Fi”, top left"). Always shown, whatever the bar settings. */
    private val answerCard = android.widget.TextView(svc).apply {
        setTextColor(0xFF0B1B3A.toInt())
        textSize = 15f
        setPadding(dp(12), dp(8), dp(12), dp(8))
        maxWidth = (svc.resources.displayMetrics.widthPixels * 0.94).toInt()
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xF2FFFFFF.toInt()); setStroke(dp(2), 0xFF3D5AFE.toInt()) }
        visibility = android.view.View.GONE
    }
    private var answerSeq = 0

    fun showAnswer(text: String) = main.post {
        val seq = ++answerSeq
        answerCard.text = "💬 $text"
        answerCard.visibility = android.view.View.VISIBLE
        refreshPanel()
        // Long enough to read: ~1 s per 12 characters, 4–12 s; the next command replaces it.
        main.postDelayed({ if (seq == answerSeq) { answerCard.visibility = android.view.View.GONE; refreshPanel() } },
            (text.length * 85L).coerceIn(4000L, 12000L))
    }

    /** Outline [r] for 1.5 s: where the answer points. */
    fun highlight(r: android.graphics.Rect) = main.post {
        val v = android.view.View(svc).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(0x223D5AFE); setStroke(dp(3), 0xFF3D5AFE.toInt()) }
        }
        val p = WindowManager.LayoutParams(r.width() + dp(8), r.height() + dp(8),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = r.left - dp(4); y = r.top - dp(4) }
        runCatching { wm.addView(v, p) }
        main.postDelayed({ runCatching { wm.removeView(v) } }, 1500)
    }

    /** What was done (✓/✗), what's running (▶), what's waiting (⏳). */
    private val actions = android.widget.TextView(svc).apply {
        setTextColor(0xFFFFFFFF.toInt())
        textSize = 13f
        setPadding(dp(10), dp(6), dp(10), dp(6))
        maxWidth = (svc.resources.displayMetrics.widthPixels * 0.94).toInt()
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0xE61B5E20.toInt()) }
        visibility = android.view.View.GONE
    }
    private val panel = android.widget.LinearLayout(svc).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        // WRAP_CONTENT explicitly: the default for a vertical layout is MATCH_PARENT, which in a
        // wrap-content window collapses every row to the narrowest child's width.
        val wrap = { android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT) }
        addView(answerCard, wrap())
        addView(actions, wrap())
        addView(android.view.View(svc), android.widget.LinearLayout.LayoutParams(dp(4), dp(4)))
        addView(strip, wrap())
    }

    // ------------------------------------------------------------------ queue

    private class Action(val command: String, var mark: String, var note: String = "")
    private val history = ArrayDeque<Action>()   // finished, newest last
    private val queue = ArrayDeque<String>()     // waiting to run
    private var current: Action? = null
    private var hearing: String? = null           // words heard while busy, not yet final

    /** Heard something but did nothing with it: show it for 2.5 s instead of a silent "Listening…". */
    private var note: String? = null
    private var noteSeq = 0
    private fun missed(what: String) = main.post {
        val seq = ++noteSeq
        note = what; hearing = null; renderActions()
        if (!Agent.running && current == null) bar.heard("🤷 $what")
        main.postDelayed({ if (seq == noteSeq) { note = null; renderActions() } }, 2500)
    }

    private fun renderActions() {
        val lines = history.map { "${it.mark} ${it.command}${if (it.note.isNotBlank()) " — ${it.note}" else ""}" } +
            listOfNotNull(current?.let { "▶ ${it.command}${if (it.note.isNotBlank()) " · ${it.note}" else ""}" }) +
            (if (queue.isEmpty()) listOf("⏳ queue: empty") else listOf("⏳ queue (${queue.size}):") + queue.mapIndexed { i, q -> "   ${i + 1}. $q" }) +
            listOfNotNull(hearing?.let { "🎙 $it…" }, note?.let { "🤷 $it" })
        actions.text = lines.joinToString("\n")
        actions.visibility = if (!Prefs.showActions(svc)) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun finish(ok: Boolean, note: String) {
        current?.let { it.mark = if (ok) "✓" else "✗"; it.note = if (ok && note.trim().trimEnd('.').equals("done", true)) "" else note; history.addLast(it) }
        current = null
        while (history.size > 4) history.removeFirst()
        renderActions()
        // Next queued command, once the screen has settled.
        if (queue.isNotEmpty()) main.postDelayed({ if (!Agent.running && current == null && queue.isNotEmpty()) run(queue.removeFirst()) }, 100)
    }

    private val stripLp = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }

    /** Follows the voice bar until dragged on its own; then stays put. */
    private fun placeStrip() {
        if (!attached) return
        val px = Prefs.panelX(svc)
        if (px != Int.MIN_VALUE) { stripLp.x = px; stripLp.y = Prefs.panelY(svc) }
        else { stripLp.x = lp.x; stripLp.y = lp.y + maxOf(bar.height, dp(44)) + dp(6) }
        runCatching { wm.updateViewLayout(panel, stripLp) }
    }

    /** Apply the show/hide settings for the two parts of the panel. */
    fun refreshPanel() = main.post {
        strip.visibility = if (Prefs.showDebug(svc)) android.view.View.VISIBLE else android.view.View.GONE
        renderActions()
        panel.visibility = if (Prefs.showDebug(svc) || Prefs.showActions(svc) || answerCard.visibility == android.view.View.VISIBLE) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** Drag the panel anywhere; double-tap it to snap back under the voice bar. */
    private inner class PanelDrag : android.view.View.OnTouchListener {
        private val slop = android.view.ViewConfiguration.get(svc).scaledTouchSlop
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0
        private var dragging = false; private var lastTap = 0L
        override fun onTouch(v: android.view.View, e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = stripLp.x; startY = stripLp.y; dragging = false }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val m = svc.resources.displayMetrics
                        stripLp.x = (startX + dx).toInt().coerceIn(-m.widthPixels / 2, m.widthPixels / 2)
                        stripLp.y = (startY + dy).toInt().coerceIn(0, m.heightPixels - v.height)
                        wm.updateViewLayout(panel, stripLp)
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (dragging) Prefs.setPanelPosition(svc, stripLp.x, stripLp.y)
                    else {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastTap < 350) { Prefs.setPanelPosition(svc, Int.MIN_VALUE, -1); placeStrip() }
                        lastTap = now
                    }
                    dragging = false
                }
            }
            return true
        }
    }

    init {
        // Pick the guess that is a command: exact rule match first, then anything command-like.
        google.pick = { alts ->
            com.needle.launcher.voice.Hearing.choose(alts,
                exact = { com.needle.launcher.agent.RuleRouter().route(it, svc.screen()) != null },
                plausible = { Agent.looksLikeCommand(it) })
        }
    }

    private val tags = NameTags(svc, wm)

    /** The screen changed: names, if shown, follow it. Any thread. */
    fun screenChanged(s: com.needle.launcher.a11y.Screen) = main.post { if (tags.shown) tags.show(s) }

    /** While Needle touches the screen under the bar or panel, they let touches through. Main thread. */
    fun passThrough(on: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        for ((v, p) in listOf(bar to lp, panel to stripLp)) {
            p.flags = if (on) p.flags or f else p.flags and f.inv()
            if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, p) }
        }
    }

    /** Where our own bar and panel are on screen: Mirage must not read (and tap) our own text. */
    fun ownRects(): List<android.graphics.Rect> = listOf(bar, panel).filter { it.isShown }.map { v ->
        val p = IntArray(2).also { v.getLocationOnScreen(it) }
        android.graphics.Rect(p[0], p[1], p[0] + v.width, p[1] + v.height)
    }

    fun attach() {
        if (attached) return
        bar.onTap = ::togglePause
        bar.onLongPress = ::startTyping
        bar.onTyped = { text -> stopTyping(); if (text.isEmpty()) resume() else run(text) }
        lp.x = Prefs.barX(svc); lp.y = Prefs.barY(svc, dp(4))
        bar.setOnTouchListener(DragToMove())
        wm.addView(bar, lp)
        stripLp.x = lp.x; stripLp.y = lp.y + dp(50)
        wm.addView(panel, stripLp)
        DebugLog.listener = { lines -> strip.text = lines.joinToString("\n") }
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeStrip() }
        panel.setOnTouchListener(PanelDrag())
        refreshPanel()
        attached = true
        // Always listening: a tap-pause lasts until the next restart, never longer.
        paused = false
        Prefs.setPaused(svc, false)
        svc.registerReceiver(screenOn, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON))
        main.postDelayed(watchdog, WATCHDOG_MS)
        resume()
    }

    private val screenOn = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) { voice.ensureAlive(0); refresh() }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (attached) {
                if (!paused && hasMic()) {
                    voice.ensureAlive()
                }
                main.postDelayed(this, WATCHDOG_MS)
            }
        }
    }

    fun detach() {
        main.removeCallbacks(watchdog)
        runCatching { svc.unregisterReceiver(screenOn) }
        google.destroy(); whistle.destroy(); sherpa.destroy()
        DebugLog.listener = null
        if (attached) { runCatching { wm.removeView(panel) }; runCatching { wm.removeView(bar) } }
        attached = false
    }

    /** Called when the app's settings screen returns (e.g. mic just granted). */
    fun refresh() = main.post { if (!paused && bar.state != VoiceBar.State.LISTENING && !Agent.running) resume() }

    /** Test hook: feed [text] through the same path as a recognised phrase. */
    fun hearWav(file: java.io.File) = whistle.hearWav(file)

    fun simulateHeard(text: String) = main.post {
        partial(text)
        main.postDelayed({ final(text) }, 600)
    }

    // ------------------------------------------------------------------ listening

    private fun hasMic() = svc.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun resume() {
        when {
            paused -> { google.stop(); whistle.stop(); sherpa.stop(); bar.idle("Paused · tap to listen") }
            !hasMic() -> bar.done(false, "Open Needle and allow the microphone")
            !voice.available -> bar.idle("Loading speech model…")
            else -> { bar.listening(); voice.start(continuous = true) }
        }
    }

    /**
     * Show the outcome briefly while ALREADY listening for the next command:
     * the recogniser restarts now, the ✓/✗ fades back to "Listening" on its own.
     */
    private var flashSeq = 0
    private fun flash(ok: Boolean, message: String) {
        val seq = ++flashSeq
        bar.done(ok, message)
        if (!paused && hasMic() && voice.available) voice.start(continuous = true)
        main.postDelayed({
            if (seq == flashSeq && !Agent.running && (bar.state == VoiceBar.State.DONE || bar.state == VoiceBar.State.FAILED)) resume()
        }, if (ok) 900 else 1400)
    }

    /**
     * Press and drag the bar anywhere; a tap or long-press without movement
     * still reaches the bar's own click handlers. Position is remembered.
     */
    private inner class DragToMove : android.view.View.OnTouchListener {
        private val slop = android.view.ViewConfiguration.get(svc).scaledTouchSlop
        private var downX = 0f; private var downY = 0f
        private var startX = 0; private var startY = 0
        private var dragging = false

        override fun onTouch(v: android.view.View, e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; dragging = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) {
                        dragging = true
                        v.cancelLongPress(); v.isPressed = false
                    }
                    if (dragging) {
                        val m = svc.resources.displayMetrics
                        lp.x = (startX + dx).toInt().coerceIn(-m.widthPixels / 2, m.widthPixels / 2)
                        lp.y = (startY + dy).toInt().coerceIn(0, m.heightPixels - v.height)
                        wm.updateViewLayout(bar, lp)
                        placeStrip()
                        return true
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        Prefs.setBarPosition(svc, lp.x, lp.y)
                        return true // swallow: a drag is not a tap
                    }
                }
            }
            return false // let click / long-click work as before
        }
    }

    private fun togglePause() {
        paused = !paused
        Prefs.setPaused(svc, paused)
        resume()
    }

    private fun partial(text: String) {
        com.needle.launcher.vision.Vision.lastCommandAt = System.currentTimeMillis() // user is speaking: hold background Mirage
        if (pendingConfirm != null) return
        val command = command(text) ?: text.trim()
        if (Agent.running || current != null) {
            // Listening never stops while acting: the live words on the bar, and next to the queue.
            hearing = command; renderActions()
            bar.live(command)
            return
        }
        // Live text, always: whether it is a command is decided on the final words, not here.
        bar.heard(command)
        // As the words come in, let Needle decide on them early (used only if the final words match).
        main.removeCallbacks(guessSoon)
        guessWords = command
        main.postDelayed(guessSoon, 20)
    }

    private var guessWords = ""
    private val guessSoon = Runnable {
        // Not on unfinished words ("search for weather in"): on a slow phone a guess on them
        // only makes the real command wait behind it.
        if (!Agent.running && current == null && !com.needle.launcher.voice.SherpaVoice.DANGLING.containsMatchIn(guessWords) &&
            Agent.looksLikeCommand(guessWords)) Agent.speculate(svc, guessWords)
    }

    private fun final(text: String) {
        val said = Fuzzy.normalize(text)
        if (hearing != null) { hearing = null; renderActions() }

        // A pending "Tap Send?" is answered by voice as well as by the buttons.
        pendingConfirm?.let { answer ->
            when {
                YES.containsMatchIn(said) -> answer(true)
                NO.containsMatchIn(said) -> answer(false)
            }
            return
        }
        NAMES.matchEntire(said)?.let { m ->
            if (m.groupValues[1] in setOf("show", "turn on")) tags.show(svc.screen()) else tags.hide()
            flash(true, said); return
        }
        PANEL.matchEntire(said)?.let { m ->
            val on = m.groupValues[1] in setOf("show", "turn on")
            if (m.groupValues[2].startsWith("action")) Prefs.setShowActions(svc, on) else Prefs.setShowDebug(svc, on)
            refreshPanel(); flash(true, said); return
        }
        if (STOP.matches(said)) {
            DebugLog.add("heard \"$text\": stopping, ${queue.size} queued dropped")
            queue.clear(); if (Agent.running) Agent.cancel()
            renderActions(); return
        }
        val command = command(text)
        DebugLog.add("heard \"$text\"")
        if (Agent.running || current != null) {
            // Busy: keep it for later instead of dropping it.
            if (command != null && Agent.looksLikeCommand(command)) {
                queue.addLast(command)
                DebugLog.add("queued \"$command\" (${queue.size} waiting)")
                renderActions()
            } else DebugLog.add("ignored while busy: doesn't sound like a command")
            return
        }
        if (command == null || !Agent.looksLikeCommand(command, svc.screen())) {
            DebugLog.add("ignored: doesn't sound like a command")
            missed("ignored “${text.take(40)}”")
            if (bar.state != VoiceBar.State.DONE && bar.state != VoiceBar.State.FAILED) bar.listening()
            return
        }
        run(command)
    }

    /** The command in [text]: all of it, or what follows the wake word when one is required. */
    private fun command(text: String): String? {
        val t = text.trim()
        if (!Prefs.requireWake(svc)) return t.ifEmpty { null }
        val wake = Fuzzy.normalize(Prefs.wakeWord(svc))
        val said = Fuzzy.normalize(t)
        for (p in listOf("hey $wake", "ok $wake", "okay $wake", wake)) {
            if (said.startsWith("$p ")) return said.removePrefix(p).trim().ifEmpty { null }
        }
        return null
    }

    // ------------------------------------------------------------------ running

    private fun run(command: String) {
        current = Action(command, "▶"); renderActions()
        bar.running(command)
        if (!Agent.run(svc, command, ui(command))) { queue.addFirst(command); current = null; renderActions() }
    }

    private fun ui(command: String) = object : AgentUi {
        override fun status(text: String) { main.post {
            if (pendingConfirm == null) bar.running(command, text.substringAfter("] ").substringBefore(" → "))
            current?.let { a ->
                val n = text.substringAfter("] ").substringBefore(" → ").take(40)
                a.note = if (Fuzzy.normalize(n) == Fuzzy.normalize(a.command)) "" else n
                renderActions()
            }
        } }
        override fun confirm(question: String, answer: (Boolean) -> Unit) {
            main.post {
                // Buttons and voice share one answer; whichever comes first wins.
                var answered = false
                val once: (Boolean) -> Unit = { yes ->
                    if (!answered) { answered = true; pendingConfirm = null; bar.running(command); answer(yes) }
                }
                pendingConfirm = once
                bar.confirm(question, once)
            }
        }
        override fun answer(text: String) { showAnswer(text); main.post { current?.let { it.note = text.lineSequence().first().take(50) } } }
        override fun highlight(bounds: android.graphics.Rect) { this@Overlay.highlight(bounds) }
        override fun ignored(reason: String) {
            main.post { pendingConfirm = null; flash(false, "Not understood"); finish(false, "not understood") }
        }
        override fun done(ok: Boolean, text: String) {
            main.post {
                pendingConfirm = null
                val note = current?.note.orEmpty()
                val answeredQ = note.startsWith("Yes") || note.startsWith("No")
                flash(ok, if (ok) (if (answeredQ) note.substringBefore(" —") else command) else text)
                finish(ok, if (answeredQ) note else if (ok) text.take(40) else text.take(50))
            }
        }
    }

    // ------------------------------------------------------------------ typing fallback

    private fun startTyping() {
        google.stop(); whistle.stop(); sherpa.stop()
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        wm.updateViewLayout(bar, lp)
        bar.typing()
    }

    private fun stopTyping() {
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        wm.updateViewLayout(bar, lp)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), svc.resources.displayMetrics).toInt()

    private companion object {
        const val WATCHDOG_MS = 5_000L
        val YES = Regex("^(yes|yeah|yep|yup|confirm|do it|ok|okay|sure|send it|go ahead)\\b")
        val STOP = Regex("^(stop|cancel|stop it|stop that|cancel that|cancel all|clear queue|clear the queue|never mind|nevermind)$")
        val NAMES = Regex("^(show|hide|turn on|turn off|remove|clear)\\s+(?:the\\s+|all\\s+(?:the\\s+)?)?(?:names|labels|numbers|tags|icon names|button names)$")
        val PANEL = Regex("^(show|hide|turn on|turn off)\\s+(?:the\\s+)?(debug|actions?|log|logs)(?:\\s+bar)?$")
        val NO = Regex("^(no|nope|cancel|stop|don t|dont|wait)\\b")
    }
}
