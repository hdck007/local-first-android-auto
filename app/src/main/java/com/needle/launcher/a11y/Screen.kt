package com.needle.launcher.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.needle.launcher.apps.Fuzzy

/**
 * One thing on screen the agent can act on. Only named, visible, actionable
 * nodes survive pruning: unnamed layout containers, decorative images and
 * off-screen rows are dropped, so a WhatsApp chat list collapses to one line
 * per chat.
 */
data class UiElement(
    val index: Int,
    val label: String,
    val role: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val bounds: Rect,
    val text: String,
    val node: AccessibilityNodeInfo,
    /** Where a web link goes (Chrome reports it), e.g. "play.google.com"; empty otherwise. */
    val site: String = "",
) {
    val isLink get() = role == "Link"
}

data class TargetMatch(val element: UiElement, val score: Double)

class Screen(val pkg: String, val elements: List<UiElement>) {


    /** Changes when what is visible changes: used to verify that an action did something. */
    val signature: Int = (pkg + elements.joinToString("|") { "${it.label}@${it.bounds.top}:${it.text}" }).hashCode()

    /**
     * The screen summary the agent works from: one line per element, under a
     * character budget. The full list stays in [elements] for grounding; this
     * is for people and for the few labels pinned into Needle's system prompt.
     */
    fun compact(maxChars: Int = 1200): String {
        val sb = StringBuilder("app: ").append(pkg).append('\n')
        for (e in elements) {
            val flags = buildString {
                if (e.editable) append(" [input]")
                if (e.scrollable) append(" [scrollable]")
            }
            val line = "${e.index}. ${e.role} \"${e.label.take(48)}\"$flags\n"
            if (sb.length + line.length > maxChars) {
                sb.append("… ${elements.size - e.index + 1} more\n")
                break
            }
            sb.append(line)
        }
        return sb.toString()
    }

    /**
     * The hierarchy as trimmed XML under a token budget (default 1k): the form
     * to hand a model with a real context window, and what is saved per step.
     *
     * Raw `uiautomator dump` XML is 20-60K tokens, mostly attributes (bounds,
     * class, package, resource-id, a dozen booleans per node). This keeps one
     * flat element per named actionable node: a short tag for its role, its
     * number (what a tool call refers to), its label, and an input's current
     * value. Layout containers are gone; a chat row is one <item>. Elements
     * past the budget are counted in <more>, never silently dropped.
     *
     *   <screen app="com.whatsapp" n="23">
     *     <btn i="1" t="Search"/>
     *     <item i="4" t="Mom · see you at 6 · 10:42"/>
     *     <input i="9" t="Message" v="" focused="1"/>
     *     <list i="3" t="chats" scroll="1"/>
     *     <more n="5"/>
     *   </screen>
     */
    fun toXml(maxTokens: Int = 1000): String {
        val budgetChars = (maxTokens * CHARS_PER_TOKEN).toInt()
        val head = "<screen app=\"${esc(pkg)}\" n=\"${elements.size}\">\n"
        val tail = "</screen>"
        val sb = StringBuilder(head)
        val seen = HashSet<String>()
        for ((k, e) in elements.withIndex()) {
            val tag = when {
                e.editable -> "input"
                e.scrollable && !e.clickable -> "list"
                e.isLink -> "link"
                e.role == "Button" -> "btn"
                e.role == "Toggle" -> "toggle"
                e.role == "Image" -> "img"
                else -> "item"
            }
            // The same label twice in one role (a repeated "More options") is noise.
            if (!seen.add("$tag:${e.label}") && !e.editable) continue
            val line = buildString {
                append("  <").append(tag).append(" i=\"").append(e.index).append("\" t=\"").append(esc(e.label.take(MAX_LABEL))).append('"')
                if (e.editable) {
                    append(" v=\"").append(esc(e.text.take(MAX_LABEL))).append('"')
                    if (e.node.isFocused) append(" focused=\"1\"")
                }
                if (e.scrollable) append(" scroll=\"1\"")
                if (e.node.isChecked) append(" on=\"1\"")
                append("/>\n")
            }
            val more = "  <more n=\"${elements.size - k}\"/>\n"
            if (sb.length + line.length + more.length + tail.length > budgetChars) {
                sb.append(more)
                break
            }
            sb.append(line)
        }
        return sb.append(tail).toString()
    }

    /** The few most useful labels, for Needle's pinned system prompt. */
    fun labels(max: Int = 12): List<String> =
        elements.filter { it.clickable || it.editable }.map { it.label.take(32) }.distinct().take(max)

    /** Best on-screen element for a spoken target ("mom", "the search button", "send"). */
    fun find(target: String): TargetMatch? {
        val t = Fuzzy.normalize(target)
            .removePrefix("the ").removeSuffix(" button").removeSuffix(" icon").trim()
        if (t.isEmpty()) return null
        val saidButton = Regex("\\b(icon|button)$").containsMatchIn(Fuzzy.normalize(target))
        // "the arrow in the bottom right": what, then where. Of the things that fit
        // the name, the one nearest that spot.
        PLACED.matchEntire(t)?.let { m -> placed(m.groupValues[1].removePrefix("the ").trim(), m.groupValues[2])?.let { return it } }
        // "chats tab" is the tab named "Chats", but "new tab" is not "News":
        // the shortened name must be the label exactly.
        if (t.endsWith(" tab")) {
            val bare = t.removeSuffix(" tab").trim()
            findNamed(t, saidButton)?.let { return it }
            return elements.firstOrNull { (it.clickable || it.editable) && Fuzzy.normalize(it.label.substringBefore(" · ")) == bare }
                ?.let { TargetMatch(it, 1.0) }
        }
        return findNamed(t, saidButton)
    }

    private fun findNamed(t: String, saidButton: Boolean): TargetMatch? {
        named(t)?.let { return it }
        ordinal(t)?.let { return it }
        icon(t)?.let { return it }
        corner(t)?.let { return it }
        // "the search bar", "address bar", "text box": the screen's input, whatever its label.
        // Not "search icon"/"search button": that is a button, not the box.
        if (!saidButton && Regex("^(?:search|address|url|text|input|type)\\s*(?:bar|box|field|area)?$|^(?:text|input)\\s+(?:box|field)$").matches(t))
            input()?.let { return TargetMatch(it, 1.0) }
        return elements.asSequence()
            .filter { it.clickable || it.editable }
            // A row's own title ("Display") outranks text borrowed from its children
            // ("Accessibility · Screen readers, display, …").
            .map { TargetMatch(it, maxOf(Fuzzy.score(t, it.label.substringBefore(" · ")), 0.9 * Fuzzy.score(t, it.label))) }
            .filter { it.score >= MIN_TARGET_SCORE }
                        // On a tie, a row or button beats a text field: after "search mom" the
            // search box contains "mom" too, and it is never what "tap mom" means.
            .sortedWith(compareByDescending<TargetMatch> { it.score }
                .thenBy { if (it.element.editable) 1 else 0 }
                .thenBy { it.element.bounds.top })
            .firstOrNull()
    }

    /**
     * "the first link", "second option", "last result", "top video": the Nth
     * tappable row in reading order, below the app's toolbar and search box.
     */
    fun ordinal(t: String): TargetMatch? {
        val m = ORDINAL.find(t) ?: return null
        val word = m.groupValues[1]
        val rows = elements.filter {
            it.clickable && !it.editable && it.label.isNotBlank() && it.bounds.height() > 0 &&
                // A search bar is a tool, never "an option".
                !Fuzzy.normalize(it.label).let { l -> l.startsWith("search") || l.endsWith(" search") }
        }
        if (rows.isEmpty()) return null
        // Options are the full-width rows of the main list; toolbars, search bars
        // and small "Close" buttons are not. Without a list: rows below the search box.
        val list = scrollable()
        val inList = list?.let { l ->
            rows.filter { it !== l && l.bounds.contains(it.bounds) && it.bounds.width() >= l.bounds.width() / 2 }
        }.orEmpty()
        // Results start below the page's own search box (Google, Play Store, Settings search).
        val boxInList = list?.let { l -> elements.filter { it.editable && l.bounds.contains(it.bounds) }.maxOfOrNull { it.bounds.bottom } }
        val listBody = if (boxInList != null) inList.filter { it.bounds.top >= boxInList } else inList
        val top = elements.filter { it.editable }.maxOfOrNull { it.bounds.bottom } ?: 0
        val saidLink = Regex("\\b(link|links|result|results)\\b").containsMatchIn(t)
        val linksOnly = if (saidLink && listBody.any { it.isLink }) listBody.filter { it.isLink } else listBody
        val body = linksOnly.filterNot { SKIP.matches(Fuzzy.normalize(it.label)) }
            .ifEmpty { rows.filter { it.bounds.top >= top }.ifEmpty { rows } }
            .sortedWith(compareBy<UiElement> { it.bounds.top }.thenBy { it.bounds.left })
            // A big row and its own inner link are one result.
            .fold(mutableListOf<UiElement>()) { acc, e -> if (acc.none { it.bounds.contains(e.bounds) }) acc += e; acc }
        val n = when (word) {
            "first", "1st", "top", "one" -> 0; "second", "2nd", "two" -> 1; "third", "3rd", "three" -> 2
            "fourth", "4th", "four" -> 3; "fifth", "5th", "five" -> 4; "last", "bottom" -> body.size - 1
            else -> return null
        }
        return body.getOrNull(n)?.let { TargetMatch(it, 1.0) }
    }

    /**
     * "the YouTube link", "wikipedia result", "first link of YouTube",
     * "second result for cats": a thing called X, in reading order. The kind
     * word (link, result…) is how people point, not part of the label.
     */
    fun named(t: String): TargetMatch? {
        val (word, name) = KIND_OF.matchEntire(t)?.let { it.groupValues[1] to it.groupValues[2] }
            ?: KIND_AFTER.matchEntire(t)?.let { it.groupValues[1] to it.groupValues[2] }
            ?: return null
        val n = when (word) {
            "", "first", "1st", "top" -> 0; "second", "2nd" -> 1; "third", "3rd" -> 2; "fourth", "4th" -> 3; "fifth", "5th" -> 4
            "last" -> -1; else -> 0
        }
        val q = name.removePrefix("the ").trim()
        // "first link", "next result": a position, not a name; ordinal() handles it.
        if (q.isEmpty() || Regex("^(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|last|top|bottom|next|previous|this|that|a|any)$").matches(q)) return null
        // Results sit below the page's own search box; the query chip ("youtube · ×") is not a result.
        val list = scrollable()
        val boxBottom = list?.let { l -> elements.filter { it.editable && l.bounds.contains(it.bounds) }.maxOfOrNull { it.bounds.bottom } } ?: 0
        val candidates = elements.filter { it.clickable && !it.editable && it.label.isNotBlank() && it.bounds.top >= boxBottom }
            .filterNot { it.label.trimEnd().endsWith("×") }
        // On a web page "link"/"result" means a real link (Chrome marks them), not an image or widget.
        val pool = candidates.filter { it.isLink }.ifEmpty { candidates }
        val hits = pool.asSequence()
            .filter { e -> maxOf(Fuzzy.score(q, e.label.substringBefore(" · ")), Fuzzy.score(q, e.label), siteScore(q, e.site)) >= 0.8 }
            .sortedWith(compareBy<UiElement> { it.bounds.top }.thenBy { it.bounds.left })
            .fold(mutableListOf<UiElement>()) { acc, e -> if (acc.none { it.bounds.contains(e.bounds) }) acc += e; acc }
        val pick = if (n < 0) hits.lastOrNull() else hits.getOrNull(n)
        return pick?.let { TargetMatch(it, 1.0) }
    }

    /** "play store" → play.google.com, "wikipedia" → en.wikipedia.org, "youtube" → youtube.com. */
    private fun siteScore(q: String, site: String): Double {
        if (site.isEmpty()) return 0.0
        val names = listOf(site, site.substringBeforeLast('.').substringAfterLast('.')) + (SITE_ALIASES[site] ?: emptyList())
        return names.maxOf { Fuzzy.score(q.removeSuffix(".com"), it) }
    }

    /**
     * What people call icons vs. what apps label them: "three dots" is
     * "More options", "hamburger" is "Open navigation drawer", "the X" is
     * "Close" or "Clear". Matches by the icon's job, not its picture.
     */
    fun icon(t: String): TargetMatch? {
        val wanted = ICONS.firstOrNull { (said, _) -> said.matches(t) }?.second ?: return null
        // Icons are small: prefer the smallest matching button over a wide text button ("ADD ACCOUNT").
        return elements.filter { it.clickable && wanted.containsMatchIn(Fuzzy.normalize(it.label.substringBefore(" · "))) }
            .minByOrNull { it.bounds.width() * it.bounds.height() }
            ?.let { TargetMatch(it, 1.0) }
    }

    /**
     * Where, not what: "top right", "the button at the bottom left", "top
     * left corner". The tappable thing nearest that spot of the screen.
     */
    fun corner(t: String): TargetMatch? {
        val m = CORNER.matchEntire(t) ?: return null
        val all = elements.filter { it.clickable && !it.bounds.isEmpty }
        if (all.isEmpty()) return null
        val l = all.minOf { it.bounds.left }; val r = all.maxOf { it.bounds.right }
        val tp = all.minOf { it.bounds.top }; val b = all.maxOf { it.bounds.bottom }
        val words = m.value
        val x = when { "left" in words -> l; "right" in words -> r; else -> (l + r) / 2 }.toFloat()
        val y = when { "top" in words || "upper" in words -> tp; "bottom" in words || "lower" in words -> b; else -> (tp + b) / 2 }.toFloat()
        return all.minByOrNull { val dx = it.bounds.exactCenterX() - x; val dy = it.bounds.exactCenterY() - y; dx * dx + dy * dy }
            ?.let { TargetMatch(it, 1.0) }
    }

    /** Everything tappable that fits [name], nearest the spot [where] names. */
    private fun placed(name: String, where: String): TargetMatch? {
        if (name.isEmpty()) return null
        val all = elements.filter { it.clickable && !it.bounds.isEmpty }
        if (all.isEmpty()) return null
        val icons = ICONS.filter { (said, _) -> said.matches(name) }.map { it.second } +
            (if (ARROW.matches(name)) listOf(ARROW_LABEL) else emptyList())
        fun label(e: UiElement) = Fuzzy.normalize(e.label.substringBefore(" · "))
        val fits = all.filter { e -> icons.any { it.containsMatchIn(label(e)) } || Fuzzy.score(name, label(e)) >= MIN_TARGET_SCORE }
        val l = all.minOf { it.bounds.left }; val r = all.maxOf { it.bounds.right }
        val tp = all.minOf { it.bounds.top }; val b = all.maxOf { it.bounds.bottom }
        val x = when { "left" in where -> l; "right" in where -> r; else -> (l + r) / 2 }.toFloat()
        val y = when { "top" in where || "upper" in where -> tp; "bottom" in where || "lower" in where -> b; else -> (tp + b) / 2 }.toFloat()
        return fits.minByOrNull { val dx = it.bounds.exactCenterX() - x; val dy = it.bounds.exactCenterY() - y; dx * dx + dy * dy }
            ?.let { TargetMatch(it, 1.0) }
    }

    /** The input to type into: the focused field if there is one, else the first. */
    fun input(): UiElement? =
        elements.firstOrNull { it.editable && it.node.isFocused } ?: elements.firstOrNull { it.editable }

    /** The main scrollable area: the largest one on screen. */
    fun scrollable(): UiElement? =
        elements.filter { it.scrollable }.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }

    companion object {
        private val ICONS: List<Pair<Regex, Regex>> = listOf(
            Regex("^(?:(?:3|three) dots?(?: menu| icon| button)?|dots(?: menu)?|kebab(?: menu)?|overflow(?: menu)?|more(?: options| menu)?|options(?: menu)?|menu button|app menu)$") to
                Regex("(^|\\W)(more options|customize and control.*|overflow.*|app menu)$|^(more|options|menu)$"),
            Regex("^(?:hamburger(?: menu| icon)?|(?:3|three) lines(?: menu)?|side menu|navigation(?: menu| drawer)?|drawer|open drawer)$") to
                Regex("(navigation drawer|open drawer|show navigation|^navigation|^menu$|open menu)"),
            Regex("^(?:back arrow|back button|arrow|up arrow|navigate up)$") to
                Regex("^(navigate up|back|go back|up)$"),
            Regex("^(?:x|cross|close button|close icon|x button|clear button)$") to
                Regex("^(close.*|clear.*|dismiss|cancel|×)$"),
            Regex("^(?:plus|plus button|add button|new button|plus icon|fab)$") to
                Regex("^(new .*|add.*|create.*|compose.*|start chat|new chat|\\+|.*floating action.*)$"),
            Regex("^(?:tabs(?: button| icon)?|tab switcher|tab count|switch tabs)$") to
                Regex("(switch tabs|open tabs|tab switcher)"),
            Regex("^(?:magnifying glass|search icon|search button|lens)$") to
                Regex("^(search.*|google lens)$"),
            Regex("^(?:mic|microphone|mic icon|voice search)$") to
                Regex("(voice search|microphone|mic|speak)"),
            Regex("^(?:home button|home icon)$") to Regex("^(home)$"),
            Regex("^(?:refresh|reload|refresh button|reload button)$") to Regex("^(refresh|reload.*)$"),
            Regex("^(?:share(?: button| icon)?)$") to Regex("^(share.*)$"),
            Regex("^(?:settings(?: icon| gear)?|gear(?: icon)?|cog)$") to Regex("^(settings|preferences)$"),
        )
        private val PLACED = Regex("^(.+?)\\s+(?:at|in|on|from)\\s+the\\s+((?:top|upper|bottom|lower|middle)(?:\\s+(?:left|right))?|left|right|center|middle)(?:\\s+(?:corner|side|of the screen))?$")
        /** A bare "arrow" or "chevron" can point either way: back, next, forward. */
        private val ARROW = Regex("^(?:(?:next|forward|right|left|back|previous)\\s+)?(?:arrow|chevron)(?:\\s+(?:button|icon))?$|^next(?:\\s+button)?$")
        private val ARROW_LABEL = Regex("^(navigate up|back|go back|up|next.*|forward|continue|previous.*|›|>|→|<|‹|←)$")
        private val CORNER = Regex("^(?:the\\s+)?(?:(?:button|icon|thing|one)\\s+(?:at|in|on)\\s+the\\s+)?(top|upper|bottom|lower)?\\s*(left|right|middle|center)?(?:\\s+(?:corner|side|button|icon))?$")
        private val SKIP = Regex("^(skip to.*|google|sign in|menu|more options)$")
        private val SITE_ALIASES = mapOf(
            "play.google.com" to listOf("play store", "google play", "playstore"),
            "apps.apple.com" to listOf("app store"),
            "en.wikipedia.org" to listOf("wikipedia", "wiki"),
            "x.com" to listOf("twitter"), "twitter.com" to listOf("twitter"),
            "reddit.com" to listOf("reddit"), "amazon.in" to listOf("amazon"), "amazon.com" to listOf("amazon"),
        )
        private const val KINDS = "link|links|result|results|option|item|video|entry|site|website|page|article|listing"
        // "first link of YouTube", "result for cats", "second video about dogs"
        private val KIND_OF = Regex("^(?:the\\s+)?(?:(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|last|top)\\s+)?(?:$KINDS)\\s+(?:of|for|about|to|on|with|from|called|named|saying)\\s+(.+)$")
        // "the YouTube link", "first YouTube result", "wikipedia page"
        private val KIND_AFTER = Regex("^(?:the\\s+)?(?:(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|last|top)\\s+)?(.+?)\\s+(?:$KINDS)$")
        private val ORDINAL = Regex("^(?:the\\s+)?(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|last|top|bottom)\\b(?:\\s+(?:one|link|option|result|item|video|row|entry|song|message|chat|email|post|app))?$")
        const val MIN_TARGET_SCORE = 0.6
        /** Same estimate the harness's android/probe.mjs uses. */
        const val CHARS_PER_TOKEN = 3.6
        private const val MAX_LABEL = 48
        val EMPTY = Screen("", emptyList())

        fun estimateTokens(s: String): Int = Math.round(s.length / CHARS_PER_TOKEN).toInt()

        private fun esc(s: String) = s
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
            .replace("\n", " ")
    }
}

object ScreenReader {
    private const val MAX_NODES = 1500
    private const val MAX_ELEMENTS = 80

    fun read(root: AccessibilityNodeInfo?): Screen {
        if (root == null) return Screen.EMPTY
        val pkg = root.packageName?.toString().orEmpty()
        val out = ArrayList<UiElement>()
        var visited = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty() && visited < MAX_NODES && out.size < MAX_ELEMENTS) {
            val n = stack.removeLast()
            visited++
            if (!n.isVisibleToUser) continue

            val clickable = n.isClickable || n.isLongClickable || n.isCheckable
            val editable = n.isEditable
            val scrollable = n.isScrollable
            if (clickable || editable || scrollable) {
                val label = labelOf(n, deep = clickable && !editable)
                // One-character names count when they are a key: "7" on a calculator, "A" on a keyboard.
                if (label.length > 1 || label.singleOrNull()?.isLetterOrDigit() == true || editable || scrollable) {
                    val r = Rect().also { n.getBoundsInScreen(it) }
                    if (r.width() > 0 && r.height() > 0) {
                        out += UiElement(
                            index = out.size + 1,
                            label = label.ifEmpty { if (editable) "text field" else "list" },
                            role = roleOf(n),
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            bounds = r,
                            // An empty field reports its hint as its text; that is not a value.
                            text = if (editable && !n.isShowingHintText) n.text?.toString().orEmpty() else "",
                            node = n,
                            site = siteOf(n),
                        )
                    }
                }
            }
            // Push children in reverse so they are visited top-to-bottom.
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
        }
        return Screen(pkg, out)
    }

    /**
     * Own text, else content description, else hint, else view id. A clickable
     * row with no name of its own (a chat row, a contact row) is named after the
     * text inside it, so "Mom" resolves to the row you can actually tap.
     */
    private fun labelOf(n: AccessibilityNodeInfo, deep: Boolean): String {
        own(n)?.let { return it }
        if (deep) {
            val parts = ArrayList<String>(3)
            collectText(n, parts, depth = 0)
            if (parts.isNotEmpty()) return parts.joinToString(" · ").take(80)
        }
        n.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return n.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' ').orEmpty()
    }

    private fun own(n: AccessibilityNodeInfo): String? =
        (n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() })

    private fun collectText(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (out.size >= 3 || depth > 4) return
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            own(c)?.let { if (out.size < 3) out += it.take(40) }
            collectText(c, out, depth + 1)
        }
    }

    /** The host a web link points to. Google wraps results as /url?q=<real url>. */
    private fun siteOf(n: AccessibilityNodeInfo): String {
        val raw = n.extras?.getString("AccessibilityNodeInfo.targetUrl") ?: return ""
        val uri = runCatching { android.net.Uri.parse(raw) }.getOrNull() ?: return ""
        val real = if (uri.path == "/url") (uri.getQueryParameter("q") ?: uri.getQueryParameter("url")) else raw
        val host = runCatching { android.net.Uri.parse(real ?: "").host }.getOrNull().orEmpty()
        return host.removePrefix("www.").removePrefix("m.")
    }

    private fun roleOf(n: AccessibilityNodeInfo): String {
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
        // Web content: Chrome says what each element is.
        when (n.extras?.getString("AccessibilityNodeInfo.chromeRole")) {
            "link" -> return "Link"
            "button", "popUpButton" -> return "Button"
            "heading" -> return "Heading"
        }
        return when {
            n.isEditable -> "Input"
            cls.contains("Button") -> "Button"
            cls.contains("Image") -> "Image"
            n.isCheckable -> "Toggle"
            n.isScrollable -> "List"
            else -> cls.removeSuffix("Layout").ifEmpty { "View" }
        }
    }
}
