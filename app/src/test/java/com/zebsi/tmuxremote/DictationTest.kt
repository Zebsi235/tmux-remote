package com.zebsi.tmuxremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The spoken command that sends what was dictated. */
class DictationTest {

    @Test
    fun sendOnItsOwnOrAtTheEnd() {
        for (s in listOf("send", "enter", "senden", "abschicken", " Send ", "enter send", "send soon".replace("soon", "sen"), "send sen sent")) {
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
    fun aLoneMisheardSendIsNeverEnter() {
        // Review finding 3: "sand" on its own pressed Enter on whatever was at the prompt.
        for (s in listOf("sand", "sent", " Sand ", "sen", "sand sent")) {
            assertEquals(s, false, splitSend(s).second)
            assertTrue(s, isMisheardSend(s))
        }
        for (s in listOf("send", "sand castle", "the message was sent", "")) assertFalse(s, isMisheardSend(s))
        assertEquals("" to true, splitSend("send sand"))
    }

    @Test
    fun hangUpOnlyOnItsOwn() {
        for (s in listOf("hang up", " Hang  up ", "auflegen", "end call")) assertTrue(s, isHangUpWord(s))
        for (s in listOf("", "hang", "do not hang up yet", "soll ich auflegen")) assertFalse(s, isHangUpWord(s))
    }

    @Test
    fun cancelAndNoise() {
        for (s in listOf("scratch that", "cancel", " Never  mind ", "abbrechen")) assertTrue(s, isCancelWord(s))
        for (s in listOf("", "cancel the build", "do not scratch that")) assertFalse(s, isCancelWord(s))
        for (s in listOf("but", "am", " the ", "und")) assertTrue(s, isNoise(s))
        for (s in listOf("", "yes", "but why", "nein")) assertFalse(s, isNoise(s))
    }
}
