package com.zebsi.tmuxremote

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * A call with the session the phone is attached to: the microphone keeps listening, what was
 * said is typed and sent after a pause, and replies are read out. It belongs to the app, not to
 * a screen, so it goes on with the screen off, with another app in front, and after the app was
 * swiped away; [CallService] keeps Android from stopping it. Main thread only.
 */
object Call {
    private const val SEND_AFTER_MS = 3000L
    private val ui = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var turnedSpeakOn = false
    private var input: TmuxLink.CallInput? = null
    private var callNumber = 0
    var lastOutcome = ""
        private set
    private var unsent = false
    private var unsentWords = 0

    var on = false
        private set

    /** The session the call is with, for the call screen. */
    var name = ""
        private set

    /** What the call is doing right now, in words for the call screen. */
    var status = ""
        private set(v) {
            field = v
            onChange?.invoke()
        }

    /** Set by the screen that shows the call; called whenever [on] or [status] changed. */
    var onChange: (() -> Unit)? = null

    /** Set by the terminal screen while it is visible. */
    var screenVisible = false

    // Never send while a reply is still sounding: wait until it is over and try again.
    private val autoSend: Runnable = object : Runnable {
        override fun run() {
            if (!on || !unsent) return
            if (Speaker.recentlySpoke) ui.postDelayed(this, 1000) else send()
        }
    }

    /** Must be called while the app is on screen (Android rule for the microphone). False when Android refuses. */
    fun start(ctx: Context, hostId: String, title: String): Boolean {
        if (on) return true
        val a = ctx.applicationContext
        if (!CallService.start(a, hostId, title)) return false
        CrashLog.note("call started with $title")
        app = a
        callNumber++
        input = null
        lastOutcome = ""
        on = true
        name = title
        unsent = false
        unsentWords = 0
        turnedSpeakOn = !Store.speakReplies
        if (turnedSpeakOn) {
            Store.speakReplies = true
            TmuxLink.speakingChanged(true)
        }
        status = "Loading the speech model…"
        Dictation.start(a, Store.speechLang, heard, call = true) { if (on) status = "Listening…" }
        Speaker.say(
            if (Store.speechLang == "de") "Anruf läuft. Nach einer kurzen Pause wird gesendet. Sag auflegen zum Beenden."
            else "Call started. Just talk, a short pause sends it. Say hang up to end."
        )
        return true
    }

    fun end() {
        if (!on) return
        CrashLog.note("call ended (screen ${if (screenVisible) "visible" else "away"})")
        on = false
        input = null
        ui.removeCallbacks(autoSend)
        unsent = false
        unsentWords = 0
        Dictation.stop()
        Speaker.stop() // no tone: hanging up needs no "sent" sound
        app?.let { CallService.stop(it) }
        if (turnedSpeakOn) {
            Store.speakReplies = false
            TmuxLink.speakingChanged(false)
        }
        // The link was kept busy for the call; without a screen it goes back to resting.
        if (!screenVisible) TmuxLink.pause()
        status = ""
    }

    /** Throw away what was said and not yet sent. */
    fun cancelUnsent() {
        if (!on) return
        ui.removeCallbacks(autoSend)
        if (unsent) {
            unsent = false
            unsentWords = 0
            input?.write("\u0015") // Ctrl-U: clear the input line
            input = null
            dropped("", "cancelled")
        }
        status = "Thrown away. Listening…"
    }

    private fun send() {
        unsent = false
        unsentWords = 0
        val writer = input ?: TmuxLink.callInput()
        input = null
        val mine = callNumber
        writer.write("\r") { success ->
            if (!on || mine != callNumber) return@write
            if (success) {
                Speaker.callFeedback(sent = true)
                CrashLog.note("call sent a message (screen ${if (screenVisible) "visible" else "away"})")
                lastOutcome = "Sent"
                status = "Sent. Waiting for the reply…"
            } else dropped("", "connection lost")
        }
    }

    private fun dropped(text: String, reason: String) {
        val count = if (text.isEmpty()) 0 else text.split(' ').size
        CrashLog.note("call dropped $count words: $reason")
        Speaker.callFeedback(sent = false)
        val note = if (text.isEmpty()) "Dropped — $reason" else "Dropped — $reason: ${text.take(80)}"
        lastOutcome = note
        onChange?.invoke()
        app?.let { android.widget.Toast.makeText(it, note, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun scheduleSend() {
        ui.removeCallbacks(autoSend)
        if (unsent) ui.postDelayed(autoSend, if (unsentWords < 3) SEND_AFTER_MS + 2000 else SEND_AFTER_MS)
    }

    private val heard = object : Dictation.Callback {
        override fun onPartial(text: String) {
            if (!on) return
            // Still talking: wait with sending.
            if (text.isNotEmpty()) ui.removeCallbacks(autoSend)
            status = text.ifEmpty { if (Speaker.isSpeaking) "Speaking…" else if (unsent) "Sending in a moment…" else "Listening…" }
        }

        override fun onText(text: String) {
            if (!on) return
            if (isHangUpWord(text)) {
                end()
                return
            }
            if (isCancelWord(text)) {
                cancelUnsent()
                return
            }
            // A cough or a rustle comes out as one small word: not worth typing, let alone sending.
            if (isNoise(text)) {
                onDropped(text, "short noise")
                return
            }
            val (words, send) = splitSend(text)
            ui.removeCallbacks(autoSend)
            if (words.isNotEmpty()) {
                val writer = input ?: TmuxLink.callInput().also { input = it }
                writer.write("$words ")
                unsent = true
                unsentWords += words.split(" ").size
            }
            if (send) {
                send()
            } else if (unsent) {
                // Nobody says "send" in a talk: a pause sends. A word or two may be the start of a
                // sentence with a thinking pause after it, so that waits longer.
                scheduleSend()
                status = "Sending in a moment…"
            }
        }

        override fun onDropped(text: String, reason: String) {
            if (!on) return
            dropped(text, reason)
            scheduleSend()
        }

        override fun onListening() {
            if (on && Store.listenTick) Speaker.tick()
        }

        override fun onError(message: String) {
            if (!on) return
            CrashLog.note("call microphone error: $message")
            Speaker.say(if (Store.speechLang == "de") "Das Mikrofon ist ausgefallen, der Anruf endet." else "The microphone stopped, the call ends.")
            end()
        }
    }
}
