package com.zebsi.tmuxremote

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.InputStream
import kotlin.concurrent.thread
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.SpeechStreamService

private val SEND_WORDS = setOf("send", "enter", "senden", "abschicken", "absenden")

// What the recogniser often makes of "send" said on its own. Only taken when nothing else was said.
private val SEND_MISHEARD = setOf("sent", "sen", "sand", "sends")

/**
 * Splits a dictated sentence into its text and whether it asks to send. "send" ("enter",
 * "senden", "abschicken") counts when it is the whole sentence or its last word: people say it
 * right after the message, without the pause that would make it a sentence of its own. A
 * sentence that is only send words, even misheard ones ("send sen sent"), is a plain send.
 */
fun splitSend(sentence: String): Pair<String, Boolean> {
    val words = sentence.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return "" to false
    val low = words.map { it.lowercase() }
    if (low.any { it in SEND_WORDS } && low.all { it in SEND_WORDS || it in SEND_MISHEARD }) return "" to true
    var end = words.size
    while (end > 0 && low[end - 1] in SEND_WORDS) end--
    return words.subList(0, end).joinToString(" ") to (end < words.size)
}

/**
 * True when a sentence is only what "send" is often misheard as ("sand", "sent"), with no real
 * send word. It is neither text nor a send: on its own such a word must never press Enter.
 */
fun isMisheardSend(sentence: String): Boolean {
    val low = sentence.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return low.isNotEmpty() && low.size <= 2 && low.all { it in SEND_MISHEARD }
}

// Short answers to a question of the assistant: kept even when the recogniser is less sure.
private val SHORT_ANSWERS = setOf("yes", "no", "yeah", "nope", "okay", "ok", "sure", "go ahead", "do it", "stop", "wait", "right", "correct",
    "ja", "nein", "genau", "mach das", "stopp", "warte", "passt")

private val HANG_UP = setOf("hang up", "hangup", "end call", "auflegen", "anruf beenden")

private val CANCEL = setOf("scratch that", "cancel that", "cancel", "delete that", "never mind", "abbrechen", "lösch das", "vergiss das", "streich das")

/** True when a dictated sentence is nothing but the spoken command to throw away what was said and not yet sent. */
fun isCancelWord(sentence: String): Boolean =
    sentence.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ") in CANCEL

// What the recogniser makes of a cough, a rustle or a room's noise: one small word.
private val NOISE = setOf("the", "but", "am", "a", "an", "huh", "hm", "hmm", "uh", "um", "oh", "ah", "and", "i", "it", "in", "he", "und", "ich", "äh", "ähm", "einen", "eine", "nun")

/** True when a "sentence" is most likely noise and not something said: a single small word on its own. */
fun isNoise(sentence: String): Boolean {
    val words = sentence.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return words.size == 1 && words[0] in NOISE
}

/** True when a dictated sentence is nothing but the spoken command to end a call. */
fun isHangUpWord(sentence: String): Boolean =
    sentence.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ") in HANG_UP

/**
 * Speech to text on the phone itself (Vosk). The German and English models ship inside the APK
 * (assets/speech/<lang>) and are copied to the app's storage on first use, because the
 * recogniser needs real files. Nothing is sent anywhere.
 */
object Dictation {

    interface Callback {
        /** Words heard so far in the running sentence. */
        fun onPartial(text: String)

        /** A finished sentence. */
        fun onText(text: String)
        fun onDropped(text: String, reason: String) {}
        fun onError(message: String)

        /** In a call with "Don't listen while speaking": a reply is over and the microphone counts again. */
        fun onListening() {}

        /** A spoken segment ended, with or without words (a withdrawn partial ends as an empty one). */
        fun onSegmentEnd() {}

        /**
         * In a call: words heard while a reply played or just after. They may be the phone's own
         * voice, so they are neither sent nor reported as the user's.
         */
        fun onPausedSpeech(text: String) {}

        /** In a call: one or two words the recogniser was unsure of, most likely noise. Not sent, no cue. */
        fun onIgnored(text: String, reason: String) {}
    }

    /** Loudness of the microphone audio that can become a message, 0..1; 0 while it is paused. Any thread. */
    @Volatile var level = 0f
        private set

    /** Maps the loudness of 16-bit samples to 0..1: quiet room about 0, normal talking 0.5-0.9. */
    internal fun levelOf(buf: ShortArray, offset: Int, size: Int): Float {
        if (size <= 0) return 0f
        var sum = 0.0
        for (i in offset until offset + size) { val v = buf[i].toDouble(); sum += v * v }
        val rms = kotlin.math.sqrt(sum / size) / 32768.0
        if (rms <= 0.0) return 0f
        val db = 20 * kotlin.math.log10(rms)
        return ((db + 55) / 40).toFloat().coerceIn(0f, 1f)
    }

    val LANGUAGES = listOf("de", "en")

    private val ui = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var modelLang = ""
    private var service: SpeechService? = null
    private var mic: Mic? = null
    private var session = 0

    /**
     * The microphone of a call. Unlike the plain one it asks Android for the processing phones
     * use in calls: what the loudspeaker plays is taken out of the recording, and steady noise
     * is damped. That is what lets the user talk while a reply is being read out.
     */
    private class Mic(
        private val rec: Recognizer,
        private val listener: RecognitionListener,
        private val filtered: RecognitionListener,
        private val muted: RecognitionListener,
        private val onOpen: () -> Unit
    ) {
        @Volatile private var run = true

        @SuppressLint("MissingPermission")
        private fun open(): AudioRecord? = try {
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // With "Don't listen while speaking" the phone's voice is cut out by time, so the
            // source tuned for speech recognition is used: the call processing of
            // VOICE_COMMUNICATION (echo removal, strong noise suppression) blurs words for the
            // recogniser, worst in a car. Talking over replies still needs the echo removal.
            val source = if (Store.halfDuplex) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION
            val ar = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200) * 2)
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                ar.release()
                null
            } else {
                ar.startRecording()
                if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    ar.release()
                    null
                } else ar
            }
        } catch (e: Exception) {
            CrashLog.note("call microphone open failed: $e")
            null
        }

        fun start() {
            thread(name = "call-mic") {
                var ar = open()
                var echo: AcousticEchoCanceler? = null
                var noise: NoiseSuppressor? = null
                fun effects(r: AudioRecord) {
                    runCatching { echo?.release() }
                    runCatching { noise?.release() }
                    if (Store.halfDuplex) {
                        echo = null
                        noise = null
                        return
                    }
                    echo = runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                    noise = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                }
                var failure: String? = null
                try {
                    if (ar == null) {
                        failure = "The microphone could not be opened."
                        return@thread
                    }
                    effects(ar)
                    val buf = ShortArray(1600)
                    val stamp = AudioTimestamp()
                    val gate = CallAudioGate()
                    var framesRead = 0L
                    var reopened = 0L // when the recorder was last opened again, to allow one retry at a time
                    var sink = if (Store.halfDuplex) filtered else listener
                    fun changeSink(next: RecognitionListener) {
                        if (next === sink) return
                        val previous = sink
                        val result = rec.finalResult
                        rec.reset()
                        ui.post { previous.onResult(result); previous.onPartialResult("") }
                        sink = next
                    }
                    fun decode(target: RecognitionListener, offset: Int, size: Int) {
                        changeSink(target)
                        level = if (target === muted) 0f else maxOf(levelOf(buf, offset, size), level * 0.6f)
                        val samples = if (offset == 0) buf else buf.copyOfRange(offset, offset + size)
                        if (rec.acceptWaveForm(samples, size)) {
                            val result = rec.result
                            ui.post { target.onResult(result) }
                        } else if (target !== muted) {
                            val partial = rec.partialResult
                            ui.post { target.onPartialResult(partial) }
                        }
                    }
                    while (run) {
                        val r = ar!!
                        val n = r.read(buf, 0, buf.size)
                        if (n < 0) {
                            // The audio device went away (Bluetooth switch, another app took the
                            // microphone). One reopen; a second failure soon after ends the call.
                            level = 0f
                            CrashLog.note("call microphone read failed ($n)")
                            runCatching { r.stop() }
                            r.release()
                            ar = null
                            val now = SystemClock.elapsedRealtime()
                            if (now - reopened < 10_000 || !run) {
                                failure = "The microphone stopped ($n)."
                                break
                            }
                            reopened = now
                            Thread.sleep(300)
                            ar = open()
                            if (ar == null) {
                                failure = "The microphone stopped and could not be opened again."
                                break
                            }
                            effects(ar)
                            framesRead = 0L
                            CrashLog.note("call microphone opened again")
                            continue
                        }
                        if (n == 0) continue
                        val readEnd = System.nanoTime()
                        val target = if (Store.halfDuplex) filtered else listener
                        val ranges = if (target === filtered) {
                            val first = if (r.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                                // After a recorder overrun, unread frames older than its buffer
                                // are gone. Re-anchor the counter instead of dating all later
                                // speech before the overrun.
                                framesRead = maxOf(framesRead, stamp.framePosition - r.bufferSizeInFrames - n)
                                (stamp.nanoTime + (framesRead - stamp.framePosition) * 62_500L)
                                    .coerceAtMost(readEnd - n * 62_500L)
                            } else readEnd - n * 62_500L
                            Speaker.playback.mutedSamples(first, n)
                        } else emptyList()
                        framesRead += n
                        gate.read(n, ranges, { changeSink(muted) }, {
                            changeSink(target)
                            if (target === filtered) ui.post { onOpen() }
                        }, { offset, size -> decode(muted, offset, size) }) { offset, size ->
                            decode(target, offset, size)
                        }
                    }
                    val result = rec.finalResult
                    val last = sink
                    ui.post { last.onFinalResult(result) }
                } catch (e: Throwable) {
                    failure = e.message ?: e.javaClass.simpleName
                } finally {
                    level = 0f
                    ar?.let { runCatching { it.stop() }; it.release() }
                    runCatching { echo?.release() }
                    runCatching { noise?.release() }
                    rec.close()
                    val why = failure
                    if (why != null && run) ui.post { listener.onError(Exception(why)) }
                }
            }
        }

        fun stop() {
            run = false
        }
    }

    /** Copy assets/speech/<lang> to files/speech/<lang> once per model version. Also used for the voice. */
    fun unpack(ctx: Context, lang: String): File {
        val dir = File(ctx.filesDir, "speech/$lang")
        val want = ctx.assets.open("speech/$lang/MODEL_NAME").use { String(it.readBytes()).trim() }
        val mark = File(dir, ".unpacked")
        if (mark.exists() && mark.readText() == want) return dir
        dir.deleteRecursively()
        fun copy(asset: String, to: File) {
            val children = ctx.assets.list(asset) ?: emptyArray()
            if (children.isEmpty()) {
                to.parentFile?.mkdirs()
                ctx.assets.open(asset).use { i -> to.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            } else {
                to.mkdirs()
                for (c in children) copy("$asset/$c", File(to, c))
            }
        }
        copy("speech/$lang", dir)
        mark.writeText(want)
        return dir
    }

    @Synchronized
    private fun load(ctx: Context, lang: String): Model {
        model?.let { if (modelLang == lang) return it }
        runCatching { model?.close() }
        model = null
        val m = Model(unpack(ctx, lang).absolutePath)
        model = m
        modelLang = lang
        return m
    }

    /** Below this mean word confidence a sentence in a call is taken for noise or music. */
    private const val MIN_CONFIDENCE = 0.55

    /** The same for a "sentence" of one or two words, which noise produces most often. */
    private const val MIN_SHORT_CONFIDENCE = 0.85

    /** Mean word confidence of a result (1 when the recogniser gave none). */
    private fun confidence(json: String?): Double = try {
        val words = JSONObject(json ?: "{}").optJSONArray("result")
        if (words == null || words.length() == 0) 1.0
        else (0 until words.length()).sumOf { words.getJSONObject(it).optDouble("conf", 1.0) } / words.length()
    } catch (e: Exception) {
        1.0
    }

    private fun text(json: String?, key: String): String = try {
        JSONObject(json ?: "{}").optString(key).trim()
    } catch (e: Exception) {
        ""
    }

    /** Start listening on the microphone. [onReady] runs when the model is loaded (first time: a few seconds). */
    fun start(ctx: Context, lang: String, cb: Callback, call: Boolean = false, onReady: () -> Unit) {
        stop()
        val mine = ++session
        val app = ctx.applicationContext
        thread(name = "speech-load") {
            try {
                val rec = Recognizer(load(app, lang), 16000f)
                if (call) {
                    rec.setWords(true) // word confidences, see confidence()
                    // Longer pauses inside a sentence: a thinking pause does not cut it in two,
                    // and the recogniser keeps the whole sentence as context.
                    runCatching { rec.setEndpointerMode(2) } // LONG
                }
                ui.post {
                    if (mine != session) {
                        rec.close()
                        return@post
                    }
                    try {
                        fun listener(filtered: Boolean, muted: Boolean = false) = object : RecognitionListener {
                            // The microphone also hears the phone reading a reply out. A sentence
                            // that overlaps with that is the phone's own voice and is dropped.
                            var echo = false
                            // This sentence is the user talking over a reply (barge-in): it is kept.
                            var barged = false

                            private fun own(): Boolean {
                                val was = echo
                                echo = false
                                return was
                            }

                            override fun onPartialResult(hypothesis: String?) {
                                if (mine != session || muted) return
                                val heard = text(hypothesis, "partial")
                                if (!filtered && Speaker.recentlySpoke && !barged) {
                                    // In a call the user may talk over a reply (when "Don't listen while
                                    // speaking" is off): that ends the reading and is taken as said.
                                    if (call && Speaker.interruptedBy(heard)) {
                                        Speaker.stop()
                                        echo = false
                                        barged = true
                                    } else {
                                        echo = true
                                    }
                                }
                                if (mine == session) cb.onPartial(if (echo) "" else heard)
                            }

                            override fun onResult(hypothesis: String?) {
                                if (mine != session) return
                                val t = text(hypothesis, "text")
                                if (t.isNotEmpty() && keep(t, hypothesis)) cb.onText(t)
                                if (mine == session) cb.onSegmentEnd()
                            }

                            override fun onFinalResult(hypothesis: String?) {
                                // After stop() only an explicit "stop and keep what was said" lets the last words in.
                                if (mine != session && mine != flushSession) return
                                val t = text(hypothesis, "text")
                                if (t.isNotEmpty() && keep(t, hypothesis)) cb.onText(t)
                                if (mine == session) cb.onSegmentEnd()
                            }

                            /**
                             * A finished sentence is held back when it was heard while a reply
                             * played or just after (it may be the phone's own voice: reported as
                             * paused, never as the user's words), and in a call when the
                             * recogniser itself is unsure of it: music and road noise come out as
                             * long strings of words it has little confidence in.
                             */
                            private fun keep(t: String, json: String?): Boolean {
                                val wasBarge = barged
                                barged = false
                                val wasEcho = own()
                                val paused = when {
                                    muted -> true
                                    wasBarge && !wasEcho -> return true
                                    wasEcho -> true
                                    !filtered && Speaker.recentlySpoke -> true
                                    !filtered && Speaker.soundsLikeOwn(t) -> true
                                    else -> false
                                }
                                if (paused) {
                                    if (call) cb.onPausedSpeech(t)
                                    return false
                                }
                                val conf = confidence(json)
                                val count = t.split(' ').count { it.isNotEmpty() }
                                // Road noise comes out as one or two short words ("rome", "see",
                                // "some"): those need far more certainty than a sentence, and are
                                // set aside quietly, without the drop cue.
                                if (call && count <= 2 && conf < MIN_SHORT_CONFIDENCE && !isHangUpWord(t) && !isCancelWord(t) &&
                                    !splitSend(t).second && t.lowercase() !in SHORT_ANSWERS) {
                                    cb.onIgnored(t, "stray word (%.2f)".format(conf))
                                    return false
                                }
                                if (call && conf < MIN_CONFIDENCE) {
                                    cb.onDropped(t, "unsure (%.2f)".format(conf))
                                    return false
                                }
                                return true
                            }

                            override fun onError(exception: Exception?) {
                                if (mine == session) cb.onError(exception?.message ?: "microphone error")
                            }

                            override fun onTimeout() {}
                        }
                        if (call) {
                            mic = Mic(rec, listener(false), listener(true), listener(true, muted = true)) { if (mine == session) cb.onListening() }.also { it.start() }
                        } else {
                            val svc = SpeechService(rec, 16000f)
                            service = svc
                            svc.startListening(listener(false))
                        }
                        onReady()
                    } catch (e: Exception) {
                        cb.onError(e.message ?: "The microphone could not be opened.")
                    }
                }
            } catch (e: Throwable) {
                ui.post { if (mine == session) cb.onError(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    // A stopped recording whose last words may still come in (explicit Stop of plain dictation).
    private var flushSession = -1

    /**
     * Stop listening. With [flush] (the user tapped Stop) the words of the running sentence still
     * arrive through onText; otherwise (cancel, dismiss, switch, hang up) they are thrown away.
     */
    fun stop(flush: Boolean = false) {
        flushSession = if (flush) session else -1
        session++
        mic?.stop()
        mic = null
        val svc = service ?: return
        service = null
        runCatching { svc.stop() }
        ui.postDelayed({ runCatching { svc.shutdown() } }, 500)
    }

    /** Free the model's memory (it is loaded again on the next start). */
    @Synchronized
    fun release() {
        runCatching { model?.close() }
        model = null
        modelLang = ""
    }

    /** Recognise a 16 kHz mono 16-bit WAV stream; used by the self-test. Calls [done] on the main thread. */
    fun transcribe(ctx: Context, lang: String, wav: InputStream, done: (String) -> Unit) {
        val app = ctx.applicationContext
        thread(name = "speech-file") {
            try {
                val rec = Recognizer(load(app, lang), 16000f)
                wav.skip(44)
                val parts = ArrayList<String>()
                ui.post {
                    SpeechStreamService(rec, wav, 16000f).start(object : RecognitionListener {
                        override fun onPartialResult(hypothesis: String?) {}
                        override fun onResult(hypothesis: String?) {
                            text(hypothesis, "text").let { if (it.isNotEmpty()) parts.add(it) }
                        }

                        override fun onFinalResult(hypothesis: String?) {
                            text(hypothesis, "text").let { if (it.isNotEmpty()) parts.add(it) }
                            done(parts.joinToString(" "))
                        }

                        override fun onError(exception: Exception?) = done("ERROR ${exception?.message}")
                        override fun onTimeout() {}
                    })
                }
            } catch (e: Throwable) {
                ui.post { done("ERROR ${e.javaClass.simpleName}: ${e.message}") }
            }
        }
    }
}
