package com.zebsi.tmuxremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speaks short texts. Call from the main thread.
 *
 * English is spoken by the voice packed into the app (a Piper voice run by sherpa-onnx, in
 * assets/speech/voice-en, see tools/fetch_speech_models.sh): it sounds far less like a machine
 * than the phone's own engine and also runs on the phone. Without that voice in the build, in
 * German, or when it fails to load, the phone's text-to-speech engine speaks instead. That
 * engine is started on first use and kept; texts that arrive before it is ready wait.
 */
object Speaker {
    private const val TAG = "TmuxRemoteVoice"
    private const val VOICE = "voice-en"
    private val ui = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    // The packed voice. Texts are made into sound and played one after the other on one thread.
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "voice").apply { isDaemon = true } }
    private val pending = AtomicInteger()
    private val sequence = AtomicInteger()
    internal val playback = PlaybackWindows()
    private val activeIds = mutableSetOf<String>()
    @Volatile private var epoch = 0 // raised by stop(): what is playing or waiting ends
    @Volatile private var track: AudioTrack? = null
    @Volatile private var voiceBroken = false
    private var hasVoice: Boolean? = null
    private var voice: OfflineTts? = null // worker thread only

    // The phone's own engine.
    private var tts: TextToSpeech? = null
    private var ready = false
    private data class Line(val text: String, val label: String, val id: String? = null)
    private val waiting = ArrayList<Line>()

    /**
     * How replies are played: like a navigation app's directions. On a phone they go wherever
     * music goes (car over Bluetooth too) and are mixed over it; a car with Android Auto or a
     * car system of its own gives them their own volume. How loud they are against the music
     * is set in the app ([Store.voiceLevel]). Music is turned down only when the user asked
     * for it ([Store.duckMusic]).
     */
    private val attrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private var focus: AudioFocusRequest? = null // main thread only
    private val letGo = Runnable { if (pending.get() == 0 && tts?.isSpeaking != true) dropFocus() }

    /** Main thread: music is turned down until [dropFocus]. */
    private fun takeFocus() {
        ui.removeCallbacks(letGo)
        if (focus != null || !Store.duckMusic) return
        val am = appContext?.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        if (runCatching { am.requestAudioFocus(req) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
    }

    private fun dropFocus() {
        val req = focus ?: return
        focus = null
        runCatching { appContext?.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req) }
    }

    /** Main thread: music comes back up a moment after the last line, not between two lines. */
    private fun releaseSoon() {
        ui.removeCallbacks(letGo)
        ui.postDelayed(letGo, 700)
    }

    /**
     * The packed voice comes out well below the loudness of music. Each piece is first raised so
     * its loudest point sits just under full scale (at most 3 times), then set to the user's
     * level. Above full scale the peaks are rounded off instead of clipped, so a high level
     * sounds denser and louder rather than broken.
     */
    internal fun louder(samples: FloatArray, level: Float) {
        var peak = 0f
        for (v in samples) { val a = if (v < 0) -v else v; if (a > peak) peak = a }
        if (peak < 1e-4f) return
        val gain = minOf(3f, 0.9f / peak) * level
        for (i in samples.indices) {
            val x = samples[i] * gain
            val a = if (x < 0) -x else x
            samples[i] = if (a <= 0.7f) x else (0.7f + 0.3f * kotlin.math.tanh((a - 0.7f) / 0.3f)) * (if (x < 0) -1f else 1f)
        }
    }

    // When the last reply stopped sounding. The microphone can still hear it for a moment
    // (car speakers, Bluetooth delay, the recogniser finishing a sentence).
    @Volatile private var lastSound = 0L

    val recentlySpoke: Boolean get() = playback.active(System.nanoTime(), includeTail = true)

    @Synchronized
    private fun started(id: String, allowedEpoch: Int): Boolean {
        if (allowedEpoch != epoch) return false
        val now = System.nanoTime()
        activeIds.add(id)
        playback.start(id, now)
        CrashLog.note("speaking start $id at ${now / 1_000_000} ms")
        return true
    }

    /**
     * [bluetooth]: where the sound really went, when the player could tell (null: unknown, then
     * any connected Bluetooth output counts, the safe side). [how]: drained or timeout, for the log.
     */
    @Synchronized
    private fun ended(id: String, now: Long = System.nanoTime(), bluetooth: Boolean? = null, how: String = "") {
        if (!activeIds.remove(id)) return
        val bt = bluetooth ?: onBluetooth()
        val tailMs = if (bt) 900L else 500L
        playback.end(id, now, tailMs * 1_000_000)
        lastSound = SystemClock.elapsedRealtime()
        CrashLog.note("speaking end $id at ${now / 1_000_000} ms, tail ${tailMs} ms${if (how.isEmpty()) "" else ", $how"}")
        ui.post { releaseSoon() }
    }

    // The output the packed voice last played on (null until it played once). Used instead of
    // "some Bluetooth device is connected", which is also true for a car that is not playing.
    @Volatile private var lastRoute: Int? = null

    private fun isBluetooth(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        (android.os.Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    private fun isWired(type: Int) = type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
        type == AudioDeviceInfo.TYPE_USB_HEADSET

    /**
     * True when a sentence the microphone took is most likely the reply itself coming back
     * (heard from car or phone speakers a little later): most of its words are words of what
     * was just read out.
     */
    fun soundsLikeOwn(heard: String): Boolean {
        if (SystemClock.elapsedRealtime() - lastSound > 8000 && !isSpeaking) return false
        val w = words(heard)
        if (w.isEmpty()) return false
        val own = w.count { it in spoken }
        return own * 10 >= w.size * 6
    }

    /** Told once per problem, in plain words (main thread). */
    var onProblem: ((String) -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val isSpeaking: Boolean get() = playback.active(System.nanoTime(), includeTail = false)

    // The words being read out, to tell the phone's own voice in the microphone from the user's.
    @Volatile private var spoken: Set<String> = emptySet()

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }

    /**
     * True when what the microphone hears while a reply is read out is the user talking over it.
     * Never when "Don't listen while speaking" is on ([Store.halfDuplex], the default): then
     * nothing heard during a reply counts, so the reply cannot come back as a message (in a car
     * the recogniser mishears it as other words). The buttons still work while it speaks.
     * Otherwise: with a wired headset the microphone does not hear the reply, so any word is the
     * user; on a loudspeaker or Bluetooth it takes words the reply does not hold.
     */
    fun interruptedBy(heard: String): Boolean {
        if (Store.halfDuplex) return false
        val w = words(heard)
        if (w.isEmpty()) return false
        if (onHeadset()) return true
        val foreign = w.count { it !in spoken }
        return foreign >= 2 && foreign * 2 >= w.size
    }

    /** Sound goes out over Bluetooth: it leaves the car's speakers a good while after we wrote it. */
    private fun onBluetooth(): Boolean {
        val am = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isBluetooth(it.type) }
    }

    private fun onHeadset(): Boolean {
        // Bluetooth is left out: it may be a car, whose speakers the microphone hears well.
        lastRoute?.let { return isWired(it) }
        val am = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isWired(it.type) }
    }

    private fun packed(ctx: Context): Boolean =
        hasVoice ?: (!ctx.assets.list("speech/$VOICE").isNullOrEmpty()).also { hasVoice = it }

    /** [done] (for the self-test) gets the milliseconds until the first sound, or -1 when the packed voice did not speak. */
    fun say(text: String, source: String? = null, done: ((Long) -> Unit)? = null) {
        if (text.isBlank()) return
        val ctx = appContext ?: return
        val label = if (source == null) "" else " log=${source.take(64)} ${text.take(30)}"
        val line = Line(text, label)
        spoken = (if (isSpeaking) spoken else emptySet()) + words(text)
        if (Store.speechLang == "en" && packed(ctx)) {
            // One queue for both voices: when the packed voice fails, the phone's engine speaks
            // the following lines on this same worker, one after the other, never on top.
            val mine = epoch
            pending.incrementAndGet()
            takeFocus()
            worker.execute {
                var first = -1L
                val played = AtomicInteger()
                val piecesDone = AtomicInteger() // pieces fully said
                // The library reads the text as plain UTF-8, which Java does not hand over for
                // signs beyond the basic plane (emoji), and it has nothing to say without a letter.
                val plain = text.filter { !it.isSurrogate() && !it.isISOControl() }
                try {
                    if (mine != epoch) return@execute
                    if (voiceBroken) {
                        sayWithPhoneAndWait(ctx, line, mine)
                        return@execute
                    }
                    if (plain.any { it.isLetterOrDigit() }) first = speakPacked(ctx, plain, mine, label, played, piecesDone)
                } catch (e: Throwable) {
                    Log.w(TAG, "packed voice failed", e)
                    voiceBroken = true
                    // Never the whole line again after part of it was heard: that is what sounds
                    // like two voices or a stutter. The phone says only the pieces not said yet.
                    CrashLog.note("packed voice failed after ${played.get()} chunks, ${piecesDone.get()} pieces: $e")
                    // The piece that failed is skipped whole (part of it may have been heard).
                    val rest = if (played.get() == 0) text else speechPieces(plain).drop(piecesDone.get() + 1).joinToString(" ")
                    if (rest.isNotBlank() && mine == epoch) runCatching { sayWithPhoneAndWait(ctx, Line(rest, line.label), mine) }
                } finally {
                    pending.decrementAndGet()
                    ui.post { if (!isSpeaking) releaseSoon() }
                    done?.let { ui.post { it(first) } }
                }
            }
            return
        }
        sayWithPhone(ctx, line)
    }

    // Phone-engine lines spoken from the worker: their id -> what wakes the worker when done.
    private val phoneDone = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /** Worker thread: the phone's engine speaks [line]; returns when it is over (or after a safe time). */
    private fun sayWithPhoneAndWait(ctx: Context, line: Line, mine: Int) {
        val latch = java.util.concurrent.CountDownLatch(1)
        val id = "$mine/phone-${sequence.incrementAndGet()}${line.label}"
        phoneDone[id] = latch
        ui.post { if (mine == epoch) sayWithPhone(ctx, line, id) else phoneDone.remove(id)?.countDown() }
        latch.await(15_000L + line.text.length * 120L, java.util.concurrent.TimeUnit.MILLISECONDS)
        phoneDone.remove(id)
    }

    private fun loadVoice(ctx: Context): OfflineTts {
        val dir = Dictation.unpack(ctx, VOICE)
        val onnx = dir.listFiles { f -> f.name.endsWith(".onnx") }?.firstOrNull() ?: error("no voice model in $dir")
        val vits = OfflineTtsVitsModelConfig().apply {
            model = onnx.absolutePath
            tokens = File(dir, "tokens.txt").absolutePath
            dataDir = File(dir, "espeak-ng-data").absolutePath
        }
        return OfflineTts(config = OfflineTtsConfig().apply { model = OfflineTtsModelConfig().apply { this.vits = vits; numThreads = 2 } })
    }

    /** Worker thread: sound is made sentence by sentence and played as it comes. Returns ms to the first sound. */
    private fun speakPacked(ctx: Context, text: String, mine: Int, label: String, played: AtomicInteger, done: AtomicInteger): Long {
        val t0 = SystemClock.elapsedRealtime()
        val engine = voice ?: loadVoice(ctx).also { voice = it }
        val rate = engine.sampleRate()
        val out = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT), rate * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        var first = -1L
        try {
            track = out
            // A real class: the library looks up the exact (float array, Integer) signature.
            val play = object : Function1<FloatArray, Int> {
                override fun invoke(samples: FloatArray): Int {
                    if (mine != epoch) return 0
                    if (samples.isEmpty()) return 1
                    louder(samples, Store.voiceLevel / 100f)
                    val id = "packed-${sequence.incrementAndGet()}$label"
                    // Queue the beginning before play so loading and synthesis stay outside
                    // the speaking window. Cancellation and starting playback are serialized.
                    val primed = out.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
                    check(primed >= 0) { "AudioTrack prime failed ($primed)" }
                    val playStart = System.nanoTime()
                    synchronized(this@Speaker) {
                        if (mine != epoch) return 0
                        out.play()
                        started(id, mine)
                    }
                    played.incrementAndGet()
                    val route = out.routedDevice
                    route?.let { lastRoute = it.type }
                    CrashLog.note("speaking route $id: ${route?.type ?: "unknown"} level ${Store.voiceLevel}% rate $rate")
                    var how = "stopped"
                    try {
                        if (first < 0) first = SystemClock.elapsedRealtime() - t0
                        var written = primed
                        while (written < samples.size && mine == epoch) {
                            val n = out.write(samples, written, samples.size - written, AudioTrack.WRITE_BLOCKING)
                            if (mine != epoch) return 0
                            check(n > 0) { "AudioTrack write failed ($n)" }
                            written += n
                        }
                        // A short final chunk may be smaller than the startup threshold.
                        // Fill it with silence, but only wait for the speech frames.
                        if (written < out.bufferSizeInFrames && mine == epoch) {
                            val padding = FloatArray(out.bufferSizeInFrames - written)
                            val n = out.write(padding, 0, padding.size, AudioTrack.WRITE_BLOCKING)
                            if (mine != epoch) return 0
                            check(n == padding.size) { "AudioTrack padding failed ($n)" }
                        }
                        how = if (awaitPresentation(out, written, rate, mine, playStart)) "drained" else "timeout"
                    } finally {
                        // Where it ended up playing (a car may take over in the middle of a reply).
                        val now = out.routedDevice?.type
                        now?.let { lastRoute = it }
                        ended(id, bluetooth = now?.let { isBluetooth(it) }, how = how)
                        out.pause()
                        out.flush() // also resets the head position for the next chunk
                    }
                    return if (mine == epoch) 1 else 0
                }
            }
            // Long sentences are said in shorter pieces: the voice slurs into mumbling on very
            // long input without a pause in it.
            for (piece in speechPieces(text)) {
                if (mine != epoch) break
                engine.generateWithCallback(piece, 0, 1.0f, play)
                done.incrementAndGet()
            }
        } finally {
            track = null
            runCatching { out.stop() }
            out.release()
        }
        Log.i(TAG, "first sound after $first ms")
        return first
    }

    /** True when the last frame was heard; false when the wait gave up (the rest is then cut). */
    private fun awaitPresentation(out: AudioTrack, frames: Int, rate: Int, mine: Int, playStart: Long): Boolean {
        // Only the track buffer can remain after a blocking write, even on a long line. Bluetooth
        // reports late, so the wait is generous: giving up early cuts off the last words.
        val deadline = System.nanoTime() + out.bufferSizeInFrames * 1_000_000_000L / rate + 1_500_000_000L
        val ts = android.media.AudioTimestamp()
        while (mine == epoch && System.nanoTime() < deadline) {
            val heard = if (out.getTimestamp(ts) && ts.nanoTime >= playStart && ts.framePosition <= out.bufferSizeInFrames.coerceAtLeast(frames)) {
                ts.framePosition + (System.nanoTime() - ts.nanoTime) * rate / 1_000_000_000L
            } else out.playbackHeadPosition.toLong() and 0xffffffffL
            if (heard >= frames) return true
            Thread.sleep(10)
        }
        return mine != epoch
    }

    private fun sayWithPhone(ctx: Context, line: Line, id: String? = null) {
        lastRoute = null // the phone's engine plays where Android puts it; the packed voice's route says nothing about it
        val entry = Line(line.text, line.label, id)
        if (tts == null) {
            waiting.add(entry)
            tts = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    tts?.setAudioAttributes(attrs)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {
                            val generation = id?.substringBefore('/')?.toIntOrNull() ?: return
                            started(id, generation)
                        }
                        override fun onDone(id: String?) { id?.let { ended(it); phoneDone.remove(it)?.countDown() } }
                        override fun onStop(id: String?, interrupted: Boolean) { id?.let { ended(it); phoneDone.remove(it)?.countDown() } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) { id?.let { ended(it); phoneDone.remove(it)?.countDown() }; ui.post { releaseSoon() } }
                    })
                    val queued = ArrayList(waiting)
                    waiting.clear()
                    for (t in queued) speakNow(t)
                } else {
                    tts = null
                    ready = false
                    waiting.clear()
                    phoneDone.values.forEach { it.countDown() }
                    phoneDone.clear()
                    onProblem?.invoke("This phone has no speech output set up (Settings, Text-to-speech).")
                }
            }
            return
        }
        if (!ready) waiting.add(entry) else speakNow(entry)
    }

    private fun speakNow(line: Line) {
        val engine = tts ?: return
        val locale = if (Store.speechLang == "de") Locale.GERMANY else Locale.US
        val r = engine.setLanguage(locale)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            onProblem?.invoke("The voice for ${locale.displayLanguage} is not installed on this phone (Settings, Text-to-speech).")
        }
        takeFocus()
        val vol = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, minOf(1f, Store.voiceLevel / 100f)) }
        val id = line.id ?: "$epoch/phone-${sequence.incrementAndGet()}${line.label}"
        if (engine.speak(line.text, TextToSpeech.QUEUE_ADD, vol, id) == TextToSpeech.ERROR) {
            phoneDone.remove(id)?.countDown()
            releaseSoon()
        }
    }

    /** A short tone: "heard you, it is sent". Comes at once, before any reply can. */
    fun ack() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            ui.postDelayed({ tone.release() }, 600)
        }
    }

    /** sent: one short buzz and the ack tone. Not sent: two buzzes and the nack tone; [long]: the call itself ended (three long buzzes). */
    fun callFeedback(sent: Boolean, long: Boolean = false) {
        val pattern = when {
            sent -> longArrayOf(0, 60)
            long -> longArrayOf(0, 300, 150, 300, 150, 300)
            else -> longArrayOf(0, 90, 90, 90)
        }
        runCatching {
            val effect = android.os.VibrationEffect.createWaveform(pattern, -1)
            appContext?.getSystemService(android.os.Vibrator::class.java)?.vibrate(effect)
        }
        if (sent) ack() else runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(if (long) ToneGenerator.TONE_CDMA_CALLDROP_LITE else ToneGenerator.TONE_PROP_NACK, if (long) 900 else 200)
            ui.postDelayed({ tone.release() }, 1500)
        }
    }

    /** One short, light buzz: something was heard and set aside as noise. */
    fun softBuzz() {
        runCatching {
            appContext?.getSystemService(android.os.Vibrator::class.java)?.vibrate(android.os.VibrationEffect.createOneShot(30, 80))
        }
    }

    /** A soft tick: "I am listening again". */
    fun tick() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 35)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 40)
            ui.postDelayed({ tone.release() }, 300)
        }
    }

    /** Be quiet now and forget what was queued. */
    fun stop() {
        synchronized(this) {
            epoch++
            activeIds.toList().forEach { ended(it) }
        }
        track?.let { t -> runCatching { t.pause(); t.flush() } }
        waiting.clear()
        tts?.stop()
        phoneDone.values.forEach { it.countDown() }
        phoneDone.clear()
        releaseSoon()
    }
}
