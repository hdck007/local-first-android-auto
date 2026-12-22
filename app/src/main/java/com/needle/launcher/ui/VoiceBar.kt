package com.needle.launcher.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The whole visible UI of the agent: one slim pill at the top of the screen.
 *
 *   listening  ● open whats app and sear…     (live words; the dot pulses with your voice)
 *   paused     ✦ Paused · tap to listen        (tap toggles · long-press: type)
 *   running    ◌ open whatsapp · Opened WhatsApp
 *   done       ✓ open whatsapp                 (green, then back to idle)
 *   failed     ✗ Couldn't find "mom"          (red)
 *   confirm    Tap "Send"?   [Yes] [No]
 *
 * Main thread only.
 */
@SuppressLint("SetTextI18n", "ViewConstructor")
class VoiceBar(ctx: Context) : LinearLayout(ctx) {

    enum class State { IDLE, LISTENING, RUNNING, DONE, FAILED, CONFIRM, TYPING }

    var state = State.IDLE; private set
    var onTap: () -> Unit = {}
    var onLongPress: () -> Unit = {}
    var onTyped: (String) -> Unit = {}

    private val dot = TextView(ctx)
    private val text = TextView(ctx)
    private val edit = EditText(ctx)
    private val yes = button("Yes", 0xFF00C853.toInt())
    private val no = button("No", 0xFFD50000.toInt())
    private val bg = GradientDrawable().apply { cornerRadius = dp(24).toFloat() }
    private var answer: ((Boolean) -> Unit)? = null
    private var spinner: ValueAnimator? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(10), dp(12), dp(10))
        background = bg
        elevation = dp(6).toFloat()
        minimumWidth = dp(160)

        dot.apply { textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        text.apply {
            setTextColor(Color.WHITE); textSize = 15f
            maxLines = 2; ellipsize = TextUtils.TruncateAt.START // newest words stay visible
            setPadding(dp(10), 0, dp(4), 0)
        }
        edit.apply {
            setTextColor(Color.WHITE); setHintTextColor(0x99FFFFFF.toInt()); textSize = 15f
            hint = "Type a command"; setSingleLine(); imeOptions = EditorInfo.IME_ACTION_GO
            background = null; visibility = GONE
            setOnEditorActionListener { _, _, _ ->
                val t = text.toString().trim(); setText("")
                onTyped(t); true
            }
        }
        addView(dot, LayoutParams(dp(22), dp(22)))
        addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(edit, LayoutParams(dp(220), LayoutParams.WRAP_CONTENT))
        addView(yes); addView(no)
        yes.setOnClickListener { reply(true) }
        no.setOnClickListener { reply(false) }

        setOnClickListener { if (state != State.CONFIRM && state != State.TYPING && state != State.RUNNING) onTap() }
        setOnLongClickListener { onLongPress(); true }
        contentDescription = "Needle voice bar"
        idle()
    }

    // ------------------------------------------------------------------ states

    fun idle(message: String = "Tap to speak") = show(State.IDLE, "✦", message, BG_IDLE)

    /** Waiting for words: no "Listening…" label, the words themselves appear here as you speak. */
    fun listening() = show(State.LISTENING, "●", "🎙", BG_LISTEN)

    /** Words being spoken while a command runs: shown over its status; the status is in the actions bar. */
    fun live(words: String) { text.text = "🎙 $words" }

    /** Live words while you speak. */
    fun heard(words: String) {
        if (state != State.LISTENING) listening()
        text.text = words
    }

    /** The mic level, roughly -2..10 dB: the dot grows with your voice. */
    fun level(db: Float) {
        if (state != State.LISTENING) return
        val s = 1f + ((db + 2f) / 12f).coerceIn(0f, 1f) * 0.7f
        dot.scaleX = s; dot.scaleY = s
    }

    fun running(command: String, step: String? = null) {
        show(State.RUNNING, "◌", if (step.isNullOrBlank()) command else "$command · $step", BG_RUN)
        spinner = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { dot.rotation = it.animatedValue as Float }
            start()
        }
    }

    fun done(ok: Boolean, message: String) =
        if (ok) show(State.DONE, "✓", message, BG_OK) else show(State.FAILED, "✗", message, BG_FAIL)

    fun confirm(question: String, onAnswer: (Boolean) -> Unit) {
        answer = onAnswer
        show(State.CONFIRM, "?", question, BG_RUN)
        yes.visibility = VISIBLE; no.visibility = VISIBLE
    }

    fun typing() {
        show(State.TYPING, "⌨", "", BG_IDLE)
        text.visibility = GONE
        edit.visibility = VISIBLE
        edit.requestFocus()
    }

    // ------------------------------------------------------------------ internals

    private fun reply(v: Boolean) {
        val a = answer; answer = null
        yes.visibility = GONE; no.visibility = GONE
        a?.invoke(v)
    }

    private fun show(s: State, icon: String, msg: String, color: Int) {
        spinner?.cancel(); spinner = null
        dot.rotation = 0f; dot.scaleX = 1f; dot.scaleY = 1f
        state = s
        dot.text = icon
        text.text = msg
        text.visibility = VISIBLE
        edit.visibility = if (s == State.TYPING) VISIBLE else GONE
        if (s != State.CONFIRM) { yes.visibility = GONE; no.visibility = GONE }
        bg.setColor(color)
    }

    private fun button(label: String, color: Int) = Button(context).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); textSize = 13f
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(16).toFloat() }
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(dp(14), dp(6), dp(14), dp(6))
        visibility = GONE
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val BG_IDLE = 0xE6121218.toInt()
        private const val BG_LISTEN = 0xF03D5AFE.toInt()
        private const val BG_RUN = 0xF0263238.toInt()
        private const val BG_OK = 0xF000A152.toInt()
        private const val BG_FAIL = 0xF0C62828.toInt()
    }
}
