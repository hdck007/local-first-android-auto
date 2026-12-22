package com.needle.launcher.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.WindowManager
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.a11y.Screen

/**
 * "show names": a tag on every tappable thing with the name you can say to tap it.
 * Things the app left unnamed get a number instead ("tap 3"). The layer never takes
 * touches; it follows the screen until "hide names".
 */
class NameTags(private val svc: AgentService, private val wm: WindowManager) {

    private data class Tag(val text: String, val bounds: Rect, val number: Boolean)

    private var tags: List<Tag> = emptyList()
    val shown get() = view.isAttachedToWindow

    private val density = svc.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE63D5AFE.toInt() }
    private val numberFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6D84315.toInt() }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = 0x993D5AFE.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 11 * density; isFakeBoldText = true }

    private val view = object : View(svc) {
        override fun onDraw(c: Canvas) {
            val origin = IntArray(2).also { getLocationOnScreen(it) }
            val pad = 3 * density
            for (t in tags) {
                val b = RectF(t.bounds).apply { offset(-origin[0].toFloat(), -origin[1].toFloat()) }
                c.drawRoundRect(b, 4 * density, 4 * density, outline)
                val w = text.measureText(t.text) + 2 * pad
                val h = text.textSize + 2 * pad
                val x = b.left.coerceIn(0f, (width - w).coerceAtLeast(0f))
                val y = b.top.coerceIn(0f, (height - h).coerceAtLeast(0f))
                c.drawRoundRect(RectF(x, y, x + w, y + h), 4 * density, 4 * density, if (t.number) numberFill else fill)
                c.drawText(t.text, x + pad, y + pad - text.ascent(), text)
            }
        }
    }

    private val lp = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    )

    /** Main thread. */
    fun show(screen: Screen) {
        val w = svc.resources.displayMetrics.widthPixels
        val h = svc.resources.displayMetrics.heightPixels
        val all = screen.elements.filter { (it.clickable || it.editable) && !it.bounds.isEmpty && it.bounds.width() * it.bounds.height() < w * h * 0.6 }
            .distinctBy { it.bounds.flattenToString() }
        // A row that holds other tappable things is tagged through them, not on top of them.
        // A named box with a small button inside (a search bar with an avatar) keeps its own tag.
        val leaves = all.filter { outer ->
            val inner = all.filter { it !== outer && outer.bounds.contains(it.bounds) && it.bounds != outer.bounds }
            inner.isEmpty() || (outer.label.isNotBlank() &&
                inner.sumOf { it.bounds.width().toLong() * it.bounds.height() } < outer.bounds.width().toLong() * outer.bounds.height() / 2)
        }
        // A number that is already a button's name ("3" on a keypad or calendar) is never a tag:
        // "tap 3" must press that button. Tags skip those numbers.
        val taken = screen.elements.mapNotNull { e -> e.label.substringBefore(" · ").trim().takeIf { l -> l.isNotEmpty() && l.all { it.isDigit() } }?.toIntOrNull() }.toSet()
        var n = 0
        val numbers = HashMap<Int, Rect>()
        tags = leaves.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })).map { e ->
            val name = e.label.substringBefore(" · ").trim()
            if (name.isEmpty()) {
                do n++ while (n in taken); numbers[n] = Rect(e.bounds); Tag("#$n", e.bounds, true)
            } else Tag(if (name.length > 22) name.take(21) + "…" else name, e.bounds, false)
        }
        numbered = numbers
        if (!view.isAttachedToWindow) runCatching { wm.addView(view, lp) }
        view.invalidate()
    }

    fun hide() {
        tags = emptyList(); numbered = emptyMap()
        if (view.isAttachedToWindow) runCatching { wm.removeView(view) }
    }

    companion object {
        /** Number on screen -> where it is, while the names are shown: "tap 3". */
        @Volatile var numbered: Map<Int, Rect> = emptyMap()
    }
}
