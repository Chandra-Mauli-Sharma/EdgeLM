package ai.edgelm.runtime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * A live audio level meter — the bar-graph "someone is talking" visualiser.
 *
 * Two sources feed it and they're deliberately different:
 *
 *  - **Listening**: [push] takes a real RMS level per audio buffer, so the bars track what
 *    the microphone actually hears. That matters — a meter that wiggles regardless of input
 *    tells the user nothing about whether they're being picked up, which is the single most
 *    common "why didn't it hear me" failure.
 *  - **Speaking**: Android's TextToSpeech exposes no amplitude without routing through a
 *    Visualizer (which needs its own audio-session plumbing and the RECORD_AUDIO permission
 *    aimed at our own output). For that case [setSynthetic] animates a plausible waveform.
 *    It is honestly decorative, and it's only ever used while WE are the ones making noise.
 */
class WaveformView(context: Context) : View(context) {

    private val bars = 32
    private val levels = FloatArray(bars)          // 0..1, index 0 = newest
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private var synthetic = false
    private var phase = 0f
    /** Decays toward 0 when nothing arrives, so the meter falls instead of freezing. */
    private var lastPush = 0L

    var accent: Int = Color.parseColor("#9BFF3C")
    var accent2: Int = Color.parseColor("#2DE3FF")

    /** Feed one real amplitude, 0..1. Called per audio buffer from the capture thread. */
    fun push(level: Float) {
        val v = level.coerceIn(0f, 1f)
        synchronized(levels) {
            System.arraycopy(levels, 0, levels, 1, bars - 1)
            levels[0] = v
        }
        lastPush = System.currentTimeMillis()
        postInvalidateOnAnimation()
    }

    /** Switch to the decorative animation used while the device is speaking. */
    fun setSynthetic(on: Boolean) {
        synthetic = on
        if (on) postInvalidateOnAnimation() else reset()
    }

    fun reset() {
        synchronized(levels) { levels.fill(0f) }
        synthetic = false
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (paint.shader == null) {
            paint.shader = LinearGradient(0f, 0f, w, 0f, accent, accent2, Shader.TileMode.CLAMP)
        }

        if (synthetic) {
            // Three detuned sines summed — reads as speech-like variation rather than the
            // obvious single-frequency pulse that looks fake immediately.
            phase += 0.22f
            synchronized(levels) {
                for (i in 0 until bars) {
                    val t = phase - i * 0.28f
                    val v = (sin(t) * 0.45f + sin(t * 0.53f + 1.1f) * 0.3f + sin(t * 1.7f) * 0.18f)
                    levels[i] = abs(v).coerceIn(0.06f, 1f)
                }
            }
        } else if (System.currentTimeMillis() - lastPush > 90) {
            // No fresh audio: decay so a stopped mic visibly falls silent.
            var moving = false
            synchronized(levels) {
                for (i in 0 until bars) {
                    if (levels[i] > 0.01f) { levels[i] *= 0.82f; moving = true }
                }
            }
            if (!moving) return
        }

        val slot = w / bars
        val barW = slot * 0.55f
        val mid = h / 2f
        val minH = barW                                   // a dot at rest, never nothing
        synchronized(levels) {
            for (i in 0 until bars) {
                // Newest on the RIGHT: sound moves the way text does.
                val x = w - (i + 1) * slot + (slot - barW) / 2f
                val bh = max(minH, levels[i] * (h * 0.92f))
                rect.set(x, mid - bh / 2f, x + barW, mid + bh / 2f)
                paint.alpha = (255 * (0.35f + 0.65f * (1f - i.toFloat() / bars))).toInt()
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
            }
        }
        postInvalidateOnAnimation()
    }
}
