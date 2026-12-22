package com.needle.launcher.agent

import org.json.JSONArray
import org.json.JSONObject

/** One primitive the agent decided on. Arguments are strings: names and visible text, never selectors. */
data class ToolCall(
    val name: String,
    val args: Map<String, String> = emptyMap(),
    /** "rule" or "needle": who decided. */
    val source: String = "rule",
    val confidence: Double = 1.0,
) {
    fun arg(k: String): String = args[k].orEmpty()
    override fun toString(): String =
        "$name(" + args.entries.joinToString { "${it.key}=\"${it.value}\"" } + ")"

    /** How the call reads to a person, for "Scroll down?" confirmations. */
    fun describe(): String = when (name) {
        Tools.OPEN_APP -> "Open ${arg("app")}"
        Tools.CLICK -> "Tap \"${arg("target")}\""
        Tools.TYPE_TEXT -> "Type \"${arg("text")}\""
        Tools.SEARCH -> "Search for \"${arg("query")}\""
        Tools.SCROLL -> "Scroll ${arg("direction")}"
        Tools.SWIPE -> "Swipe ${arg("direction")}"
        Tools.GO_BACK -> "Go back"
        Tools.GO_HOME -> "Go home"
        Tools.CLOSE_APP -> if (arg("app").isBlank()) "Close this app" else "Close ${arg("app")}"
        Tools.SYSTEM -> "Open " + arg("action").replace('_', ' ')
        else -> toString()
    }
}

/**
 * The whole vocabulary: ten phone primitives that drive any app. Written the
 * way the Cactus guide says Needle reads tools: one narrow action per tool, a
 * plain description that lists the words people use, enum values named the way
 * people say them, and `triggers` (regexes the engine matches against the
 * request) so a phrasing that must reach a tool always does.
 */
object Tools {
    const val OPEN_APP = "open_app"
    const val CLICK = "click"
    const val TYPE_TEXT = "type_text"
    const val CLEAR_TEXT = "clear_text"
    const val SUBMIT = "submit"
    const val LONG_PRESS = "long_press"
    const val REPEAT = "repeat_last"
    const val ON_SCREEN = "is_on_screen"
    const val DESCRIBE = "describe_screen"
    const val DOUBLE_TAP = "double_tap"
    const val ZOOM = "zoom"
    const val SEARCH = "search"
    const val SCROLL = "scroll"
    const val SWIPE = "swipe"
    const val GO_BACK = "go_back"
    const val GO_HOME = "go_home"
    const val CLOSE_APP = "close_app"
    const val SYSTEM = "system"

    /** [SYSTEM] actions: each one is a direct Android call (performGlobalAction), no gestures. */
    val SYSTEM_ACTIONS = listOf("recents", "notifications", "quick_settings", "lock_screen", "screenshot")

    private fun tool(
        name: String, description: String,
        props: JSONObject = JSONObject(), required: List<String> = emptyList(),
        triggers: List<String> = emptyList(),
    ) = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required)))
        .apply { if (triggers.isNotEmpty()) put("triggers", JSONArray(triggers)) }

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun enumOf(desc: String, vararg v: String) =
        JSONObject().put("type", "string").put("description", desc).put("enum", JSONArray(v.toList()))

    val json: String by lazy {
        JSONArray(
            listOf(
                tool(OPEN_APP,
                    "Open or launch an installed app by its name. Covers: open, launch, start, bring up, go to, show me, take me to an app.",
                    JSONObject().put("app", str("the app's name, e.g. WhatsApp, Settings, Camera")), listOf("app"),
                    listOf("^(open|launch|start) ")),
                tool(CLICK,
                    "Tap, press, click, select or open one thing in the current app: a button, link, tab, icon, contact, chat or list item on the screen; " +
                        "an app-menu item such as new tab, refresh, reload, share, downloads, find in page; " +
                        "or a position such as first link, second result, last option. " +
                        "When the user describes something and then says tap it, the target is the described thing: " +
                        "'there is a red button at the bottom, press it' -> red button; 'there is a link called images, click on it' -> images; " +
                        "'a logo that is a search bar, tap it' -> search bar.",
                    JSONObject().put("target", str("the thing's text as written on the screen, or the menu item, or the position such as first link")), listOf("target"),
                    listOf("^(tap|click|press|hit|select)\\b")),
                tool(TYPE_TEXT,
                    "Type, write, enter or input text into the text box on the screen.",
                    JSONObject().put("text", str("exactly the words to type")), listOf("text"),
                    listOf("^(type|write|enter|input)\\b")),
                tool(ON_SCREEN,
                    "Answer a question about whether something is on the screen, and where: is there, are there, do we have, do you see, can you see, where is, any, is it showing. Answers yes or no; does not tap anything.",
                    JSONObject().put("thing", str("what to look for, e.g. login button, Wi-Fi, YouTube link, a cat")), listOf("thing"),
                    listOf("^(is|are) there\\b", "^(do|did) (we|you|i) (have|see)\\b", "^(can|could) (you|i) see\\b", "^where('s| is| are)\\b")),
                tool(DESCRIBE,
                    "Say what is on the screen right now: what's on the screen, what am I looking at, what do you see, describe the screen, read the screen, what page is this. Does not tap anything.",
                    triggers = listOf("\\b(what('s| is) on (the |this )?screen|describe (the |this )?screen|read (the |this )?screen|what (do|can) you see|what am i looking at)\\b")),
                tool(REPEAT,
                    "Do the previous action again, on the screen as it is now: again, more, once more, repeat, repeat that, do it again, same again, keep going, one more time, twice, three more times. Only when no new action is named.",
                    JSONObject().put("times", str("how many times, 1 to 5; twice = 2").put("default", "1")),
                    triggers = listOf("^(again|more|once more|repeat|keep going|same again)\\b", "\\b(again|one more time|once more)$", "^(twice|(two|three|four|five|\\d) (more )?times)$")),
                tool(LONG_PRESS,
                    "Long press, press and hold, or touch and hold one thing on the screen (to select it or open its options).",
                    JSONObject().put("target", str("the thing's text as written on the screen, or a position such as first message")), listOf("target"),
                    listOf("\\b(long press|press and hold|touch and hold|hold down)\\b")),
                tool(DOUBLE_TAP,
                    "Double tap one thing on the screen, or the middle of the screen if nothing is named.",
                    JSONObject().put("target", str("the thing's text on the screen; empty for the middle").put("default", "")),
                    triggers = listOf("\\bdouble[- ]?tap\\b", "\\bdouble[- ]?click\\b")),
                tool(ZOOM,
                    "Zoom in or out with a two-finger pinch: zoom in = bigger, closer; zoom out = smaller, further.",
                    JSONObject().put("direction", enumOf("in or out", "in", "out")), listOf("direction"),
                    listOf("\\bzoom (in|out)\\b", "\\bpinch\\b")),
                tool(SUBMIT,
                    "Press enter, go or search on the keyboard to submit what was typed.",
                    JSONObject(), emptyList(),
                    listOf("^(press|hit|tap) (enter|go|return)\\b", "^(submit|enter|go)$")),
                tool(CLEAR_TEXT,
                    "Clear, erase, delete or empty all the text in the search box or text field.",
                    JSONObject(), emptyList(),
                    listOf("^(clear|erase|wipe|empty)\\b", "^(delete|remove) (the |all )?(text|search|query|everything)")),
                tool(SEARCH,
                    "Search or find something inside the current app, or go to a website in the browser: a contact, chat, setting, web search or web address.",
                    JSONObject().put("query", str("the words or web address to search for")), listOf("query"),
                    listOf("^(search|find|look up|look for)\\b")),
                tool(SCROLL,
                    "Scroll the list or page on the screen to see more. down = lower, further, next, page down. up = higher, page up, to the top. Not for refreshing or reloading.",
                    JSONObject().put("direction", enumOf("which way the content moves", "down", "up")), listOf("direction"),
                    listOf("\\bscroll\\b", "\\bpage (up|down)\\b")),
                tool(SWIPE,
                    "Swipe or flick the screen with one finger: left, right, up or down.",
                    JSONObject().put("direction", enumOf("which way the finger moves", "left", "right", "up", "down")), listOf("direction"),
                    listOf("\\b(swipe|flick)\\b")),
                tool(GO_BACK,
                    "Go back to the previous screen. Covers: back, go back, previous, return, undo that screen.",
                    triggers = listOf("^(go )?back$", "\\bprevious screen\\b")),
                tool(GO_HOME,
                    "Go to the phone's home screen. Covers: home, go home, home screen, main screen, take me home.",
                    triggers = listOf("\\bhome ?screen\\b", "^(go |take me )?home$")),
                tool(CLOSE_APP,
                    "Close, quit, exit, kill or shut an app completely. Leave app empty for the app on screen now.",
                    JSONObject().put("app", str("the app's name; empty for the current app").put("default", "")),
                    triggers = listOf("^(close|quit|exit|kill|shut)\\b")),
                tool(SYSTEM,
                    "Open a phone system panel or action: recents (recent apps, app switcher), notifications (notification shade), quick_settings, lock_screen (lock the phone), screenshot (take a screenshot).",
                    JSONObject().put("action", enumOf("the system panel or action", *SYSTEM_ACTIONS.toTypedArray())), listOf("action"),
                    listOf("\\b(recent apps|recents|notifications?|quick settings|screen ?shot)\\b", "^lock\\b")),
            )
        ).toString()
    }
}
