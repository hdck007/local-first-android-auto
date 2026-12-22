package com.needle.launcher.vision

import android.util.Log
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.apps.Fuzzy
import com.needle.launcher.engine.NeedleEngine
import org.json.JSONObject

/**
 * Mirage as the eyes for what the accessibility tree can't see: games,
 * canvases, Flutter/WebView content, image-only buttons. One screenshot in,
 * every text line and object out, each with a box on a 0..1000 scale; the
 * box centre, scaled to the display, is where to tap.
 */
object Vision {
    private const val TAG = "NeedleVision"
    @Volatile var options = """{"sections":["objects","text"],"fields":["bbox","score","description"]}"""
    private const val OPTIONS = """{"sections":["objects","text"],"fields":["bbox","score","description"]}"""

    data class Seen(val label: String, val kind: String, val x: Float, val y: Float, val score: Double)

    val ready get() = NeedleEngine.visionReady

    /** Everything Mirage reads on screen, in display pixels. Empty if vision is off or the screenshot is refused. */
    /** Width Mirage is given: smaller is faster; boxes are 0..1000, so taps don't care. */
    @Volatile var lookWidth = 720

    fun look(svc: AgentService): List<Seen> {
        if (!ready) return emptyList()
        val t0 = System.currentTimeMillis()
        val shot = svc.screenshotRgb(lookWidth) ?: return emptyList()
        val t1 = System.currentTimeMillis()
        val json = NeedleEngine.describe(shot.bytes, shot.width, shot.height, options) ?: return emptyList()
        val o = JSONObject(json)
        val out = mutableListOf<Seen>()
        fun add(arr: String, key: String, kind: String) {
            val a = o.optJSONArray(arr) ?: return
            for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                val b = e.optJSONArray("bbox") ?: continue
                val cx = (b.getDouble(0) + b.getDouble(2)) / 2 / 1000 * shot.screenWidth
                val cy = (b.getDouble(1) + b.getDouble(3)) / 2 / 1000 * shot.screenHeight
                // Objects are named by what they look like: "orange icon", "red button".
                val looks = e.optJSONObject("description")?.let { d -> d.keys().asSequence().map { d.optString(it) }.joinToString(" ") }.orEmpty()
                val label = if (kind == "object" && looks.isNotBlank()) "$looks ${e.optString(key)}" else e.optString(key)
                out += Seen(label.trim(), kind, cx.toFloat(), cy.toFloat(), e.optDouble("score", 0.0))
            }
        }
        add("text", "string", "text")
        add("objects", "name", "object")
        dropOwn(svc, out)
        Log.i(TAG, "look: ${out.size} items, screenshot ${t1 - t0} ms, mirage ${System.currentTimeMillis() - t1} ms")
        return out
    }

    /** Screenshots include our own bar and panel; what Mirage reads there is never a target. */
    private fun dropOwn(svc: AgentService, items: MutableList<Seen>) {
        val own = svc.overlay?.ownRects().orEmpty()
        if (own.isNotEmpty()) items.removeAll { s -> own.any { it.contains(s.x.toInt(), s.y.toInt()) } }
    }

    /** Mirage's text lines for the screen with this accessibility signature (filled in the background). */
    @Volatile private var cached: Pair<Int, List<String>>? = null

    fun cachedText(signature: Int): List<String>? = cached?.takeIf { it.first == signature }?.second

    /**
     * A screen is "thin" when the accessibility tree gives too little to act
     * on: web pages, games, image-only UIs. Only those get a Mirage read.
     */
    fun isThin(screen: com.needle.launcher.a11y.Screen) = screen.elements.count { it.label.isNotBlank() } < 8

    /** Read [screen] with Mirage once and remember its text for Needle's context. */
    @Volatile private var lastEnrich = 0L
    @Volatile var lastCommandAt = 0L

    /** Off: on a phone each pass holds the shared engine for seconds, and a command would wait behind it. */
    @Volatile var enrichOn = false

    fun enrich(svc: AgentService, screen: com.needle.launcher.a11y.Screen) {
        if (!enrichOn) return
        if (!ready || !isThin(screen) || cachedText(screen.signature) != null) return
        // Mirage and Needle share the engine: never make a command wait on this.
        val now = System.currentTimeMillis()
        if (com.needle.launcher.agent.Agent.running || now - lastCommandAt < 3000 || now - lastEnrich < 4000) return
        lastEnrich = now
        val known = screen.elements.map { Fuzzy.normalize(it.label) }
        val text = look(svc).asSequence()
            .filter { it.kind == "text" && it.score >= 0.5 && it.label.length >= 3 }
            .map { it.label.trim() }
            .filter { l -> known.none { it.contains(Fuzzy.normalize(l)) } } // only what the tree missed
            .distinct().take(25).toList()
        cached = screen.signature to text
    }

    /** Best match for [target] among already-seen items (no new screenshot). */
    fun match(seen: List<Seen>, target: String): Seen? {
        val t = Fuzzy.normalize(target).removePrefix("the ").removeSuffix(" button").removeSuffix(" icon").trim()
        if (t.isEmpty()) return null
        return seen.map { it to Fuzzy.score(t, it.label) * (if (it.kind == "text") 1.0 else 0.9) }
            .filter { it.second >= 0.75 }
            .maxWithOrNull(compareBy<Pair<Seen, Double>> { it.second }.thenBy { it.first.score })?.first
    }

    // ------------------------------------------------------------ zoom

    /** A shape Mirage describes ("circular symbol", "square icon") and the icon it makes. */
    private enum class Shape { DOTS, LINES, SQUARE, CROSS, PLUS, ARROW, LENS, MIC, GEAR }

    /** Which icon the user means, and where that icon usually sits. */
    private val ICONS: List<Triple<Regex, Shape, String>> = listOf(
        Triple(Regex("(three|3) dots|dots|kebab|overflow|more options|more|options|menu button|app menu"), Shape.DOTS, "top right"),
        Triple(Regex("hamburger|(three|3) lines|side menu|drawer|navigation"), Shape.LINES, "top left"),
        Triple(Regex("tabs|tab switcher|tab count|square"), Shape.SQUARE, "top right"),
        Triple(Regex("^(x|cross)$|close|clear|dismiss"), Shape.CROSS, "top"),
        Triple(Regex("plus|add|new|compose|fab"), Shape.PLUS, "bottom right"),
        Triple(Regex("back arrow|arrow|navigate up|back button"), Shape.ARROW, "top left"),
        Triple(Regex("magnifying|search|lens"), Shape.LENS, "top"),
        Triple(Regex("mic|microphone|voice"), Shape.MIC, "top"),
        Triple(Regex("gear|cog|settings"), Shape.GEAR, "top"),
    )

    /** Words Mirage uses for each shape. */
    private val WORDS = mapOf(
        Shape.DOTS to Regex("circle|circular|dot|ellipsis"),
        Shape.LINES to Regex("line|bar|stripe|menu|hamburger"),
        Shape.SQUARE to Regex("square|box|rectangle"),
        Shape.CROSS to Regex("\\bx\\b|cross|close|multiplication"),
        Shape.PLUS to Regex("plus|cross|add"),
        Shape.ARROW to Regex("arrow|chevron|back"),
        Shape.LENS to Regex("magnif|lens|search|loupe"),
        Shape.MIC to Regex("micro|mic\\b"),
        Shape.GEAR to Regex("gear|cog|settings"),
    )

    /** Labels that say nothing about what a button does. */
    private val BLANK = Regex("^(|button|image|icon|imageview|imagebutton|view|null|unlabeled.*)$")

    /**
     * Last resort for small icons Mirage can't see at full-screen scale:
     * crop where the thing should be, enlarge it about 4×, ask Mirage again,
     * and map the boxes back to the screen.
     *
     * What to crop, in order:
     *  1. tappable elements the app left unnamed (the tree knows they're buttons, not what they are)
     *  2. the part of the screen the user named ("top right")
     *  3. where that icon usually lives (⋮ top right, ☰ top left, + bottom right)
     *  4. the top and bottom bars, where icons live
     */
    /** "three dots", "hamburger", "back arrow": a known icon, which only the zoom pass can see. */
    fun isIcon(target: String) = Fuzzy.normalize(target).let { t -> ICONS.any { it.first.containsMatchIn(t) } }

    fun zoomFind(svc: AgentService, target: String, screen: com.needle.launcher.a11y.Screen): Seen? {
        if (!ready) return null
        val t0 = System.currentTimeMillis()
        val t = Fuzzy.normalize(target).removePrefix("the ").removeSuffix(" button").removeSuffix(" icon").trim()
        if (t.isEmpty()) return null
        val shot = svc.screenshotBitmap() ?: return null
        val W = shot.width; val H = shot.height
        // The status bar (clock, battery) is never what the user means.
        val sb = svc.resources.getIdentifier("status_bar_height", "dimen", "android").takeIf { it != 0 }
            ?.let { svc.resources.getDimensionPixelSize(it) } ?: (H * 0.03).toInt()
        // Nor is the system navigation bar (back, home, recents): those are actions, not targets.
        val nb = svc.resources.getIdentifier("navigation_bar_height", "dimen", "android").takeIf { it != 0 }
            ?.let { svc.resources.getDimensionPixelSize(it) } ?: 0
        val icon = ICONS.firstOrNull { it.first.containsMatchIn(t) }
        val bar = (H * 0.10).toInt()
        fun area(where: String): android.graphics.Rect {
            val top = "top" in where || "upper" in where; val bottom = "bottom" in where || "lower" in where
            val left = "left" in where; val right = "right" in where
            val x0 = if (right) (W * 0.55).toInt() else 0; val x1 = if (left) (W * 0.45).toInt() else W
            val y0 = if (bottom) H - bar - (H * 0.04).toInt() else sb
            val y1 = if (top) bar else if (bottom) H else H
            return android.graphics.Rect(x0, y0, x1, y1)
        }
        val crops = mutableListOf<Pair<android.graphics.Rect, android.graphics.Rect?>>() // crop, button bounds if from tree
        // Fastest first: where the user said, then the bar the icon lives in. Each crop is one Mirage call.
        val said = Regex("top|bottom|upper|lower|left|right").findAll(t).joinToString(" ") { it.value }
        // Match on what it is, not on the words for where it is.
        val name = t.replace(Regex("\\s+(?:at|in|on|from)\\s+the\\s+(?:top|upper|bottom|lower|middle|left|right|center|\\s)+(?:corner|side|of the screen)?$"), "").trim().ifEmpty { t }
        if (said.isNotBlank()) crops += area(said) to null
        icon?.let { crops += (if ("bottom" in it.third) android.graphics.Rect(0, H - bar - (H * 0.04).toInt(), W, H) else android.graphics.Rect(0, sb, W, bar)) to null }
        screen.elements.filter { it.clickable && BLANK.matches(Fuzzy.normalize(it.label)) && !it.bounds.isEmpty && it.bounds.width() < W / 3 }
            .take(6).forEach { e ->
                val pad = 16
                crops += android.graphics.Rect(e.bounds).apply { inset(-pad, -pad); intersect(0, 0, W, H) } to e.bounds
            }
        icon?.let { crops += area(it.third) to null }
        crops += android.graphics.Rect(0, sb, W, bar) to null
        crops += android.graphics.Rect(0, H - bar - (H * 0.04).toInt(), W, H) to null

        val seen = mutableSetOf<String>()
        for ((crop, button) in crops) {
            if (!seen.add(crop.flattenToString())) continue
            if (System.currentTimeMillis() - t0 > 2500) break // keep it fast
            val scale = minOf(4f, 1280f / crop.width()).coerceAtLeast(1f)
            val part = android.graphics.Bitmap.createBitmap(shot, crop.left, crop.top, crop.width(), crop.height())
            val big = android.graphics.Bitmap.createScaledBitmap(part, (crop.width() * scale).toInt(), (crop.height() * scale).toInt(), true)
            val json = NeedleEngine.describe(AgentService.Pixels.rgbBytes(big), big.width, big.height, OPTIONS) ?: continue
            val own = svc.overlay?.ownRects().orEmpty()
            val items = parse(JSONObject(json)) { bx, by -> crop.left + bx / 1000f * crop.width() to crop.top + by / 1000f * crop.height() }
                .filter { b -> own.none { it.contains(b.x.toInt(), b.y.toInt()) } }
            // Where the user said beats where the icon usually lives.
            val home = icon?.let { corner(said.ifBlank { it.third }, W, H) }
            val hit = pick(items.filter { it.y > sb && it.y < H - nb }, name, icon?.second, home, W,
                saidWhere = said.takeIf { it.isNotBlank() }?.let { corner(it, W, H) })
            Log.i(TAG, "zoom ${crop.toShortString()} x${"%.1f".format(scale)}: ${items.size} items -> ${hit?.label ?: "-"} :: " +
                items.joinToString(" | ") { "${it.kind[0]}:${it.label.take(24)}@${it.x.toInt()},${it.y.toInt()} ${it.w.toInt()}x${it.h.toInt()}" })
            if (hit != null) {
                // Inside an unnamed button: tap the button's centre, not the glyph's.
                val (x, y) = button?.let { it.exactCenterX() to it.exactCenterY() } ?: (hit.x to hit.y)
                Log.i(TAG, "zoomFind \"$t\" -> ${hit.label} @${x.toInt()},${y.toInt()} in ${System.currentTimeMillis() - t0} ms")
                return Seen(hit.label, "zoom", x, y, hit.score)
            }
        }
        Log.i(TAG, "zoomFind \"$t\" -> nothing in ${System.currentTimeMillis() - t0} ms")
        return null
    }

    private fun corner(where: String, w: Int, h: Int): Pair<Float, Float> = Pair(
        when { "right" in where -> w.toFloat(); "left" in where -> 0f; else -> w / 2f },
        when { "bottom" in where -> h.toFloat(); else -> h * 0.06f },
    )

    /** Boxes from one Mirage answer, as centre points via [toScreen]. Width/height kept in label-free form for shape rules. */
    private class Box(val label: String, val kind: String, val x: Float, val y: Float, val w: Float, val h: Float, val score: Double)

    private fun parse(o: JSONObject, toScreen: (Float, Float) -> Pair<Float, Float>): List<Box> {
        val out = mutableListOf<Box>()
        for ((arr, key, kind) in listOf(Triple("text", "string", "text"), Triple("objects", "name", "object"))) {
            val a = o.optJSONArray(arr) ?: continue
            for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                val b = e.optJSONArray("bbox") ?: continue
                val (x0, y0) = toScreen(b.getDouble(0).toFloat(), b.getDouble(1).toFloat())
                val (x1, y1) = toScreen(b.getDouble(2).toFloat(), b.getDouble(3).toFloat())
                val looks = e.optJSONObject("description")?.let { d -> d.keys().asSequence().map { d.optString(it) }.joinToString(" ") }.orEmpty()
                out += Box("$looks ${e.optString(key)}".trim(), kind, (x0 + x1) / 2, (y0 + y1) / 2, x1 - x0, y1 - y0, e.optDouble("score", 0.0))
            }
        }
        return out
    }

    /**
     * The box that is [t]: by its words, or by how Mirage reports that icon.
     * Measured on Chrome: ⋮ comes back as the character ":" in a tall narrow
     * box, the tabs button as its count ("6") in a square box. Among several
     * candidates, the one nearest the icon's usual corner wins.
     */
    private fun pick(items: List<Box>, t: String, shape: Shape?, home: Pair<Float, Float>?, width: Int,
                     saidWhere: Pair<Float, Float>? = null): Seen? {
        // "the arrow in the bottom right": only things in that part of the screen count.
        val inPlace = { b: Box -> saidWhere == null ||
            (saidWhere.first == width / 2f || kotlin.math.abs(b.x - saidWhere.first) < width * 0.45f) &&
            kotlin.math.abs(b.y - saidWhere.second) < width * 2.2f * 0.35f }
        items.filter { it.label.length > 1 && inPlace(it) }.map { it to Fuzzy.score(t, it.label) }.filter { it.second >= 0.75 }.maxByOrNull { it.second }?.first
            ?.let { return Seen(it.label, it.kind, it.x, it.y, it.score) }
        shape ?: return null
        val words = WORDS.getValue(shape)
        fun glyph(b: Box) = b.label.substringAfterLast(' ').trim()
        val small = items.filter { it.w in 6f..90f && it.h in 10f..90f }
        val tall = { b: Box -> b.h >= b.w * 1.5f }
        val squareish = { b: Box -> b.w / b.h in 0.6f..1.6f }
        val candidates = when (shape) {
            Shape.DOTS -> small.filter { tall(it) && (glyph(it) in setOf(":", "⋮", "i", "!", "|", "1", "l", "I", ".") || it.kind == "object" && it.w < 30) }
            // ☰ comes back as "=" / "≡", or as a short wide box ("blue button" 47×22 in Contacts).
            Shape.LINES -> small.filter { glyph(it) in setOf("=", "≡", "三", "E", "-") || it.kind == "object" && it.w >= it.h * 1.6f && it.w < 80 || words.containsMatchIn(it.label) && squareish(it) }
            Shape.SQUARE -> small.filter { squareish(it) && (glyph(it).all { c -> c.isDigit() } && glyph(it).isNotEmpty() || words.containsMatchIn(it.label)) }
            Shape.CROSS -> small.filter { glyph(it) in setOf("x", "X", "×", "✕") || words.containsMatchIn(it.label) }
            Shape.PLUS -> small.filter { glyph(it) in setOf("+", "十", "t") || words.containsMatchIn(it.label) }
            Shape.ARROW -> small.filter { glyph(it) in setOf("<", "←", "‹", "€", ">", "→", "›") || words.containsMatchIn(it.label) }
            else -> small.filter { words.containsMatchIn(it.label) }
        }
        // An icon that lives in a corner must be in that third of the screen (no ☰ on the right).
        val height = width * 2.2f
        val near = if (home == null) candidates else candidates.filter {
            (home.first == width / 2f || kotlin.math.abs(it.x - home.first) < width * 0.3f) &&
                kotlin.math.abs(it.y - home.second) < height * 0.2f // top icons in the top fifth, bottom ones in the bottom fifth
        }
        val best = if (home == null) near.maxByOrNull { it.score }
            else near.minByOrNull { (it.x - home.first) * (it.x - home.first) + (it.y - home.second) * (it.y - home.second) }
        return best?.let { Seen("${shape.name.lowercase()} (${it.label})", "zoom", it.x, it.y, it.score) }
    }

    /** Where to tap for [target] ("settings", "the search icon"), by what's written or drawn there. */
    fun find(svc: AgentService, target: String): Seen? {
        val t = Fuzzy.normalize(target).removePrefix("the ").removeSuffix(" button").removeSuffix(" icon").trim()
        if (t.isEmpty()) return null
        return look(svc)
            .map { it to Fuzzy.score(t, it.label) * (if (it.kind == "text") 1.0 else 0.9) }
            .filter { it.second >= 0.75 }
            // Prefer the best match; among equals, the most confidently read one.
            .maxWithOrNull(compareBy<Pair<Seen, Double>> { it.second }.thenBy { it.first.score })
            ?.first
    }
}
