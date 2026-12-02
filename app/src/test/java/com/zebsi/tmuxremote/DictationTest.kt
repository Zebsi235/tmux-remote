package com.zebsi.tmuxremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The spoken command that sends what was dictated. */
class DictationTest {

    @Test
    fun sendOnItsOwnOrAtTheEnd() {
        for (s in listOf("send", "enter", "senden", "abschicken", " Send ", "enter send", "sent", "send soon".replace("soon", "sen"), "send sen sent")) {
            assertEquals(s, "" to true, splitSend(s))
        }
        assertEquals("test" to true, splitSend("test send"))
        assertEquals("can you still respond" to true, splitSend("can you still respond enter send"))
        assertEquals("das war alles" to true, splitSend("das war alles senden"))
        for (s in listOf("send me the file", "the message was sent", "sender", "what did you send yesterday")) {
            assertEquals(s, s to false, splitSend(s))
        }
        assertEquals("" to false, splitSend(""))
    }

    @Test
    fun hangUpOnlyOnItsOwn() {
        for (s in listOf("hang up", " Hang  up ", "auflegen", "end call")) assertTrue(s, isHangUpWord(s))
        for (s in listOf("", "hang", "do not hang up yet", "soll ich auflegen")) assertFalse(s, isHangUpWord(s))
    }
}
