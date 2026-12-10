package com.example.videomerger

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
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
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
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
import java.util.concurrent.Executor
import kotlin.math.max
import kotlin.math.min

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

/**
 * Sports-style transition for ONE clip. Draws the tail of the junction after this clip
 * (atEnd) and/or the head of the junction before it (atStart).
 *
 * Timeline around a cut (t = 0 is the cut, always hidden under full cover):
 *   [-(hold/2 + inS) .. -hold/2]  bars slide IN (5 from the top, then 5 from the bottom)
 *   [-hold/2 .. +hold/2]          screen fully covered
 *   [+hold/2 .. +hold/2 + outS]   bars slide back OUT the way they came, revealing the next clip
 *
 * The bitmap is exactly the output video size so it fills the whole frame.
 * Times are measured from the first frame this overlay sees, so it works whether the
 * exporter reports clip-relative or timeline timestamps.
 */
class BarsTransitionOverlay(
    videoW: Int,
    videoH: Int,
    private val inS: Float,
    private val holdS: Float,
    private val outS: Float,
    private val colorTop: Int,
    private val colorBottom: Int,
    private val clipDurS: Float,
    private val atStart: Boolean,
    private val atEnd: Boolean
) : BitmapOverlay() {

    // Each phase (in / out) is split the same way: gap between groups + 4 staggers + one bar's travel.
    private val inBar = 0.45f * inS
    private val inStagger = 0.075f * inS
    private val inGroupGap = 0.25f * inS
    private val outBar = 0.45f * outS
    private val outStagger = 0.075f * outS
    private val outGroupGap = 0.25f * outS

    private val bw = max(2, videoW)
    private val bh = max(2, videoH)
    private val empty: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private val frames = arrayOf(
        Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888),
        Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    )
    private val canvases = frames.map { Canvas(it) }
    private var flip = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private var firstPtUs = -1L

    // diagnostics
    @Volatile var calls = 0
    @Volatile var drawn = 0

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        calls++
        if (firstPtUs < 0) firstPtUs = presentationTimeUs
        val local = (presentationTimeUs - firstPtUs) / 1_000_000f
        val headEnd = holdS / 2 + outS + 0.3f
        val tailStart = -(holdS / 2 + inS) - 0.05f
        var t: Float? = null
        if (atStart && local <= headEnd) t = local
        if (t == null && atEnd) {
            val te = local - clipDurS
            if (te >= tailStart) t = te
        }
        if (t == null) return empty
        drawn++
        flip = 1 - flip
        val bmp = frames[flip]
        bmp.eraseColor(Color.TRANSPARENT)
        draw(canvases[flip], t)
        return bmp
    }

    private fun easeOut(p: Float): Float { val q = 1f - p; return 1f - q * q * q }
    private fun easeIn(p: Float): Float = p * p * (0.4f + 0.6f * p)

    private fun draw(c: Canvas, t: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val s = h * 0.21f
        val sw = (w + s + 8f) / 10f
        val inStart = -holdS / 2 - inS
        val outStart = holdS / 2

        for (k in 0 until 10) {
            val top = k % 2 == 0
            val idx = k / 2
            val pin = ((t - (inStart + (if (top) 0f else inGroupGap) + idx * inStagger)) / inBar).coerceIn(0f, 1f)
            if (pin <= 0f) continue
            val pout = ((t - (outStart + (if (top) 0f else outGroupGap) + idx * outStagger)) / outBar).coerceIn(0f, 1f)
            // 0 = fully covering, 1 = fully off screen
            val away = (1f - easeOut(pin)) + easeIn(pout)
            if (away >= 1f) continue
            // Slide along the bar's own axis: top bars go up-right, bottom bars go down-left,
            // exactly the way each bar is leaning. away = 1 means fully off screen.
            val dir = if (top) 1f else -1f
            val dx = away * s * 1.02f * dir
            val dy = -away * h * 1.02f * dir

            val u0 = -s / 2 - 4f + k * sw - 1.5f
            val u1 = u0 + sw + 3f
            path.reset()
            path.moveTo(u0 + s / 2, 0f)
            path.lineTo(u1 + s / 2, 0f)
            path.lineTo(u1 - s / 2, h)
            path.lineTo(u0 - s / 2, h)
            path.close()

            paint.color = if (top) colorTop else colorBottom
            c.save()
            c.translate(dx, dy)
            c.drawPath(path, paint)
            c.restore()
        }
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

class Clip(val uri: Uri, val name: String, val durMs: Long, var transAfter: Boolean = true)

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
    private var holdS = 1.0f
    private var outS = 1.0f
    private var colTop = 0xFF0B1F3A.toInt()
    private var colBottom = 0xFFE63946.toInt()
    private var overlays: List<BarsTransitionOverlay> = emptyList()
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
            text = "Join clips with sports-style transitions"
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
        style.addView(slider("Bars in: ", 28, 8, { "%.1fs".format(0.2f + it * 0.1f) }) { inS = 0.2f + it * 0.1f }, lp(10))
        style.addView(slider("Hold (full cover): ", 30, 10, { "%.1fs".format(it * 0.1f) }) { holdS = it * 0.1f }, lp(10))
        style.addView(slider("Bars out: ", 28, 8, { "%.1fs".format(0.2f + it * 0.1f) }) { outS = 0.2f + it * 0.1f }, lp(10))
        style.addView(colorRow("Top bars", colTop) { colTop = it }, lp(8))
        style.addView(colorRow("Bottom bars", colBottom) { colBottom = it }, lp(0))
        root.addView(style, lp(14))

        mergeBtn = pill("Merge videos", GO).apply { setOnClickListener { merge() } }
        root.addView(mergeBtn, lp(18))

        status = TextView(this).apply { textSize = 13f; setTextColor(GRAY); setPadding(dp(4), dp(10), dp(4), 0) }
        root.addView(status, lp(0))

        setContentView(scroll)
        renderList()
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
        val (w, h) = targetSize(clips[0].uri)
        val made = mutableListOf<BarsTransitionOverlay>()
        fillStats = FillStats()
        val items = clips.mapIndexed { i, c ->
            val fx = mutableListOf<Effect>(
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
            )
            val before = i > 0 && clips[i - 1].transAfter
            val after = i < clips.size - 1 && c.transAfter
            if (before || after) {
                val ov = BarsTransitionOverlay(
                    w, h, inS, holdS, outS, colTop, colBottom,
                    c.durMs / 1000f, before, after
                )
                made.add(ov)
                val clipS = c.durMs / 1000f
                fx.add(
                    FrameFillEffect(
                        clipS, before, after,
                        holdS / 2 + outS + 0.4f,
                        inS + holdS / 2 + 0.4f,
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
        val composition = Composition.Builder(EditedMediaItemSequence(items)).build()
        val out = File(cacheDir, "merged.mp4").also { it.delete() }

        mergeBtn.isEnabled = false
        status.text = "Merging… 0%"

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacksAndMessages(null)
                    status.text = "Saving…"
                    saveToMovies(out)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    handler.removeCallbacksAndMessages(null)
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
