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
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.BitmapOverlay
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
 * Sports-style transition for ONE clip. Draws the end of the junction after this clip
 * (atEnd) and/or the start of the junction before it (atStart).
 * 5 slanted bars drop in from the top (left to right, one by one), then 5 rise in from the
 * bottom, they cover the screen, hold, then all leave together while zooming.
 * Times are measured from the first frame this overlay sees, so it works whether the
 * exporter reports clip-relative or timeline timestamps.
 */
class BarsTransitionOverlay(
    videoW: Int,
    videoH: Int,
    private val holdS: Float,
    speed: Float,
    private val colorTop: Int,
    private val colorBottom: Int,
    private val clipDurS: Float,
    private val atStart: Boolean,
    private val atEnd: Boolean
) : BitmapOverlay() {

    private val barDur = 0.35f / speed
    private val stagger = 0.08f / speed
    private val groupGap = 0.5f / speed
    private val exitLen = 0.7f / speed

    private val entryLen = groupGap + 4 * stagger + barDur
    private val bmpScale = min(1f, 1280f / max(videoW, videoH))
    private val bw = max(2, (videoW * bmpScale).toInt())
    private val bh = max(2, (videoH * bmpScale).toInt())
    private val empty: Bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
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
        val lo = -(holdS / 2 + entryLen) - 0.05f
        val hi = holdS / 2 + exitLen + 0.05f
        var t: Float? = null
        if (atEnd) {
            val te = local - clipDurS
            if (te >= lo) t = te
        }
        if (t == null && atStart && local <= hi) t = local
        if (t == null) return empty
        drawn++
        flip = 1 - flip
        val bmp = frames[flip]
        bmp.eraseColor(Color.TRANSPARENT)
        draw(canvases[flip], t)
        return bmp
    }

    private fun easeOut(p: Float): Float { val q = 1f - p; return 1f - q * q * q }
    private fun easeIn(p: Float): Float = p * p * p

    private fun draw(c: Canvas, t: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val s = h * 0.21f
        val sw = (w + s + 8f) / 10f
        val e0 = -holdS / 2 - entryLen
        val exitStart = holdS / 2

        val x = ((t - exitStart) / exitLen).coerceIn(0f, 1f)
        val ex = easeIn(x)
        val zoom = 1f + 1.1f * ex
        val exitShift = h * 1.15f * ex
        val fade = if (x > 0.6f) 1f - (x - 0.6f) / 0.4f else 1f

        val layer = if (fade < 1f) c.saveLayerAlpha(0f, 0f, w, h, (fade * 255).toInt()) else c.save()
        c.translate(w / 2, h / 2)
        c.scale(zoom, zoom)
        c.translate(-w / 2, -h / 2)

        for (k in 0 until 10) {
            val top = k % 2 == 0
            val idx = k / 2
            val start = e0 + (if (top) 0f else groupGap) + idx * stagger
            val p = ((t - start) / barDur).coerceIn(0f, 1f)
            if (p <= 0f) continue
            val e = easeOut(p)
            val y = if (top) -(1f - e) * h * 1.1f - exitShift else (1f - e) * h * 1.1f + exitShift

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
            c.translate(0f, y)
            c.drawPath(path, paint)
            c.restore()
        }
        c.restoreToCount(layer)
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
    private var holdS = 1.5f
    private var speed = 1.0f
    private var colTop = 0xFF0B1F3A.toInt()
    private var colBottom = 0xFFE63946.toInt()
    private var overlays: List<BarsTransitionOverlay> = emptyList()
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

    private fun colorRow(label: String, initial: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        row.addView(
            TextView(this).apply { text = label; textSize = 15f; setTextColor(INK) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(
            TextView(this).apply { text = "tap to change   "; textSize = 12f; setTextColor(GRAY) }
        )
        val chip = View(this)
        var cur = initial
        fun paintChip() {
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cur)
                setStroke(dp(2), 0xFFBDBDBD.toInt())
            }
        }
        paintChip()
        chip.setOnClickListener {
            pickColor(cur) { c -> cur = c; paintChip(); onPick(c) }
        }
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
        fun current() = Color.HSVToColor(floatArrayOf(sv.hue, sv.sat, sv.value))
        fun refresh() { preview.background = rounded(current(), 10, 0xFFBDBDBD.toInt()) }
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
                    sv.hue = p.toFloat()
                    sv.invalidate()
                    refresh()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        refresh()
        box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        box.addView(hueBar, lp(14).apply { height = dp(36) })
        box.addView(preview, lp(14).apply { height = dp(36) })

        AlertDialog.Builder(this)
            .setTitle("Pick a colour")
            .setView(box)
            .setPositiveButton("Select") { _, _ -> onPicked(current()) }
            .setNegativeButton("Cancel", null)
            .show()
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
        style.addView(slider("Cover time: ", 35, 10, { "%.1fs".format(0.5f + it * 0.1f) }) { holdS = 0.5f + it * 0.1f }, lp(10))
        style.addView(slider("Speed: ", 15, 5, { "%.1fx".format(0.5f + it * 0.1f) }) { speed = 0.5f + it * 0.1f }, lp(10))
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
        return "\nTransition check: spots=${overlays.size}, calls=${overlays.sumOf { it.calls }}, drawn=${overlays.sumOf { it.drawn }}"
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
        val items = clips.mapIndexed { i, c ->
            val fx = mutableListOf<Effect>(
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
            )
            val before = i > 0 && clips[i - 1].transAfter
            val after = i < clips.size - 1 && c.transAfter
            if (before || after) {
                val ov = BarsTransitionOverlay(
                    w, h, holdS, speed, colTop, colBottom,
                    c.durMs / 1000f, before, after
                )
                made.add(ov)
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
