package com.zebsi.tmuxremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A cloud of pixels that swells with the user's voice while the call listens, breathes slowly
 * in another colour while a reply plays (the microphone is paused then), and lies grey and still
 * while loading or reconnecting. It reads [Dictation.level] and [Call.phase] each frame and only
 * animates while it is on screen.
 */
class ListeningOrb(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val count = 180
    private val radius = FloatArray(count) { sqrt((it + 0.5f) / count) } // even spread over the disc
    private val angle = FloatArray(count) { (it * 2.39996323f) % (2 * PI.toFloat()) } // golden angle
    private val seed = FloatArray(count) { ((it * 7919) % 1000) / 1000f * 2 * PI.toFloat() }
    private var level = 0f

    private val green = Color.rgb(0x5F, 0xD7, 0x87)
    private val blue = Color.rgb(0x6C, 0xA8, 0xFF)
    private val amber = Color.rgb(0xFF, 0xAF, 0x00)
    private val grey = Color.rgb(0x60, 0x6A, 0x75)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = Call.phase
        val listening = p == Call.Phase.LISTENING || p == Call.Phase.HEARING || p == Call.Phase.WAITING_TO_SEND
        val target = if (listening) Dictation.level else 0f
        level += (target - level) * (if (target > level) 0.45f else 0.12f)
        val t = SystemClock.uptimeMillis() / 1000f
        val cx = width / 2f
        val cy = height / 2f
        val big = min(width, height) / 2f * 0.78f
        val color = when {
            listening -> green
            p == Call.Phase.SPEAKING -> blue
            p == Call.Phase.SENDING -> green
            p == Call.Phase.RECONNECTING -> amber
            else -> grey
        }
        // Listening: still at rest, wide and lively with the voice. Speaking: a slow calm breath.
        val swell = when {
            listening -> 0.03f + 0.45f * level
            p == Call.Phase.SPEAKING -> 0.05f * (1 + sin(t * 1.6f)) / 2
            else -> 0f
        }
        val pixel = big / 26f
        for (i in 0 until count) {
            val wobble = sin(seed[i] * 3 + t * (if (listening) 6f else 1.5f)) * 0.5f + 0.5f
            val r = radius[i] * big * (1 + swell * (0.4f + 0.6f * wobble) * (1.2f - radius[i]))
            val a = angle[i] + t * (if (p == Call.Phase.SPEAKING) 0.15f else 0.05f)
            val x = cx + cos(a) * r
            val y = cy + sin(a) * r
            val size = pixel * (0.55f + 0.9f * level * (1 - radius[i]) + 0.25f * wobble * swell * 4)
            val alpha = (255 * (1.05f - radius[i] * 0.6f)).toInt().coerceIn(60, 255)
            paint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawRect(x - size / 2, y - size / 2, x + size / 2, y + size / 2, paint)
        }
        if (isShown && Call.on) postInvalidateOnAnimation()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidate()
    }
}

/**
 * The call screen: session name and "on call" at the top, the orb with what the call is doing,
 * the words being said (settled words bright, the running guess dimmer), what happened to the
 * last message, and the last reply as text. Laid out in one column upright and in two side by
 * side when turned; all state lives in [Call], so a turn of the phone only rebuilds the views.
 */
class CallScreen(
    private val ctx: Context,
    private val onCancel: () -> Unit,
    private val onHangUp: () -> Unit,
    private val onTerminal: () -> Unit,
) : FrameLayout(ctx) {
    private lateinit var name: TextView
    private lateinit var state: TextView
    private lateinit var words: TextView
    private lateinit var wordsScroll: ScrollView
    private lateinit var outcome: TextView
    private lateinit var reply: TextView
    private lateinit var replyScroll: ScrollView
    private lateinit var orb: ListeningOrb
    private var landscape = false

    private fun dp(v: Int) = Look.dp(ctx, v)

    init {
        setBackgroundColor(Look.background)
        isClickable = true
        build()
    }

    fun relayout(landscape: Boolean) {
        if (landscape == this.landscape && childCount > 0) return
        this.landscape = landscape
        removeAllViews()
        build()
        refresh()
    }

    private fun label(text: String, color: Int = Look.dim) = TextView(ctx).apply {
        this.text = text
        setTextColor(color)
        letterSpacing = 0.12f
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    }

    private fun build() {
        val big = if (landscape) 22f else 27f
        name = TextView(ctx).apply {
            setTextColor(Look.text)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (landscape) 24f else 30f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("● ON CALL", Look.green))
            addView(name)
        }
        orb = ListeningOrb(ctx)
        state = TextView(ctx).apply {
            setTextColor(Look.text)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        }
        words = TextView(ctx).apply {
            setTextColor(Look.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, big)
            setLineSpacing(0f, 1.1f)
        }
        wordsScroll = ScrollView(ctx).apply { addView(words); isVerticalScrollBarEnabled = false }
        outcome = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(6), 0, dp(6))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        reply = TextView(ctx).apply {
            setTextColor(Look.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (landscape) 16f else 18f)
            setLineSpacing(0f, 1.1f)
        }
        replyScroll = ScrollView(ctx).apply { addView(reply) }
        val replyCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Look.shape(ctx, Look.card, 14, Look.line)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(label("LAST REPLY"))
            addView(replyScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val buttons = LinearLayout(ctx).apply {
            addView(Look.button(ctx, "Throw away", null, Look.text) { onCancel() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(Look.button(ctx, "Terminal", null, Look.text) { onTerminal() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(Look.button(ctx, "Hang up", Look.red, Color.WHITE) { onHangUp() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        if (!landscape) {
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(16))
            }
            col.addView(head)
            col.addView(orb, LinearLayout.LayoutParams(match, dp(150)).apply { topMargin = dp(4) })
            col.addView(state, LinearLayout.LayoutParams(match, wrap))
            col.addView(wordsScroll, LinearLayout.LayoutParams(match, 0, 1.1f).apply { topMargin = dp(10) })
            col.addView(outcome, LinearLayout.LayoutParams(match, wrap))
            col.addView(replyCard, LinearLayout.LayoutParams(match, 0, 1f).apply { bottomMargin = dp(12) })
            col.addView(buttons, LinearLayout.LayoutParams(match, wrap))
            addView(col, LayoutParams(match, match))
        } else {
            val row = LinearLayout(ctx).apply { setPadding(dp(16), dp(10), dp(16), dp(10)) }
            val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            left.addView(head)
            left.addView(orb, LinearLayout.LayoutParams(match, 0, 1f))
            left.addView(state, LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(8) })
            left.addView(buttons, LinearLayout.LayoutParams(match, wrap))
            val right = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, 0, 0) }
            right.addView(wordsScroll, LinearLayout.LayoutParams(match, 0, 1f))
            right.addView(outcome, LinearLayout.LayoutParams(match, wrap))
            right.addView(replyCard, LinearLayout.LayoutParams(match, 0, 1f))
            row.addView(left, LinearLayout.LayoutParams(0, match, 0.9f))
            row.addView(right, LinearLayout.LayoutParams(0, match, 1.1f))
            addView(row, LayoutParams(match, match))
        }
    }

    /** Show what [Call] holds now. Cheap; called on every change. */
    fun refresh() {
        name.text = Call.name
        val p = Call.phase
        state.text = Call.phaseText(p)
        state.setTextColor(
            when (p) {
                Call.Phase.SPEAKING -> Color.rgb(0x6C, 0xA8, 0xFF)
                Call.Phase.RECONNECTING -> Color.rgb(0xFF, 0xAF, 0x00)
                Call.Phase.LOADING -> Look.dim
                else -> Look.green
            }
        )
        val b = SpannableStringBuilder()
        val settled = Call.draftText
        val guess = Call.partial
        when {
            settled.isNotEmpty() || guess.isNotEmpty() -> {
                b.append(settled)
                if (guess.isNotEmpty()) {
                    if (b.isNotEmpty()) b.append(' ')
                    val at = b.length
                    b.append(guess)
                    b.setSpan(ForegroundColorSpan(Color.rgb(0xA8, 0xB4, 0xC0)), at, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    b.setSpan(StyleSpan(Typeface.ITALIC), at, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            Call.lastSent.isNotEmpty() -> {
                b.append("Sent: ").append(Call.lastSent)
                b.setSpan(ForegroundColorSpan(Look.dim), 0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            else -> {
                b.append("Your words appear here as you speak.")
                b.setSpan(ForegroundColorSpan(Look.dim), 0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (words.text.toString() != b.toString()) {
            words.text = b
            wordsScroll.post { wordsScroll.fullScroll(View.FOCUS_DOWN) }
        }
        val o = Call.lastOutcome
        outcome.text = o
        outcome.setTextColor(if (o.startsWith("Sent")) Look.green else Color.rgb(0xFF, 0xAF, 0x00))
        outcome.visibility = if (o.isEmpty()) View.INVISIBLE else View.VISIBLE
        val r = Call.lastReply.ifEmpty { "No reply yet." }
        if (reply.text.toString() != r) {
            reply.text = r
            reply.setTextColor(if (Call.lastReply.isEmpty()) Look.dim else Look.text)
            replyScroll.post { replyScroll.scrollTo(0, 0) }
        }
        orb.invalidate()
    }
}
