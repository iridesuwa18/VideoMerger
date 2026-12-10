package com.example.videomerger

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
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

/**
 * Sports-style transition: 5 slanted bars drop in from the top (left to right, one by one),
 * then 5 rise in from the bottom (left to right). They interlock and cover the screen,
 * hold, then all leave together while zooming. The clip cut happens while covered.
 */
class BarsTransitionOverlay(
    private val boundariesUs: List<Long>,
    videoW: Int,
    videoH: Int,
    private val holdS: Float,         // seconds the screen stays fully covered
    speed: Float,                     // 1.0 = normal, 2.0 = twice as fast
    private val colorTop: Int,
    private val colorBottom: Int
) : BitmapOverlay() {

    private val barDur = 0.35f / speed     // each bar's slide-in
    private val stagger = 0.08f / speed    // delay between bars in a group
    private val groupGap = 0.5f / speed    // delay before the bottom group starts
    private val exitLen = 0.7f / speed     // zoom-out length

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

    // diagnostics, shown after export
    @Volatile var calls = 0
    @Volatile var drawn = 0
    @Volatile var minPtUs = Long.MAX_VALUE
    @Volatile var maxPtUs = Long.MIN_VALUE

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        calls++
        if (presentationTimeUs < minPtUs) minPtUs = presentationTimeUs
        if (presentationTimeUs > maxPtUs) maxPtUs = presentationTimeUs
        val t = relTime(presentationTimeUs) ?: return empty
        drawn++
        flip = 1 - flip
        val bmp = frames[flip]
        bmp.eraseColor(Color.TRANSPARENT)
        draw(canvases[flip], t)
        return bmp
    }

    private fun relTime(ptUs: Long): Float? {
        val lo = -(holdS / 2 + entryLen) - 0.05f
        val hi = holdS / 2 + exitLen + 0.05f
        for (b in boundariesUs) {
            val t = (ptUs - b) / 1_000_000f
            if (t in lo..hi) return t
        }
        return null
    }

    private fun easeOut(p: Float): Float { val q = 1f - p; return 1f - q * q * q }
    private fun easeIn(p: Float): Float = p * p * p

    private fun draw(c: Canvas, t: Float) {
        val w = bw.toFloat()
        val h = bh.toFloat()
        val s = h * 0.21f                         // slant (horizontal shear across full height)
        val sw = (w + s + 8f) / 10f               // width of one bar column
        val e0 = -holdS / 2 - entryLen            // when the first bar starts moving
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

class MainActivity : ComponentActivity() {

    private val clips = mutableListOf<Uri>()
    private val names = mutableListOf<String>()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var mergeBtn: Button
    private lateinit var fancy: CheckBox
    private lateinit var opts: LinearLayout
    private var overlayRef: BarsTransitionOverlay? = null
    private var cuts = ""
    private var holdS = 1.5f
    private var speed = 1.0f
    private var colTop = 0xFF0B1F3A.toInt()
    private var colBottom = 0xFFE63946.toInt()
    private val palette = intArrayOf(
        0xFF0B1F3A.toInt(), 0xFFE63946.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt(),
        0xFFFFC107.toInt(), 0xFF2E7D32.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt()
    )
    private var selected = -1
    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris.forEach { clips.add(it); names.add(displayName(it)) }
            refresh()
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun slider(label: String, max: Int, start: Int, fmt: (Int) -> String, onChange: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val text = TextView(this).apply { this.text = label + fmt(start) }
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

    private fun swatchRow(label: String, initial: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply { text = label; minWidth = dp(90) })
        val views = mutableListOf<View>()
        var current = initial
        fun restyle() {
            views.forEachIndexed { i, v ->
                val sel = palette[i] == current
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette[i])
                    setStroke(dp(if (sel) 3 else 1), if (sel) 0xFFFF9800.toInt() else 0xFF888888.toInt())
                }
            }
        }
        palette.forEach { c ->
            val v = View(this)
            v.setOnClickListener { current = c; onPick(c); restyle() }
            val lp = LinearLayout.LayoutParams(dp(30), dp(30)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            row.addView(v, lp)
            views.add(v)
        }
        restyle()
        return row
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        val title = TextView(this).apply { text = "Video Merger"; textSize = 24f }
        val add = Button(this).apply {
            text = "Add videos"
            setOnClickListener { picker.launch(arrayOf("video/*")) }
        }

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_single_choice, names)
        list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> selected = pos }
        }

        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun small(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
        row.addView(small("Up") { move(-1) })
        row.addView(small("Down") { move(1) })
        row.addView(small("Remove") { remove() })

        fancy = CheckBox(this).apply {
            text = "Slanted bars transition"
            isChecked = true
        }
        opts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        opts.addView(slider("Cover time: ", 35, 10, { "%.1fs".format(0.5f + it * 0.1f) }) { holdS = 0.5f + it * 0.1f })
        opts.addView(slider("Speed: ", 15, 5, { "%.1fx".format(0.5f + it * 0.1f) }) { speed = 0.5f + it * 0.1f })
        opts.addView(swatchRow("Top bars", colTop) { colTop = it })
        opts.addView(swatchRow("Bottom bars", colBottom) { colBottom = it })
        fancy.setOnCheckedChangeListener { _, on -> opts.visibility = if (on) View.VISIBLE else View.GONE }

        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        mergeBtn = Button(this).apply {
            text = "Merge"
            setOnClickListener { merge() }
        }

        root.addView(title)
        root.addView(add)
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(row)
        root.addView(fancy)
        root.addView(opts)
        root.addView(status)
        root.addView(mergeBtn)
        setContentView(root)
    }

    private fun refresh() {
        adapter.notifyDataSetChanged()
        if (selected in names.indices) list.setItemChecked(selected, true) else {
            selected = -1
            list.clearChoices()
        }
    }

    private fun move(delta: Int) {
        val to = selected + delta
        if (selected !in clips.indices || to !in clips.indices) return
        clips.add(to, clips.removeAt(selected))
        names.add(to, names.removeAt(selected))
        selected = to
        refresh()
    }

    private fun remove() {
        if (selected !in clips.indices) return
        clips.removeAt(selected)
        names.removeAt(selected)
        selected = -1
        refresh()
    }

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
        val o = overlayRef ?: return "\nTransition: off"
        val range = if (o.calls == 0) "none" else
            "%.1f-%.1fs".format(o.minPtUs / 1e6, o.maxPtUs / 1e6)
        return "\nTransition: calls=${o.calls}, drawn=${o.drawn}, times=$range, cuts at [$cuts]"
    }

    private fun merge() {
        overlayRef = null
        if (clips.size < 2) {
            Toast.makeText(this, "Add at least 2 videos", Toast.LENGTH_SHORT).show()
            return
        }
        val (w, h) = targetSize(clips[0])
        val effects = Effects(
            emptyList(),
            listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
        )
        val items = clips.map {
            EditedMediaItem.Builder(MediaItem.fromUri(it)).setEffects(effects).build()
        }
        val builder = Composition.Builder(EditedMediaItemSequence(items))

        if (fancy.isChecked) {
            val boundaries = mutableListOf<Long>()
            var acc = 0L
            for (i in 0 until clips.size - 1) {
                acc += durationMs(clips[i])
                boundaries.add(acc * 1000L)
            }
            val overlay = BarsTransitionOverlay(boundaries, w, h, holdS, speed, colTop, colBottom)
            overlayRef = overlay
            cuts = boundaries.joinToString { "%.1f".format(it / 1e6) }
            builder.setEffects(
                Effects(
                    emptyList(),
                    listOf<Effect>(OverlayEffect(ImmutableList.of<TextureOverlay>(overlay)))
                )
            )
        }
        val composition = builder.build()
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
