package com.needle.launcher.agent

import com.needle.launcher.a11y.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class StepsTest {
    @Test fun verbAfterAppNameIsANewStep() {
        assertEquals(listOf("open calendar", "click on the arrow on the bottom right"), Steps.split("open calendar click on the arrow on the bottom right"))
        assertEquals(listOf("open chrome", "search for youtube"), Steps.split("open chrome search for youtube"))
        assertEquals(listOf("open play store", "tap the search bar"), Steps.split("open play store tap the search bar"))
        assertEquals(listOf("open google search"), Steps.split("open google search"))
        assertEquals(listOf("open chrome", "search for youtube"), Steps.split("open chrome and search for youtube"))
    }

    @Test fun splitsOnlyBeforeAVerb() {
        assertEquals(listOf("open whatsapp", "search mom", "type hello there", "tap send"),
            Steps.split("open whatsapp and search mom then send hello there"))
        assertEquals(listOf("type salt and pepper"), Steps.split("type salt and pepper"))
        assertEquals(listOf("open settings", "scroll down", "tap network"),
            Steps.split("open settings, scroll down and then tap network"))
        assertEquals(listOf("close whatsapp", "go home"), Steps.split("close whatsapp and go home"))
    }

    @Test fun bareSendIsATap() {
        assertEquals(listOf("tap send"), Steps.split("send"))
        assertEquals(listOf("tap send"), Steps.split("send it"))
    }
}

class RuleRouterTest {
    private val r = RuleRouter()
    private fun route(s: String) = r.route(s, Screen.EMPTY)

    @Test fun primitives() {
        assertEquals(ToolCall(Tools.CLICK, mapOf("target" to "new chat")), route("tap on the new chat"))
        assertEquals(ToolCall(Tools.TYPE_TEXT, mapOf("text" to "hello")), route("type hello"))
        assertEquals(ToolCall(Tools.SEARCH, mapOf("query" to "mom")), route("search for mom"))
        assertEquals(ToolCall(Tools.SCROLL, mapOf("direction" to "down")), route("scroll"))
        assertEquals(ToolCall(Tools.SCROLL, mapOf("direction" to "up")), route("scroll up a bit"))
        assertEquals(ToolCall(Tools.SWIPE, mapOf("direction" to "left")), route("swipe left"))
        assertEquals(ToolCall(Tools.OPEN_APP, mapOf("app" to "whatsapp")), route("open whatsapp"))
    }

    @Test fun fillerIsStripped() {
        assertEquals("hit search", Steps.strip("Please hit search"))
        assertEquals("tap search", Steps.strip("can you please tap search for me"))
        assertEquals("select the first option", Steps.strip("Now you need to select the first option."))
        assertEquals("tap on youtube link", Steps.strip("now you need to tap on YouTube link").lowercase())
    }

    @Test fun clearAndKeyboard() {
        for (s in listOf("clear", "clear it", "clear the search bar", "erase the text", "delete everything", "clear search"))
            assertEquals(s, Tools.CLEAR_TEXT, route(s)?.name)
        for (s in listOf("press enter", "hit enter", "submit", "search it", "press the search button"))
            assertEquals(s, Tools.SUBMIT, route(s)?.name)
        for (s in listOf("close keyboard", "hide the keyboard", "dismiss keyboard"))
            assertEquals(s, Tools.GO_BACK, route(s)?.name)
    }

    @Test fun questions() {
        assertEquals(Tools.DESCRIBE, route("what's on the screen")?.name)
        assertEquals(Tools.DESCRIBE, route("what am i looking at")?.name)
        assertEquals(Tools.DESCRIBE, route("describe the screen")?.name)
        val q = mapOf("is there a login button" to "login button", "do we have wifi on the screen" to "wifi",
            "see a cat" to "cat", "where is the search bar" to "search bar", "are there any videos" to "videos")
        for ((said, thing) in q) {
            val c = route(said)
            assertEquals(said, Tools.ON_SCREEN, c?.name); assertEquals(said, thing, c?.arg("thing"))
        }
    }

    @Test fun canYouSeeIsAQuestion() {
        assertEquals("can you see youtube", Steps.split("can you see youtube").single())
        assertEquals("tap search", Steps.split("can you tap search").single())
        assertEquals(Tools.ON_SCREEN, route("can you see youtube")?.name)
        assertTrue(Agent.looksLikeCommand("what's on the screen now"))
    }

    @Test fun repeatRuns() {
        for (s in listOf("more more more", "more more", "again and again", "more, more, more", "again again again again", "more more more more more"))
            assertEquals(s, Tools.REPEAT, route(s)?.name)
        assertTrue(Agent.looksLikeCommand("more more more more more"))
        for (s in listOf("keep going keep going", "keep going keep going keep going", "again more keep going"))
            assertEquals(s, Tools.REPEAT, route(s)?.name)
        assertTrue(Agent.looksLikeCommand("keep going keep going keep going"))
    }

    @Test fun spokenNumbersTypeAsDigits() {
        assertEquals("55512", Agent.spokenDigits("five five five one two"))
        assertEquals("25", Agent.spokenDigits("twenty five"))
        assertEquals("9800", Agent.spokenDigits("nine eight double oh"))
        assertEquals("42", Agent.spokenDigits("42"))
        assertEquals("one more thing", Agent.spokenDigits("one more thing"))
        assertEquals("hello", Agent.spokenDigits("hello"))
    }

    @Test fun repeatCountsEveryWord() {
        assertEquals(3, Agent.repeatCount("1", "again again again"))
        assertEquals(3, Agent.repeatCount("1", "keep going keep going keep going"))
        assertEquals(3, Agent.repeatCount("1", "again more keep going"))
        assertEquals(2, Agent.repeatCount("1", "again and again"))
        assertEquals(1, Agent.repeatCount("1", "keep going"))
        assertEquals(5, Agent.repeatCount("1", "5 more times"))
    }

    @Test fun repeatLast() {
        for (s in listOf("again", "more", "once more", "one more time", "repeat", "repeat that", "do it again", "keep going", "twice", "3 more times", "again and again"))
            assertEquals(s, Tools.REPEAT, route(s)?.name)
        // A named direction is still its own action, not a repeat.
        assertEquals(Tools.SCROLL, route("down more")?.name)
        assertEquals(Tools.SCROLL, route("scroll down")?.name)
    }

    @Test fun gestures() {
        assertEquals(Tools.LONG_PRESS, route("long press the first message")?.name)
        assertEquals(Tools.LONG_PRESS, route("press and hold mom")?.name)
        assertEquals(Tools.DOUBLE_TAP, route("double tap")?.name)
        assertEquals(Tools.DOUBLE_TAP, route("double tap the photo")?.name)
        assertEquals("in", route("zoom in")?.arg("direction"))
        assertEquals("out", route("pinch out")?.arg("direction"))
    }

    @Test fun bareDirections() {
        for ((s, tool, dir) in listOf(
            Triple("down", Tools.SCROLL, "down"), Triple("Up", Tools.SCROLL, "up"),
            Triple("down a bit", Tools.SCROLL, "down"), Triple("up please", Tools.SCROLL, "up"),
            Triple("go up a bit", Tools.SCROLL, "up"), Triple("move down", Tools.SCROLL, "down"),
            Triple("left", Tools.SWIPE, "left"), Triple("right", Tools.SWIPE, "right"),
        )) {
            val c = route(s)
            assertEquals(s, tool, c?.name)
            assertEquals(s, dir, c?.arg("direction"))
        }
        assertEquals(Tools.GO_BACK, route("hit back")?.name)
    }

    @Test fun navigation() {
        for (s in listOf("back", "go back", "previous screen", "go to the previous screen"))
            assertEquals(s, Tools.GO_BACK, route(s)?.name)
        for (s in listOf("home", "go home", "go to home screen", "go to the homescreen", "take me home"))
            assertEquals(s, Tools.GO_HOME, route(s)?.name)
    }

    @Test fun closeApp() {
        for (s in listOf("close", "close app", "close this app", "close it", "quit the app"))
            assertEquals(s, ToolCall(Tools.CLOSE_APP), route(s))
        assertEquals(ToolCall(Tools.CLOSE_APP, mapOf("app" to "whatsapp")), route("close whatsapp"))
        assertEquals(ToolCall(Tools.CLOSE_APP, mapOf("app" to "chrome")), route("force stop the chrome app"))
    }

    @Test fun systemActions() {
        val sys = { s: String -> route(s)?.takeIf { it.name == Tools.SYSTEM }?.arg("action") }
        assertEquals("recents", sys("show recent apps"))
        assertEquals("recents", sys("recents"))
        assertEquals("notifications", sys("pull down notifications"))
        assertEquals("quick_settings", sys("open quick settings"))
        assertEquals("lock_screen", sys("lock the phone"))
        assertEquals("screenshot", sys("take a screenshot"))
    }

    @Test fun unknownFallsThroughToNeedle() {
        assertNull(route("I want to chat with my mother about dinner plans"))
    }
}
