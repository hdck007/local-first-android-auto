package com.needle.launcher.agent

import com.needle.launcher.a11y.Screen
import com.needle.launcher.apps.AppIndex
import com.needle.launcher.apps.Fuzzy
import com.needle.launcher.engine.NeedleEngine
import org.json.JSONObject

/** Turns one step of a command into one primitive, or null if it can't. */
interface Router {
    fun route(step: String, screen: Screen): ToolCall?
}

/** Tries each router in order. */
class ChainRouter(private vararg val routers: Router) : Router {
    override fun route(step: String, screen: Screen): ToolCall? =
        routers.firstNotNullOfOrNull { it.route(step, screen) }
}

/**
 * Every phrase goes to Needle 3 first, so "down scroll", "page down" and
 * "scroll down" all resolve to the same scroll(direction=down). Its answer is
 * kept when the words support it (Agent.disagrees); a refusal, a low score or
 * a contradiction falls through to the deterministic rules, which also cover
 * the phone when the engine isn't loaded.
 */
class NeedleFirstRouter(private val needle: NeedleRouter, private val rules: RuleRouter) : Router {
    @Volatile var lastDecision: String = ""; private set

    fun prewarm(screen: Screen) = needle.prewarm(screen)

    override fun route(step: String, screen: Screen): ToolCall? {
        val ruled = rules.route(step, screen)
        val n = needle.route(step, screen)?.let { canonical(it, step, screen) }
        if (n != null) {
            val why = Agent.disagrees(n, step, screen)
            if (why == null) { lastDecision = "needle"; return withExactText(n, ruled) }
            lastDecision = "needle rejected ($why)"
        } else lastDecision = "needle: no call"
        return ruled?.also { lastDecision += " -> rule" }
    }

    /** Map the model's near-misses onto the tools we have: click("back") is go_back, "this app" is the current one. */
    private fun canonical(c: ToolCall, step: String, screen: Screen? = null): ToolCall {
        if (c.name == Tools.OPEN_APP && screen != null &&
            Regex("^(?:tap|click|press|hit|select|choose|touch)\\b", RegexOption.IGNORE_CASE).containsMatchIn(step.trim())) {
            val target = step.trim().replace(Regex("^(?:tap|click|press|hit|select|choose|touch)\\s+(?:on\\s+)?(?:the\\s+)?", RegexOption.IGNORE_CASE), "")
            if (screen.find(target) != null || screen.find(c.arg("app")) != null)
                return c.copy(name = Tools.CLICK, args = mapOf("target" to target))
        }
        // Moves follow the direction actually spoken: "scroll right" is a swipe right
        // (the scroll tool is vertical), "down scroll" can never be up.
        if (c.name == Tools.SCROLL || c.name == Tools.SWIPE) {
            val said = DIRS.filter { Regex("\\b$it\\b").containsMatchIn(Fuzzy.normalize(step)) }
            if (said.size == 1) {
                val d = said[0]
                val tool = if (d == "left" || d == "right") Tools.SWIPE else c.name
                return c.copy(name = tool, args = mapOf("direction" to d))
            }
        }
        if (c.name == Tools.CLICK) when (Fuzzy.normalize(c.arg("target")).removePrefix("the ").removeSuffix(" button")) {
            "back", "go back", "previous" -> return c.copy(name = Tools.GO_BACK, args = emptyMap())
            "home", "home screen", "homescreen" -> return c.copy(name = Tools.GO_HOME, args = emptyMap())
            "enter", "press enter", "the enter key", "enter key", "go", "submit", "return" ->
                return c.copy(name = Tools.SUBMIT, args = emptyMap())
        }
        if (c.name == Tools.CLOSE_APP && Fuzzy.normalize(c.arg("app")) in CURRENT) return c.copy(args = emptyMap())
        return c
    }

    /** Needle picks the tool; when the rules agree on it, their verbatim text wins ("write hello there" keeps "there"). */
    private fun withExactText(n: ToolCall, ruled: ToolCall?): ToolCall {
        if (ruled == null || ruled.name != n.name) return n
        val keys = listOf("text", "query", "target").filter {
            ruled.arg(it).length > n.arg(it).length && Fuzzy.normalize(ruled.arg(it)).contains(Fuzzy.normalize(n.arg(it)))
        }
        if (keys.isEmpty()) return n
        return n.copy(args = n.args + keys.associateWith { ruled.arg(it) })
    }

    private companion object {
        val DIRS = listOf("up", "down", "left", "right")
        val CURRENT = setOf("", "this", "this app", "it", "current", "current app", "the app", "app", "this one")
    }
}

/**
 * Deterministic phrasing → primitive. Covers the everyday forms instantly and
 * with no chance of a hallucinated call; anything it doesn't recognise falls
 * through to Needle.
 */
class RuleRouter : Router {
    private val i = RegexOption.IGNORE_CASE
    private val open = Regex("^(?:please\\s+)?(?:open|launch|start|go to|switch to|show)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+app)?$", i)
    private val click = Regex("^(?:tap|click|press|hit|select|choose)\\s+(?:on\\s+)?(?:the\\s+)?(.+?)$", i)
    private val type = Regex("^(?:type|write|enter)\\s+(?:in\\s+)?(.+)$", i)
    private val search = Regex("^(?:search|find|look)\\s+(?:for\\s+|up\\s+)?(.+)$", i)
    private val bare = Regex("^(?:a bit\\s+|a little\\s+)?(up|down|left|right)(?:\\s+(?:a bit|a little|more|again|please))*$", i)
    private val goDir = Regex("^(?:go|move)\\s+(up|down)(?:\\s+.*)?$", i)
    private val scroll = Regex("^scroll(?:\\s+(up|down))?(?:\\s+.*)?$", i)
    private val swipe = Regex("^swipe\\s+(up|down|left|right)(?:\\s+.*)?$", i)
    private val back = Regex("^(?:go\\s+|hit\\s+|press\\s+|tap\\s+)?(?:back|to (?:the )?previous screen|previous screen)$", i)
    private val home = Regex("^(?:go\\s+|take me\\s+)?(?:to\\s+)?(?:the\\s+)?home(?:\\s*screen)?$", i)
    private val keyboard = Regex("^(?:close|hide|dismiss|remove|get rid of|put away)\\s+(?:the\\s+)?keyboard$", i)
    private val url = Regex("^(?:go to|open|visit|load|navigate to|browse to)\\s+((?:https?://)?[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:com|org|net|in|io|co|dev|ai|edu|gov|app|me|tv|uk)(?:/\\S*)?)$", i)
    private val longPress = Regex("^(?:long[- ]?press|press and hold|touch and hold|hold down|hold)\\s+(?:on\\s+)?(?:the\\s+)?(.+)$", i)
    private val doubleTap = Regex("^double[- ]?(?:tap|click)(?:\\s+(?:on\\s+)?(?:the\\s+)?(.+))?$", i)
    private val zoom = Regex("^(?:zoom|pinch)\\s+(in|out)(?:\\s+.*)?$", i)
    private val refresh = Regex("^(?:refresh|reload)(?:\\s+(?:the|this)?\\s*(?:page|site|tab|it))?$", i)
    private val describeQ = Regex("^(?:what(?:'s| is) on (?:the |this |my )?screen|what(?:'s| is) (?:this|here|this page|this screen)|describe (?:the |this )?(?:screen|page)|read (?:the |this )?(?:screen|page)|what (?:do|can) you see|what am i looking at|tell me what(?:'s| is) on (?:the )?screen)(?: (?:now|right now))?$", i)
    // "is there a login button", "do we have wifi on the screen", "can you see youtube", "where is the search bar", "see a cat"
    private val onScreenQ = Regex("^(?:(?:is|are) there (?:a |an |any |the |some )?(.+?)|(?:do|did) (?:we|you|i) (?:have|see) (?:a |an |any |the |some )?(.+?)|(?:can|could) (?:you|i|we) see (?:a |an |any |the |some )?(.+?)|see (?:a |an |any |the |some )?(.+?)|where(?:'s| is| are) (?:the |a |my )?(.+?)|is (?:the )?(.+?) (?:showing|visible|there))(?: (?:on|in) (?:the |this )?(?:screen|page)| here| anywhere)?$", i)
    // "more more more", "again and again", "more, more": one repeat per word.
    private val repeatRun = Regex("^(?:please\\s+)?(?:more|again|keep going)(?:[\\s,]+(?:and\\s+)?(?:more|again|keep going))+(?:\\s+please)?$", i)
    private val repeat = Regex("^(?:(?:do\\s+(?:it|that|this)\\s+)?again|(?:one\\s+)?more(?:\\s+(?:time|times|please))?|once more|repeat(?:\\s+(?:it|that|this|the last one))?|keep going|same again|one more time|twice|thrice|(?:\\d|one|two|three|four|five)\\s+(?:more\\s+)?times|(?:again\\s+)?(?:and\\s+)?again(?:\\s+please)?)$", i)
    private val submit = Regex("^(?:(?:press|hit|tap)\\s+(?:the\\s+)?(?:enter|go|return)(?:\\s+(?:key|button))?|(?:press|hit)\\s+(?:the\\s+)?search(?:\\s+(?:key|button))?|tap\\s+(?:the\\s+)?search\\s+(?:key|button)|submit(?: it)?|enter|go|search it|search that)$", i)
    private val clearText = Regex("^(?:clear|erase|wipe|empty|delete|remove)(?:\\s+(?:it|this|that|all|everything|all the text|the text|text|the search(?: bar| box| field)?|search(?: bar| box)?|the field|field|the box|the query|query))?$", i)
    private val closeCurrent = Regex("^(?:close|quit|exit|kill|dismiss)(?:\\s+(?:this|the|current|it))?(?:\\s+app)?$", i)
    private val closeNamed = Regex("^(?:close|quit|exit|kill|force stop|force close)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", i)
    private val recents = Regex("^(?:show\\s+|open\\s+|go to\\s+)?(?:the\\s+)?(?:recent apps|recents|recent|app switcher|overview|multitask(?:ing)?)$", i)
    private val notifications = Regex("^(?:show\\s+|open\\s+|pull down\\s+|check\\s+)?(?:the\\s+|my\\s+)?notifications?(?:\\s+(?:shade|panel))?$", i)
    private val quickSettings = Regex("^(?:show\\s+|open\\s+)?(?:the\\s+)?quick settings$", i)
    private val lock = Regex("^lock(?:\\s+the)?(?:\\s+(?:screen|phone|device))?$", i)
    private val screenshot = Regex("^(?:take\\s+(?:a\\s+)?)?screen\\s*shot$", i)

    override fun route(step: String, screen: Screen): ToolCall? {
        val s = step.trim()
        if (back.matches(s)) return ToolCall(Tools.GO_BACK)
        if (home.matches(s)) return ToolCall(Tools.GO_HOME)
        if (recents.matches(s)) return ToolCall(Tools.SYSTEM, mapOf("action" to "recents"))
        if (notifications.matches(s)) return ToolCall(Tools.SYSTEM, mapOf("action" to "notifications"))
        if (quickSettings.matches(s)) return ToolCall(Tools.SYSTEM, mapOf("action" to "quick_settings"))
        if (lock.matches(s)) return ToolCall(Tools.SYSTEM, mapOf("action" to "lock_screen"))
        if (screenshot.matches(s)) return ToolCall(Tools.SYSTEM, mapOf("action" to "screenshot"))
        // Before the close-app rules: "close keyboard" is not an app.
        if (keyboard.matches(s)) return ToolCall(Tools.GO_BACK)
        if (clearText.matches(s)) return ToolCall(Tools.CLEAR_TEXT)
        if (submit.matches(s)) return ToolCall(Tools.SUBMIT)
        if (describeQ.matches(s)) return ToolCall(Tools.DESCRIBE)
        onScreenQ.matchEntire(s)?.let { m -> m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.let { return ToolCall(Tools.ON_SCREEN, mapOf("thing" to it.trim())) } }
        if (repeatRun.matches(s)) return ToolCall(Tools.REPEAT, mapOf("times" to "1"))
        repeat.matchEntire(s)?.let { return ToolCall(Tools.REPEAT, mapOf("times" to "1")) }
        // Refresh is a button (often in the ⋮ menu), not a gesture.
        if (refresh.matches(s)) return ToolCall(Tools.CLICK, mapOf("target" to "refresh"))
        longPress.matchEntire(s)?.let { return ToolCall(Tools.LONG_PRESS, mapOf("target" to it.groupValues[1])) }
        doubleTap.matchEntire(s)?.let { return ToolCall(Tools.DOUBLE_TAP, mapOf("target" to it.groupValues[1])) }
        zoom.matchEntire(s)?.let { return ToolCall(Tools.ZOOM, mapOf("direction" to it.groupValues[1].lowercase())) }
        if (closeCurrent.matches(s)) return ToolCall(Tools.CLOSE_APP)
        closeNamed.matchEntire(s)?.let { return ToolCall(Tools.CLOSE_APP, mapOf("app" to it.groupValues[1])) }
        // A bare direction is a move: "down", "up please", "left".
        bare.matchEntire(s)?.let {
            val d = it.groupValues[1].lowercase()
            return ToolCall(if (d == "up" || d == "down") Tools.SCROLL else Tools.SWIPE, mapOf("direction" to d))
        }
        goDir.matchEntire(s)?.let { return ToolCall(Tools.SCROLL, mapOf("direction" to it.groupValues[1].lowercase())) }
        scroll.matchEntire(s)?.let { return ToolCall(Tools.SCROLL, mapOf("direction" to (it.groupValues[1].ifEmpty { "down" }).lowercase())) }
        swipe.matchEntire(s)?.let { return ToolCall(Tools.SWIPE, mapOf("direction" to it.groupValues[1].lowercase())) }
        type.matchEntire(s)?.let { return ToolCall(Tools.TYPE_TEXT, mapOf("text" to it.groupValues[1])) }
        search.matchEntire(s)?.let { return ToolCall(Tools.SEARCH, mapOf("query" to it.groupValues[1])) }
        click.matchEntire(s)?.let { return ToolCall(Tools.CLICK, mapOf("target" to it.groupValues[1])) }
        url.matchEntire(s)?.let { return ToolCall(Tools.SEARCH, mapOf("query" to it.groupValues[1])) }
        open.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]
            // "open the menu" inside an app is a tap, not an app launch.
            val app = AppIndex.best(name)
            if (app != null && app.score >= AppIndex.AUTO_LAUNCH) return ToolCall(Tools.OPEN_APP, mapOf("app" to name))
            // "launch chrome for me": the app is inside the tail, not the whole tail.
            mentionedApp(s)?.let { return ToolCall(Tools.OPEN_APP, mapOf("app" to it)) }
            if (screen.find(name) != null) return ToolCall(Tools.CLICK, mapOf("target" to name))
            // Not an app ("open a new tab", "open history"): a thing to tap, on screen or in the menu.
            if (AppIndex.all().isNotEmpty() && (app == null || app.score < 0.6)) return ToolCall(Tools.CLICK, mapOf("target" to name.removePrefix("a ").removePrefix("an ")))
            return ToolCall(Tools.OPEN_APP, mapOf("app" to name))
        }
        // A sentence that names an installed app is a request to open it:
        // "bring up the clock", "I want to see my contacts", "get me to the camera".
        // Measured on Android 11: Needle 2 mapped these to scroll(up) / search / go_back.
        mentionedApp(s)?.let { return ToolCall(Tools.OPEN_APP, mapOf("app" to it)) }

        // A bare word or two that names an app is the spotlight case: "WhatsApp".
        if (Fuzzy.normalize(s).split(' ').size <= 3) {
            val app = AppIndex.best(s)
            if (app != null && app.score >= 0.88) return ToolCall(Tools.OPEN_APP, mapOf("app" to s))
            // ...or something on screen: "Mom", "Settings".
            val hit = screen.find(s)
            if (hit != null && hit.score >= 0.88) return ToolCall(Tools.CLICK, mapOf("target" to s))
        }
        return null
    }

    private val openish = Regex("\\b(open|launch|start|see|show|view|check|use|bring up|get me|take me|go to|switch to|want|need|run)\\b", i)

    /** The longest 1-3 word run in [s] that exactly names an installed app, if the sentence asks to go there. */
    private fun mentionedApp(s: String): String? {
        if (!openish.containsMatchIn(s)) return null
        val words = Fuzzy.normalize(s).split(' ')
        for (n in 3 downTo 1) {
            for (start in 0..words.size - n) {
                val gram = words.subList(start, start + n).joinToString(" ")
                if (gram.length < 3 || gram in STOP) continue
                val m = AppIndex.best(gram) ?: continue
                if (m.score >= 0.98) return gram
            }
        }
        return null
    }

    private companion object {
        val STOP = setOf("the", "app", "my", "see", "use", "want", "need", "open", "show", "start", "check", "phone", "screen")
    }
}

/**
 * Needle 3 as the fallback router. It sees the step, never the UI tree: the
 * current app and a handful of visible labels go into the PINNED system
 * prompt (measured on the web harness: state in the user turn gets read as
 * the request; in the system prompt it lifted confidence to 1.000).
 */
class NeedleRouter(private val minConfidence: Double = 0.1) : Router {
    companion object {
        const val SCREEN_TOKENS = 600
        /**
         * Screen in the prompt: off. Any change to the pinned prompt means the engine
         * reads the whole prompt + tools again: measured on a Realme 3 Pro (SD710) that
         * is 15–22 s per screen change, against ~0.9 s for a decision on a pinned prompt.
         * A fixed prompt is read once at start and never again. The harness finds the
         * target on screen itself (tree, then Mirage).
         */
        const val SCREEN_IN_PROMPT = false
    }

    /** Pin [screen]'s context now; a later route() on the same screen skips the prefill. */
    fun prewarm(screen: Screen) {
        if (!NeedleEngine.ready) return
        val app = AppIndex.byPackage(screen.pkg)?.label ?: screen.pkg.ifEmpty { "home screen" }
        NeedleEngine.pin(context(app, screen), Tools.json)
    }

    override fun route(step: String, screen: Screen): ToolCall? {
        if (!NeedleEngine.ready) return null
        val app = AppIndex.byPackage(screen.pkg)?.label ?: screen.pkg.ifEmpty { "home screen" }
        val system = context(app, screen)
        lastSystem = system
        if (!NeedleEngine.pin(system, Tools.json)) return null
        // Lower-case so the tools' trigger patterns match whatever the recogniser capitalised.
        val raw = NeedleEngine.complete(step.trim().lowercase()) ?: return null
        lastRaw = raw
        return parse(raw)
    }

    /**
     * What the model knows about the phone on EVERY command: the app in front
     * and the whole visible screen as the trimmed XML (inputs, lists, buttons,
     * rows with their text, focus, scrollability), within [SCREEN_TOKENS].
     * It goes in the pinned system turn ("session facts"), so the engine
     * prefills it once per screen and reuses the cached KV until the screen
     * changes; a repeat command on the same screen pays nothing for it.
     */
    fun context(app: String, screen: Screen): String = if (!SCREEN_IN_PROMPT) FIXED else buildString {
        append("You operate an Android phone for the user: one tool call per request, on the app shown below. ")
        append("For click, copy the target from a t=\"...\" on the screen when one matches; menu items and positions like first link are fine too. ")
        append("The user may first describe a thing and then say tap it, press that or click on it: then the target is the thing described, ")
        append("and if they say what it really is (a logo that is a search bar), use what it is: search bar. ")
        append("If the request is not about using the phone, call no tool. ")
        append("Current app: ").append(app).append(".\n")
        if (screen.elements.isNotEmpty()) append("Screen:\n").append(screen.toXml(SCREEN_TOKENS))
        else append("Screen: unreadable.")
        // Accessibility + Mirage: on thin screens, what the screenshot shows that the tree doesn't.
        com.needle.launcher.vision.Vision.cachedText(screen.signature)?.takeIf { it.isNotEmpty() }?.let {
            append("\nAlso visible (from the screenshot): ").append(it.joinToString(" | "))
        }
    }

    /** The prompt when the screen is left out: the same text always, so it is read once. */
    private val FIXED = "You operate an Android phone for the user: one tool call per request. " +
        "For click, the target is the thing the user names; menu items and positions like first link are fine too. " +
        "The user may first describe a thing and then say tap it, press that or click on it: then the target is the thing described, " +
        "and if they say what it really is (a logo that is a search bar), use what it is: search bar. " +
        "If the request is not about using the phone, call no tool."

    @Volatile var lastSystem: String? = null

    /** The last raw engine envelope, for the debug ROUTE log. */
    @Volatile var lastRaw: String? = null

    /**
     * The Cactus guide's routing: an empty call list is a refusal; the engine
     * already withholds calls under its 0.1 floor (suppressed_calls). Above
     * that, [minConfidence] decides. With always-on listening, a middling
     * score is far more often chatter than a command, so it is ignored.
     */
    private fun parse(raw: String): ToolCall? = runCatching {
        val o = JSONObject(raw)
        if (o.optBoolean("success", true).not()) return null
        val confidence = o.optDouble("confidence", 0.0)
        val ungrounded = o.optJSONObject("validation")?.optJSONArray("ungrounded")?.length() ?: 0
        if (confidence < minConfidence || ungrounded > 0) return null
        val call = o.optJSONArray("function_calls")?.optJSONObject(0) ?: return null
        val argsJson = call.optJSONObject("arguments") ?: JSONObject()
        val args = argsJson.keys().asSequence().associateWith { argsJson.opt(it)?.toString().orEmpty() }
        ToolCall(call.getString("name"), args, source = "needle", confidence = confidence)
    }.getOrNull()
}
