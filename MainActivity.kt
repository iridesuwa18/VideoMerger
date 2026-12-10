package com.example.videomerger

import android.content.ContentValues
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
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File

class MainActivity : ComponentActivity() {

    private val clips = mutableListOf<Uri>()
    private val names = mutableListOf<String>()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var mergeBtn: Button
    private var selected = -1
    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris.forEach { clips.add(it); names.add(displayName(it)) }
            refresh()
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

        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        mergeBtn = Button(this).apply {
            text = "Merge"
            setOnClickListener { merge() }
        }

        root.addView(title)
        root.addView(add)
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(row)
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

    private fun merge() {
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
                    status.text = "Done. Saved to Movies/VideoMerger"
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
