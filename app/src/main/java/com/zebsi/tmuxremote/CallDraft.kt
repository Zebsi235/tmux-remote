package com.zebsi.tmuxremote

/**
 * What a call has heard and not sent yet. It lives on the phone only: nothing reaches the
 * terminal until the whole message is submitted, so a hang-up, a cancel or a misheard word can
 * never send or erase text that was already at the prompt. No Android classes; src/test covers it.
 */
internal class CallDraft {
    enum class Heard { HANG_UP, CANCEL, NOISE, MISHEARD, ADDED, SEND, NOTHING_TO_SEND }

    private val parts = ArrayList<String>()

    /** The recogniser's current guess for the sentence being spoken; replaced as it revises it. */
    var partial = ""

    val text: String get() = parts.joinToString(" ")
    val words: Int get() = parts.sumOf { p -> p.split(' ').count { it.isNotEmpty() } }
    fun isEmpty() = parts.isEmpty()

    /** A finished sentence. */
    fun hear(sentence: String): Heard {
        partial = ""
        return when {
            isHangUpWord(sentence) -> Heard.HANG_UP
            isCancelWord(sentence) -> { parts.clear(); Heard.CANCEL }
            isNoise(sentence) -> Heard.NOISE
            isMisheardSend(sentence) -> Heard.MISHEARD
            else -> {
                val (words, send) = splitSend(sentence)
                if (words.isNotEmpty()) parts.add(words)
                when {
                    !send -> if (words.isNotEmpty()) Heard.ADDED else Heard.NOISE
                    parts.isEmpty() -> Heard.NOTHING_TO_SEND
                    else -> Heard.SEND
                }
            }
        }
    }

    /** True when the pause timer should run: there is something to send and nobody is speaking. */
    fun timerWanted() = parts.isNotEmpty() && partial.isEmpty()

    /** How long a pause sends: a word or two may be the start of a sentence with a thinking pause. */
    fun pauseMs(base: Long) = if (words < 3) base + 2000 else base

    /** The message, and the draft is empty again. */
    fun take(): String {
        val t = text
        parts.clear()
        partial = ""
        return t
    }

    /** Put a message back that could not be submitted (the link is reconnecting). */
    fun restore(t: String) {
        if (t.isNotEmpty()) parts.add(0, t)
    }

    fun clear() {
        parts.clear()
        partial = ""
    }
}
