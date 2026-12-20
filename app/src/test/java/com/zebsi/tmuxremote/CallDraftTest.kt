package com.zebsi.tmuxremote

import com.zebsi.tmuxremote.CallDraft.Heard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call's own draft: nothing reaches the terminal until the whole message is submitted. */
class CallDraftTest {

    @Test
    fun sendNeedsWordsOfThisCall() {
        val d = CallDraft()
        // A lone send with nothing said in the call must not press Enter on the prompt.
        assertEquals(Heard.NOTHING_TO_SEND, d.hear("send"))
        assertEquals(Heard.MISHEARD, d.hear("sand"))
        assertTrue(d.isEmpty())
        assertEquals(Heard.ADDED, d.hear("check the build"))
        assertEquals(Heard.MISHEARD, d.hear("sand"))
        assertEquals("check the build", d.text)
        assertEquals(Heard.SEND, d.hear("and push it send"))
        assertEquals("check the build and push it", d.take())
        assertTrue(d.isEmpty())
    }

    @Test
    fun cancelOnlyDropsTheCallsOwnWords() {
        val d = CallDraft()
        d.hear("hello there")
        assertEquals(Heard.CANCEL, d.hear("scratch that"))
        assertTrue(d.isEmpty())
        assertEquals(Heard.HANG_UP, d.hear("hang up"))
        assertEquals(Heard.NOISE, d.hear("uh"))
    }

    @Test
    fun aWithdrawnGuessReArmsThePause() {
        // Review finding 7: a partial that vanished left the draft waiting for ever.
        val d = CallDraft()
        d.hear("one two three")
        assertTrue(d.timerWanted())
        d.partial = "and"
        assertFalse(d.timerWanted()) // still talking
        d.partial = ""               // the recogniser withdrew it; the final result is empty
        assertTrue(d.timerWanted())
        assertEquals(3000L, d.pauseMs(3000))
        val short = CallDraft().apply { hear("yes") }
        assertEquals(5000L, short.pauseMs(3000))
    }

    @Test
    fun aMessageThatCouldNotGoOutIsKept() {
        val d = CallDraft()
        d.hear("first part")
        val t = d.take()
        d.hear("second")
        d.restore(t)
        assertEquals("first part second", d.text)
        assertEquals(3, d.words)
    }

    @Test
    fun portsAreChecked() {
        assertEquals(22, parsePort(""))
        assertEquals(2222, parsePort(" 2222 "))
        for (bad in listOf("0", "65536", "22a", "-1")) assertEquals(bad, null, parsePort(bad))
    }

    @Test
    fun longSentencesAreSpokenInPieces() {
        val long = "The real numbers are in, and they're better than you feared, because all three registrations together come to about twenty six euros once and then a small fee every year after that."
        val pieces = speechPieces("Short one. $long Done!")
        assertEquals("Short one.", pieces.first())
        assertEquals("Done!", pieces.last())
        assertTrue(pieces.all { it.length <= MAX_PIECE })
        assertEquals(long.replace(" ", ""), pieces.drop(1).dropLast(1).joinToString("").replace(" ", ""))
        assertEquals(listOf("Fine."), speechPieces("Fine."))
    }
}
