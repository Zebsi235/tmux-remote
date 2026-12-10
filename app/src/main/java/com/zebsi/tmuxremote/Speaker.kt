package com.zebsi.tmuxremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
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
    private val pending = AtomicInteger(0)
    @Volatile private var epoch = 0 // raised by stop(): what is playing or waiting ends
    @Volatile private var track: AudioTrack? = null
    @Volatile private var voiceBroken = false
    private var hasVoice: Boolean? = null
    private var voice: OfflineTts? = null // worker thread only

    // The phone's own engine.
    private var tts: TextToSpeech? = null
    private var ready = false
    private val waiting = ArrayList<String>()

    /** Told once per problem, in plain words (main thread). */
    var onProblem: ((String) -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val isSpeaking: Boolean get() = pending.get() > 0 || tts?.isSpeaking == true

    // The words being read out, to tell the phone's own voice in the microphone from the user's.
    @Volatile private var spoken: Set<String> = emptySet()

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }

    /**
     * True when what the microphone hears while a reply is read out is the user talking over it.
     * With a headset the microphone does not hear the reply, so any word is the user. On the
     * loudspeaker some of the reply can still leak in: then it takes words the reply does not hold.
     */
    fun interruptedBy(heard: String): Boolean {
        val w = words(heard)
        if (w.isEmpty()) return false
        if (onHeadset()) return true
        val foreign = w.count { it !in spoken }
        return foreign >= 2 && foreign * 2 >= w.size
    }

    private fun onHeadset(): Boolean {
        val am = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun packed(ctx: Context): Boolean =
        hasVoice ?: (!ctx.assets.list("speech/$VOICE").isNullOrEmpty()).also { hasVoice = it }

    /** [done] (for the self-test) gets the milliseconds until the first sound, or -1 when the packed voice did not speak. */
    fun say(text: String, done: ((Long) -> Unit)? = null) {
        if (text.isBlank()) return
        val ctx = appContext ?: return
        spoken = (if (isSpeaking) spoken else emptySet()) + words(text)
        if (Store.speechLang == "en" && !voiceBroken && packed(ctx)) {
            val mine = epoch
            pending.incrementAndGet()
            worker.execute {
                var first = -1L
                try {
                    // The library reads the text as plain UTF-8, which Java does not hand over for
                    // signs beyond the basic plane (emoji), and it has nothing to say without a letter.
                    val plain = text.filter { !it.isSurrogate() && !it.isISOControl() }
                    if (mine == epoch && plain.any { it.isLetterOrDigit() }) first = speakPacked(ctx, plain, mine)
                } catch (e: Throwable) {
                    Log.w(TAG, "packed voice failed", e)
                    voiceBroken = true
                    ui.post { if (mine == epoch) sayWithPhone(ctx, text) }
                } finally {
                    pending.decrementAndGet()
                    done?.let { ui.post { it(first) } }
                }
            }
            return
        }
        sayWithPhone(ctx, text)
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
    private fun speakPacked(ctx: Context, text: String, mine: Int): Long {
        val t0 = SystemClock.elapsedRealtime()
        val engine = voice ?: loadVoice(ctx).also { voice = it }
        val rate = engine.sampleRate()
        val out = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT), rate * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        var frames = 0
        var first = -1L
        try {
            track = out
            out.play()
            // A real class, not a lambda: the library looks the method up by its exact
            // signature (float array in, Integer out), which a compiled lambda does not have.
            val play = object : Function1<FloatArray, Int> {
                override fun invoke(samples: FloatArray): Int {
                    if (mine != epoch) return 0
                    if (first < 0) first = SystemClock.elapsedRealtime() - t0
                    out.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                    frames += samples.size
                    return 1
                }
            }
            engine.generateWithCallback(text, 0, 1.0f, play)
            // The last second is still in the buffer: wait until it is out.
            val end = SystemClock.elapsedRealtime() + frames * 1000L / rate + 2000
            while (mine == epoch && out.playbackHeadPosition < frames && SystemClock.elapsedRealtime() < end) Thread.sleep(40)
        } finally {
            track = null
            runCatching { out.stop() }
            out.release()
        }
        Log.i(TAG, "said ${frames * 1000L / rate} ms of sound, first after $first ms")
        return first
    }

    private fun sayWithPhone(ctx: Context, text: String) {
        if (tts == null) {
            waiting.add(text)
            tts = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    val queued = ArrayList(waiting)
                    waiting.clear()
                    for (t in queued) speakNow(t)
                } else {
                    tts = null
                    ready = false
                    waiting.clear()
                    onProblem?.invoke("This phone has no speech output set up (Settings, Text-to-speech).")
                }
            }
            return
        }
        if (!ready) waiting.add(text) else speakNow(text)
    }

    private fun speakNow(text: String) {
        val engine = tts ?: return
        val locale = if (Store.speechLang == "de") Locale.GERMANY else Locale.US
        val r = engine.setLanguage(locale)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            onProblem?.invoke("The voice for ${locale.displayLanguage} is not installed on this phone (Settings, Text-to-speech).")
        }
        engine.speak(text, TextToSpeech.QUEUE_ADD, null, "say-" + SystemClock.uptimeMillis())
    }

    /** A short tone: "heard you, it is sent". Comes at once, before any reply can. */
    fun ack() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            ui.postDelayed({ tone.release() }, 600)
        }
    }

    /** Be quiet now and forget what was queued. */
    fun stop() {
        epoch++
        track?.let { t -> runCatching { t.pause(); t.flush() } }
        waiting.clear()
        tts?.stop()
    }
}
