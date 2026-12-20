package com.zebsi.tmuxremote

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * A call with one tmux pane: the microphone keeps listening, what was said is collected on the
 * phone and submitted to that pane after a pause, and replies of its session are read out and
 * shown. It belongs to the app, not to a screen, so it goes on with the screen off, with another
 * app in front, after the app was swiped away and through screen rotation; [CallService] keeps
 * Android from stopping it. This object owns the microphone, the call's link target and its
 * notification: everything it started ends in [end]. Main thread only.
 */
object Call {
    private const val SEND_AFTER_MS = 3000L
    private val ui = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var turnedSpeakOn = false
    private var callNumber = 0
    private val draft = CallDraft()

    /** Where the call is: the host, the tmux session and pane it was started with. Never moves. */
    private var hostId = ""
    var sessionId = ""
        private set
    private var paneId = ""
    private var created = "" // when the session was made: ids repeat after a tmux server restart

    var on = false
        private set

    /** The session the call is with, for the call screen. */
    var name = ""
        private set

    /** Words said and not sent yet, and the recogniser's current guess for the running sentence. */
    val draftText: String get() = draft.text
    val partial: String get() = draft.partial

    /** What happened to the last thing said: sent, dropped (and why), paused. Kept until something new happens. */
    var lastOutcome = ""
        private set

    /** The words of the last message sent, shown until new words come. */
    var lastSent = ""
        private set

    /** The latest spoken reply of the call's session, as text. */
    var lastReply = ""
        private set

    /** Why the last call ended when it was not the user's choice; shown after the call screen closed. */
    var endReason = ""
        private set

    private var ready = false
    private var sending = false

    enum class Phase { LOADING, LISTENING, HEARING, SPEAKING, WAITING_TO_SEND, SENDING, RECONNECTING }

    /** What the call is doing right now. */
    val phase: Phase get() = when {
        !ready -> Phase.LOADING
        !TmuxLink.connected -> Phase.RECONNECTING
        sending -> Phase.SENDING
        Speaker.recentlySpoke -> Phase.SPEAKING
        draft.partial.isNotEmpty() -> Phase.HEARING
        !draft.isEmpty() -> Phase.WAITING_TO_SEND
        else -> Phase.LISTENING
    }

    fun phaseText(p: Phase = phase): String = when (p) {
        Phase.LOADING -> "Loading the speech model…"
        Phase.LISTENING -> "Listening"
        Phase.HEARING -> "Hearing you"
        Phase.SPEAKING -> "Speaking — mic paused"
        Phase.WAITING_TO_SEND -> "Sending after a pause…"
        Phase.SENDING -> "Sending…"
        Phase.RECONNECTING -> "Reconnecting — your words are kept"
    }

    /** Set by the screen that shows the call; called whenever something on it changed. */
    var onChange: (() -> Unit)? = null

    /** Set by the terminal screen while it is visible. */
    var screenVisible = false

    private fun changed() = onChange?.invoke()

    /** Diary notes of a call belong to the call's host, whatever is open when they are written. */
    private fun note(what: String) = CrashLog.note(what, hostId.ifEmpty { null })

    // Never send while a reply is still sounding, while the user is still talking or while the
    // link is down: wait and try again. The draft stays on the phone meanwhile.
    private val autoSend: Runnable = object : Runnable {
        override fun run() {
            timerSet = false
            if (!on || draft.isEmpty() || sending) return
            if (Speaker.recentlySpoke || draft.partial.isNotEmpty() || !TmuxLink.connected) {
                timerSet = true
                ui.postDelayed(this, 1000)
                changed()
            } else send()
        }
    }

    // Keeps the screen label and the notification true while nothing else happens (a reply ends,
    // the link comes back).
    private var shownPhase: Phase? = null
    private val watcher: Runnable = object : Runnable {
        override fun run() {
            if (!on) return
            // The notification only follows the big states; words come and go too fast for it.
            val p = when (val now = phase) {
                Phase.HEARING, Phase.WAITING_TO_SEND, Phase.SENDING -> Phase.LISTENING
                else -> now
            }
            if (p != shownPhase) {
                shownPhase = p
                app?.let { CallService.update(it, name, phaseText(p)) }
            }
            changed()
            ui.postDelayed(this, 500)
        }
    }

    /**
     * Must be called while the app is on screen (Android rule for the microphone). The call is
     * bound to [sessionId] and its active pane on [hostId] now; it never follows the terminal to
     * another session. Returns an error text, or null when the call runs.
     */
    fun start(ctx: Context, hostId: String, sessionId: String, created: String, paneId: String, title: String): String? {
        if (on) return null
        val a = ctx.applicationContext
        if (!CallService.start(a, hostId, title)) return "Android did not let the call start."
        CrashLog.note("call started with $title ($sessionId $paneId)", hostId)
        app = a
        callNumber++
        this.hostId = hostId
        this.sessionId = sessionId
        this.created = created
        this.paneId = paneId
        Store.diagHostId = hostId
        draft.clear()
        lastOutcome = ""
        lastSent = ""
        lastReply = ""
        endReason = ""
        ready = false
        sending = false
        on = true
        name = title
        turnedSpeakOn = !Store.speakReplies
        if (turnedSpeakOn) {
            Store.speakReplies = true
            TmuxLink.speakingChanged(true)
        }
        TmuxLink.callTargetChanged(sessionId)
        val mine = callNumber
        Dictation.start(a, Store.speechLang, heard, call = true) {
            if (on && mine == callNumber) {
                ready = true
                changed()
            }
        }
        Speaker.say(
            if (Store.speechLang == "de") "Anruf läuft. Nach einer kurzen Pause wird gesendet. Sag auflegen zum Beenden."
            else "Call started. Just talk, a short pause sends it. Say hang up to end."
        )
        shownPhase = null
        ui.post(watcher)
        changed()
        return null
    }

    /** Hang up: everything the call started stops, what was not sent is thrown away. */
    fun end() {
        if (!on) return
        note("call ended (screen ${if (screenVisible) "visible" else "away"}, ${draft.words} unsent words discarded)")
        on = false
        ready = false
        sending = false
        ui.removeCallbacks(autoSend); timerSet = false
        ui.removeCallbacks(watcher)
        draft.clear()
        Dictation.stop()
        Speaker.stop() // no tone: hanging up needs no "sent" sound
        app?.let { CallService.stop(it) }
        TmuxLink.callTargetChanged(null)
        if (turnedSpeakOn) {
            Store.speakReplies = false
            TmuxLink.speakingChanged(false)
        }
        // The link was kept busy for the call; without a screen it goes back to resting.
        if (!screenVisible) TmuxLink.pause()
        changed()
    }

    /** The call ends for a reason the user did not choose: say so on screen and with a cue that outlasts the call. */
    private fun endBecause(reason: String) {
        if (!on) return
        note("call ends: $reason")
        end()
        endReason = reason
        Speaker.callFeedback(sent = false, long = true)
        app?.let {
            android.widget.Toast.makeText(it, "Call ended: $reason", android.widget.Toast.LENGTH_LONG).show()
            // Seen later too when the screen was off: a notification that stays until read.
            App.callEnded(it, hostId, name, reason)
        }
        changed()
    }

    fun clearEndReason() {
        endReason = ""
    }

    /** The link was closed for good (disconnect, session exit, another host): the call cannot go on. */
    fun linkEnded(reason: String) = endBecause(reason)

    /** Throw away what was said and not yet sent. Nothing at the terminal's prompt is touched. */
    fun cancelUnsent() {
        if (!on) return
        ui.removeCallbacks(autoSend); timerSet = false
        if (!draft.isEmpty()) {
            val words = draft.text
            draft.clear()
            dropped(words, "thrown away")
        }
        changed()
    }

    /** A reply line of the call's session; [speak] false: it was already in the log when the call began. */
    fun reply(text: String, speak: Boolean) {
        if (!on) return
        lastReply = text
        changed()
    }

    private fun send() {
        val text = draft.take()
        if (text.isEmpty()) return
        sending = true
        changed()
        val mine = callNumber
        TmuxLink.submit(hostId, sessionId, created, paneId, text) { result ->
            if (!on || mine != callNumber) return@submit
            sending = false
            // Words said while this was on its way wait for their own pause.
            ui.post { rearm() }
            when (result) {
                Submit.SENT -> {
                    Speaker.callFeedback(sent = true)
                    note("call sent ${text.split(' ').size} words (screen ${if (screenVisible) "visible" else "away"})")
                    lastSent = text
                    lastOutcome = "Sent"
                }
                Submit.NO_LINK -> {
                    // Not typed anywhere yet: keep it and try again when the link is back.
                    draft.restore(text)
                    lastOutcome = "Not sent yet — reconnecting"
                    ui.removeCallbacks(autoSend)
                    timerSet = true
                    ui.postDelayed(autoSend, 1500)
                }
                Submit.PANE_GONE -> {
                    dropped(text, "the session's pane is gone")
                    endBecause("$name is no longer there.")
                }
                Submit.OTHER_HOST -> {
                    dropped(text, "another host is open")
                    endBecause("Another host was opened.")
                }
                Submit.FAILED -> dropped(text, "tmux refused it")
                Submit.UNKNOWN -> dropped(text, "connection lost while sending; check the session")
            }
            changed()
        }
    }

    private fun dropped(text: String, reason: String) {
        val count = if (text.isEmpty()) 0 else text.split(' ').size
        note("call dropped $count words: $reason")
        Speaker.callFeedback(sent = false)
        lastOutcome = if (text.isEmpty()) "Dropped — $reason" else "Dropped — $reason: ${text.take(80)}"
        changed()
    }

    private var timerSet = false

    /** Start the pause countdown again when it is wanted (something to send, nobody talking); else stop it. */
    private fun rearm() {
        ui.removeCallbacks(autoSend)
        timerSet = on && draft.timerWanted() && !sending
        if (timerSet) ui.postDelayed(autoSend, draft.pauseMs(SEND_AFTER_MS))
    }

    /** After an event that is not the user's speech: a running countdown goes on, a missing one starts. */
    private fun keepArmed() {
        if (!timerSet) rearm()
    }

    private val heard = object : Dictation.Callback {
        override fun onPartial(text: String) {
            if (!on || text == draft.partial) return
            val wasTalking = draft.partial.isNotEmpty()
            draft.partial = text
            // The recogniser reports a guess for every tenth of a second, also an empty one in
            // silence: only starting to talk stops the pause timer, and only a guess withdrawn
            // to nothing starts it again.
            if (wasTalking != text.isNotEmpty()) rearm()
            changed()
        }

        override fun onText(text: String) {
            if (!on) return
            when (draft.hear(text)) {
                CallDraft.Heard.HANG_UP -> { end(); return }
                CallDraft.Heard.CANCEL -> { ui.removeCallbacks(autoSend); lastOutcome = "Thrown away"; Speaker.callFeedback(sent = false) }
                // A cough or a rustle comes out as one small word: not worth sending.
                CallDraft.Heard.NOISE -> note("call ignored a noise word")
                CallDraft.Heard.MISHEARD -> { lastOutcome = "Not sure I heard \"send\" — say it again"; note("call ignored a lone \"$text\"") }
                CallDraft.Heard.NOTHING_TO_SEND -> lastOutcome = "Nothing to send yet"
                CallDraft.Heard.SEND -> {
                    ui.removeCallbacks(autoSend)
                    // One message on its way at a time; these words follow after it.
                    if (!sending) { send(); return }
                }
                // Nobody says "send" in a talk: a pause sends.
                CallDraft.Heard.ADDED -> { lastSent = ""; lastOutcome = "" }
            }
            rearm()
            changed()
        }

        override fun onSegmentEnd() {
            if (!on) return
            draft.partial = ""
            rearm()
            changed()
        }

        override fun onDropped(text: String, reason: String) {
            if (!on) return
            dropped(text, reason)
            keepArmed()
        }

        override fun onIgnored(text: String, reason: String) {
            if (!on) return
            note("call ignored \"$text\": $reason")
            lastOutcome = "Ignored a stray word: $text"
            Speaker.softBuzz()
            keepArmed()
            changed()
        }

        override fun onPausedSpeech(text: String) {
            if (!on) return
            // Could be the phone's own voice: no buzz, no claim whose words these were.
            note("call: ${text.split(' ').size} words while the mic was paused")
            lastOutcome = "Mic was paused while I spoke — say it again if it was you"
            changed()
        }

        override fun onListening() {
            if (on && Store.listenTick) Speaker.tick()
            changed()
        }

        override fun onError(message: String) {
            if (!on) return
            note("call microphone error: $message")
            endBecause("The microphone stopped.")
        }
    }
}
