package com.example.videomerger

import android.app.AlertDialog
import android.content.ContentValues
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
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
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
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
enum class SoundKind { SWISH, RIFFLE, THUMP, TICK, CHIME, WHOOSH, CLANG, ZAP, BOOM, TING, VOICE }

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
    var durS: Float,
    val pan: Float,
    val gain: Float,
    val a: Float = 0f,
    val b: Float = 1f,
    val c: Float = 0.28f,
    /** For VOICE events: the word to say. */
    val text: String = ""
)

object Fx {
    const val TEXT_DELAY = 0.05f
    const val LETTER_STEP = 0.04f
    const val SLAM = 0.24f
    const val EXIT = 0.3f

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
    fun soundFor(sp: Spot, cutT: Float, inS: Float, outS: Float, voice: Boolean = false): List<SoundEvent> {
        val ev = ArrayList<SoundEvent>()
        val el = elems(sp.style)
        val inBar = 0.45f * inS
        val outBar = 0.45f * outS
        val coverStart = if (sp.kind == SpotKind.INTRO) cutT else cutT - sp.coverBefore

        // plates swoosh in, and each one lands with its own metal clang
        if (sp.kind != SpotKind.INTRO) {
            val inStart = cutT - sp.coverBefore - inS
            val d = inBar.coerceIn(0.16f, 0.45f)
            for ((k, e) in el.withIndex()) {
                val st = inStart + e.inFrac * inS + (inBar - d)
                ev.add(SoundEvent(st, SoundKind.WHOOSH, d + 0.08f, e.pan, 0.7f, a = 1f))
                ev.add(SoundEvent(st + d, SoundKind.CLANG, 0.5f, e.pan, 0.3f, a = 340f + ((k * 97) % 240)))
            }
        }

        // every word is its own impact, then one metallic clink per letter
        val wordsL = sp.label.split('|')
        val coverEnd = if (sp.kind == SpotKind.OUTRO) coverStart + 1000f else cutT + sp.coverAfter
        val seg = wordSegFor(wordsL.size, coverStart, coverEnd)
        for (k in wordsL.indices) {
            val ws = coverStart + k * seg
            val hot = wordsL.size > 1 && k == wordsL.size - 1
            val heavy = hot || sp.kind != SpotKind.CUT
            impactSounds(ev, ws, heavy)
            val label = wordsL[k]
            if (voice && label.any { it.isLetterOrDigit() }) {
                ev.add(SoundEvent(ws + 0.06f, SoundKind.VOICE, 1.5f, 0f, 1f, a = if (heavy) 1f else 0f, text = label))
            }
            for (i in label.indices) {
                if (label[i] == ' ') continue
                val tk = ws + Fx.TEXT_DELAY + i * Fx.LETTER_STEP + Fx.SLAM * 0.55f
                val pan = -0.6f + 1.2f * i / max(1, label.length - 1)
                ev.add(SoundEvent(tk, SoundKind.CLANG, 0.2f, pan, 0.2f, a = 1500f + 90f * (i % 7)))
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
        SoundKind.VOICE -> Voice.render(ev)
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

/** Announcer voice: each word is spoken by the phone's own text-to-speech engine, then roughed up to sound like an arcade announcer. */
object Voice {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()

    private fun key(text: String, hot: Boolean) = text + if (hot) "#h" else "#n"
    fun clear() = cache.clear()
    fun has(text: String, hot: Boolean) = cache.containsKey(key(text, hot))
    fun lengthS(text: String, hot: Boolean): Float = (cache[key(text, hot)]?.size ?: 0) / Synth.SR.toFloat()

    fun render(ev: SoundEvent): FloatArray {
        val m = cache[key(ev.text, ev.a > 0.5f)] ?: return FloatArray(2)
        val out = FloatArray(m.size * 2)
        for (i in m.indices) {
            val v = m[i] * ev.gain
            out[i * 2] = v
            out[i * 2 + 1] = v
        }
        return out
    }

    /** Reads the 16-bit WAV that TextToSpeech wrote and stores the processed take. */
    fun load(text: String, hot: Boolean, file: File): Boolean {
        val b = try { file.readBytes() } catch (e: Throwable) { return false }
        if (b.size < 44) return false
        fun u16(o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        var pos = 12
        var ch = 1
        var sr = 22050
        var bits = 16
        var tag = 1
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val len0 = u32(pos + 4)
            if (id == "fmt ") {
                tag = u16(pos + 8); ch = u16(pos + 10); sr = u32(pos + 12); bits = u16(pos + 22)
            } else if (id == "data") {
                dataOff = pos + 8
                dataLen = if (len0 < 0 || dataOff + len0 > b.size) b.size - dataOff else len0
                break
            }
            if (len0 < 0) break
            pos += 8 + len0 + (len0 and 1)
        }
        if (dataOff < 0 || bits != 16 || ch < 1 || sr < 4000 || (tag != 1 && tag != 0xFFFE)) return false
        val frames = dataLen / (2 * ch)
        if (frames < 100) return false
        // mono, resampled to the mixer's rate
        val outLen = (frames.toLong() * Synth.SR / sr).toInt()
        val mono = FloatArray(outLen)
        for (i in 0 until outLen) {
            val src = i.toFloat() * sr / Synth.SR
            val i0 = min(frames - 1, src.toInt())
            val i1 = min(frames - 1, i0 + 1)
            val fr = src - i0
            val o0 = dataOff + i0 * 2 * ch
            val o1 = dataOff + i1 * 2 * ch
            val s0 = ((b[o0].toInt() and 0xFF) or (b[o0 + 1].toInt() shl 8)).toShort() / 32768f
            val s1 = ((b[o1].toInt() and 0xFF) or (b[o1 + 1].toInt() shl 8)).toShort() / 32768f
            mono[i] = s0 + (s1 - s0) * fr
        }
        // trim the silence at both ends
        var a = 0
        while (a < outLen && abs(mono[a]) < 0.02f) a++
        var z = outLen - 1
        while (z > a && abs(mono[z]) < 0.01f) z--
        if (z - a < 400) return false
        a = max(0, a - 441)
        z = min(outLen - 1, z + 2205)
        var peak = 0f
        for (i in a..z) peak = max(peak, abs(mono[i]))
        if (peak < 1e-4f) return false
        val sc = 0.95f / peak
        val len = z - a + 1
        val d1 = (0.09f * Synth.SR).toInt()
        val d2 = (0.18f * Synth.SR).toInt()
        val out = FloatArray(len + d2 + 64)
        for (i in 0 until len) {
            // push it into soft saturation, then add two slap-back echoes (bigger for the "hot" word)
            val y = tanh(2.2f * mono[a + i] * sc) * 0.9f
            out[i] += y
            out[i + d1] += y * (if (hot) 0.45f else 0.35f)
            out[i + d2] += y * (if (hot) 0.28f else 0.2f)
        }
        val fade = min(300, out.size)
        for (i in 0 until fade) out[out.size - 1 - i] *= i / fade.toFloat()
        cache[key(text, hot)] = out
        return true
    }
}

/** Mixes all cues into one stereo 16-bit WAV, streaming it to disk in chunks to keep memory low. */
object SfxWriter {
    private class Group(var start: Float, var end: Float, val evs: ArrayList<SoundEvent>)

    fun write(file: File, events: List<SoundEvent>, totalS: Float, volume: Float): Boolean {
        val sr = Synth.SR
        // keep the WAV a hair shorter than the video so it never extends the output
        val totalFrames = ((totalS - 0.25f) * sr).toInt()
        if (totalFrames <= sr || events.isEmpty()) return false

        val sorted = events.sortedBy { it.timeS }
        val groups = ArrayList<Group>()
        for (e in sorted) {
            val last = groups.lastOrNull()
            val endT = e.timeS + e.durS + 0.05f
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
                val bytes = ByteArray(buf.size * 2)
                for (i in buf.indices) {
                    val v = (tanh(buf[i] * 0.95f) * 32767f).toInt()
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

            c.save()
            c.translate(dx, dy)
            // hard offset shadow
            slantPoly(u0 + sw * 0.07f, u1 + sw * 0.07f, 0f, h, h, s, path)
            fillA(c, Color.BLACK, 120)
            // solid body
            slantPoly(u0, u1, 0f, h, h, s, path)
            fill(c, base)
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
        bg.shader = if (sp != null && t >= 0f) shB else shA
        c.drawRect(0f, 0f, w, h, bg)
        if (sp != null && ov != null) {
            val ph = ((t * 0.3f) % 1f + 1f) % 1f
            dot.color = 0x66FFFFFF
            c.drawCircle(w * (0.15f + 0.7f * ph), h * 0.62f, h * 0.16f, dot)
            ov.drawPreview(c, t, sp)
        } else {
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

class Clip(
    val uri: Uri,
    val name: String,
    val durMs: Long,
    var transAfter: Boolean = true,
    /** Custom text for the transition after this clip (null = automatic "ROUND n | FIGHT!"). */
    var transText: String? = null
)

class MainActivity : ComponentActivity() {

    private val BG = 0xFFF2F4F8.toInt()
    private val CARD = 0xFFFFFFFF.toInt()
    private val INK = 0xFF1B1F27.toInt()
    private val GRAY = 0xFF6B7280.toInt()
    private val ACCENT = 0xFF1565C0.toInt()
    private val GO = 0xFF2E7D32.toInt()

    private val clips = mutableListOf<Clip>()
    private lateinit var listBox: LinearLayout
    private lateinit var status: TextView
    private lateinit var mergeBtn: Button
    private var inS = 1.0f
    private var holdS = 2.4f
    private var outS = 1.0f
    private var colTop = 0xFF0B1F3A.toInt()
    private var colBottom = 0xFFE63946.toInt()
    private var overlays: List<TransitionOverlay> = emptyList()
    private var styleChoice = 0   // 0 = mix, 1..4 = bars / split / blinds / burst
    private var sfxOn = true
    private var voiceOn = true
    private var sfxVol = 0.7f
    private var introOn = true
    private var outroOn = true
    private lateinit var introEdit: EditText
    private lateinit var outroEdit: EditText
    private lateinit var preview: TransitionPreviewView
    private var fillStats = FillStats()
    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris.forEach { clips.add(Clip(it, displayName(it), durationMs(it))) }
            renderList()
        }

    // ---------- small UI helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun pill(label: String, color: Int): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        background = rounded(color, 28)
        stateListAnimator = null
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 16)
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun lp(topDp: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(topDp) }

    private fun slider(label: String, max: Int, start: Int, fmt: (Int) -> String, onChange: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val text = TextView(this).apply {
            this.text = label + fmt(start)
            setTextColor(INK)
            textSize = 15f
        }
        val bar = SeekBar(this).apply {
            this.max = max
            progress = start
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    onChange(p)
                    text.text = label + fmt(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(text)
        box.addView(bar)
        return box
    }

    private fun hexOf(c: Int) = "#%06X".format(c and 0xFFFFFF)

    private fun colorRow(label: String, initial: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        row.addView(
            TextView(this).apply { text = label; textSize = 15f; setTextColor(INK) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        var cur = initial
        val hexLabel = TextView(this).apply {
            text = hexOf(cur) + "   "
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(GRAY)
        }
        row.addView(hexLabel)
        val chip = View(this)
        fun paintChip() {
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cur)
                setStroke(dp(2), 0xFFBDBDBD.toInt())
            }
            hexLabel.text = hexOf(cur) + "   "
        }
        paintChip()
        val open = View.OnClickListener {
            pickColor(cur) { c -> cur = c; paintChip(); onPick(c) }
        }
        chip.setOnClickListener(open)
        hexLabel.setOnClickListener(open)
        row.addView(chip, LinearLayout.LayoutParams(dp(40), dp(40)))
        return row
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
        box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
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

    private fun chipRow(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<TextView>()
        fun paintChips(sel: Int) {
            chips.forEachIndexed { i, tv ->
                val on = i == sel
                tv.background = rounded(if (on) ACCENT else 0xFFE5E7EB.toInt(), 18)
                tv.setTextColor(if (on) Color.WHITE else INK)
            }
        }
        labels.forEachIndexed { i, l ->
            val tv = TextView(this).apply {
                text = l
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                setOnClickListener { onSelect(i); paintChips(i) }
            }
            chips.add(tv)
            row.addView(
                tv,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) leftMargin = dp(6) }
            )
        }
        paintChips(selected)
        return row
    }

    private fun checkRow(label: String, on: Boolean, onChange: (Boolean) -> Unit): CheckBox =
        CheckBox(this).apply {
            text = label
            textSize = 15f
            setTextColor(INK)
            isChecked = on
            setOnCheckedChangeListener { _, b -> onChange(b) }
        }

    private fun textField(initial: String, hintText: String): EditText = EditText(this).apply {
        setText(initial)
        hint = hintText
        textSize = 15f
        setTextColor(INK)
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

    // ---------- screen ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(36), dp(16), dp(28))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "Video Merger"
            textSize = 30f
            setTextColor(INK)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Join clips with retro battle-style transitions"
            textSize = 14f
            setTextColor(GRAY)
        })

        val add = pill("+  Add videos", ACCENT).apply { setOnClickListener { picker.launch(arrayOf("video/*")) } }
        root.addView(add, lp(16))

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listBox, lp(8))

        val style = card()
        style.addView(TextView(this).apply {
            text = "Transition style"
            textSize = 17f
            setTextColor(INK)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        style.addView(
            chipRow(listOf("Mix", "Clash", "Versus", "Strike", "Thunder"), styleChoice) { styleChoice = it },
            lp(10)
        )
        style.addView(slider("Bars in: ", 28, 8, { "%.1fs".format(0.2f + it * 0.1f) }) { inS = 0.2f + it * 0.1f }, lp(10))
        style.addView(slider("Hold (full cover): ", 40, 24, { "%.1fs".format(it * 0.1f) }) { holdS = it * 0.1f }, lp(10))
        style.addView(slider("Bars out: ", 28, 8, { "%.1fs".format(0.2f + it * 0.1f) }) { outS = 0.2f + it * 0.1f }, lp(10))
        style.addView(colorRow("Top bars", colTop) { colTop = it }, lp(8))
        style.addView(colorRow("Bottom bars", colBottom) { colBottom = it }, lp(0))
        preview = TransitionPreviewView(this)
        style.addView(preview, lp(14))
        val prevRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val half = { m: Int ->
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(m) }
        }
        prevRow.addView(pill("▶  Transition", ACCENT).apply { setOnClickListener { previewTransition() } }, half(0))
        prevRow.addView(pill("▶  Intro", ACCENT).apply { setOnClickListener { previewIntro() } }, half(8))
        style.addView(prevRow, lp(8))
        root.addView(style, lp(14))

        val extras = card()
        extras.addView(TextView(this).apply {
            text = "Intro, outro & sound"
            textSize = 17f
            setTextColor(INK)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        extras.addView(checkRow("Intro at the start", introOn) { introOn = it }, lp(6))
        introEdit = textField("LET'S START!", "Intro text")
        extras.addView(introEdit, lp(0))
        extras.addView(checkRow("Outro at the end", outroOn) { outroOn = it }, lp(8))
        outroEdit = textField("IT'S FINISHED!", "Outro text")
        extras.addView(outroEdit, lp(0))
        extras.addView(checkRow("Sound effects (metal clash & lightning)", sfxOn) { sfxOn = it }, lp(10))
        extras.addView(checkRow("Announcer voice (says the words)", voiceOn) { voiceOn = it }, lp(4))
        extras.addView(slider("SFX volume: ", 100, 70, { "$it%" }) { sfxVol = it / 100f }, lp(4))
        root.addView(extras, lp(12))

        mergeBtn = pill("Merge videos", GO).apply { setOnClickListener { merge() } }
        root.addView(mergeBtn, lp(18))

        status = TextView(this).apply { textSize = 13f; setTextColor(GRAY); setPadding(dp(4), dp(10), dp(4), 0) }
        root.addView(status, lp(0))

        setContentView(scroll)
        renderList()
    }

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
        preview.play(spots, inS, outS, colTop, colBottom)
    }

    private fun previewIntro() {
        val st = if (styleChoice == 0) TStyle.BURST else TStyle.values()[styleChoice - 1]
        val text = normalizeLabel(introEdit.text.toString()).ifEmpty { "LET'S START!" }
        preview.play(listOf(Spot(st, text, SpotKind.INTRO, 0f, max(holdS, 1.4f))), inS, outS, colTop, colBottom)
    }

    override fun onPause() {
        preview.stop()
        super.onPause()
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun iconBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 18f
        setTextColor(GRAY)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnClickListener { onClick() }
    }

    private fun renderList() {
        listBox.removeAllViews()
        if (clips.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "No clips yet. Tap Add videos."
                textSize = 14f
                setTextColor(GRAY)
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, dp(18))
            }, lp())
            return
        }
        clips.forEachIndexed { i, c ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(CARD, 14)
                setPadding(dp(14), dp(8), dp(4), dp(8))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = "${i + 1}.  ${c.name}"
                textSize = 15f
                setTextColor(INK)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            info.addView(TextView(this).apply {
                text = fmt(c.durMs)
                textSize = 12f
                setTextColor(GRAY)
            })
            row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(iconBtn("▲") { move(i, -1) })
            row.addView(iconBtn("▼") { move(i, 1) })
            row.addView(iconBtn("✕") { remove(i) })
            listBox.addView(row, lp(if (i == 0) 0 else 0))

            if (i < clips.size - 1) {
                val on = c.transAfter
                val chip = TextView(this).apply {
                    text = if (on) "✦  Transition here  (tap to remove)" else "+  Add transition here"
                    textSize = 13f
                    setTextColor(if (on) ACCENT else GRAY)
                    gravity = Gravity.CENTER
                    background = rounded(if (on) 0xFFE3F0FF.toInt() else 0xFFE5E7EB.toInt(), 18)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setOnClickListener { c.transAfter = !c.transAfter; renderList() }
                }
                val clp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(6)
                    bottomMargin = dp(6)
                }
                listBox.addView(chip, clp)
                if (on) {
                    val et = textField("ROUND ${autoRound(i)} | FIGHT!", "Transition text (use | for two words)")
                    et.setText(c.transText ?: "ROUND ${autoRound(i)} | FIGHT!")
                    et.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, st: Int, cnt: Int, aft: Int) {}
                        override fun onTextChanged(s: CharSequence?, st: Int, bef: Int, cnt: Int) {}
                        override fun afterTextChanged(e: Editable?) {
                            val txt = e?.toString().orEmpty()
                            c.transText = if (txt.isBlank()) null else txt
                        }
                    })
                    listBox.addView(et, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) })
                }
            } else {
                listBox.addView(View(this), LinearLayout.LayoutParams(1, dp(4)))
            }
        }
    }

    private fun move(i: Int, delta: Int) {
        val to = i + delta
        if (i !in clips.indices || to !in clips.indices) return
        clips.add(to, clips.removeAt(i))
        renderList()
    }

    private fun remove(i: Int) {
        if (i !in clips.indices) return
        clips.removeAt(i)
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

    private fun diag(): String {
        if (overlays.isEmpty()) return ""
        return "\nTransition check: spots=${overlays.size}, calls=${overlays.sumOf { it.calls }}, drawn=${overlays.sumOf { it.drawn }}, filled=${fillStats.filled}, longest source gap=${fillStats.maxGapMs}ms"
    }

    // ---------- merge ----------
    private fun merge() {
        overlays = emptyList()
        if (clips.size < 2) {
            Toast.makeText(this, "Add at least 2 videos", Toast.LENGTH_SHORT).show()
            return
        }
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
        val introText = normalizeLabel(introEdit.text.toString()).ifEmpty { "LET'S START!" }
        val outroText = normalizeLabel(outroEdit.text.toString()).ifEmpty { "IT'S FINISHED!" }
        val introStyle = if (styleChoice == 0) TStyle.BURST else styles[styleChoice - 1]
        val outroStyle = if (styleChoice == 0) TStyle.BARS else styles[styleChoice - 1]
        val introSpot = if (introOn) Spot(introStyle, introText, SpotKind.INTRO, 0f, max(holdS, 1.4f)) else null
        val outroSpot = if (outroOn) Spot(outroStyle, outroText, SpotKind.OUTRO, max(holdS * 1.2f, 1.8f), 0f) else null

        val made = mutableListOf<TransitionOverlay>()
        fillStats = FillStats()
        val items = clips.mapIndexed { i, c ->
            val fx = mutableListOf<Effect>(
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
            )
            val head = if (i == 0) introSpot else junction[i - 1]
            val tail = if (i == n - 1) outroSpot else junction[i]
            if (head != null || tail != null) {
                val clipS = c.durMs / 1000f
                val ov = TransitionOverlay(w, h, inS, outS, colTop, colBottom, clipS, head, tail)
                made.add(ov)
                fx.add(
                    FrameFillEffect(
                        clipS, head != null, tail != null,
                        (head?.let { it.coverAfter + outS } ?: 0f) + 0.4f,
                        (tail?.let { it.coverBefore + inS } ?: 0f) + 0.4f,
                        fillStats
                    )
                )
                fx.add(OverlayEffect(ImmutableList.of<TextureOverlay>(ov)))
            }
            EditedMediaItem.Builder(MediaItem.fromUri(c.uri))
                .setEffects(Effects(emptyList(), fx))
                .build()
        }
        overlays = made

        // sound cues, placed on the final timeline
        val events = ArrayList<SoundEvent>()
        var acc = 0f
        var durationsOk = true
        clips.forEachIndexed { i, c ->
            val d = c.durMs / 1000f
            if (d <= 0f) durationsOk = false
            if (i == 0 && introSpot != null) events.addAll(Fx.soundFor(introSpot, 0f, inS, outS, voiceOn))
            acc += d
            if (i < n - 1) {
                junction[i]?.let { events.addAll(Fx.soundFor(it, acc, inS, outS, voiceOn)) }
            } else {
                outroSpot?.let { events.addAll(Fx.soundFor(it, acc, inS, outS, voiceOn)) }
            }
        }
        val totalS = acc
        val vol = sfxVol

        mergeBtn.isEnabled = false
        val mixEvents = ArrayList(if (sfxOn) events else events.filter { it.kind == SoundKind.VOICE })
        if ((sfxOn || voiceOn) && durationsOk && mixEvents.isNotEmpty()) {
            prepareVoices(mixEvents) {
                status.text = "Making sounds…"
                val wav = File(cacheDir, "sfx.wav").also { it.delete() }
                Thread {
                    val ok = try {
                        SfxWriter.write(wav, mixEvents, totalS, vol)
                    } catch (e: Throwable) {
                        false
                    }
                    runOnUiThread { startExport(items, if (ok) wav else null) }
                }.start()
            }
        } else {
            startExport(items, null)
        }
    }

    /**
     * Has the phone's text-to-speech engine say every announcer word once, then calls [done].
     * If anything goes wrong (no engine, slow engine) the video just gets no voice.
     */
    private fun prepareVoices(events: ArrayList<SoundEvent>, done: () -> Unit) {
        val need = events.filter { it.kind == SoundKind.VOICE }.map { Pair(it.text, it.a > 0.5f) }.distinct()
        if (need.isEmpty()) {
            done()
            return
        }
        Voice.clear()
        status.text = "Recording the announcer…"
        var finished = false
        var tts: TextToSpeech? = null
        fun finish() {
            if (finished) return
            finished = true
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (e: Throwable) {
            }
            events.removeAll { it.kind == SoundKind.VOICE && !Voice.has(it.text, it.a > 0.5f) }
            for (e in events) if (e.kind == SoundKind.VOICE) e.durS = Voice.lengthS(e.text, e.a > 0.5f)
            done()
        }
        handler.postDelayed({ finish() }, 25000)

        val files = ArrayList<Triple<String, Boolean, File>>()
        var idx = 0
        var cur: Triple<String, Boolean, File>? = null
        fun next() {
            if (finished) return
            val t = tts
            if (t == null) {
                finish()
                return
            }
            if (idx >= need.size) {
                Thread {
                    for ((tx, hot, f) in files) {
                        Voice.load(tx, hot, f)
                        f.delete()
                    }
                    runOnUiThread { finish() }
                }.start()
                return
            }
            val (text, hot) = need[idx]
            idx++
            val f = File(cacheDir, "voice_$idx.wav").also { it.delete() }
            cur = Triple(text, hot, f)
            t.setPitch(if (hot) 0.55f else 0.7f)
            t.setSpeechRate(if (hot) 0.75f else 0.85f)
            val r = t.synthesizeToFile(text.lowercase(Locale.US), Bundle(), f, "v$idx")
            if (r != TextToSpeech.SUCCESS) next()
        }
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                runOnUiThread {
                    cur?.let { files.add(it) }
                    next()
                }
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String?) {
                runOnUiThread { next() }
            }
        }
        try {
            tts = TextToSpeech(this) { st ->
                val t = tts
                if (st != TextToSpeech.SUCCESS || t == null) {
                    finish()
                    return@TextToSpeech
                }
                t.setLanguage(Locale.US)
                t.setOnUtteranceProgressListener(listener)
                next()
            }
        } catch (e: Throwable) {
            finish()
        }
    }

    private fun startExport(items: List<EditedMediaItem>, sfx: File?) {
        val sequences = mutableListOf(EditedMediaItemSequence(items))
        if (sfx != null) {
            val sfxItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(sfx))).build()
            sequences.add(EditedMediaItemSequence(listOf(sfxItem)))
        }
        val composition = Composition.Builder(sequences).build()
        val out = File(cacheDir, "merged.mp4").also { it.delete() }

        status.text = "Merging… 0%"

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacksAndMessages(null)
                    sfx?.delete()
                    status.text = "Saving…"
                    saveToMovies(out)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    handler.removeCallbacksAndMessages(null)
                    sfx?.delete()
                    mergeBtn.isEnabled = true
                    status.text = "Failed: ${exportException.message}"
                }
            })
            .build()
        transformer = t
        t.start(composition, out.absolutePath)

        val holder = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (t.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    status.text = "Merging… ${holder.progress}%"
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
                    mergeBtn.isEnabled = true
                    status.text = "Done. Saved to Movies/VideoMerger" + diag()
                    overlays.forEach { it.freeFrames() }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    mergeBtn.isEnabled = true
                    status.text = "Save failed: ${e.message}"
                }
            }
        }.start()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        transformer?.cancel()
        super.onDestroy()
    }
}
