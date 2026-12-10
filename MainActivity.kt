package com.example.videomerger

import android.app.AlertDialog
import android.content.ContentValues
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.Effect
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import java.io.File
import java.io.OutputStream
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Saturation/value square for the colour picker. */
class SatValView(ctx: Context) : View(ctx) {
    var hue = 0f
    var sat = 1f
    var value = 1f
    var onChange: (() -> Unit)? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringLight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.WHITE
    }
    private val ringDark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 9f; color = Color.BLACK
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.shader = LinearGradient(
            0f, 0f, w, 0f, Color.WHITE,
            Color.HSVToColor(floatArrayOf(hue, 1f, 1f)), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
        p.shader = LinearGradient(0f, 0f, 0f, h, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null
        val x = sat * w
        val y = (1f - value) * h
        c.drawCircle(x, y, 16f, ringDark)
        c.drawCircle(x, y, 16f, ringLight)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if (width > 0 && height > 0) {
            sat = (e.x / width).coerceIn(0f, 1f)
            value = 1f - (e.y / height).coerceIn(0f, 1f)
            invalidate()
            onChange?.invoke()
        }
        return true
    }
}

enum class TStyle { BARS, SPLIT, BLINDS, BURST }
enum class SpotKind { CUT, INTRO, OUTRO }
enum class SoundKind { SWISH, RIFFLE, THUMP, TICK, CHIME, WHOOSH, CLANG, ZAP, BOOM, TING, RISER, DUCK }

/** One moving piece of a transition (a bar, a half, a slab, a circle) with its stagger and stereo position. */
class Elem(val inFrac: Float, val outFrac: Float, val pan: Float)

/**
 * One transition "moment". coverBefore / coverAfter = seconds of full cover before / after the cut
 * (t = 0 is the cut). INTRO has no bars-in phase (it starts covered), OUTRO has no bars-out phase
 * (it stays covered until the video ends).
 */
class Spot(
    val style: TStyle,
    val label: String,
    val kind: SpotKind,
    val coverBefore: Float,
    val coverAfter: Float
)

class SoundEvent(
    var timeS: Float,
    val kind: SoundKind,
    val durS: Float,
    val pan: Float,
    val gain: Float,
    val a: Float = 0f,
    val b: Float = 1f,
    val c: Float = 0.28f
)

object Fx {
    const val TEXT_DELAY = 0.05f
    const val LETTER_STEP = 0.04f
    const val SLAM = 0.24f
    const val EXIT = 0.3f

    /** A-minor pentatonic (semitones above A3): the plates land as a rising run instead of random pitches. */
    private val PENT = intArrayOf(0, 3, 5, 7, 10, 12, 15, 17, 19, 22)
    private val CLINK = intArrayOf(0, 2, 4, 7, 9)

    /** Seconds each word of a multi-word label (split by '|') gets of the full-cover hold. */
    fun wordSeg(nWords: Int, cs: Float, ce: Float): Float =
        if (nWords <= 1) ce - cs else if (ce - cs > 100f) 1.1f else (ce - cs) / nWords

    fun elems(style: TStyle): List<Elem> = when (style) {
        TStyle.BARS -> (0 until 10).map { k ->
            val d = (if (k % 2 == 0) 0f else 0.25f) + (k / 2) * 0.075f
            Elem(d, d, -0.8f + 1.6f * k / 9f)
        }
        // back halves arrive first / leave last, front halves the opposite
        TStyle.SPLIT -> listOf(
            Elem(0f, 0.25f, -0.6f), Elem(0.04f, 0.29f, 0.6f),
            Elem(0.25f, 0f, -0.35f), Elem(0.29f, 0.04f, 0.35f)
        )
        TStyle.BLINDS -> (0 until 6).map { i ->
            Elem(i * 0.11f, i * 0.11f, if (i % 2 == 0) -0.7f else 0.7f)
        }
        // outer ring first in / last out, inner disc the opposite
        TStyle.BURST -> listOf(Elem(0f, 0.25f, -0.2f), Elem(0.25f, 0f, 0.2f))
    }

    /** All sound cues for one transition moment. cutT = time of the cut on the final timeline. */
    private fun wordSegFor(n: Int, cs: Float, ce: Float): Float = wordSeg(n, cs, ce)

    /** The big hit when plates clash: explosion, two metal clangs, a lightning crack and falling sparks. */
    private fun impactSounds(ev: ArrayList<SoundEvent>, t: Float, heavy: Boolean) {
        ev.add(SoundEvent(t, SoundKind.BOOM, if (heavy) 1.1f else 0.8f, 0f, if (heavy) 0.8f else 0.6f))
        ev.add(SoundEvent(t, SoundKind.CLANG, if (heavy) 1.2f else 0.9f, -0.15f, if (heavy) 0.6f else 0.45f, a = if (heavy) 300f else 480f))
        ev.add(SoundEvent(t + 0.02f, SoundKind.CLANG, 0.8f, 0.2f, 0.3f, a = if (heavy) 452f else 731f))
        ev.add(SoundEvent(t, SoundKind.ZAP, if (heavy) 1.0f else 0.8f, 0f, if (heavy) 0.7f else 0.55f, a = if (heavy) 1f else 0f))
        ev.add(SoundEvent(t + 0.04f, SoundKind.TING, 0.7f, 0f, 0.45f, a = if (heavy) 14f else 9f))
    }

    /** All sound cues for one transition moment. cutT = time of the cut on the final timeline. */
    fun soundFor(sp: Spot, cutT: Float, inS: Float, outS: Float): List<SoundEvent> {
        val ev = ArrayList<SoundEvent>()
        val el = elems(sp.style)
        val inBar = 0.45f * inS
        val outBar = 0.45f * outS
        val coverStart = if (sp.kind == SpotKind.INTRO) cutT else cutT - sp.coverBefore

        // plates swoosh in, and each one lands with its own metal clang
        if (sp.kind != SpotKind.INTRO) {
            val inStart = cutT - sp.coverBefore - inS
            val d = inBar.coerceIn(0.16f, 0.45f)

            // rising tension sweep that stops just short of the hit, while the rest of the mix dips under it
            val riseLen = coverStart - 0.07f - inStart
            if (riseLen > 0.12f) {
                ev.add(SoundEvent(inStart, SoundKind.RISER, riseLen, 0f, 0.6f, a = 190f))
                // DUCK is not a sound: gain = how far the mix drops (0.3 = to 30%) for the 0.1s before the hit
                ev.add(SoundEvent(coverStart - 0.1f, SoundKind.DUCK, 0.1f, 0f, 0.3f))
            }

            // plates land in arrival order, each one a step higher on the scale
            val order = el.indices.sortedBy { el[it].inFrac }
            for ((k, e) in el.withIndex()) {
                val st = inStart + e.inFrac * inS + (inBar - d)
                ev.add(SoundEvent(st, SoundKind.WHOOSH, d + 0.08f, e.pan, 0.7f, a = 1f))
                val step = (order.indexOf(k) * 9f / max(1, el.size - 1)).toInt().coerceIn(0, 9)
                val hz = 220f * 2f.pow(PENT[step] / 12f)
                ev.add(SoundEvent(st + d, SoundKind.CLANG, 0.5f, e.pan, 0.34f, a = hz))
            }
        }

        // every word is its own impact, then one metallic clink per letter
        val wordsL = sp.label.split('|')
        val coverEnd = if (sp.kind == SpotKind.OUTRO) coverStart + 1000f else cutT + sp.coverAfter
        val seg = wordSegFor(wordsL.size, coverStart, coverEnd)
        for (k in wordsL.indices) {
            val ws = coverStart + k * seg
            val hot = wordsL.size > 1 && k == wordsL.size - 1
            impactSounds(ev, ws, hot || sp.kind != SpotKind.CUT)
            val label = wordsL[k]
            for (i in label.indices) {
                if (label[i] == ' ') continue
                val tk = ws + Fx.TEXT_DELAY + i * Fx.LETTER_STEP + Fx.SLAM * 0.55f
                val pan = -0.6f + 1.2f * i / max(1, label.length - 1)
                val hz = 1320f * 2f.pow(CLINK[(i * 3) % 5] / 12f)
                ev.add(SoundEvent(tk, SoundKind.CLANG, 0.2f, pan, 0.1f + 0.05f * ((i * 7) % 3), a = hz))
            }
        }

        if (sp.kind == SpotKind.INTRO) {
            // sparkling run-up for the intro
            ev.add(SoundEvent(coverStart + 0.1f, SoundKind.TING, 0.9f, 0f, 0.4f, a = 12f))
        }

        if (sp.kind == SpotKind.OUTRO) {
            ev.add(SoundEvent(coverStart + 0.45f, SoundKind.CHIME, 1.3f, -0.15f, 0.28f, a = 987.8f))
            ev.add(SoundEvent(coverStart + 0.58f, SoundKind.CHIME, 1.2f, 0.15f, 0.2f, a = 1480f))
            ev.add(SoundEvent(coverStart + 0.5f, SoundKind.TING, 1.0f, 0f, 0.4f, a = 10f))
        } else {
            val outStart = cutT + sp.coverAfter
            val d = outBar.coerceIn(0.16f, 0.45f)
            ev.add(SoundEvent(outStart - 0.12f, SoundKind.WHOOSH, 0.5f, 0f, 0.85f, a = 1f))
            for (e in el) {
                val st = outStart + e.outFrac * outS
                ev.add(SoundEvent(st, SoundKind.WHOOSH, d + 0.05f, e.pan, 0.65f, a = 0f))
            }
        }
        for (e in ev) if (e.timeS < 0f) e.timeS = 0f
        return ev
    }
}

/** Tiny synth: every sound is generated from noise / sine waves, so no audio files are needed. */
object Synth {
    const val SR = 44100
    private const val TWO_PI = 6.2831855f
    private const val HALF_PI = 1.5707964f

    private fun gains(pan: Float): FloatArray {
        val a = (pan.coerceIn(-1f, 1f) + 1f) * 0.7853982f
        return floatArrayOf(cos(a), sin(a))
    }

    fun render(ev: SoundEvent): FloatArray = when (ev.kind) {
        SoundKind.SWISH -> swish(ev)
        SoundKind.RIFFLE -> riffle(ev)
        SoundKind.THUMP -> thump(ev)
        SoundKind.TICK -> tick(ev)
        SoundKind.CHIME -> chime(ev)
        SoundKind.WHOOSH -> whoosh(ev)
        SoundKind.CLANG -> clang(ev)
        SoundKind.ZAP -> zap(ev)
        SoundKind.BOOM -> boom(ev)
        SoundKind.TING -> ting(ev)
        SoundKind.RISER -> riser(ev)
        SoundKind.DUCK -> FloatArray(0)
    }

    /** Rising tension: a detuned stereo tone that climbs in pitch over a noise sweep that opens up. a = start pitch in Hz. */
    private fun riser(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(555L + (ev.timeS * 1000f).toLong())
        val f0 = if (ev.a > 0f) ev.a else 200f
        val tailN = max(1, (0.03f * SR).toInt()).toFloat()
        var phL = 0f
        var phR = 0f
        var lp = 0f
        for (i in 0 until n) {
            val p = i / (n - 1f)
            val f = f0 * 7f.pow(p)
            phL += TWO_PI * f / SR
            phR += TWO_PI * f * 1.006f / SR
            val x = rnd.nextFloat() * 2f - 1f
            lp += (0.02f + 0.6f * p * p) * (x - lp)
            val env = p.pow(2.4f) * min(1f, (n - i) / tailN)
            val tl = sin(phL) + 0.5f * sin(2f * phL) + 0.33f * sin(3f * phL)
            val tr = sin(phR) + 0.5f * sin(2f * phR) + 0.33f * sin(3f * phR)
            out[i * 2] = (tl * 0.2f + lp * 1.6f) * env * ev.gain
            out[i * 2 + 1] = (tr * 0.2f + lp * 1.6f) * env * ev.gain
        }
        return out
    }

    private fun tailFade(i: Int, n: Int): Float = min(1f, (n - i) / 1500f)

    /** Deep swoosh: noise through a resonant band-pass that sweeps. a = 1 rises (arriving), 0 falls (leaving). */
    private fun whoosh(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random((ev.timeS * 1000f).toLong() + 4441L)
        val up = ev.a > 0.5f
        val f0 = if (up) 220f else 2800f
        val f1 = if (up) 3600f else 160f
        var low = 0f
        var band = 0f
        var rum = 0f
        for (i in 0 until n) {
            val p = i / (n - 1f)
            val fc = f0 * (f1 / f0).pow(p)
            val f = 2f * sin(3.1415927f * fc / SR)
            val x = rnd.nextFloat() * 2f - 1f
            low += f * band
            val high = x - low - 0.32f * band
            band += f * high
            rum += 0.02f * (x - rum)
            val env = if (up) p.pow(1.8f) * min(1f, (1f - p) * 8f) else min(1f, p * 30f) * (1f - p).pow(1.6f)
            val s = (band * 0.9f + rum * 5f) * env * ev.gain * tailFade(i, n)
            val pp = (ev.pan + (if (up) -0.6f + 1.2f * p else 0.6f - 1.2f * p)).coerceIn(-1f, 1f)
            val ang = (pp + 1f) * 0.7853982f
            out[i * 2] = s * cos(ang)
            out[i * 2 + 1] = s * sin(ang)
        }
        return out
    }

    /** Struck metal: inharmonic partials that ring and beat, plus a bright transient. a = base pitch in Hz. */
    private fun clang(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(31L + (ev.timeS * 1000f).toLong())
        val g = gains(ev.pan)
        val base = if (ev.a > 0f) ev.a else 520f
        val ratio = floatArrayOf(1f, 2.76f, 5.4f, 8.93f, 13.34f, 18.64f)
        val amp = floatArrayOf(1f, 0.8f, 0.6f, 0.45f, 0.3f, 0.2f)
        val dec = floatArrayOf(5f, 8f, 12f, 18f, 28f, 40f)
        val ph = FloatArray(6) { rnd.nextFloat() * TWO_PI }
        var lp = 0f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            var tone = 0f
            for (k in 0 until 6) {
                val f = base * ratio[k]
                if (f < SR * 0.45f) tone += sin(TWO_PI * f * ts + ph[k]) * amp[k] * exp(-ts * dec[k])
            }
            tone += 0.5f * sin(TWO_PI * base * 1.007f * ts) * exp(-ts * dec[0])
            val x = rnd.nextFloat() * 2f - 1f
            lp += 0.25f * (x - lp)
            val hit = (x - lp) * exp(-ts * 500f) * 1.2f
            val s = (tone * 0.28f + hit * 0.9f) * ev.gain * tailFade(i, n)
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }

    /** Lightning: a sharp crack, crackling bursts that spread across the stereo field, and a rumble. a = 1 adds an electric buzz. */
    private fun zap(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(77L + (ev.timeS * 1000f).toLong())
        val heavy = ev.a > 0.5f
        var lpH = 0f
        var lpR = 0f
        var burstLeft = 0
        var burstLen = 1
        var burstAmp = 0f
        var bg0 = 0.7f
        var bg1 = 0.7f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            val p = i / (n - 1f)
            val x = rnd.nextFloat() * 2f - 1f
            lpH += 0.45f * (x - lpH)
            val hp = x - lpH
            var l = hp * exp(-ts * 70f) * 1.7f
            var r = l
            if (burstLeft <= 0 && rnd.nextFloat() < (0.0035f + 0.004f * (1f - p)) * (1f - p).pow(1.2f)) {
                burstLen = 30 + rnd.nextInt(260)
                burstLeft = burstLen
                burstAmp = 0.4f + rnd.nextFloat() * 0.8f
                val gg = gains(rnd.nextFloat() * 1.8f - 0.9f)
                bg0 = gg[0]
                bg1 = gg[1]
            }
            if (burstLeft > 0) {
                val bp = burstLeft / burstLen.toFloat()
                val y = hp * bp * bp * burstAmp * 1.3f
                l += y * bg0
                r += y * bg1
                burstLeft--
            }
            if (heavy) {
                val gate = 0.6f + 0.4f * (if (sin(TWO_PI * 23f * ts) > 0f) 1f else -1f)
                val buzz = (sin(TWO_PI * 100f * ts) + 0.5f * sin(TWO_PI * 300f * ts)) * 0.22f * gate * exp(-ts * 2.5f)
                l += buzz
                r += buzz
            }
            lpR += 0.012f * (x - lpR)
            val rumble = lpR * 10f * (1f - exp(-ts * 30f)) * exp(-ts * (if (heavy) 1.8f else 3.2f))
            val fade = ev.gain * tailFade(i, n)
            out[i * 2] = (l + rumble) * fade
            out[i * 2 + 1] = (r + rumble) * fade
        }
        return out
    }

    /** Spark explosion: a deep boom with a falling pitch, a noise blast that darkens, and a crack on top. */
    private fun boom(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(13L + (ev.timeS * 1000f).toLong())
        val g = gains(ev.pan)
        var ph = 0f
        var lp = 0f
        var lp2 = 0f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            val f = 34f + 120f * exp(-ts * 12f)
            ph += TWO_PI * f / SR
            val body = sin(ph) * exp(-ts * 4.5f)
            val x = rnd.nextFloat() * 2f - 1f
            lp += (0.03f + 0.55f * exp(-ts * 14f)) * (x - lp)
            val blast = lp * exp(-ts * 7f) * 2.2f
            lp2 += 0.3f * (x - lp2)
            val crack = (x - lp2) * exp(-ts * 150f) * 1.2f
            val s = (body + blast + crack) * ev.gain * 0.9f * tailFade(i, n)
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }

    /** Falling sparks: lots of tiny bright pings scattered over the stereo field. a = how many. */
    private fun ting(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(123L + (ev.timeS * 1000f).toLong())
        val count = if (ev.a >= 1f) ev.a.toInt() else 8
        val pitches = floatArrayOf(1f, 1.2599f, 1.4983f, 1.8878f, 2f, 2.5198f)
        val len = (0.28f * SR).toInt()
        val room = max(0, n - len)
        for (j in 0 until count) {
            val start = (rnd.nextFloat() * room).toInt()
            val f = 2093f * pitches[rnd.nextInt(pitches.size)]
            val amp = (0.25f + 0.5f * rnd.nextFloat()) * ev.gain
            val dec = 14f + 20f * rnd.nextFloat()
            val g = gains(rnd.nextFloat() * 1.8f - 0.9f)
            for (k in 0 until len) {
                val ts = k / SR.toFloat()
                val sm = (sin(TWO_PI * f * ts) + 0.4f * sin(TWO_PI * f * 2.76f * ts) * exp(-ts * 30f)) *
                    exp(-ts * dec) * amp * (1f - exp(-ts * 2000f))
                val idx = (start + k) * 2
                if (idx + 1 < out.size) {
                    out[idx] += sm * g[0]
                    out[idx + 1] += sm * g[1]
                }
            }
        }
        return out
    }

    /** Soft band-passed noise that sweeps up (a=1) or down (a=0): paper / cloth sliding by. */
    private fun swish(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random((ev.timeS * 1000f).toLong() + 7919L * ev.kind.ordinal)
        val g = gains(ev.pan)
        val up = ev.a > 0.5f
        val attack = if (up) 0.72f else 0.25f
        var y1 = 0f
        var y2 = 0f
        for (i in 0 until n) {
            val p = i / (n - 1f)
            val q = if (up) p else 1f - p
            val fHi = (1800f + 4200f * q) * ev.b
            val fLo = fHi * ev.c
            val aH = 1f - exp(-TWO_PI * fHi / SR)
            val aL = 1f - exp(-TWO_PI * fLo / SR)
            val x = rnd.nextFloat() * 2f - 1f
            y1 += aH * (x - y1)
            y2 += aL * (x - y2)
            val env = if (p < attack) {
                val u = sin(p / attack * HALF_PI)
                u * u
            } else {
                val u = cos((p - attack) / (1f - attack) * HALF_PI)
                u * u
            }
            val s = (y1 - y2) * 3.2f * env * ev.gain
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }

    /** A burst of tiny card-flick grains that gets denser: the "shuffling" texture. */
    private fun riffle(ev: SoundEvent): FloatArray {
        val count = max(3, ev.a.toInt())
        val gl = (0.016f * SR).toInt()
        val n = (ev.durS * SR).toInt() + gl + 8
        val out = FloatArray(n * 2)
        val rnd = java.util.Random((ev.timeS * 1000f).toLong() * 31L + 17L)
        for (j in 0 until count) {
            val u = j / (count - 1f)
            val pos = (ev.durS * 0.92f * u.pow(1.3f) * SR).toInt()
            val amp = (0.35f + 0.65f * rnd.nextFloat()) * ev.gain
            val pan = (ev.pan + (rnd.nextFloat() - 0.5f) * 0.6f).coerceIn(-1f, 1f)
            val g = gains(pan)
            var lp = 0f
            for (k in 0 until gl) {
                val x = rnd.nextFloat() * 2f - 1f
                lp += 0.22f * (x - lp)
                val hp = x - lp
                val s = hp * exp(-k / (gl * 0.22f)) * amp
                val idx = (pos + k) * 2
                if (idx + 1 < out.size) {
                    out[idx] += s * g[0]
                    out[idx + 1] += s * g[1]
                }
            }
        }
        return out
    }

    /** Soft low "thud" with a tiny click on top. */
    private fun thump(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(99L + (ev.timeS * 1000f).toLong())
        val g = gains(ev.pan)
        var ph = 0f
        var lp = 0f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            val f = 46f + 95f * exp(-ts * 15f)
            ph += TWO_PI * f / SR
            val body = sin(ph) * exp(-ts * 8f)
            lp += 0.08f * ((rnd.nextFloat() * 2f - 1f) - lp)
            val click = lp * exp(-ts * 260f) * 1.6f
            val s = (body + click) * ev.gain
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }

    /** Crisp little keyboard-style tap. a = pitch multiplier. */
    private fun tick(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val rnd = java.util.Random(5L + (ev.timeS * 1000f).toLong())
        val g = gains(ev.pan)
        val pitch = if (ev.a > 0f) ev.a else 1f
        var lp = 0f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            val x = rnd.nextFloat() * 2f - 1f
            lp += 0.3f * (x - lp)
            val hp = x - lp
            val s = (hp * exp(-ts * 700f) * 0.9f +
                sin(TWO_PI * 2300f * pitch * ts) * exp(-ts * 520f) * 0.35f) * ev.gain
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }

    /** Soft bell for the outro. a = frequency in Hz. */
    private fun chime(ev: SoundEvent): FloatArray {
        val n = max(64, (ev.durS * SR).toInt())
        val out = FloatArray(n * 2)
        val g = gains(ev.pan)
        val f = if (ev.a > 0f) ev.a else 880f
        for (i in 0 until n) {
            val ts = i / SR.toFloat()
            val att = 1f - exp(-ts * 180f)
            val tone = sin(TWO_PI * f * ts) +
                0.35f * sin(TWO_PI * f * 2.01f * ts) * exp(-ts * 2f) +
                0.15f * sin(TWO_PI * f * 3.02f * ts) * exp(-ts * 4f)
            val s = tone * exp(-ts * 3.2f) * att * ev.gain
            out[i * 2] = s * g[0]
            out[i * 2 + 1] = s * g[1]
        }
        return out
    }
}

/** Mixes all cues into one stereo 16-bit WAV, streaming it to disk in chunks to keep memory low. */
object SfxWriter {
    private class Group(var start: Float, var end: Float, val evs: ArrayList<SoundEvent>)

    /** Seconds of room tail kept after the last cue of a group. */
    private const val TAIL = 0.8f

    fun write(file: File, events: List<SoundEvent>, totalS: Float, volume: Float): Boolean {
        val sr = Synth.SR
        // keep the WAV a hair shorter than the video so it never extends the output
        val totalFrames = ((totalS - 0.25f) * sr).toInt()
        val ducks = events.filter { it.kind == SoundKind.DUCK }
        val sounds = events.filter { it.kind != SoundKind.DUCK }
        if (totalFrames <= sr || sounds.isEmpty()) return false

        val sorted = sounds.sortedBy { it.timeS }
        val groups = ArrayList<Group>()
        for (e in sorted) {
            val last = groups.lastOrNull()
            val endT = e.timeS + e.durS + 0.05f + TAIL
            if (last != null && e.timeS <= last.end) {
                last.evs.add(e)
                last.end = max(last.end, endT)
            } else {
                groups.add(Group(e.timeS, endT, arrayListOf(e)))
            }
        }

        file.outputStream().buffered().use { os ->
            os.write(header(totalFrames))
            var pos = 0
            for (g in groups) {
                val gs = (g.start * sr).toInt()
                val ge = min((g.end * sr).toInt(), totalFrames)
                if (gs >= totalFrames || ge <= gs || gs < pos) continue
                silence(os, gs - pos)
                val buf = FloatArray((ge - gs) * 2)
                for (e in g.evs) {
                    val s = Synth.render(e)
                    val off = ((e.timeS * sr).toInt() - gs) * 2
                    for (j in s.indices) {
                        val idx = off + j
                        if (idx >= 0 && idx < buf.size) buf[idx] += s[j] * volume
                    }
                }
                duck(buf, gs, ducks, sr)
                reverb(buf, 0.26f)
                val bytes = ByteArray(buf.size * 2)
                for (i in buf.indices) {
                    val v = (tanh(buf[i] * 0.9f) * 32767f).toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                os.write(bytes)
                pos = ge
            }
            silence(os, totalFrames - pos)
        }
        return true
    }

    /** Dips the mix just before a hit (the dip eases in and out), so the impact feels much bigger. */
    private fun duck(buf: FloatArray, gs: Int, ducks: List<SoundEvent>, sr: Int) {
        val ge = gs + buf.size / 2
        for (d in ducks) {
            val ds = (d.timeS * sr).toInt()
            val de = ((d.timeS + d.durS) * sr).toInt()
            val from = max(ds, gs)
            val to = min(de, ge)
            if (to <= from) continue
            val ramp = max(1, min((de - ds) / 3, (0.015f * sr).toInt()))
            for (f in from until to) {
                val k = min(1f, min(f - ds, de - f).toFloat() / ramp)
                val gain = 1f - (1f - d.gain) * k
                val idx = (f - gs) * 2
                buf[idx] *= gain
                buf[idx + 1] *= gain
            }
        }
    }

    /** Small stereo room (Freeverb-style: 4 damped combs + 2 allpasses per side) so the synth sounds like it is in a space. */
    private fun reverb(buf: FloatArray, wet: Float) {
        val frames = buf.size / 2
        val fadeN = (0.3f * Synth.SR).toInt().toFloat()
        for (ch in 0..1) {
            val combLens = if (ch == 0) intArrayOf(1557, 1617, 1491, 1422) else intArrayOf(1580, 1640, 1514, 1445)
            val apLens = if (ch == 0) intArrayOf(225, 556) else intArrayOf(248, 579)
            val comb = Array(4) { FloatArray(combLens[it]) }
            val combIdx = IntArray(4)
            val combLp = FloatArray(4)
            val ap = Array(2) { FloatArray(apLens[it]) }
            val apIdx = IntArray(2)
            for (i in 0 until frames) {
                val x = buf[i * 2 + ch]
                val input = x * 0.25f
                var sum = 0f
                for (c in 0 until 4) {
                    val cb = comb[c]
                    val y = cb[combIdx[c]]
                    combLp[c] += 0.7f * (y - combLp[c])
                    cb[combIdx[c]] = input + combLp[c] * 0.78f
                    combIdx[c] = (combIdx[c] + 1) % cb.size
                    sum += y
                }
                for (a in 0 until 2) {
                    val ab = ap[a]
                    val bo = ab[apIdx[a]]
                    val out = -sum + bo
                    ab[apIdx[a]] = sum + bo * 0.5f
                    apIdx[a] = (apIdx[a] + 1) % ab.size
                    sum = out
                }
                val tail = min(1f, (frames - i) / fadeN)
                buf[i * 2 + ch] = x + sum * wet * tail
            }
        }
    }

    private fun header(frames: Int): ByteArray {
        val dataSize = frames * 4
        val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray())
        b.putInt(36 + dataSize)
        b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray())
        b.putInt(16)
        b.putShort(1.toShort())
        b.putShort(2.toShort())
        b.putInt(Synth.SR)
        b.putInt(Synth.SR * 4)
        b.putShort(4.toShort())
        b.putShort(16.toShort())
        b.put("data".toByteArray())
        b.putInt(dataSize)
        return b.array()
    }

    private fun silence(os: OutputStream, frames: Int) {
        var left = frames.toLong() * 4L
        val zeros = ByteArray(32768)
        while (left > 0) {
            val k = min(left, zeros.size.toLong()).toInt()
            os.write(zeros, 0, k)
            left -= k
        }
    }
}

/**
 * Transition overlay for ONE clip: draws the head (junction before this clip, or the intro) and/or
 * the tail (junction after it, or the outro). Four looks (bars / split / blinds / burst), each with
 * depth shading, speed lines, an impact flash and a slam-in label.
 *
 * The bitmap is exactly the output video size so it fills the whole frame. Times are measured from
 * the first frame this overlay sees, so it works whether the exporter reports clip-relative or
 * timeline timestamps.
 */
class TransitionOverlay(
    videoW: Int,
    videoH: Int,
    private val inS: Float,
    private val outS: Float,
    private val colA: Int,
    private val colB: Int,
    private val clipDurS: Float,
    private val head: Spot?,
    private val tail: Spot?
) : BitmapOverlay() {

    private val inBar = 0.45f * inS
    private val outBar = 0.45f * outS

    private val bw = max(2, videoW)
    private val bh = max(2, videoH)

    // ---- texture layers (built once): halftone dots, film grain, vignette ----
    private val dotTile: Bitmap = run {
        val n = max(8, bh / 70)
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) }
        Canvas(b).drawCircle(n / 2f, n / 2f, n * 0.27f, p)
        b
    }
    private val dotPaint = Paint().apply {
        val sh = BitmapShader(dotTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        sh.setLocalMatrix(Matrix().apply { setRotate(30f) })
        shader = sh
    }
    private val grainTile: Bitmap = run {
        val r = java.util.Random(7)
        val px = IntArray(128 * 128) { val v = r.nextInt(256); Color.argb(r.nextInt(40), v, v, v) }
        Bitmap.createBitmap(px, 128, 128, Bitmap.Config.ARGB_8888)
    }
    private val grainShader = BitmapShader(grainTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    private val grainPaint = Paint().apply { shader = grainShader }
    private val grainM = Matrix()
    private val vigPaint = Paint().apply {
        shader = RadialGradient(
            bw / 2f, bh / 2f, hypot(bw / 2f, bh / 2f),
            intArrayOf(0x00000000, 0x00000000, 0x88000000.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
    }
    private var glowMask: BlurMaskFilter? = null
    private var glowR = -1f
    private val empty: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private var frames: Array<Bitmap>? = null
    private var canvases: List<Canvas> = emptyList()
    private var flip = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val clip = Path()
    private var firstPtUs = -1L

    private val elBars = Fx.elems(TStyle.BARS)
    private val elSplit = Fx.elems(TStyle.SPLIT)
    private val elBlinds = Fx.elems(TStyle.BLINDS)
    private val elBurst = Fx.elems(TStyle.BURST)

    private fun mkText(st: Paint.Style) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        textSkewX = -0.22f
        style = st
        if (st == Paint.Style.STROKE) strokeJoin = Paint.Join.ROUND
    }

    private val tFill = mkText(Paint.Style.FILL)
    private val tLine = mkText(Paint.Style.STROKE)

    // diagnostics
    @Volatile var calls = 0
    @Volatile var drawn = 0

    fun freeFrames() {
        frames = null
        canvases = emptyList()
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        calls++
        if (firstPtUs < 0) firstPtUs = presentationTimeUs
        val local = (presentationTimeUs - firstPtUs) / 1_000_000f
        var spot: Spot? = null
        var t = 0f
        if (head != null && local <= head.coverAfter + outS + 0.3f) {
            spot = head
            t = local
        }
        if (spot == null && tail != null) {
            val te = local - clipDurS
            if (te >= -(tail.coverBefore + inS) - 0.05f) {
                spot = tail
                t = te
            }
        }
        if (spot == null) {
            // outside the transition windows: give the memory back
            frames = null
            canvases = emptyList()
            return empty
        }
        drawn++
        var fr = frames
        if (fr == null) {
            fr = arrayOf(
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888),
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            )
            frames = fr
            canvases = fr.map { Canvas(it) }
        }
        flip = 1 - flip
        val bmp = fr[flip]
        bmp.eraseColor(Color.TRANSPARENT)
        draw(canvases[flip], t, spot)
        return bmp
    }

    // ---------- helpers ----------
    private fun easeOut(p: Float): Float { val q = 1f - p; return 1f - q * q * q }
    private fun easeIn(p: Float): Float = p * p * (0.4f + 0.6f * p)
    private fun easeOutBack(p: Float): Float { val q = p - 1f; return 1f + 2.70158f * q * q * q + 1.70158f * q * q }

    private fun mix(a: Int, b: Int, f: Float): Int {
        val r = Color.red(a) + ((Color.red(b) - Color.red(a)) * f).toInt()
        val g = Color.green(a) + ((Color.green(b) - Color.green(a)) * f).toInt()
        val bl = Color.blue(a) + ((Color.blue(b) - Color.blue(a)) * f).toInt()
        return Color.rgb(r, g, bl)
    }

    /** 0 = fully covering, 1 = fully off screen. */
    private fun awayOf(t: Float, inStart: Float, outStart: Float, e: Elem): Float {
        val pin = ((t - (inStart + e.inFrac * inS)) / inBar).coerceIn(0f, 1f)
        if (pin <= 0f) return 1f
        val pout = ((t - (outStart + e.outFrac * outS)) / outBar).coerceIn(0f, 1f)
        return ((1f - easeOut(pin)) + easeIn(pout)).coerceIn(0f, 1f)
    }

    /** Slanted band: x positions are measured at the vertical middle, leaning by s over the height h. */
    private fun slantPoly(xl: Float, xr: Float, y0: Float, y1: Float, h: Float, s: Float, out: Path) {
        out.reset()
        out.moveTo(xl + s / 2f - s * y0 / h, y0)
        out.lineTo(xr + s / 2f - s * y0 / h, y0)
        out.lineTo(xr + s / 2f - s * y1 / h, y1)
        out.lineTo(xl + s / 2f - s * y1 / h, y1)
        out.close()
    }

    /** Horizontal slab that leans by s2; ya..yb is the band inside the slab y0..y1. */
    private fun hBand(xl: Float, xr: Float, ya: Float, yb: Float, y0: Float, y1: Float, s2: Float, out: Path) {
        val span = y1 - y0
        val oa = s2 * (y1 - ya) / span
        val ob = s2 * (y1 - yb) / span
        out.reset()
        out.moveTo(xl + oa, ya)
        out.lineTo(xr + oa, ya)
        out.lineTo(xr + ob, yb)
        out.lineTo(xl + ob, yb)
        out.close()
    }

    /** Draws one preview frame of [sp] at time [t] (0 = the cut) onto any canvas of the same size. */
    fun drawPreview(c: Canvas, t: Float, sp: Spot) = draw(c, t, sp)

    // ---------- paint helpers ----------
    private val rng = java.util.Random()
    private val boltPath = Path()
    private val bpx = FloatArray(20)
    private val bpy = FloatArray(20)
    private val ends = FloatArray(4)
    private var boltGlow = 0xFFFFD23F.toInt()
    private var boltAmp = 0.055f
    private var scan = FloatArray(0)
    private val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.MITER; strokeCap = Paint.Cap.BUTT; color = Color.BLACK
    }

    private fun al(f: Float): Int = (f * 255f).toInt().coerceIn(0, 255)
    private fun opaque(col: Int): Int = col or (0xFF shl 24)

    /** Always resets the shader AND the alpha, so a fill can never inherit a see-through paint. */
    private fun fill(c: Canvas, col: Int) {
        paint.shader = null
        paint.color = col
        c.drawPath(path, paint)
    }

    private fun fillA(c: Canvas, col: Int, a: Int) {
        paint.shader = null
        paint.color = Color.argb(a, Color.red(col), Color.green(col), Color.blue(col))
        c.drawPath(path, paint)
    }

    private fun outline(c: Canvas, wd: Float) {
        linePaint.color = Color.BLACK
        linePaint.strokeWidth = wd
        c.drawPath(path, linePaint)
    }

    private fun halftone(c: Canvas) {
        c.drawPath(path, dotPaint)
    }

    /** Vignette + moving film grain over the covered frame, so the flat shapes get some tooth. */
    private fun finish(c: Canvas, t: Float, cov: Float) {
        if (cov <= 0f) return
        val w = bw.toFloat()
        val h = bh.toFloat()
        vigPaint.alpha = al(cov)
        c.drawRect(0f, 0f, w, h, vigPaint)
        val f = (t * 60f).toInt()
        grainM.setTranslate(((f * 37) % 128).toFloat(), ((f * 91) % 128).toFloat())
        grainShader.setLocalMatrix(grainM)
        grainPaint.alpha = al(cov)
        c.drawRect(0f, 0f, w, h, grainPaint)
    }

    // ---------- lightning ----------
    private fun buildBolt(x0: Float, y0: Float, x1: Float, y1: Float, seg: Int, amp: Float, p: Path) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = max(1f, hypot(dx, dy))
        val nx = -dy / len
        val ny = dx / len
        p.reset()
        p.moveTo(x0, y0)
        bpx[0] = x0; bpy[0] = y0
        for (i in 1..seg) {
            val f = i.toFloat() / seg
            val off = if (i == seg) 0f else (rng.nextFloat() - 0.5f) * 2f * amp
            val x = x0 + dx * f + nx * off
            val y = y0 + dy * f + ny * off
            p.lineTo(x, y)
            bpx[i] = x; bpy[i] = y
        }
    }

    private fun strokeBolt(c: Canvas, a: Float, wd: Float) {
        // soft outer glow first
        val gr = max(4f, wd * 4f)
        if (gr != glowR) {
            glowMask = BlurMaskFilter(gr, BlurMaskFilter.Blur.NORMAL)
            glowR = gr
        }
        strokeP.maskFilter = glowMask
        strokeP.color = Color.argb(al(0.55f * a), Color.red(boltGlow), Color.green(boltGlow), Color.blue(boltGlow))
        strokeP.strokeWidth = wd * 6f
        c.drawPath(boltPath, strokeP)
        strokeP.maskFilter = null
        strokeP.color = Color.argb(al(0.6f * a), 0, 0, 0)
        strokeP.strokeWidth = wd * 4.4f
        c.drawPath(boltPath, strokeP)
        strokeP.color = Color.argb(al(0.95f * a), Color.red(boltGlow), Color.green(boltGlow), Color.blue(boltGlow))
        strokeP.strokeWidth = wd * 2.5f
        c.drawPath(boltPath, strokeP)
        strokeP.color = Color.argb(al(a), 255, 255, 255)
        strokeP.strokeWidth = wd
        c.drawPath(boltPath, strokeP)
    }

    private fun drawBolt(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, seed: Long, a: Float, wd: Float) {
        if (a <= 0f) return
        rng.setSeed(seed)
        val len = hypot(x1 - x0, y1 - y0)
        buildBolt(x0, y0, x1, y1, 14, len * boltAmp, boltPath)
        strokeBolt(c, a, wd)
        val base = Math.atan2((y1 - y0).toDouble(), (x1 - x0).toDouble()).toFloat()
        for (b in 0 until 2) {
            val k = 3 + b * 5 + rng.nextInt(3)
            val sx = bpx[k]
            val sy = bpy[k]
            val ang = base + (if (b == 0) 0.6f else -0.6f) * (0.6f + rng.nextFloat() * 0.6f)
            buildBolt(sx, sy, sx + cos(ang) * len * 0.28f, sy + sin(ang) * len * 0.28f, 6, len * 0.03f, boltPath)
            strokeBolt(c, a * 0.85f, wd * 0.55f)
        }
    }

    private fun set4(o: FloatArray, a: Float, b: Float, e: Float, f: Float) {
        o[0] = a; o[1] = b; o[2] = e; o[3] = f
    }

    private fun boltCount(st: TStyle): Int = when (st) {
        TStyle.BARS -> 2
        TStyle.SPLIT -> 3
        TStyle.BLINDS -> 3
        TStyle.BURST -> 6
    }

    private fun boltEnds(st: TStyle, i: Int, out: FloatArray) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        when (st) {
            TStyle.BARS ->
                if (i == 0) set4(out, 0f, h * 0.05f, w, h * 0.95f) else set4(out, w, h * 0.05f, 0f, h * 0.95f)
            TStyle.SPLIT -> {
                val x = w / 2f + (i - 1) * w * 0.07f
                set4(out, x + h * 0.05f, -8f, x - h * 0.05f, h + 8f)
            }
            TStyle.BLINDS -> {
                val y = h * (i + 1) / 4f
                if (i % 2 == 0) set4(out, -8f, y, w + 8f, y + h * 0.04f) else set4(out, w + 8f, y, -8f, y - h * 0.04f)
            }
            TStyle.BURST -> {
                val a = 0.52f + i * 1.0472f
                val r = hypot(w, h) * 0.5f
                set4(out, w / 2f, h / 2f, w / 2f + cos(a) * r, h / 2f + sin(a) * r)
            }
        }
    }

    /**
     * Shockwave ring, flying sparks and crackling lightning at the moment of a clash.
     * mode 0 = classic yellow, 1 = jagged cyan (the "ROUND" word), 2 = thick hot strikes from the top (the "FIGHT" word).
     */
    private fun impactFx(c: Canvas, t: Float, cs: Float, ce: Float, st: TStyle, mode: Int, salt: Long) {
        val tt = t - cs
        val fade = ((ce - t) / 0.12f).coerceIn(0f, 1f)
        if (tt < 0f || fade <= 0f) return
        boltGlow = when (mode) {
            1 -> 0xFF3DDCFF.toInt()
            2 -> 0xFFFF5A2B.toInt()
            else -> 0xFFFFD23F.toInt()
        }
        boltAmp = when (mode) {
            1 -> 0.08f
            2 -> 0.035f
            else -> 0.055f
        }
        val w = bw.toFloat()
        val h = bh.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        val sp = tt / 0.45f
        if (sp < 1f) {
            val r = easeOut(sp) * hypot(cx, cy)
            val a = 1f - sp
            strokeP.color = Color.argb(al(a), 0, 0, 0)
            strokeP.strokeWidth = h * 0.05f * a + 6f
            c.drawCircle(cx, cy, r, strokeP)
            strokeP.color = Color.argb(al(a), 255, 255, 255)
            strokeP.strokeWidth = h * 0.03f * a + 2f
            c.drawCircle(cx, cy, r, strokeP)
        }

        val kp = tt / 0.55f
        if (kp < 1f) {
            val nSp = if (mode == 2) 24 else 16
            for (i in 0 until nSp) {
                val ang = i * (6.2831855f / nSp) + ((i * 37) % 7) * 0.11f
                val d0 = easeOut(kp) * h * (0.18f + 0.34f * (((i * 5) % 7) / 7f))
                val ln = h * 0.06f * (1f - kp)
                val x0 = cx + cos(ang) * d0
                val y0 = cy + sin(ang) * d0
                strokeP.color = if (i % 2 == 0) Color.WHITE else boltGlow
                strokeP.strokeWidth = h * 0.007f
                c.drawLine(x0, y0, x0 + cos(ang) * ln, y0 + sin(ang) * ln, strokeP)
            }
        }

        val q = (tt * 24f).toInt()
        val n = if (mode == 2) 4 else boltCount(st)
        val wd = max(2.5f, h * 0.0055f) * (if (mode == 2) 1.7f else 1f)
        val strongT = if (mode == 2) 0.85f else 0.6f
        if (tt < strongT) {
            val dim = if (q % 3 == 2) 0.45f else 1f
            for (i in 0 until n) {
                if (mode == 2) set4(ends, w * (0.12f + 0.25f * i), -8f, w * 0.5f + (i - 1.5f) * w * 0.1f, h * 0.62f)
                else boltEnds(st, i, ends)
                drawBolt(c, ends[0], ends[1], ends[2], ends[3], q * 131L + i * 977L + 17L + salt, dim * fade, wd)
            }
        } else if (q % 8 < 3) {
            val i = (q / 8) % n
            if (mode == 2) set4(ends, w * (0.12f + 0.25f * i), -8f, w * 0.5f + (i - 1.5f) * w * 0.1f, h * 0.62f)
            else boltEnds(st, i, ends)
            drawBolt(c, ends[0], ends[1], ends[2], ends[3], q * 131L + i * 977L + 17L + salt, 0.8f * fade, wd)
        }
    }

    private fun scanlines(c: Canvas, a: Float) {
        if (a <= 0f) return
        val w = bw.toFloat()
        val h = bh.toFloat()
        val step = max(4f, h / 160f)
        val n = (h / step).toInt() + 1
        if (scan.size != n * 4) scan = FloatArray(n * 4)
        for (i in 0 until n) {
            val y = i * step + step * 0.5f
            scan[i * 4] = 0f; scan[i * 4 + 1] = y; scan[i * 4 + 2] = w; scan[i * 4 + 3] = y
        }
        linePaint.color = Color.argb(al(0.28f * a), 0, 0, 0)
        linePaint.strokeWidth = step * 0.38f
        c.drawLines(scan, linePaint)
    }

    // ---------- main draw ----------
    private fun draw(c: Canvas, t: Float, sp: Spot) {
        val h = bh.toFloat()
        val inStart = if (sp.kind == SpotKind.INTRO) -1000f else -sp.coverBefore - inS
        val outStart = if (sp.kind == SpotKind.OUTRO) 1000f else sp.coverAfter
        val cs = if (sp.kind == SpotKind.INTRO) 0f else -sp.coverBefore
        val ce = if (sp.kind == SpotKind.OUTRO) 1000f else sp.coverAfter
        // multi-word labels ("ROUND 2|FIGHT!"): each word gets its own impact (flash, shake, lightning)
        val nW = sp.label.split('|').size
        val seg = Fx.wordSeg(nW, cs, ce)
        val k = if (t < cs) 0 else min(nW - 1, ((t - cs) / seg).toInt())
        val ist = cs + k * seg
        val mode = if (nW == 1) 0 else if (k < nW - 1) 1 else 2
        val salt = sp.label.hashCode().toLong() * 31L + k * 7919L
        val tt = t - ist

        // screen shake on impact
        val shk = if (tt in 0f..0.6f) exp(-tt * 8f) else 0f
        c.save()
        if (shk > 0.02f) c.translate(sin(tt * 140f) * h * 0.008f * shk, cos(tt * 113f) * h * 0.006f * shk)
        // punch: the whole slab set swells and twists a touch on each hit (direction alternates per word)
        val pk = if (tt in 0f..0.5f) exp(-tt * 9f) else 0f
        if (pk > 0.01f) {
            val sgn = if ((salt and 1L) == 0L) 1f else -1f
            val sc = 1f + 0.05f * pk
            c.scale(sc, sc, bw / 2f, h / 2f)
            c.rotate(sgn * 0.8f * pk, bw / 2f, h / 2f)
        }
        when (sp.style) {
            TStyle.BARS -> drawBars(c, t, inStart, outStart)
            TStyle.SPLIT -> drawSplit(c, t, inStart, outStart, cs)
            TStyle.BLINDS -> drawBlinds(c, t, inStart, outStart)
            TStyle.BURST -> drawBurst(c, t, inStart, outStart)
        }
        c.restore()

        val cov = min((t - cs) / 0.15f, (ce - t) / 0.15f).coerceIn(0f, 1f)
        if (sp.style != TStyle.BURST) speedLines(c, t, cov, h * 0.21f)
        scanlines(c, cov)
        finish(c, t, cov)
        impactFx(c, t, ist, ce, sp.style, mode, salt)

        // hard retro hit-flash: white, colour, half white
        if (tt >= 0f && tt < 0.18f) {
            when ((tt / 0.045f).toInt()) {
                0 -> c.drawColor(Color.WHITE)
                1 -> c.drawColor(opaque(colB))
                2 -> c.drawColor(Color.argb(150, 255, 255, 255))
                else -> {}
            }
        }

        drawLabel(c, t, sp, cs, ce)
    }

    private fun speedLines(c: Canvas, t: Float, a: Float, s: Float) {
        if (a <= 0f) return
        val w = bw.toFloat()
        val h = bh.toFloat()
        for (i in 0 until 9) {
            val spd = 0.30f + (i % 4) * 0.17f
            var ph = (i * 0.211f + t * spd) % 1f
            if (ph < 0f) ph += 1f
            val x = ph * (w + 2f * s) - s
            val lw = w * (0.0035f + (i % 3) * 0.0026f)
            slantPoly(x, x + lw, 0f, h, h, s, path)
            fillA(c, Color.WHITE, al(0.42f * a))
        }
    }

    // ---------- CLASH (bars): 5 slanted plates from the top, 5 from the bottom ----------
    private fun drawBars(c: Canvas, t: Float, inStart: Float, outStart: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val s = h * 0.21f
        val sw = (w + s + 8f) / 10f
        val ol = max(3f, h * 0.006f)
        for (k in 0 until 10) {
            val away = awayOf(t, inStart, outStart, elBars[k])
            if (away >= 1f) continue
            val top = k % 2 == 0
            val dir = if (top) 1f else -1f
            val dx = away * s * 1.02f * dir
            val dy = -away * h * 1.02f * dir
            val u0 = -s / 2 - 4f + k * sw - 1.5f
            val u1 = u0 + sw + 3f
            val base = opaque(if (top) colA else colB)

            // motion-blur ghosts: faint copies of where the plate was a moment ago
            if (away > 0.02f) {
                for (gI in 1..2) {
                    val ag = awayOf(t - gI * 0.028f, inStart, outStart, elBars[k])
                    if (abs(ag - away) < 0.015f || ag >= 1f) continue
                    c.save()
                    c.translate(ag * s * 1.02f * dir, -ag * h * 1.02f * dir)
                    slantPoly(u0, u1, 0f, h, h, s, path)
                    fillA(c, base, if (gI == 1) 85 else 45)
                    c.restore()
                }
            }

            c.save()
            c.translate(dx, dy)
            // hard offset shadow
            slantPoly(u0 + sw * 0.07f, u1 + sw * 0.07f, 0f, h, h, s, path)
            fillA(c, Color.BLACK, 120)
            // solid body
            slantPoly(u0, u1, 0f, h, h, s, path)
            fill(c, base)
            halftone(c)
            // dark trailing stripe + bright catch-light stripe (flat, retro)
            slantPoly(u1 - sw * 0.24f, u1, 0f, h, h, s, path)
            fill(c, mix(base, Color.BLACK, 0.35f))
            slantPoly(u0 + sw * 0.12f, u0 + sw * 0.21f, 0f, h, h, s, path)
            fill(c, mix(base, Color.WHITE, 0.6f))
            // chunky black outline
            slantPoly(u0, u1, 0f, h, h, s, path)
            outline(c, ol)
            // white-hot leading edge while it moves
            val glow = min(1f, away * 8f)
            if (glow > 0f) {
                if (top) slantPoly(u0, u1, h - 14f, h, h, s, path) else slantPoly(u0, u1, 0f, 14f, h, s, path)
                fillA(c, Color.WHITE, al(glow))
            }
            c.restore()
        }
    }

    // ---------- VERSUS (split): two layered halves slam together along a slanted seam ----------
    private fun drawSplit(c: Canvas, t: Float, inStart: Float, outStart: Float, cs: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val s = h * 0.13f
        val cx = w / 2f
        val travel = cx + s + 14f
        val stripe = w * 0.05f
        val xl = -s - 24f
        val xr = w + s + 24f
        val ol = max(3f, h * 0.006f)
        for (i in 0 until 4) {
            val away = awayOf(t, inStart, outStart, elSplit[i])
            if (away >= 1f) continue
            val left = i % 2 == 0
            val front = i >= 2
            val pull = if (front) stripe / 2f else -3f
            val col = opaque(if (front) colA else colB)

            path.reset()
            if (left) {
                path.moveTo(xl, 0f)
                path.lineTo(cx + s / 2f - pull, 0f)
                path.lineTo(cx - s / 2f - pull, h)
                path.lineTo(xl, h)
            } else {
                path.moveTo(cx + s / 2f + pull, 0f)
                path.lineTo(xr, 0f)
                path.lineTo(xr, h)
                path.lineTo(cx - s / 2f + pull, h)
            }
            path.close()

            c.save()
            c.translate(if (left) -away * travel else away * travel, 0f)
            if (front) {
                c.save()
                c.translate(if (left) 18f else -18f, 0f)
                fillA(c, Color.BLACK, 120)
                c.restore()
            }
            fill(c, if (front) col else mix(col, Color.BLACK, 0.3f))
            halftone(c)
            outline(c, ol)
            if (front) {
                if (left) slantPoly(cx - pull - ol * 2.5f, cx - pull, 0f, h, h, s, path)
                else slantPoly(cx + pull, cx + pull + ol * 2.5f, 0f, h, h, s, path)
                fill(c, Color.WHITE)
            }
            c.restore()
        }
    }

    // ---------- STRIKE (blinds): six slanted slabs slamming in alternately from left and right ----------
    private fun drawBlinds(c: Canvas, t: Float, inStart: Float, outStart: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val n = 6
        val rowH = h / n
        val s2 = rowH * 0.9f
        val travel = w + s2 + 24f
        val xl = -s2 - 12f
        val xr = w + 12f
        val ol = max(3f, h * 0.006f)
        for (i in 0 until n) {
            val away = awayOf(t, inStart, outStart, elBlinds[i])
            if (away >= 1f) continue
            val fromLeft = i % 2 == 0
            val y0 = i * rowH - 1f
            val y1 = (i + 1) * rowH + 1f
            val base = opaque(if (i % 2 == 0) colA else colB)
            if (away > 0.02f) {
                for (gI in 1..2) {
                    val ag = awayOf(t - gI * 0.028f, inStart, outStart, elBlinds[i])
                    if (abs(ag - away) < 0.015f || ag >= 1f) continue
                    c.save()
                    c.translate(if (fromLeft) -ag * travel else ag * travel, 0f)
                    hBand(xl, xr, y0, y1, y0, y1, s2, path)
                    fillA(c, base, if (gI == 1) 85 else 45)
                    c.restore()
                }
            }
            c.save()
            c.translate(if (fromLeft) -away * travel else away * travel, 0f)
            // hard shadow below the slab
            c.save()
            c.translate(0f, rowH * 0.08f)
            hBand(xl, xr, y0, y1, y0, y1, s2, path)
            fillA(c, Color.BLACK, 120)
            c.restore()
            // solid body + light top stripe + dark bottom stripe
            hBand(xl, xr, y0, y1, y0, y1, s2, path)
            fill(c, base)
            halftone(c)
            hBand(xl, xr, y0 + rowH * 0.10f, y0 + rowH * 0.18f, y0, y1, s2, path)
            fill(c, mix(base, Color.WHITE, 0.55f))
            hBand(xl, xr, y1 - rowH * 0.30f, y1, y0, y1, s2, path)
            fill(c, mix(base, Color.BLACK, 0.3f))
            hBand(xl, xr, y1 - rowH * 0.16f, y1 - rowH * 0.11f, y0, y1, s2, path)
            fill(c, Color.WHITE)
            hBand(xl, xr, y0, y1, y0, y1, s2, path)
            outline(c, ol)
            // white-hot leading tip while sliding
            val glow = min(1f, away * 8f)
            if (glow > 0f) {
                if (fromLeft) hBand(xr - 30f, xr, y0, y1, y0, y1, s2, path) else hBand(xl, xl + 30f, y0, y1, y0, y1, s2, path)
                fillA(c, Color.WHITE, al(glow))
            }
            c.restore()
        }
    }

    // ---------- THUNDER (burst): two discs with a flat retro sunburst ----------
    private fun drawBurst(c: Canvas, t: Float, inStart: Float, outStart: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val rMax = hypot(cx, cy) * 1.05f
        for (i in 0 until 2) {
            val away = awayOf(t, inStart, outStart, elBurst[i])
            val r = rMax * (1f - away)
            if (r < 2f) continue
            val base = opaque(if (i == 0) colB else colA)
            paint.shader = null
            paint.color = if (i == 0) mix(base, Color.BLACK, 0.25f) else base
            c.drawCircle(cx, cy, r, paint)
            c.drawCircle(cx, cy, r, dotPaint)
            if (i == 1) {
                clip.reset()
                clip.addCircle(cx, cy, r, Path.Direction.CW)
                c.save()
                c.clipPath(clip)
                val rot = t * 0.9f
                val nW = 20
                for (j in 0 until nW) {
                    val a0 = rot + j * 6.2831855f / nW
                    val a1 = a0 + 3.1415927f / nW
                    path.reset()
                    path.moveTo(cx, cy)
                    path.lineTo(cx + rMax * 1.3f * cos(a0), cy + rMax * 1.3f * sin(a0))
                    path.lineTo(cx + rMax * 1.3f * cos(a1), cy + rMax * 1.3f * sin(a1))
                    path.close()
                    fill(c, mix(base, Color.WHITE, 0.28f))
                }
                c.restore()
            }
            // chunky black rim with a white inner ring
            linePaint.color = Color.BLACK
            linePaint.strokeWidth = h * 0.016f
            c.drawCircle(cx, cy, r, linePaint)
            linePaint.color = Color.WHITE
            linePaint.strokeWidth = h * 0.006f
            c.drawCircle(cx, cy, r - h * 0.012f, linePaint)
        }
    }

    // ---------- label: big italic arcade letters slamming in one by one ----------
    private fun fitSize(txt: String, maxW: Float, cap: Float = bh * 0.2f): Float {
        tFill.textSize = 100f
        val wid100 = tFill.measureText(txt) + 5f * max(0, txt.length - 1)
        return min(maxW / wid100 * 100f, cap)
    }

    private fun drawLabel(c: Canvas, t: Float, sp: Spot, cs: Float, ce: Float) {
        val words = sp.label.split('|')
        val seg = Fx.wordSeg(words.size, cs, ce)
        for (k in words.indices) {
            val ws = cs + k * seg
            val last = k == words.size - 1
            val we = if (last) ce else ws + seg
            // a word that is not the last lingers 0.2s so it crosses over with the next one
            if (t >= ws && (last || t < we + 0.2f)) drawWord(c, t, words[k], ws, we, last && words.size > 1)
        }
    }

    private fun drawWord(c: Canvas, t: Float, label: String, cs: Float, ce: Float, big: Boolean) {
        val tt = t - cs
        if (tt < Fx.TEXT_DELAY) return
        val exitP = ((t - (ce - 0.12f)) / Fx.EXIT).coerceIn(0f, 1f)
        if (exitP >= 1f) return
        val w = bw.toFloat()
        val h = bh.toFloat()

        // the final word (FIGHT!) is drawn much larger and slams in harder
        val fw = if (big) 0.95f else 0.86f
        val cap = if (big) bh * 0.40f else bh * 0.2f
        var lines = listOf(label)
        var size = fitSize(label, w * fw, cap)
        val mid = label.length / 2
        var split = -1
        for (i in label.indices) {
            if (label[i] == ' ' && (split < 0 || abs(i - mid) < abs(split - mid))) split = i
        }
        if (split > 0 && size < h * 0.12f) {
            val l1 = label.substring(0, split)
            val l2 = label.substring(split + 1)
            val s2 = min(fitSize(l1, w * fw, cap), fitSize(l2, w * fw, cap))
            if (s2 > size * 1.25f) {
                lines = listOf(l1, l2)
                size = s2
            }
        }

        val cx = w / 2f
        val cy = h / 2f
        tFill.textSize = size
        tLine.textSize = size
        val capH = size * 0.72f
        val gap = size * 0.05f
        val lineH = size * 1.02f
        val decay = exp(-tt * 5f)
        val shx = sin(tt * 110f) * size * 0.03f * decay
        val shy = cos(tt * 93f) * size * 0.02f * decay
        val pulse = 1f + 0.012f * sin(tt * 7f)
        val ext = size * 0.025f
        val extColor = mix(opaque(colB), Color.BLACK, 0.5f)
        val gh = size * (0.012f + 0.05f * decay)
        // hard-split chrome face: white top, yellow bottom
        val face = LinearGradient(
            0f, -capH / 2f, 0f, capH / 2f,
            intArrayOf(Color.WHITE, Color.WHITE, 0xFFFFD23F.toInt(), 0xFFFFD23F.toInt()),
            floatArrayOf(0f, 0.5f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        tLine.strokeWidth = size * 0.13f
        tLine.clearShadowLayer()

        var idx = 0
        for (li in lines.indices) {
            val line = lines[li]
            val cw = FloatArray(line.length) { tFill.measureText(line[it].toString()) }
            var lw = gap * max(0, line.length - 1)
            for (v in cw) lw += v
            var x = cx - lw / 2f
            val baseY = cy + (li - (lines.size - 1) / 2f) * lineH + capH / 2f
            for (ci in line.indices) {
                val i = idx++
                val wc = cw[ci]
                val ch = line[ci]
                if (ch != ' ') {
                    val p = ((tt - (Fx.TEXT_DELAY + i * Fx.LETTER_STEP)) / Fx.SLAM).coerceIn(0f, 1f)
                    if (p > 0f) {
                        val sc = (1f + (if (big) 2.2f else 1.4f) * (1f - easeOutBack(p))) * pulse * (1f + 0.9f * easeIn(exitP))
                        val rot = (1f - easeOut(p)) * (if (i % 2 == 0) -12f else 12f)
                        val al255 = (min(1f, p * 4f) * (1f - exitP) * 255f).toInt()
                        val s = ch.toString()
                        val dx0 = -wc / 2f
                        val dy0 = capH / 2f
                        c.save()
                        c.translate(x + wc / 2f + shx, baseY - capH / 2f + shy)
                        c.scale(sc, sc)
                        c.rotate(rot)
                        // chunky hard extrusion
                        tLine.color = Color.argb(al255, Color.red(extColor), Color.green(extColor), Color.blue(extColor))
                        for (d in 6 downTo 1) c.drawText(s, dx0 + d * ext, dy0 + d * ext, tLine)
                        // thick black outline
                        tLine.color = Color.argb(al255, 0, 0, 0)
                        c.drawText(s, dx0, dy0, tLine)
                        // cyan / magenta misregistration ghosts (decays after the slam)
                        tFill.shader = null
                        tFill.color = Color.argb((al255 * 0.8f).toInt(), 0, 240, 255)
                        c.drawText(s, dx0 + gh, dy0, tFill)
                        tFill.color = Color.argb((al255 * 0.8f).toInt(), 255, 0, 150)
                        c.drawText(s, dx0 - gh, dy0, tFill)
                        // chrome face
                        tFill.shader = face
                        tFill.alpha = al255
                        c.drawText(s, dx0, dy0, tFill)
                        c.restore()
                    }
                }
                x += wc + gap
            }
            if (li < lines.size - 1) idx++
        }
        tFill.shader = null
        tFill.alpha = 255
    }
}

/** Small 16:9 player that runs the real transition drawing over a fake video so it can be previewed. */
class TransitionPreviewView(ctx: Context) : View(ctx) {
    private var overlay: TransitionOverlay? = null
    private var spot: Spot? = null
    private var t = 0f
    private var anim: ValueAnimator? = null
    private var token = 0
    private val bg = Paint()
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val clipP = Path()
    var frameA: Bitmap? = null
    var frameB: Bitmap? = null
    private val srcR = Rect()
    private val dstR = RectF()
    private val scrim = Paint().apply { color = 0x88000000.toInt() }
    private var shA: LinearGradient? = null
    private var shB: LinearGradient? = null

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        setMeasuredDimension(w, w * 9 / 16)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        shA = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF1E3A8A.toInt(), 0xFF7C3AED.toInt(), Shader.TileMode.CLAMP)
        shB = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF047857.toInt(), 0xFFF59E0B.toInt(), Shader.TileMode.CLAMP)
        clipP.reset()
        clipP.addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 24f, 24f, Path.Direction.CW)
        hint.textSize = h * 0.07f
    }

    fun stop() {
        token++
        anim?.cancel()
        anim = null
    }

    /** Plays the spots one after another; the cut (t = 0) swaps the fake clip behind the overlay. */
    fun play(spots: List<Spot>, inS: Float, outS: Float, colA: Int, colB: Int) {
        stop()
        if (width < 2 || height < 2 || spots.isEmpty()) return
        val my = token
        var i = 0
        fun next() {
            if (my != token) return
            if (i >= spots.size) {
                spot = null
                overlay = null
                invalidate()
                return
            }
            val sp = spots[i++]
            overlay = TransitionOverlay(width, height, inS, outS, colA, colB, 0f, null, null)
            spot = sp
            val t0 = if (sp.kind == SpotKind.INTRO) 0f else -(sp.coverBefore + inS) - 0.05f
            val t1 = sp.coverAfter + outS + 0.3f
            t = t0
            val a = ValueAnimator.ofFloat(t0, t1)
            a.duration = ((t1 - t0) * 1000f).toLong().coerceAtLeast(200L)
            a.interpolator = LinearInterpolator()
            a.addUpdateListener {
                t = it.animatedValue as Float
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (my == token) next()
                }
            })
            anim = a
            a.start()
        }
        next()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sp = spot
        val ov = overlay
        c.save()
        c.clipPath(clipP)
        // real footage from the first two clips when there is some, otherwise a gradient stand-in
        val fa = frameA
        val fr = if (sp != null && t >= 0f) (frameB ?: fa) else fa
        if (fr != null) {
            val fw = fr.width.toFloat()
            val fh = fr.height.toFloat()
            val scale = max(w / fw, h / fh)
            val sw = (w / scale).toInt()
            val sh = (h / scale).toInt()
            val sx = ((fw - sw) / 2f).toInt()
            val sy = ((fh - sh) / 2f).toInt()
            srcR.set(sx, sy, sx + sw, sy + sh)
            dstR.set(0f, 0f, w, h)
            c.drawBitmap(fr, srcR, dstR, null)
        } else {
            bg.shader = if (sp != null && t >= 0f) shB else shA
            c.drawRect(0f, 0f, w, h, bg)
        }
        if (sp != null && ov != null) {
            if (fr == null) {
                val ph = ((t * 0.3f) % 1f + 1f) % 1f
                dot.color = 0x66FFFFFF
                c.drawCircle(w * (0.15f + 0.7f * ph), h * 0.62f, h * 0.16f, dot)
            }
            ov.drawPreview(c, t, sp)
        } else {
            if (fr != null) c.drawRect(0f, 0f, w, h, scrim)
            c.drawText("Tap a preview button", w / 2f, h / 2f + hint.textSize / 3f, hint)
        }
        c.restore()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }
}

/** Counters shown in the status line so we can see whether gaps were filled. */
class FillStats {
    @Volatile var inputs = 0
    @Volatile var filled = 0
    @Volatile var maxGapMs = 0L
}

/**
 * Screen recordings (and some phone videos) are variable-frame-rate: when the picture is
 * static the file has NO frames for long stretches. An overlay is only drawn when a video frame
 * arrives, so over a static stretch the bars froze and then vanished when the next real frame
 * showed up. This effect repeats the last frame at a steady 30 fps, but ONLY inside the
 * transition windows, so the bars animate smoothly no matter how sparse the source is.
 */
class FrameFillEffect(
    private val clipDurS: Float,
    private val atStart: Boolean,
    private val atEnd: Boolean,
    private val headEndS: Float,
    private val tailLenS: Float,
    private val stats: FillStats
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        FrameFillProgram(context, useHdr, clipDurS, atStart, atEnd, headEndS, tailLenS, stats)
}

class FrameFillProgram(
    context: Context,
    private val useHdr: Boolean,
    private val clipDurS: Float,
    private val atStart: Boolean,
    private val atEnd: Boolean,
    private val headEndS: Float,
    private val tailLenS: Float,
    private val stats: FillStats
) : GlShaderProgram {

    private sealed class Job {
        class Dup(val pts: Long) : Job()
        class Input(val tex: GlTextureInfo, val pts: Long) : Job()
        class End : Job()
    }

    private val stepUs = 33_333L
    private val poolSize = 3
    private val copyProgram: GlProgram

    private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var errorExecutor: Executor = Executor { it.run() }
    private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener { }

    private val pool = ArrayList<GlTextureInfo>()
    private val free = java.util.ArrayDeque<GlTextureInfo>()
    private var held: GlTextureInfo? = null
    private var hasHeld = false
    private var heldPts = 0L
    private var firstPts = -1L
    private var texW = 0
    private var texH = 0
    private val jobs = java.util.ArrayDeque<Job>()
    private var draining = false

    init {
        try {
            copyProgram = GlProgram(
                context,
                "shaders/vertex_shader_transformation_es2.glsl",
                "shaders/fragment_shader_transformation_es2.glsl"
            )
            val identity = GlUtil.create4x4IdentityMatrix()
            copyProgram.setFloatsUniform("uTexTransformationMatrix", identity)
            copyProgram.setFloatsUniform("uTransformationMatrix", identity)
            copyProgram.setFloatsUniform("uRgbMatrix", identity)
            copyProgram.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        } catch (e: Exception) {
            throw VideoFrameProcessingException.from(e)
        }
    }

    override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
        this.inputListener = inputListener
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) {
        this.outputListener = outputListener
    }

    override fun setErrorListener(executor: Executor, errorListener: GlShaderProgram.ErrorListener) {
        this.errorExecutor = executor
        this.errorListener = errorListener
    }

    private fun fail(e: Exception) {
        errorExecutor.execute { errorListener.onError(VideoFrameProcessingException.from(e)) }
    }

    private fun inWindow(ptsUs: Long): Boolean {
        val local = (ptsUs - firstPts) / 1_000_000f
        return (atStart && local <= headEndS) || (atEnd && local >= clipDurS - tailLenS)
    }

    private fun ensureTextures(p: GlObjectsProvider, w: Int, h: Int) {
        if (pool.isNotEmpty() && w == texW && h == texH) return
        releaseTextures()
        texW = w
        texH = h
        for (i in 0 until poolSize) {
            val t = p.createBuffersForTexture(GlUtil.createTexture(w, h, useHdr), w, h)
            pool.add(t)
            free.add(t)
        }
        held = p.createBuffersForTexture(GlUtil.createTexture(w, h, useHdr), w, h)
    }

    private fun releaseTextures() {
        pool.forEach { it.release() }
        held?.release()
        pool.clear()
        free.clear()
        held = null
        hasHeld = false
    }

    private fun copy(srcTexId: Int, dst: GlTextureInfo) {
        GlUtil.focusFramebufferUsingCurrentContext(dst.fboId, dst.width, dst.height)
        GlUtil.clearFocusedBuffers()
        copyProgram.use()
        copyProgram.setSamplerTexIdUniform("uTexSampler", srcTexId, 0)
        copyProgram.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun queueInputFrame(
        glObjectsProvider: GlObjectsProvider,
        inputTexture: GlTextureInfo,
        presentationTimeUs: Long
    ) {
        try {
            ensureTextures(glObjectsProvider, inputTexture.width, inputTexture.height)
            if (firstPts < 0) firstPts = presentationTimeUs
            stats.inputs++
            if (hasHeld) {
                val gapMs = (presentationTimeUs - heldPts) / 1000
                if (inWindow(heldPts) && gapMs > stats.maxGapMs) stats.maxGapMs = gapMs
                var ts = heldPts + stepUs
                while (ts <= presentationTimeUs - stepUs / 2) {
                    if (inWindow(ts)) jobs.add(Job.Dup(ts))
                    ts += stepUs
                }
            }
            jobs.add(Job.Input(inputTexture, presentationTimeUs))
            drain()
        } catch (e: Exception) {
            fail(e)
        }
    }

    /** Emits queued frames in order, whenever an output texture is free. */
    private fun drain() {
        if (draining) return
        draining = true
        try {
            while (true) {
                val job = jobs.peekFirst() ?: return
                when (job) {
                    is Job.Dup -> {
                        val out = free.pollFirst() ?: return
                        jobs.pollFirst()
                        copy(held!!.texId, out)
                        stats.filled++
                        outputListener.onOutputFrameAvailable(out, job.pts)
                    }
                    is Job.Input -> {
                        val out = free.pollFirst() ?: return
                        jobs.pollFirst()
                        copy(job.tex.texId, out)
                        copy(job.tex.texId, held!!)
                        hasHeld = true
                        heldPts = job.pts
                        outputListener.onOutputFrameAvailable(out, job.pts)
                        inputListener.onInputFrameProcessed(job.tex)
                        inputListener.onReadyToAcceptInputFrame()
                    }
                    is Job.End -> {
                        jobs.pollFirst()
                        hasHeld = false
                        firstPts = -1L
                        outputListener.onCurrentOutputStreamEnded()
                    }
                }
            }
        } catch (e: Exception) {
            fail(e)
        } finally {
            draining = false
        }
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        if (pool.none { it === outputTexture }) return
        if (free.none { it === outputTexture }) free.add(outputTexture)
        drain()
    }

    override fun signalEndOfCurrentInputStream() {
        if (hasHeld && atEnd) {
            val endLimit = firstPts + (clipDurS * 1_000_000f).toLong() - stepUs
            var ts = heldPts + stepUs
            while (ts <= endLimit) {
                if (inWindow(ts)) jobs.add(Job.Dup(ts))
                ts += stepUs
            }
        }
        jobs.add(Job.End())
        drain()
    }

    override fun flush() {
        jobs.clear()
        free.clear()
        pool.forEach { free.add(it) }
        hasHeld = false
        firstPts = -1L
        inputListener.onFlush()
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun release() {
        try {
            releaseTextures()
            copyProgram.delete()
        } catch (e: Exception) {
            throw VideoFrameProcessingException.from(e)
        }
    }
}


// =====================================================================================
//  Quiet-part detection + fast-forward overlay
// =====================================================================================

/** One quiet stretch of a clip that gets sped up (seconds, measured in the source clip). */
class Quiet(val startS: Float, val endS: Float)

/** Listens to a clip's audio track and measures how loud every 50 ms is. */
object QuietScanner {
    const val WIN_S = 0.05f

    /** Loudness in dBFS per 50 ms window, or null when the clip has no audio / it can't be decoded. */
    fun levels(
        ctx: Context, uri: Uri, durS: Float,
        cancelled: () -> Boolean, progress: (Float) -> Unit
    ): FloatArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(ctx, uri, null)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) return null
            ex.selectTrack(track)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()

            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var isFloat = false

            var out = FloatArray(2048)
            var n = 0
            var sumSq = 0.0
            var cnt = 0
            fun emit() {
                val ms = sumSq / (cnt.toDouble() * ch)
                if (n == out.size) out = out.copyOf(out.size * 2)
                out[n++] = (10.0 * log10(ms + 1e-10)).toFloat().coerceAtLeast(-100f)
                sumSq = 0.0
                cnt = 0
            }

            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var idle = 0
            while (!outDone) {
                if (cancelled()) return null
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            if (durS > 0f) progress(min(1f, ex.sampleTime / 1_000_000f / durS))
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5_000)
                if (oi >= 0) {
                    idle = 0
                    if (info.size > 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        ob.order(ByteOrder.nativeOrder())
                        val spw = max(1, (sr * WIN_S).toInt())
                        if (isFloat) {
                            val fb = ob.asFloatBuffer()
                            while (fb.remaining() >= ch) {
                                for (k in 0 until ch) { val v = fb.get(); sumSq += (v * v).toDouble() }
                                cnt++
                                if (cnt >= spw) emit()
                            }
                        } else {
                            val sb = ob.asShortBuffer()
                            while (sb.remaining() >= ch) {
                                for (k in 0 until ch) { val v = sb.get() / 32768f; sumSq += (v * v).toDouble() }
                                cnt++
                                if (cnt >= spw) emit()
                            }
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = max(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    // 4 = AudioFormat.ENCODING_PCM_FLOAT
                    isFloat = f.containsKey("pcm-encoding") && f.getInteger("pcm-encoding") == 4
                } else if (oi == MediaCodec.INFO_TRY_AGAIN_LATER && inDone) {
                    if (++idle > 400) break   // decoder stalled: use what we have
                }
            }
            if (cnt > 0) emit()
            return if (n == 0) null else out.copyOf(n)
        } finally {
            try { codec?.stop() } catch (e: Exception) { }
            try { codec?.release() } catch (e: Exception) { }
            try { ex.release() } catch (e: Exception) { }
        }
    }
}

/** Turns a loudness curve into a short list of "nothing is happening here" stretches. */
object QuietPlan {
    private const val PAD_S = 0.35f      // stay at normal speed this long after sound stops / before it starts
    private const val MIN_FAST_S = 1.0f  // never bother speeding up less than this
    private const val BLIP_S = 0.25f     // a noise this short inside a quiet stretch doesn't break it
    private const val MAX_PER_CLIP = 60

    fun find(
        levels: FloatArray, thrDb: Float, minS: Float, durS: Float,
        protHead: Float, protTail: Float
    ): List<Quiet> {
        val n = levels.size
        val win = QuietScanner.WIN_S
        val quiet = BooleanArray(n) { levels[it] < thrDb }

        // bridge tiny blips (a click, a cough) that sit between two quiet stretches
        val blip = (BLIP_S / win).toInt()
        var i = 0
        while (i < n) {
            if (!quiet[i]) {
                var j = i
                while (j < n && !quiet[j]) j++
                if (i > 0 && j < n && j - i <= blip) for (k in i until j) quiet[k] = true
                i = j
            } else i++
        }

        val found = ArrayList<Quiet>()
        i = 0
        while (i < n) {
            if (quiet[i]) {
                var j = i
                while (j < n && quiet[j]) j++
                val s = i * win
                val e = j * win
                i = j
                if (e - s >= minS) {
                    val a = max(s + PAD_S, protHead)
                    val b = min(e - PAD_S, durS - protTail)
                    if (b - a >= MIN_FAST_S) found.add(Quiet(snap(a), snap(b)))
                }
            } else i++
        }
        if (found.size > MAX_PER_CLIP) {
            val keep = found.sortedByDescending { it.endS - it.startS }.take(MAX_PER_CLIP)
            return keep.sortedBy { it.startS }
        }
        return found
    }

    private fun snap(x: Float): Float = (x * 1000f).roundToInt() / 1000f
}

/** Two reusable full-frame bitmaps, shared by all fast-forward overlays of one export. */
class FfBuf(private val w: Int, private val h: Int) {
    private var bmps: Array<Bitmap>? = null
    private var cvs: List<Canvas> = emptyList()
    private var flip = 0

    fun next(): Pair<Bitmap, Canvas> {
        var b = bmps
        if (b == null) {
            b = arrayOf(
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            )
            bmps = b
            cvs = b.map { Canvas(it) }
        }
        flip = 1 - flip
        b[flip].eraseColor(Color.TRANSPARENT)
        return Pair(b[flip], cvs[flip])
    }

    fun free() {
        bmps = null
        cvs = emptyList()
    }
}

/** "»» FAST FORWARD 2X" badge plus a scrolling chevron strip along the bottom. */
class FastForwardOverlay(
    private val buf: FfBuf,
    w: Int,
    h: Int,
    private val segS: Float,
    private val speed: Float
) : BitmapOverlay() {

    private val ww = max(2, w).toFloat()
    private val hh = max(2, h).toFloat()
    private val u = min(ww, hh) / 100f
    private val ink = 0xFF0A0C12.toInt()
    private val gold = 0xFFFFD23F.toInt()
    private var firstPtUs = -1L

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        textSkewX = -0.22f
        color = Color.WHITE
        textSize = u * 4.4f
        letterSpacing = 0.06f
    }
    private val label = "FAST FORWARD  " + (if (speed % 1f == 0f) "${speed.toInt()}X" else "%.1fX".format(speed))
    private val labelW = tp.measureText(label)
    private val path = Path()
    private val rect = RectF()

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        if (firstPtUs < 0) firstPtUs = presentationTimeUs
        val t = (presentationTimeUs - firstPtUs) / 1_000_000f
        val a = min(t / 0.25f, (segS - t) / 0.25f).coerceIn(0f, 1f)
        val (bmp, c) = buf.next()
        if (a > 0f) draw(c, t, a)
        return bmp
    }

    private fun withA(col: Int, a: Float): Int =
        (col and 0x00FFFFFF) or ((a * 255f).toInt().coerceIn(0, 255) shl 24)

    private fun chevron(x: Float, y: Float, hgt: Float, out: Path) {
        val tip = hgt * 0.55f
        val th = hgt * 0.45f
        out.moveTo(x, y)
        out.lineTo(x + th, y)
        out.lineTo(x + th + tip, y + hgt / 2f)
        out.lineTo(x + th, y + hgt)
        out.lineTo(x, y + hgt)
        out.lineTo(x + tip, y + hgt / 2f)
        out.close()
    }

    private fun draw(c: Canvas, t: Float, a: Float) {
        // ---- bottom strip with scrolling chevrons ----
        val sh = u * 5.2f
        p.style = Paint.Style.FILL
        p.color = withA(ink, 0.62f * a)
        c.drawRect(0f, hh - sh, ww, hh, p)
        p.color = withA(gold, a)
        c.drawRect(0f, hh - sh, ww, hh - sh + u * 0.45f, p)
        val ch = sh * 0.52f
        val period = ch * 2.5f
        val shift = (t * u * 16f * (speed / 2f)) % period
        val y = hh - sh + (sh - ch) / 2f + u * 0.2f
        path.reset()
        var x = -period + shift
        while (x < ww) {
            chevron(x, y, ch, path)
            x += period
        }
        p.color = withA(gold, 0.92f * a)
        c.drawPath(path, p)

        // ---- badge, top left ----
        val pad = u * 2.4f
        val ic = u * 4.4f
        val pillH = u * 8.2f
        val pillW = pad + ic * 1.8f + u * 1.8f + labelW + pad
        val left = u * 3f
        val top = u * 3f
        rect.set(left, top, left + pillW, top + pillH)
        p.style = Paint.Style.FILL
        p.color = withA(ink, 0.80f * a)
        c.drawRoundRect(rect, pillH / 2f, pillH / 2f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = u * 0.5f
        p.color = withA(gold, a)
        c.drawRoundRect(rect, pillH / 2f, pillH / 2f, p)
        p.style = Paint.Style.FILL

        val pulse = 0.5f + 0.5f * sin(t * 10f)
        val iy = top + (pillH - ic) / 2f
        path.reset()
        chevron(left + pad, iy, ic, path)
        p.color = withA(gold, (0.35f + 0.65f * pulse) * a)
        c.drawPath(path, p)
        path.reset()
        chevron(left + pad + ic * 0.8f, iy, ic, path)
        p.color = withA(gold, (0.35f + 0.65f * (1f - pulse)) * a)
        c.drawPath(path, p)

        tp.alpha = (a * 255f).toInt().coerceIn(0, 255)
        val base = top + pillH / 2f - (tp.ascent() + tp.descent()) / 2f
        c.drawText(label, left + pad + ic * 1.8f + u * 1.8f, base, tp)
    }
}

class Clip(
    val uri: Uri,
    val name: String,
    val durMs: Long,
    var transAfter: Boolean = true,
    /** Custom text for the transition after this clip (null = automatic "ROUND n | FIGHT!"). */
    var transText: String? = null,
    var thumb: Bitmap? = null,
    var vw: Int = 0,
    var vh: Int = 0
)

/** Tiny glyph for each transition style, drawn in code so it can be tinted. */
class StyleIconView(ctx: Context, private val kind: Int) : View(ctx) {
    var tint: Int = Color.WHITE
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()

    private fun quad(x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float, c: Canvas) {
        path.reset()
        path.moveTo(x0, y0); path.lineTo(x1, y1); path.lineTo(x2, y2); path.lineTo(x3, y3)
        path.close()
        c.drawPath(path, p)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.color = tint
        when (kind) {
            0 -> {
                val r = min(w, h) * 0.12f
                for (ix in 0..1) for (iy in 0..1) c.drawCircle(w * (0.3f + 0.4f * ix), h * (0.3f + 0.4f * iy), r, p)
            }
            1 -> for (i in 0 until 4) {
                val x = w * (0.08f + i * 0.22f)
                quad(x + w * 0.1f, h * 0.12f, x + w * 0.24f, h * 0.12f, x + w * 0.14f, h * 0.88f, x, h * 0.88f, c)
            }
            2 -> {
                quad(w * 0.08f, h * 0.12f, w * 0.52f, h * 0.12f, w * 0.42f, h * 0.88f, w * 0.08f, h * 0.88f, c)
                quad(w * 0.6f, h * 0.12f, w * 0.92f, h * 0.12f, w * 0.92f, h * 0.88f, w * 0.5f, h * 0.88f, c)
            }
            3 -> for (i in 0 until 3) {
                val y = h * (0.14f + i * 0.28f)
                c.drawRect(w * 0.1f, y, w * 0.9f, y + h * 0.17f, p)
            }
            else -> {
                path.reset()
                path.moveTo(w * 0.6f, h * 0.06f); path.lineTo(w * 0.24f, h * 0.56f); path.lineTo(w * 0.46f, h * 0.56f)
                path.lineTo(w * 0.36f, h * 0.94f); path.lineTo(w * 0.76f, h * 0.4f); path.lineTo(w * 0.54f, h * 0.4f)
                path.lineTo(w * 0.68f, h * 0.06f)
                path.close()
                c.drawPath(path, p)
            }
        }
    }
}

/** Two-colour palette preset: diagonal split, ringed when it is the active one. */
class SwatchView(ctx: Context, private val a: Int, private val b: Int) : View(ctx) {
    var picked: Boolean = false
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val tri = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = w * 0.28f
        clip.reset()
        clip.addRoundRect(RectF(0f, 0f, w, h), r, r, Path.Direction.CW)
        c.save()
        c.clipPath(clip)
        p.style = Paint.Style.FILL
        p.color = a
        c.drawRect(0f, 0f, w, h, p)
        tri.reset()
        tri.moveTo(w, 0f); tri.lineTo(w, h); tri.lineTo(0f, h)
        tri.close()
        p.color = b
        c.drawPath(tri, p)
        c.restore()
        p.style = Paint.Style.STROKE
        val sw = if (picked) w * 0.1f else w * 0.04f
        p.strokeWidth = sw
        p.color = if (picked) Color.WHITE else 0x55FFFFFF
        c.drawRoundRect(RectF(sw / 2f, sw / 2f, w - sw / 2f, h - sw / 2f), r, r, p)
    }
}

class MainActivity : ComponentActivity() {

    // ---- look: dark arcade, same yellow / red / cyan as the transitions ----
    private val BG = 0xFF0A0C12.toInt()
    private val CARD = 0xFF141925.toInt()
    private val FIELD = 0xFF1D2433.toInt()
    private val STROKE = 0xFF2B3348.toInt()
    private val INK = 0xFFF3F5FA.toInt()
    private val GRAY = 0xFF8A92A6.toInt()
    private val ACCENT = 0xFFFFD23F.toInt()
    private val ACCENT_INK = 0xFF15120A.toInt()
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val palettes = listOf(
        0xFF0B1F3A.toInt() to 0xFFE63946.toInt(),
        0xFF111111.toInt() to 0xFFFFD23F.toInt(),
        0xFF5B21B6.toInt() to 0xFF22D3EE.toInt(),
        0xFF065F46.toInt() to 0xFFF97316.toInt(),
        0xFFB91C1C.toInt() to 0xFFF5F5F5.toInt()
    )

    private val clips = mutableListOf<Clip>()
    private lateinit var scroll: ScrollView
    private lateinit var listBox: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var mergeBtn: TextView
    private lateinit var cancelBtn: TextView
    private lateinit var resultRow: LinearLayout
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private lateinit var introEdit: EditText
    private lateinit var outroEdit: EditText
    private lateinit var preview: TransitionPreviewView
    private lateinit var topColorRow: LinearLayout
    private lateinit var bottomColorRow: LinearLayout
    private var swatches: List<SwatchView> = emptyList()

    private var inS = 1.0f
    private var holdS = 2.4f
    private var outS = 1.0f
    private var colTop = 0xFF0B1F3A.toInt()
    private var colBottom = 0xFFE63946.toInt()
    private var overlays: List<TransitionOverlay> = emptyList()
    private var styleChoice = 0   // 0 = mix, 1..4 = bars / split / blinds / burst
    private var sfxOn = true
    private var sfxVol = 0.7f
    private var introOn = true
    private var outroOn = true
    private var introText = "LET'S START!"
    private var outroText = "IT'S FINISHED!"

    // skip quiet parts
    private var ffOn = false
    private var ffThr = -45f      // dBFS: below this counts as quiet
    private var ffMin = 2.5f      // seconds of quiet needed before anything is sped up
    private var ffSpeed = 2f
    private var ffInfo: TextView? = null
    private var ffBufCur: FfBuf? = null
    private var scanToken = 0
    private val levelCache = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
    private val noAudio: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    private var fillStats = FillStats()
    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var titleFace: Typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val prefs by lazy { getSharedPreferences("vm", Context.MODE_PRIVATE) }

    private var exportToken = 0
    private var previewToken = 0
    private var curSfx: File? = null
    private var lastSaved: Uri? = null
    private var removed: Pair<Int, Clip>? = null
    private var player: MediaPlayer? = null

    private val hideUndo = Runnable { undoBar.visibility = View.GONE }

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val added = uris.map { Clip(it, displayName(it), durationMs(it)) }
            clips.addAll(added)
            renderList()
            Thread {
                for (c in added) loadMeta(c)
                runOnUiThread { renderList() }
            }.start()
        }

    // ---------- small UI helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun tick(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Chunky arcade button background: body with a hard offset shadow; it drops onto the shadow when pressed. */
    private fun hardBg(fill: Int, stroke: Int, shadow: Int): StateListDrawable {
        fun layers(down: Boolean): LayerDrawable {
            val sh = GradientDrawable().apply { setColor(shadow); cornerRadius = dp(12).toFloat() }
            val body = GradientDrawable().apply {
                setColor(fill); cornerRadius = dp(12).toFloat(); setStroke(dp(2), stroke)
            }
            return LayerDrawable(arrayOf<Drawable>(sh, body)).apply {
                setLayerInset(0, dp(3), dp(3), 0, 0)
                if (down) setLayerInset(1, dp(3), dp(3), 0, 0) else setLayerInset(1, 0, 0, dp(3), dp(3))
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), layers(true))
            addState(intArrayOf(), layers(false))
        }
    }

    private fun btn(label: String, primary: Boolean, small: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = if (small) 13f else 16f
            typeface = titleFace
            letterSpacing = 0.06f
            isAllCaps = true
            setTextColor(if (primary) ACCENT_INK else INK)
            val v = if (small) 8 else 13
            setPadding(dp(if (small) 12 else 14), dp(v), dp(if (small) 15 else 17), dp(v + 3))
            background = if (primary) hardBg(ACCENT, Color.BLACK, 0xFF9A7B12.toInt())
            else hardBg(FIELD, STROKE, 0xFF05060A.toInt())
            isClickable = true
            setOnClickListener { tick(this); onClick() }
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 16, STROKE)
        setPadding(dp(16), dp(14), dp(16), dp(16))
    }

    private fun lp(topDp: Int = 0) =
        LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(topDp) }

    private fun sectionTitle(label: String): LinearLayout = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(
            View(this@MainActivity).apply { setBackgroundColor(ACCENT) },
            LinearLayout.LayoutParams(dp(4), dp(16)).apply { marginEnd = dp(8) }
        )
        addView(TextView(this@MainActivity).apply {
            text = label
            textSize = 16f
            typeface = titleFace
            letterSpacing = 0.08f
            setTextColor(INK)
        })
    }

    private fun slider(label: String, max: Int, start: Int, fmt: (Int) -> String, onChange: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(
            TextView(this).apply { text = label; textSize = 14f; setTextColor(GRAY) },
            LinearLayout.LayoutParams(0, WRAP, 1f)
        )
        val value = TextView(this).apply {
            text = fmt(start); textSize = 14f; typeface = Typeface.MONOSPACE; setTextColor(ACCENT)
        }
        head.addView(value)
        val bar = SeekBar(this).apply {
            this.max = max
            progress = start
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(STROKE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    onChange(p)
                    value.text = fmt(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(head)
        box.addView(bar)
        return box
    }

    private fun toggleRow(label: String, on: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        row.addView(
            TextView(this).apply { text = label; textSize = 15f; setTextColor(INK) },
            LinearLayout.LayoutParams(0, WRAP, 1f)
        )
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val sw = Switch(this).apply {
            isChecked = on
            thumbTintList = ColorStateList(states, intArrayOf(ACCENT, GRAY))
            trackTintList = ColorStateList(states, intArrayOf(0x66FFD23F, STROKE))
            setOnCheckedChangeListener { v, b -> tick(v); onChange(b) }
        }
        row.addView(sw)
        return row
    }

    private fun hexOf(c: Int) = "#%06X".format(c and 0xFFFFFF)

    private fun colorRow(label: String, initial: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        row.addView(
            TextView(this).apply { text = label; textSize = 14f; setTextColor(GRAY) },
            LinearLayout.LayoutParams(0, WRAP, 1f)
        )
        var cur = initial
        val hexLabel = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(INK)
        }
        row.addView(hexLabel)
        val chip = View(this)
        fun paintChip() {
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cur)
                setStroke(dp(2), 0xFF4A5470.toInt())
            }
            hexLabel.text = hexOf(cur) + "   "
        }
        paintChip()
        val open = View.OnClickListener {
            pickColor(cur) { c -> cur = c; paintChip(); onPick(c) }
        }
        chip.setOnClickListener(open)
        hexLabel.setOnClickListener(open)
        row.addView(chip, LinearLayout.LayoutParams(dp(38), dp(38)))
        // lets a palette preset repaint this row from outside
        row.tag = { c: Int -> cur = c; paintChip() }
        return row
    }

    @Suppress("UNCHECKED_CAST")
    private fun setRowColor(row: LinearLayout, c: Int) {
        (row.tag as? (Int) -> Unit)?.invoke(c)
    }

    private fun pickColor(initial: Int, onPicked: (Int) -> Unit) {
        val hsv = FloatArray(3)
        Color.colorToHSV(initial, hsv)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(4))
        }
        val preview = View(this)
        val sv = SatValView(this).apply { hue = hsv[0]; sat = hsv[1]; value = hsv[2] }
        val hexInput = EditText(this).apply {
            setText(hexOf(initial))
            typeface = Typeface.MONOSPACE
            textSize = 18f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(7))
            setSelectAllOnFocus(true)
        }
        var syncing = false
        fun current() = Color.HSVToColor(floatArrayOf(sv.hue, sv.sat, sv.value))
        fun refresh(updateHex: Boolean = true) {
            preview.background = rounded(current(), 10, 0xFFBDBDBD.toInt())
            if (updateHex) {
                syncing = true
                hexInput.setText(hexOf(current()))
                syncing = false
            }
        }
        sv.onChange = { refresh() }

        val hueBar = SeekBar(this).apply {
            max = 360
            progress = hsv[0].toInt()
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    0xFFFF0000.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt(),
                    0xFF00FFFF.toInt(), 0xFF0000FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFF0000.toInt()
                )
            ).apply { cornerRadius = dp(8).toFloat() }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    sv.hue = p.toFloat()
                    sv.invalidate()
                    refresh()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: Editable?) {
                if (syncing) return
                val txt = e?.toString()?.trim()?.removePrefix("#") ?: return
                if (txt.length != 6) return
                val parsed = try { Color.parseColor("#$txt") } catch (ex: Exception) { return }
                val h = FloatArray(3)
                Color.colorToHSV(parsed, h)
                sv.hue = h[0]; sv.sat = h[1]; sv.value = h[2]
                sv.invalidate()
                hueBar.progress = h[0].toInt()
                refresh(updateHex = false)
            }
        })

        refresh(updateHex = false)
        box.addView(sv, LinearLayout.LayoutParams(MATCH, dp(220)))
        box.addView(hueBar, lp(14).apply { height = dp(36) })
        box.addView(preview, lp(14).apply { height = dp(36) })
        box.addView(TextView(this).apply {
            text = "Hex code"; textSize = 13f; setTextColor(GRAY)
        }, lp(14))
        box.addView(hexInput, lp(0))

        val dlg = AlertDialog.Builder(this)
            .setTitle("Pick a colour")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Select") { _, _ -> onPicked(current()) }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.show()
    }

    /** Transition style picker: each option has its own little glyph. */
    private fun styleChips(selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val labels = listOf("Mix", "Clash", "Versus", "Strike", "Thunder")
        val row = LinearLayout(this)
        val cells = ArrayList<LinearLayout>()
        val icons = ArrayList<StyleIconView>()
        val names = ArrayList<TextView>()
        fun paintAll(sel: Int) {
            for (i in cells.indices) {
                val on = i == sel
                cells[i].background = if (on) rounded(ACCENT, 12, Color.BLACK) else rounded(FIELD, 12, STROKE)
                names[i].setTextColor(if (on) ACCENT_INK else GRAY)
                icons[i].tint = if (on) ACCENT_INK else GRAY
            }
        }
        labels.forEachIndexed { i, l ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(10), dp(2), dp(8))
                setOnClickListener { tick(this); onSelect(i); paintAll(i) }
            }
            val ic = StyleIconView(this, i)
            val nm = TextView(this).apply {
                text = l.uppercase(); textSize = 11f; typeface = titleFace; letterSpacing = 0.05f
                gravity = Gravity.CENTER
            }
            cell.addView(ic, LinearLayout.LayoutParams(dp(26), dp(22)))
            cell.addView(nm, lp(4))
            cells.add(cell); icons.add(ic); names.add(nm)
            row.addView(
                cell,
                LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(6) }
            )
        }
        paintAll(selected)
        return row
    }

    private fun paletteRow(): LinearLayout {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val list = ArrayList<SwatchView>()
        fun refreshSel() { palettes.forEachIndexed { i, p -> list[i].picked = colTop == p.first && colBottom == p.second } }
        palettes.forEach { p ->
            val sv = SwatchView(this, p.first, p.second)
            sv.setOnClickListener {
                tick(it)
                colTop = p.first; colBottom = p.second
                setRowColor(topColorRow, colTop); setRowColor(bottomColorRow, colBottom)
                refreshSel()
            }
            list.add(sv)
            row.addView(sv, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(8) })
        }
        swatches = list
        refreshSel()
        val swap = TextView(this).apply {
            text = "⇄"; textSize = 20f; setTextColor(INK); gravity = Gravity.CENTER
            background = rounded(FIELD, 10, STROKE)
            setOnClickListener {
                tick(this)
                val t = colTop; colTop = colBottom; colBottom = t
                setRowColor(topColorRow, colTop); setRowColor(bottomColorRow, colBottom)
                refreshSel()
            }
        }
        row.addView(swap, LinearLayout.LayoutParams(dp(40), dp(40)))
        return row
    }

    private fun textField(initial: String, hintText: String): EditText = EditText(this).apply {
        setText(initial)
        hint = hintText
        textSize = 15f
        setTextColor(INK)
        setHintTextColor(GRAY)
        background = rounded(FIELD, 10, STROKE)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(InputFilter.LengthFilter(30))
    }

    private fun labelFor(st: TStyle, round: Int): String = "ROUND $round|FIGHT!"

    /** "round 1 | fight!" -> "ROUND 1|FIGHT!": words are separated by |, trimmed and upper-cased. */
    private fun normalizeLabel(raw: String): String =
        raw.split('|').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.joinToString("|")

    /** Automatic round number: counts only the transitions that are switched on. */
    private fun autoRound(i: Int): Int = (0..i).count { clips[it].transAfter } + 1

    // ---------- settings ----------
    private fun loadSettings() {
        styleChoice = prefs.getInt("style", 0)
        inS = prefs.getFloat("inS", inS)
        holdS = prefs.getFloat("holdS", holdS)
        outS = prefs.getFloat("outS", outS)
        colTop = prefs.getInt("colTop", colTop)
        colBottom = prefs.getInt("colBottom", colBottom)
        sfxOn = prefs.getBoolean("sfxOn", sfxOn)
        sfxVol = prefs.getFloat("sfxVol", sfxVol)
        introOn = prefs.getBoolean("introOn", introOn)
        outroOn = prefs.getBoolean("outroOn", outroOn)
        introText = prefs.getString("introText", introText) ?: introText
        outroText = prefs.getString("outroText", outroText) ?: outroText
        ffOn = prefs.getBoolean("ffOn", ffOn)
        ffThr = prefs.getFloat("ffThr", ffThr)
        ffMin = prefs.getFloat("ffMin", ffMin)
        ffSpeed = prefs.getFloat("ffSpeed", ffSpeed)
    }

    private fun saveSettings() {
        val it1 = if (::introEdit.isInitialized) introEdit.text.toString() else introText
        val ot1 = if (::outroEdit.isInitialized) outroEdit.text.toString() else outroText
        prefs.edit()
            .putInt("style", styleChoice)
            .putFloat("inS", inS).putFloat("holdS", holdS).putFloat("outS", outS)
            .putInt("colTop", colTop).putInt("colBottom", colBottom)
            .putBoolean("sfxOn", sfxOn).putFloat("sfxVol", sfxVol)
            .putBoolean("introOn", introOn).putBoolean("outroOn", outroOn)
            .putString("introText", it1).putString("outroText", ot1)
            .putBoolean("ffOn", ffOn).putFloat("ffThr", ffThr).putFloat("ffMin", ffMin).putFloat("ffSpeed", ffSpeed)
            .apply()
    }

    // ---------- screen ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            titleFace = Typeface.createFromAsset(assets, "fonts/anton.ttf")
        } catch (e: Exception) {
            // keep the system fallback
        }
        loadSettings()
        window.statusBarColor = BG
        window.navigationBarColor = CARD

        val frame = FrameLayout(this).apply { setBackgroundColor(BG) }
        scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(210))
        }
        scroll.addView(root)
        frame.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))

        // ----- header -----
        root.addView(TextView(this).apply {
            val sb = SpannableString("VIDEO MERGER")
            sb.setSpan(ForegroundColorSpan(ACCENT), 6, 12, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text = sb
            textSize = 38f
            typeface = titleFace
            letterSpacing = 0.03f
            setTextColor(INK)
        })
        root.addView(TextView(this).apply {
            text = "Battle-style transitions for your clips"
            textSize = 13f
            setTextColor(GRAY)
        })

        // ----- clips -----
        val clipsHead = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        clipsHead.addView(sectionTitle("CLIPS"), LinearLayout.LayoutParams(0, WRAP, 1f))
        clipsHead.addView(btn("+ Add", true, small = true) { picker.launch(arrayOf("video/*")) })
        root.addView(clipsHead, lp(22))

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listBox, lp(10))

        // ----- transitions -----
        val style = card()
        style.addView(sectionTitle("TRANSITIONS"))
        style.addView(styleChips(styleChoice) { styleChoice = it }, lp(12))
        style.addView(slider("Bars in", 28, ((inS - 0.2f) / 0.1f).roundToInt(), { "%.1fs".format(0.2f + it * 0.1f) }) { inS = 0.2f + it * 0.1f }, lp(14))
        style.addView(slider("Hold (full cover)", 40, (holdS * 10f).roundToInt(), { "%.1fs".format(it * 0.1f) }) { holdS = it * 0.1f }, lp(6))
        style.addView(slider("Bars out", 28, ((outS - 0.2f) / 0.1f).roundToInt(), { "%.1fs".format(0.2f + it * 0.1f) }) { outS = 0.2f + it * 0.1f }, lp(6))
        style.addView(TextView(this).apply { text = "COLOURS"; textSize = 12f; typeface = titleFace; letterSpacing = 0.1f; setTextColor(GRAY) }, lp(16))
        topColorRow = colorRow("Top bars", colTop) { colTop = it; swatches.forEachIndexed { i, s -> s.picked = colTop == palettes[i].first && colBottom == palettes[i].second } }
        bottomColorRow = colorRow("Bottom bars", colBottom) { colBottom = it; swatches.forEachIndexed { i, s -> s.picked = colTop == palettes[i].first && colBottom == palettes[i].second } }
        style.addView(paletteRow(), lp(8))
        style.addView(topColorRow, lp(4))
        style.addView(bottomColorRow, lp(0))
        preview = TransitionPreviewView(this)
        style.addView(preview, lp(16))
        val prevRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val half = { m: Int ->
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(m) }
        }
        prevRow.addView(btn("▶ Transition", false, small = true) { previewTransition() }, half(0))
        prevRow.addView(btn("▶ Intro", false, small = true) { previewIntro() }, half(10))
        style.addView(prevRow, lp(12))
        root.addView(style, lp(18))

        // ----- intro / outro / sound -----
        val extras = card()
        extras.addView(sectionTitle("INTRO, OUTRO & SOUND"))
        extras.addView(toggleRow("Intro at the start", introOn) { introOn = it }, lp(8))
        introEdit = textField(introText, "Intro text")
        extras.addView(introEdit, lp(0))
        extras.addView(toggleRow("Outro at the end", outroOn) { outroOn = it }, lp(8))
        outroEdit = textField(outroText, "Outro text")
        extras.addView(outroEdit, lp(0))
        extras.addView(toggleRow("Sound effects", sfxOn) { sfxOn = it }, lp(8))
        extras.addView(slider("SFX volume", 100, (sfxVol * 100f).roundToInt(), { "$it%" }) { sfxVol = it / 100f }, lp(2))
        root.addView(extras, lp(14))

        // ----- skip quiet parts -----
        val quietCard = card()
        quietCard.addView(sectionTitle("SKIP QUIET PARTS"))
        quietCard.addView(toggleRow("Fast-forward silent stretches", ffOn) { ffOn = it }, lp(8))
        quietCard.addView(slider("Counts as quiet below", 50, (ffThr + 70f).roundToInt().coerceIn(0, 50), { "${it - 70} dB" }) { ffThr = (it - 70).toFloat() }, lp(4))
        quietCard.addView(slider("Quiet for at least", 17, ((ffMin - 1.5f) / 0.5f).roundToInt().coerceIn(0, 17), { "%.1fs".format(1.5f + it * 0.5f) }) { ffMin = 1.5f + it * 0.5f }, lp(6))
        quietCard.addView(slider("Speed", 4, ((ffSpeed - 2f) / 0.5f).roundToInt().coerceIn(0, 4), { "%.1fx".format(2f + it * 0.5f) }) { ffSpeed = 2f + it * 0.5f }, lp(6))
        quietCard.addView(TextView(this).apply {
            text = "Lower dB = only near-silence counts. Raise it if room noise stops quiet parts being found."
            textSize = 12f
            setTextColor(GRAY)
        }, lp(8))
        quietCard.addView(btn("Check my clips", false, small = true) { scanReport() }, lp(12))
        ffInfo = TextView(this).apply { textSize = 13f; setTextColor(INK); visibility = View.GONE }
        quietCard.addView(ffInfo, lp(8))
        root.addView(quietCard, lp(14))

        // ----- sticky bottom bar -----
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(CARD); setStroke(dp(1), STROKE) }
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        undoBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = rounded(FIELD, 10)
            setPadding(dp(12), dp(4), dp(4), dp(4))
        }
        undoText = TextView(this).apply { textSize = 13f; setTextColor(INK); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        undoBar.addView(undoText, LinearLayout.LayoutParams(0, WRAP, 1f))
        undoBar.addView(TextView(this).apply {
            text = "UNDO"; textSize = 14f; typeface = titleFace; letterSpacing = 0.08f
            setTextColor(ACCENT); setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { undoRemove() }
        })
        bottomBar.addView(undoBar, lp(0).apply { bottomMargin = dp(8) })

        summary = TextView(this).apply { textSize = 12f; setTextColor(GRAY) }
        bottomBar.addView(summary)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(STROKE)
        }
        bottomBar.addView(progressBar, lp(8).apply { height = dp(6) })
        status = TextView(this).apply { textSize = 13f; setTextColor(INK); visibility = View.GONE }
        bottomBar.addView(status, lp(6))

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        mergeBtn = btn("Merge videos", true) { merge() }
        cancelBtn = btn("Cancel", false) { cancelExport() }.apply { visibility = View.GONE }
        btnRow.addView(mergeBtn, LinearLayout.LayoutParams(0, WRAP, 1f))
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP, 1f))
        bottomBar.addView(btnRow, lp(10))

        resultRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        resultRow.addView(btn("▶ Play", false, small = true) { playLast() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        resultRow.addView(btn("Share", false, small = true) { shareLast() }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(10) })
        bottomBar.addView(resultRow, lp(8))

        frame.addView(bottomBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        setContentView(frame)
        renderList()
    }

    // ---------- preview (with sound) ----------
    private fun previewTransition() {
        val styles = TStyle.values()
        // play the real transitions (their styles and your texts) in order, exactly like the merge will
        val spots = mutableListOf<Spot>()
        var counter = 0
        for (i in 0 until clips.size - 1) {
            if (!clips[i].transAfter) continue
            val st = if (styleChoice == 0) styles[counter % styles.size] else styles[styleChoice - 1]
            counter++
            val custom = normalizeLabel(clips[i].transText ?: "")
            spots.add(Spot(st, custom.ifEmpty { labelFor(st, autoRound(i)) }, SpotKind.CUT, holdS / 2, holdS / 2))
        }
        if (spots.isEmpty()) {
            // no clips added yet: show a sample of the chosen style(s)
            val picks = if (styleChoice == 0) styles.toList() else listOf(styles[styleChoice - 1])
            picks.forEachIndexed { i, st -> spots.add(Spot(st, labelFor(st, i + 2), SpotKind.CUT, holdS / 2, holdS / 2)) }
        }
        playPreview(spots)
    }

    private fun previewIntro() {
        val st = if (styleChoice == 0) TStyle.BURST else TStyle.values()[styleChoice - 1]
        val text = normalizeLabel(introEdit.text.toString()).ifEmpty { "LET'S START!" }
        playPreview(listOf(Spot(st, text, SpotKind.INTRO, 0f, max(holdS, 1.4f))))
    }

    private fun playPreview(spots: List<Spot>) {
        stopPlayer()
        preview.stop()
        preview.frameA = clips.firstOrNull()?.thumb
        preview.frameB = clips.getOrNull(1)?.thumb
        val tok = ++previewToken
        if (!sfxOn) {
            preview.play(spots, inS, outS, colTop, colBottom)
            return
        }
        // sound on the same timeline the animation will run on
        val events = ArrayList<SoundEvent>()
        var acc = 0f
        for (sp in spots) {
            val t0 = if (sp.kind == SpotKind.INTRO) 0f else -(sp.coverBefore + inS) - 0.05f
            val t1 = sp.coverAfter + outS + 0.3f
            events.addAll(Fx.soundFor(sp, acc - t0, inS, outS))
            acc += (t1 - t0)
        }
        val total = acc
        val vol = sfxVol
        val wav = File(cacheDir, "preview.wav").also { it.delete() }
        Thread {
            val ok = try { SfxWriter.write(wav, events, total + 0.5f, vol) } catch (e: Throwable) { false }
            runOnUiThread {
                if (tok != previewToken) return@runOnUiThread
                if (ok) startPlayer(wav)
                preview.play(spots, inS, outS, colTop, colBottom)
            }
        }.start()
    }

    private fun startPlayer(f: File) {
        try {
            val mp = MediaPlayer()
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener { m -> m.release(); if (player === m) player = null }
            mp.start()
            player = mp
        } catch (e: Exception) {
            // no sound in the preview is not worth an error
        }
    }

    private fun stopPlayer() {
        val p = player ?: return
        player = null
        try { p.stop() } catch (e: Exception) { }
        try { p.release() } catch (e: Exception) { }
    }

    override fun onPause() {
        previewToken++
        preview.stop()
        stopPlayer()
        saveSettings()
        super.onPause()
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun iconBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 17f
        setTextColor(GRAY)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(12), dp(10))
        setOnClickListener { onClick() }
    }

    // ---------- clip list ----------
    private fun emptyState(): TextView = TextView(this).apply {
        text = "+\nTap to add your clips"
        textSize = 15f
        setTextColor(GRAY)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(30), dp(16), dp(30))
        background = GradientDrawable().apply {
            setColor(0x00000000)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(2), STROKE, dp(8).toFloat(), dp(6).toFloat())
        }
        setOnClickListener { picker.launch(arrayOf("video/*")) }
    }

    private fun thumbView(c: Clip, i: Int): FrameLayout {
        val f = FrameLayout(this).apply {
            background = rounded(FIELD, 8)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
                }
            }
        }
        val bmp = c.thumb
        if (bmp != null) {
            f.addView(
                ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.CENTER_CROP },
                FrameLayout.LayoutParams(MATCH, MATCH)
            )
        } else {
            f.addView(
                TextView(this).apply { text = "▶"; setTextColor(GRAY); gravity = Gravity.CENTER; textSize = 16f },
                FrameLayout.LayoutParams(MATCH, MATCH)
            )
        }
        f.addView(
            TextView(this).apply {
                text = "%02d".format(i + 1); textSize = 11f; typeface = titleFace
                setTextColor(ACCENT_INK); background = rounded(ACCENT, 6)
                setPadding(dp(5), dp(1), dp(5), dp(1))
            },
            FrameLayout.LayoutParams(WRAP, WRAP, Gravity.START or Gravity.TOP).apply { setMargins(dp(4), dp(4), 0, 0) }
        )
        return f
    }

    private fun junction(i: Int, c: Clip): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        fun stem() = View(this).apply { setBackgroundColor(STROKE) }
        box.addView(stem(), LinearLayout.LayoutParams(dp(2), dp(8)))
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (c.transAfter) {
            val shown = normalizeLabel(c.transText ?: "")
                .ifEmpty { labelFor(TStyle.BARS, autoRound(i)) }
                .replace("|", "  ›  ")
            row.addView(TextView(this).apply {
                text = "⚡  $shown  ✎"
                textSize = 13f; typeface = titleFace; letterSpacing = 0.05f
                setTextColor(ACCENT)
                background = rounded(0x22FFD23F, 16, 0x66FFD23F)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener { editTransition(i) }
            })
            row.addView(TextView(this).apply {
                text = "OFF"; textSize = 11f; typeface = titleFace; letterSpacing = 0.08f
                setTextColor(GRAY); background = rounded(FIELD, 14, STROKE)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { tick(this); c.transAfter = false; renderList() }
            }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
        } else {
            row.addView(TextView(this).apply {
                text = "+  ADD TRANSITION"
                textSize = 12f; typeface = titleFace; letterSpacing = 0.08f
                setTextColor(GRAY)
                background = GradientDrawable().apply {
                    setColor(0x00000000); cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), STROKE, dp(5).toFloat(), dp(4).toFloat())
                }
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener { tick(this); c.transAfter = true; renderList() }
            })
        }
        box.addView(row)
        box.addView(stem(), LinearLayout.LayoutParams(dp(2), dp(8)))
        return box
    }

    private fun editTransition(i: Int) {
        val c = clips.getOrNull(i) ?: return
        val et = textField(c.transText ?: "ROUND ${autoRound(i)} | FIGHT!", "e.g. ROUND 2 | FIGHT!")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(TextView(this).apply {
            text = "Use | to split into words that hit one after another."
            textSize = 13f; setTextColor(GRAY)
        })
        box.addView(et, lp(10))
        AlertDialog.Builder(this)
            .setTitle("Transition text")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val t = et.text.toString()
                c.transText = if (t.isBlank()) null else t
                renderList()
            }
            .setNeutralButton("Auto") { _, _ -> c.transText = null; renderList() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateSummary() {
        if (!::summary.isInitialized) return
        val n = clips.size
        summary.text = when {
            n == 0 -> "Add at least 2 clips to merge"
            n == 1 -> "1 clip  ·  add one more to merge"
            else -> {
                val f = clips.first()
                "$n clips  ·  ${fmt(clips.sumOf { it.durMs })} total" +
                    (if (f.vw > 0) "  ·  ${f.vw}×${f.vh}" else "")
            }
        }
    }

    private fun renderList() {
        listBox.removeAllViews()
        updateSummary()
        if (clips.isEmpty()) {
            listBox.addView(emptyState(), lp())
            return
        }
        clips.forEachIndexed { i, c ->
            val block = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(CARD, 14, STROKE)
                setPadding(dp(2), dp(8), dp(4), dp(8))
            }
            val handle = TextView(this).apply {
                text = "≡"; textSize = 26f; setTextColor(GRAY); gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(10), dp(6))
            }
            row.addView(handle)
            row.addView(thumbView(c, i), LinearLayout.LayoutParams(dp(80), dp(46)))
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(4), 0)
            }
            info.addView(TextView(this).apply {
                text = c.name; textSize = 14f; setTextColor(INK)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            info.addView(TextView(this).apply {
                text = fmt(c.durMs) + (if (c.vw > 0) "  ·  ${c.vw}×${c.vh}" else "")
                textSize = 12f; setTextColor(GRAY)
            })
            row.addView(info, LinearLayout.LayoutParams(0, WRAP, 1f))
            row.addView(iconBtn("✕") { remove(i) })
            block.addView(row, lp())
            attachDrag(handle, block, row, i)
            if (i < clips.size - 1) block.addView(junction(i, c), lp())
            else block.addView(View(this), LinearLayout.LayoutParams(1, dp(6)))
            listBox.addView(block, lp())
        }
    }

    // ---------- drag to reorder ----------
    private var dragRaw = 0f
    private var dragStep: ((Float) -> Unit)? = null
    private val autoScroll = object : Runnable {
        override fun run() {
            val cb = dragStep ?: return
            val sl = IntArray(2)
            val bl = IntArray(2)
            scroll.getLocationOnScreen(sl)
            bottomBar.getLocationOnScreen(bl)
            val topEdge = sl[1] + dp(80)
            val bottomEdge = bl[1] - dp(60)
            var dy = 0
            if (dragRaw < topEdge) dy = -dp(9) else if (dragRaw > bottomEdge) dy = dp(9)
            if (dy != 0) {
                val before = scroll.scrollY
                scroll.scrollBy(0, dy)
                val moved = scroll.scrollY - before
                if (moved != 0) cb(moved.toFloat())
            }
            handler.postDelayed(this, 16)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(handle: View, block: View, row: View, startIndex: Int) {
        var cur = startIndex
        var top = 0f
        var lastRaw = 0f

        fun trySwap() {
            val h = block.height.toFloat()
            val center = top + block.translationY + h / 2f
            if (cur > 0) {
                val prev = listBox.getChildAt(cur - 1)
                val prevTop = top - prev.height
                if (center < prevTop + prev.height / 2f) {
                    block.translationY += top - prevTop
                    top = prevTop
                    prev.translationY = -h
                    prev.animate().translationY(0f).setDuration(120).start()
                    clips.add(cur - 1, clips.removeAt(cur))
                    listBox.removeView(block)
                    listBox.addView(block, cur - 1)
                    cur--
                    return
                }
            }
            if (cur < clips.size - 1) {
                val next = listBox.getChildAt(cur + 1)
                val nextTop = top + h
                if (center > nextTop + next.height / 2f) {
                    block.translationY -= next.height.toFloat()
                    top += next.height
                    next.translationY = h
                    next.animate().translationY(0f).setDuration(120).start()
                    clips.add(cur + 1, clips.removeAt(cur))
                    listBox.removeView(block)
                    listBox.addView(block, cur + 1)
                    cur++
                }
            }
        }

        handle.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    cur = listBox.indexOfChild(block)
                    top = block.top.toFloat()
                    lastRaw = e.rawY
                    dragRaw = e.rawY
                    row.elevation = dp(10).toFloat()
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    dragStep = { moved -> block.translationY += moved; trySwap() }
                    handler.post(autoScroll)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - lastRaw
                    lastRaw = e.rawY
                    dragRaw = e.rawY
                    block.translationY += dy
                    trySwap()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(autoScroll)
                    dragStep = null
                    block.animate().translationY(0f).setDuration(140).withEndAction { renderList() }.start()
                    true
                }
                else -> false
            }
        }
    }

    private fun remove(i: Int) {
        if (i !in clips.indices) return
        val c = clips.removeAt(i)
        removed = Pair(i, c)
        renderList()
        undoText.text = "Removed “${c.name}”"
        undoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideUndo)
        handler.postDelayed(hideUndo, 5000)
    }

    private fun undoRemove() {
        val r = removed ?: return
        removed = null
        clips.add(min(r.first, clips.size), r.second)
        handler.removeCallbacks(hideUndo)
        undoBar.visibility = View.GONE
        renderList()
    }

    // ---------- media helpers ----------
    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else null
        } ?: "clip"

    private fun durationMs(uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            r.release()
        }
    }

    /** Background: picture size and a small thumbnail for the list and the preview. */
    private fun loadMeta(c: Clip) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, c.uri)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            c.vw = w
            c.vh = h
            val atUs = min(c.durMs * 100L, 1_000_000L)
            val dh = 270
            val dw = if (w > 0 && h > 0) (dh.toFloat() * w / h).toInt().coerceIn(96, 960) else 480
            val scaled: Bitmap? = try {
                r.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dw, dh)
            } catch (e: Exception) {
                null
            }
            c.thumb = scaled ?: r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (e: Exception) {
            // a clip without a thumbnail still merges fine
        } finally {
            r.release()
        }
    }

    /** Output size = first clip's size (rotation-aware), forced to even numbers. */
    private fun targetSize(uri: Uri): Pair<Int, Int> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, uri)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 1280
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 720
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            Pair(w and 1.inv(), h and 1.inv())
        } catch (e: Exception) {
            Pair(1280, 720)
        } finally {
            r.release()
        }
    }

    // ---------- merge ----------
    private fun setStatus(s: String) {
        status.text = s
        status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun setBusy(b: Boolean) {
        mergeBtn.visibility = if (b) View.GONE else View.VISIBLE
        cancelBtn.visibility = if (b) View.VISIBLE else View.GONE
        progressBar.visibility = if (b) View.VISIBLE else View.GONE
        if (b) {
            resultRow.visibility = View.GONE
            undoBar.visibility = View.GONE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun cancelExport() {
        exportToken++
        handler.removeCallbacksAndMessages(null)
        transformer?.cancel()
        curSfx?.delete()
        curSfx = null
        ffBufCur?.free()
        setBusy(false)
        setStatus("Cancelled")
    }

    // ---------- quiet-part helpers ----------
    private fun levelsFor(c: Clip, cancelled: () -> Boolean, progress: (Float) -> Unit): FloatArray? {
        val key = c.uri.toString()
        levelCache[key]?.let { return it }
        if (key in noAudio) return null
        val lv = try {
            QuietScanner.levels(this, c.uri, c.durMs / 1000f, cancelled, progress)
        } catch (e: Throwable) {
            null
        }
        if (lv != null) levelCache[key] = lv else if (!cancelled()) noAudio.add(key)
        return lv
    }

    private fun quietFor(
        c: Clip, thr: Float, minS: Float, protHead: Float, protTail: Float,
        cancelled: () -> Boolean, progress: (Float) -> Unit
    ): List<Quiet> {
        val durS = c.durMs / 1000f
        if (durS < 4f) return emptyList()
        val lv = levelsFor(c, cancelled, progress) ?: return emptyList()
        return QuietPlan.find(lv, thr, minS, durS, protHead, protTail)
    }

    /** "Check my clips": listens to every clip and says how much would be sped up. */
    private fun scanReport() {
        val info = ffInfo ?: return
        if (clips.isEmpty()) {
            Toast.makeText(this, "Add some videos first", Toast.LENGTH_SHORT).show()
            return
        }
        val tok = ++scanToken
        val snap = clips.toList()
        val thr = ffThr
        val minS = ffMin
        val spd = ffSpeed
        val prot = holdS / 2f + max(inS, outS) + 0.7f
        info.visibility = View.VISIBLE
        info.text = "Listening…"
        Thread {
            var skipped = 0f
            var spots = 0
            var noSound = 0
            var lastPct = -1
            snap.forEachIndexed { i, c ->
                val key = c.uri.toString()
                val q = quietFor(c, thr, minS, prot, prot, { tok != scanToken }) { f ->
                    val pct = (f * 100).toInt() / 5 * 5
                    if (pct != lastPct) {
                        lastPct = pct
                        runOnUiThread { if (tok == scanToken) info.text = "Listening… clip ${i + 1}/${snap.size}  $pct%" }
                    }
                }
                lastPct = -1
                if (key in noAudio) noSound++
                spots += q.size
                skipped += q.sumOf { (it.endS - it.startS).toDouble() }.toFloat()
            }
            runOnUiThread {
                if (tok != scanToken) return@runOnUiThread
                info.text = if (spots == 0) {
                    "No quiet stretches found at these settings." +
                        (if (noSound > 0) "  ($noSound clip(s) have no sound.)" else "")
                } else {
                    "Found $spots quiet part${if (spots == 1) "" else "s"}  ·  %.0fs sped up %s, saves about %.0fs".format(
                        skipped, "%.1fx".format(spd), skipped - skipped / spd
                    ) + (if (noSound > 0) "  ($noSound clip(s) have no sound.)" else "")
                }
            }
        }.start()
    }

    // ---------- merge ----------
    private fun merge() {
        overlays = emptyList()
        ffBufCur?.free()
        ffBufCur = null
        if (clips.size < 2) {
            Toast.makeText(this, "Add at least 2 videos", Toast.LENGTH_SHORT).show()
            return
        }
        saveSettings()
        scanToken++   // stop any "check my clips" scan that is still listening
        val n = clips.size
        val (w, h) = targetSize(clips[0].uri)
        val styles = TStyle.values()

        // one Spot per junction (shared by the clip before and the clip after it)
        var counter = 0
        val junction = arrayOfNulls<Spot>(n - 1)
        for (i in 0 until n - 1) {
            if (!clips[i].transAfter) continue
            val st = if (styleChoice == 0) styles[counter % styles.size] else styles[styleChoice - 1]
            counter++
            val custom = normalizeLabel(clips[i].transText ?: "")
            junction[i] = Spot(st, custom.ifEmpty { labelFor(st, autoRound(i)) }, SpotKind.CUT, holdS / 2, holdS / 2)
        }
        val introT = normalizeLabel(introEdit.text.toString()).ifEmpty { "LET'S START!" }
        val outroT = normalizeLabel(outroEdit.text.toString()).ifEmpty { "IT'S FINISHED!" }
        val introStyle = if (styleChoice == 0) TStyle.BURST else styles[styleChoice - 1]
        val outroStyle = if (styleChoice == 0) TStyle.BARS else styles[styleChoice - 1]
        val introSpot = if (introOn) Spot(introStyle, introT, SpotKind.INTRO, 0f, max(holdS, 1.4f)) else null
        val outroSpot = if (outroOn) Spot(outroStyle, outroT, SpotKind.OUTRO, max(holdS * 1.2f, 1.8f), 0f) else null
        val heads = Array(n) { if (it == 0) introSpot else junction[it - 1] }
        val tails = Array(n) { if (it == n - 1) outroSpot else junction[it] }

        setBusy(true)
        progressBar.progress = 0
        val tok = ++exportToken

        if (!ffOn) {
            buildAndExport(tok, w, h, heads, tails, junction, introSpot, outroSpot, null)
            return
        }

        // listen to the clips first (on a worker thread), then build
        val snap = clips.toList()
        val thr = ffThr
        val minS = ffMin
        setStatus("Listening for quiet parts…")
        Thread {
            var lastPct = -1
            val plans = snap.mapIndexed { i, c ->
                // keep the transition windows untouched
                val pHead = heads[i]?.let { it.coverAfter + outS + 0.7f } ?: 0f
                val pTail = tails[i]?.let { it.coverBefore + inS + 0.7f } ?: 0f
                val q = quietFor(c, thr, minS, pHead, pTail, { tok != exportToken }) { f ->
                    val pct = (f * 100).toInt() / 5 * 5
                    if (pct != lastPct) {
                        lastPct = pct
                        runOnUiThread {
                            if (tok == exportToken) setStatus("Listening for quiet parts… clip ${i + 1}/${snap.size}  $pct%")
                        }
                    }
                }
                lastPct = -1
                q
            }
            runOnUiThread {
                if (tok != exportToken) return@runOnUiThread
                buildAndExport(tok, w, h, heads, tails, junction, introSpot, outroSpot, plans)
            }
        }.start()
    }

    private fun buildAndExport(
        tok: Int, w: Int, h: Int,
        heads: Array<Spot?>, tails: Array<Spot?>, junction: Array<Spot?>,
        introSpot: Spot?, outroSpot: Spot?,
        plans: List<List<Quiet>>?
    ) {
        val n = clips.size
        val speed = ffSpeed
        val made = mutableListOf<TransitionOverlay>()
        val ffBuf = FfBuf(w, h)
        ffBufCur = ffBuf
        fillStats = FillStats()

        fun mediaFor(c: Clip, startMs: Int, endMs: Int): MediaItem {
            if (startMs <= 0 && endMs < 0) return MediaItem.fromUri(c.uri)
            val cc = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs.toLong().coerceAtLeast(0L))
            if (endMs >= 0) cc.setEndPositionMs(endMs.toLong())
            return MediaItem.Builder().setUri(c.uri).setClippingConfiguration(cc.build()).build()
        }

        // a normal-speed piece; head / tail transitions only where this piece really is the start / end
        fun normalItem(c: Clip, startMs: Int, endMs: Int, segS: Float, head: Spot?, tail: Spot?): EditedMediaItem {
            val fx = mutableListOf<Effect>(
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
            )
            if (head != null || tail != null) {
                val ov = TransitionOverlay(w, h, inS, outS, colTop, colBottom, segS, head, tail)
                made.add(ov)
                fx.add(
                    FrameFillEffect(
                        segS, head != null, tail != null,
                        (head?.let { it.coverAfter + outS } ?: 0f) + 0.4f,
                        (tail?.let { it.coverBefore + inS } ?: 0f) + 0.4f,
                        fillStats
                    )
                )
                fx.add(OverlayEffect(ImmutableList.of<TextureOverlay>(ov)))
            }
            return EditedMediaItem.Builder(mediaFor(c, startMs, endMs))
                .setEffects(Effects(emptyList(), fx))
                .build()
        }

        // a quiet piece: sped up, with the FAST FORWARD badge
        fun fastItem(c: Clip, startMs: Int, endMs: Int): Pair<EditedMediaItem, Float> {
            val segOut = (endMs - startMs) / 1000f / speed
            val ov = FastForwardOverlay(ffBuf, w, h, segOut, speed)
            val fx = listOf<Effect>(
                SpeedChangeEffect(speed),
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT),
                FrameFillEffect(segOut, true, true, segOut + 2f, segOut + 2f, fillStats),
                OverlayEffect(ImmutableList.of<TextureOverlay>(ov))
            )
            val sonic = SonicAudioProcessor().apply { setSpeed(speed) }
            val item = EditedMediaItem.Builder(mediaFor(c, startMs, endMs))
                .setEffects(Effects(listOf<AudioProcessor>(sonic), fx))
                .build()
            return Pair(item, segOut)
        }

        val items = ArrayList<EditedMediaItem>()
        val outDur = FloatArray(n)
        clips.forEachIndexed { i, c ->
            val head = heads[i]
            val tail = tails[i]
            val durS = c.durMs / 1000f
            val q = plans?.getOrNull(i) ?: emptyList()
            if (q.isEmpty()) {
                items.add(normalItem(c, 0, -1, durS, head, tail))
                outDur[i] = durS
            } else {
                var cur = 0
                var total = 0f
                for (r in q) {
                    val a = (r.startS * 1000f).roundToInt()
                    val b = (r.endS * 1000f).roundToInt()
                    if (a > cur) {
                        val sec = (a - cur) / 1000f
                        items.add(normalItem(c, cur, a, sec, if (cur == 0) head else null, null))
                        total += sec
                    }
                    val (fi, fs) = fastItem(c, a, b)
                    items.add(fi)
                    total += fs
                    cur = b
                }
                val lastS = max(0.1f, durS - cur / 1000f)
                items.add(normalItem(c, cur, -1, lastS, null, tail))
                total += lastS
                outDur[i] = total
            }
        }
        overlays = made

        // sound cues, placed on the final timeline (after any speed-ups)
        val events = ArrayList<SoundEvent>()
        var acc = 0f
        var durationsOk = true
        clips.forEachIndexed { i, c ->
            val d = outDur[i]
            if (c.durMs <= 0L) durationsOk = false
            if (i == 0 && introSpot != null) events.addAll(Fx.soundFor(introSpot, 0f, inS, outS))
            acc += d
            if (i < n - 1) {
                junction[i]?.let { events.addAll(Fx.soundFor(it, acc, inS, outS)) }
            } else {
                outroSpot?.let { events.addAll(Fx.soundFor(it, acc, inS, outS)) }
            }
        }
        val totalS = acc
        val vol = sfxVol

        if (sfxOn && durationsOk && events.isNotEmpty()) {
            setStatus("Making sounds…")
            val wav = File(cacheDir, "sfx.wav").also { it.delete() }
            Thread {
                val ok = try {
                    SfxWriter.write(wav, events, totalS, vol)
                } catch (e: Throwable) {
                    false
                }
                runOnUiThread {
                    if (tok != exportToken) { wav.delete(); return@runOnUiThread }
                    startExport(items, if (ok) wav else null)
                }
            }.start()
        } else {
            startExport(items, null)
        }
    }

    private fun startExport(items: List<EditedMediaItem>, sfx: File?) {
        curSfx = sfx
        val sequences = mutableListOf(EditedMediaItemSequence(items))
        if (sfx != null) {
            val sfxItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(sfx))).build()
            sequences.add(EditedMediaItemSequence(listOf(sfxItem)))
        }
        val composition = Composition.Builder(sequences).build()
        val out = File(cacheDir, "merged.mp4").also { it.delete() }

        setStatus("Merging… 0%")

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacksAndMessages(null)
                    sfx?.delete()
                    progressBar.progress = 100
                    setStatus("Saving…")
                    saveToMovies(out)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    handler.removeCallbacksAndMessages(null)
                    sfx?.delete()
                    ffBufCur?.free()
                    setBusy(false)
                    setStatus("Failed: ${exportException.message}")
                }
            })
            .build()
        transformer = t
        t.start(composition, out.absolutePath)

        val holder = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (t.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    progressBar.progress = holder.progress
                    setStatus("Merging… ${holder.progress}%")
                }
                handler.postDelayed(this, 500)
            }
        }
        handler.post(poll)
    }

    private fun saveToMovies(file: File) {
        Thread {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "merged_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VideoMerger")
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { o ->
                    file.inputStream().use { it.copyTo(o) }
                }
                file.delete()
                runOnUiThread {
                    lastSaved = uri
                    setBusy(false)
                    setStatus("Done. Saved to Movies/VideoMerger")
                    resultRow.visibility = View.VISIBLE
                    overlays.forEach { it.freeFrames() }
                    ffBufCur?.free()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setBusy(false)
                    setStatus("Save failed: ${e.message}")
                }
            }
        }.start()
    }

    private fun playLast() {
        val u = lastSaved ?: return
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(u, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(i) } catch (e: Exception) {
            Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareLast() {
        val u = lastSaved ?: return
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Share video"))
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        transformer?.cancel()
        stopPlayer()
        super.onDestroy()
    }
}
