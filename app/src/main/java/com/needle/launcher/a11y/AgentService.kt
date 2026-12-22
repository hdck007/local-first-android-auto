package com.needle.launcher.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import com.needle.launcher.apps.AppIndex
import com.needle.launcher.engine.NeedleEngine
import com.needle.launcher.ui.Overlay
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class Direction { UP, DOWN, LEFT, RIGHT;
    companion object {
        fun parse(s: String?): Direction? = when (s?.trim()?.lowercase()) {
            "up" -> UP; "down" -> DOWN; "left" -> LEFT; "right" -> RIGHT; else -> null
        }
    }
}

/**
 * The hands. Reads the active app's accessibility tree and performs the
 * primitives: click, type, scroll, swipe, back, home. Targets are nodes, never
 * coordinates; a gesture at the node's centre is only the fallback when a node
 * refuses ACTION_CLICK.
 *
 * Every method here may be called from the agent's worker thread. Anything that
 * must run on the main thread is posted and awaited.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastEventAt = 0L
    var overlay: Overlay? = null
        private set

    override fun onServiceConnected() {
        instance = this
        AppIndex.refresh(this)
        NeedleEngine.start(applicationContext)
        overlay = Overlay(this).also { it.attach() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName == packageName) return // our own overlay
        lastEventAt = SystemClock.uptimeMillis()
        // Read each new screen into Needle while the user is still speaking,
        // so the command itself pays ~60 ms instead of ~800 ms.
        prewarmHandler.removeCallbacks(prewarm)
        prewarmHandler.postDelayed(prewarm, 250L)
    }

    private val prewarmThread = android.os.HandlerThread("needle-prewarm").apply { start() }
    private val prewarmHandler = android.os.Handler(prewarmThread.looper)
    private val prewarm = Runnable {
        runCatching { overlay?.screenChanged(screen()) }
        if (com.needle.launcher.agent.Agent.running) return@Runnable
        runCatching {
            val s = screen()
            com.needle.launcher.vision.Vision.enrich(this, s)
            com.needle.launcher.agent.Agent.prewarm(s)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        overlay?.detach()
        overlay = null
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- observe

    /**
     * The app the user is looking at, never our own overlay: when the overlay
     * has focus, rootInActiveWindow would be the overlay itself.
     */
    fun appRoot(): AccessibilityNodeInfo? {
        val appWindows = runCatching { windows }.getOrDefault(emptyList())
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .filter { it.root?.packageName?.toString() != packageName }
        val w = appWindows.firstOrNull { it.isActive || it.isFocused } ?: appWindows.firstOrNull()
        return w?.root ?: rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }
    }

    fun screen(): Screen = ScreenReader.read(appRoot())

    /** Wait until the UI has been quiet for [quietMs], or [timeoutMs] passes. */
    fun waitForIdle(timeoutMs: Long = 700, quietMs: Long = 120) {
        val start = SystemClock.uptimeMillis()
        SystemClock.sleep(60) // let the action's own events arrive
        while (SystemClock.uptimeMillis() - start < timeoutMs) {
            if (SystemClock.uptimeMillis() - lastEventAt >= quietMs) return
            SystemClock.sleep(60)
        }
    }

    /**
     * Poll until the screen differs from [signature] or [timeoutMs] passes.
     * Smooth scrolls and transitions start a frame or two after the action, so
     * a single read straight after the idle wait can miss them.
     */
    fun awaitChange(signature: Int, timeoutMs: Long = 400): Screen {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var s = screen()
        while (s.signature == signature && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
            s = screen()
        }
        return s
    }

    // ---------------------------------------------------------------- act

    fun click(e: UiElement): Boolean {
        // Text inside a row is often not clickable itself: climb to the row.
        var n: AccessibilityNodeInfo? = e.node
        var hops = 0
        while (n != null && !n.isClickable && hops < 6) { n = n.parent; hops++ }
        if (n != null && n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return tap(e.bounds.exactCenterX(), e.bounds.exactCenterY())
    }

    /** Press Enter / Go / Search on the keyboard for this field (API 30+). */
    fun submit(e: UiElement): Boolean =
        e.node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    fun type(e: UiElement, text: String): Boolean {
        val n = e.node
        if (!n.isFocused) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Scroll content. Node action first; a swipe in the opposite direction if the list refuses. */
    fun scroll(dir: Direction, area: UiElement?): Boolean {
        if (area != null) {
            val action = when (dir) {
                Direction.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
                Direction.UP -> AccessibilityAction.ACTION_SCROLL_UP
                Direction.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
                Direction.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            if (area.node.actionList.contains(action) && area.node.performAction(action.id)) return true
            val legacy = if (dir == Direction.DOWN || dir == Direction.RIGHT)
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (area.node.performAction(legacy)) return true
        }
        // Content moves down when the finger moves up.
        val finger = when (dir) {
            Direction.DOWN -> Direction.UP; Direction.UP -> Direction.DOWN
            Direction.LEFT -> Direction.RIGHT; Direction.RIGHT -> Direction.LEFT
        }
        return swipe(finger)
    }

    /** A finger swipe across the middle of the screen, in the direction the finger moves. */
    fun swipe(dir: Direction): Boolean {
        val m = resources.displayMetrics
        val w = m.widthPixels.toFloat()
        val h = m.heightPixels.toFloat()
        val (x1, y1, x2, y2) = when (dir) {
            Direction.UP -> listOf(w / 2, h * 0.72f, w / 2, h * 0.28f)
            Direction.DOWN -> listOf(w / 2, h * 0.28f, w / 2, h * 0.72f)
            Direction.LEFT -> listOf(w * 0.85f, h / 2, w * 0.15f, h / 2)
            Direction.RIGHT -> listOf(w * 0.15f, h / 2, w * 0.85f, h / 2)
        }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return gesture(GestureDescription.StrokeDescription(path, 0, 280))
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(path, 0, 60))
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    /** Direct call first; the swipe up from the bottom edge only if Android refuses it. */
    fun home(): Boolean {
        if (performGlobalAction(GLOBAL_ACTION_HOME)) return true
        val m = resources.displayMetrics
        return fling(m.widthPixels / 2f, m.heightPixels - 2f, m.widthPixels / 2f, m.heightPixels * 0.55f)
    }

    /** System screens and actions, all direct global actions. */
    fun system(action: String): Boolean = when (action) {
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "lock_screen" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        else -> false
    }

    /** A fast straight swipe between two points (card dismissal, edge gestures). */
    fun fling(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return gesture(GestureDescription.StrokeDescription(path, 0, 180))
    }

    /** Ends a backgrounded app's process. Only works once it is no longer in front. */
    fun killBackground(pkg: String) {
        runCatching { getSystemService(android.app.ActivityManager::class.java).killBackgroundProcesses(pkg) }
    }

    /** Press and hold: the node's long-click action, else a 700 ms touch. */
    fun longPress(e: UiElement): Boolean {
        var n: AccessibilityNodeInfo? = e.node
        var hops = 0
        while (n != null && !n.isLongClickable && hops < 6) { n = n.parent; hops++ }
        if (n != null && n.isLongClickable && n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
        return longPressAt(e.bounds.exactCenterX(), e.bounds.exactCenterY())
    }

    fun longPressAt(x: Float, y: Float): Boolean =
        gesture(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 700))

    /** Two quick taps at one spot (zoom a map or photo, like a post). */
    fun doubleTap(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(p, 0, 40), GestureDescription.StrokeDescription(p, 140, 40))
    }

    /** Two-finger pinch around the screen centre: out = zoom in, in = zoom out. */
    fun pinch(zoomIn: Boolean): Boolean {
        val m = resources.displayMetrics
        val cx = m.widthPixels / 2f; val cy = m.heightPixels / 2f
        val near = m.widthPixels * 0.08f; val far = m.widthPixels * 0.35f
        val (from, to) = if (zoomIn) near to far else far to near
        val a = Path().apply { moveTo(cx - from, cy - from); lineTo(cx - to, cy - to) }
        val b = Path().apply { moveTo(cx + from, cy + from); lineTo(cx + to, cy + to) }
        return gesture(GestureDescription.StrokeDescription(a, 0, 350), GestureDescription.StrokeDescription(b, 0, 350))
    }

    private fun gesture(vararg strokes: GestureDescription.StrokeDescription): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val g = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        // Our own bar and panel sit on top of the app: a touch under them would land on
        // them. Only then, let touches pass through them for this one gesture.
        val area = android.graphics.RectF().also { r -> strokes.forEachIndexed { i, st ->
            val b = android.graphics.RectF(); st.path.computeBounds(b, true); if (i == 0) r.set(b) else r.union(b) } }
        val ov = overlay
        val covered = ov != null && ov.ownRects().any { it.intersects(area.left.toInt(), area.top.toInt(), area.right.toInt() + 1, area.bottom.toInt() + 1) }
        val send = Runnable {
            val dispatched = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!dispatched) latch.countDown()
        }
        if (covered) main.post { ov!!.passThrough(true); main.postDelayed(send, 48) } else main.post(send)
        latch.await(3, TimeUnit.SECONDS)
        if (covered) main.post { ov!!.passThrough(false) }
        return ok
    }

    // ---------------------------------------------------------------- see

    /**
     * Screenshot, downscaled to [maxWidth] and JPEG-compressed: the compact
     * visual record of the screen for the agent's log and for a future
     * multimodal model. Returns null if the platform refuses (secure windows
     * such as banking apps always do).
     */
    fun screenshot(maxWidth: Int = 360, quality: Int = 50): ByteArray? {
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        main.post {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        if (hw != null) {
                            val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                            val scale = maxWidth.toFloat() / sw.width
                            val small = Bitmap.createScaledBitmap(sw, maxWidth, (sw.height * scale).toInt(), true)
                            bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
                        }
                    } finally { latch.countDown() }
                }
                override fun onFailure(errorCode: Int) { latch.countDown() }
            })
        }
        latch.await(3, TimeUnit.SECONDS)
        return bytes
    }

    /** A screenshot as packed RGB for Mirage, scaled to [maxWidth]; null if refused (secure windows). */
    fun screenshotRgb(maxWidth: Int = 720): Rgb? {
        val sw = screenshotBitmap() ?: return null
        val w = minOf(maxWidth, sw.width)
        val h = (sw.height * w.toFloat() / sw.width).toInt()
        val small = if (w == sw.width) sw else Bitmap.createScaledBitmap(sw, w, h, true)
        return Rgb(Pixels.rgbBytes(small), w, h, sw.width, sw.height)
    }

    @Volatile private var lastShot: Pair<Long, Bitmap>? = null

    /**
     * Full-resolution screenshot as a software bitmap (for crops). Android 11
     * allows about one screenshot every 333 ms, so one taken in the last
     * 700 ms is reused, and a refused one is retried once.
     */
    fun screenshotBitmap(): Bitmap? {
        lastShot?.let { (at, b) -> if (System.currentTimeMillis() - at < 700) return b }
        val b = capture() ?: run { Thread.sleep(350); capture() } ?: return null
        lastShot = System.currentTimeMillis() to b
        return b
    }

    private fun capture(): Bitmap? {
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        main.post {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally { latch.countDown() }
                }
                override fun onFailure(errorCode: Int) { latch.countDown() }
            })
        }
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    object Pixels {
        fun rgbBytes(b: Bitmap): ByteArray {
            val w = b.width; val h = b.height
            val px = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
            val rgb = ByteArray(w * h * 3)
            var j = 0
            for (p in px) { rgb[j++] = (p shr 16).toByte(); rgb[j++] = (p shr 8).toByte(); rgb[j++] = p.toByte() }
            return rgb
        }
    }

    class Rgb(val bytes: ByteArray, val width: Int, val height: Int, val screenWidth: Int, val screenHeight: Int)
}
