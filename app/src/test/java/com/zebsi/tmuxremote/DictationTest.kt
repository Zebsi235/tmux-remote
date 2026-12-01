package com.zebsi.tmuxremote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The spoken command that sends what was dictated. */
class DictationTest {

    @Test
    fun sendWordOnlyOnItsOwn() {
        for (s in listOf("send", "enter", "senden", "abschicken", " Send ", "enter send")) assertTrue(s, isSendWord(s))
        for (s in listOf("", "send me the file", "can you still respond enter send", "das kannst du senden", "sender")) {
            assertFalse(s, isSendWord(s))
        }
    }
}
