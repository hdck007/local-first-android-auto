package com.needle.launcher.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class HearingTest {
    @Test fun scrollMishearings() {
        for (s in listOf("school down", "stroll down", "scroll dawn", "scroll town", "scrolled down", "crawl down", "Scroll down.", "control down", "squirrel down"))
            assertEquals(s, "scroll down", Hearing.snap(s))
        for (s in listOf("school up", "scroll op", "stroll up", "scrolled up")) assertEquals(s, "scroll up", Hearing.snap(s))
        assertEquals("scroll down a bit", Hearing.snap("school down a bit"))
        assertEquals("down", Hearing.snap("done"))
        assertEquals("go down", Hearing.snap("go dawn"))
        assertEquals("go back", Hearing.snap("go bag"))
    }

    @Test fun lostVerbBecomesTap() {
        assertEquals("click the first link of YouTube", Hearing.snap("you got the first link of YouTube"))
        assertEquals("click the first link of YouTube", Hearing.snap("pick up the first link of YouTube"))
        assertEquals("click the YouTube link", Hearing.snap("quick on the YouTube link"))
        assertEquals("click the search button", Hearing.snap("lick the search button"))
        // Has a verb already: untouched.
        assertEquals("open the first link", Hearing.snap("open the first link"))
        // No link/result word: untouched.
        assertEquals("you got the first one", Hearing.snap("you got the first one"))
    }

    @Test fun leavesRealSpeechAlone() {
        assertEquals("call mom", Hearing.snap("call mom"))
        assertEquals("open school app", Hearing.snap("open school app"))
        assertEquals("tap download", Hearing.snap("tap download"))
    }

    @Test fun picksTheGuessThatIsACommand() {
        val exact = { s: String -> s.startsWith("scroll") }
        assertEquals("scroll down", Hearing.choose(listOf("school town hall", "scroll down"), exact) { false })
        assertEquals("scroll down", Hearing.choose(listOf("school down", "cool down"), exact) { false })
        assertEquals("hello there", Hearing.choose(listOf("hello there"), exact) { false })
    }

    @Test fun questionsStayQuestions() {
        org.junit.Assert.assertEquals("can you see the YouTube link", Hearing.snap("can you see the YouTube link"))
        org.junit.Assert.assertEquals("did you see the first result", Hearing.snap("did you see the first result"))
    }

    @Test fun repeatRunsKeepEveryWord() {
        org.junit.Assert.assertEquals("again again again", Hearing.snap("again agai again"))
        org.junit.Assert.assertEquals("keep going keep going keep going", Hearing.snap("Keep going, keep going, keep going."))
        org.junit.Assert.assertEquals("more more more", Hearing.snap("more moore more"))
        org.junit.Assert.assertEquals("again and again", Hearing.snap("agin and again"))
        // Not a run: left alone.
        org.junit.Assert.assertEquals("search again", Hearing.snap("search again"))
    }
}
