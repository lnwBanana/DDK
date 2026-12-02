package com.getit.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.widget.VideoView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * ตัดหัว-ท้ายคลิปแบบ "ไม่เข้ารหัสใหม่" (คัดลอกข้อมูลตรง ๆ) → เร็วมาก คุณภาพเท่าเดิม
 * ข้อจำกัด: จุดเริ่มต้องเริ่มที่ keyframe ดังนั้นต้นคลิปอาจเลยไปก่อนจุดที่เลือกเล็กน้อย (ราว 0–2 วินาที)
 */
object Trim {
    fun cut(src: File, startMs: Long, endMs: Long, dst: File) {
        val ex = MediaExtractor()
        ex.setDataSource(src.absolutePath)
        val muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val map = HashMap<Int, Int>()
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    ex.selectTrack(i)
                    map[i] = muxer.addTrack(f)
                }
            }
            if (map.isEmpty()) error("ไม่พบภาพ/เสียงในไฟล์")

            val mr = MediaMetadataRetriever()
            try {
                mr.setDataSource(src.absolutePath)
                val rot = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                muxer.setOrientationHint(rot)
            } finally {
                mr.release()
            }

            muxer.start()
            started = true

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val base = ex.sampleTime.coerceAtLeast(0)

            val buf = ByteBuffer.allocate(4 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val t = ex.sampleTime
                if (t < 0 || t > endUs) break
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = (t - base).coerceAtLeast(0)
                info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                val out = map[ex.sampleTrackIndex]
                if (out != null) muxer.writeSampleData(out, buf, info)
                ex.advance()
            }
        } finally {
            try { if (started) muxer.stop() } catch (_: Exception) { }
            try { muxer.release() } catch (_: Exception) { }
            ex.release()
        }
    }
}

fun fmtMs(ms: Float): String {
    val t = (ms / 100f).toInt() // หน่วย 0.1 วินาที
    val m = t / 600
    val s = (t % 600) / 10
    val d = t % 10
    return "%d:%02d.%d".format(m, s, d)
}

/**
 * หน้าตัดช่วง: โหลดคลิป (มาตรฐาน มีเสียง) มาครั้งเดียว → ลากสองปลายเลือกช่วง → ตัดในเครื่อง
 * ไม่ต้องโหลดซ้ำตอนบันทึก (ใช้เน็ตครั้งเดียว)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrimmerScreen(
    url: String,
    item: Item,
    viaYtdlp: Boolean,
    onClose: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dir = remember { File(ctx.cacheDir, "trim") }

    var src by remember { mutableStateOf<File?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var err by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    var durMs by remember { mutableIntStateOf(0) }
    var startMs by remember { mutableFloatStateOf(0f) }
    var endMs by remember { mutableFloatStateOf(0f) }
    var playing by remember { mutableStateOf(false) }
    val vv = remember { arrayOfNulls<VideoView>(1) }

    // โหลดคลิปมาไว้ในแคช
    LaunchedEffect(Unit) {
        val r = withContext(Dispatchers.IO) {
            runCatching {
                dir.deleteRecursively(); dir.mkdirs()
                if (viaYtdlp) {
                    val files = Ytdl.download(
                        ctx, url, Mode.VIDEO_BEST, null, dir,
                        "${dir.absolutePath}/src.%(ext)s", "trim", height = 1080,
                    ) { progress = it }
                    files.firstOrNull { it.extension.lowercase() == "mp4" } ?: error("ได้ไฟล์ไม่ใช่ mp4 — ตัดช่วงไม่ได้")
                } else {
                    val f = File(dir, "src.mp4")
                    Media.download(Media.pickVideo(item.opts, 1080).url, f) { progress = it }
                    f
                }
            }
        }
        r.onSuccess { src = it }.onFailure { err = ("โหลดคลิปไม่สำเร็จ: " + Ytdl.cleanError(it.message)).take(300) + "\n" + hintFor(it.message) }
    }

    DisposableEffect(Unit) {
        onDispose {
            Ytdl.cancel("trim")
            vv[0]?.stopPlayback()
            dir.deleteRecursively()
        }
    }

    // เล่นตัวอย่างเฉพาะช่วงที่เลือก
    LaunchedEffect(playing) {
        val v = vv[0]
        if (playing && v != null) {
            v.seekTo(startMs.toInt())
            delay(150)
            v.start()
            while (playing && v.currentPosition < endMs) delay(50)
            v.pause()
            playing = false
        }
    }

    fun setRange(s0: Float, e0: Float, seekStart: Boolean) {
        val gap = 500f
        val max = durMs.toFloat()
        var s = s0.coerceIn(0f, max)
        var e = e0.coerceIn(0f, max)
        if (e - s < gap) {
            if (seekStart) s = (e - gap).coerceAtLeast(0f) else e = (s + gap).coerceAtMost(max)
        }
        playing = false
        vv[0]?.seekTo((if (seekStart) s else e).toInt())
        startMs = s
        endMs = e
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onClose) { Text("← กลับ") }
            Text("ตัดช่วง", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        }

        val f = src
        when {
            err != null -> {
                Text(err!!, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("กลับ") }
            }
            f == null -> {
                Text("กำลังโหลดคลิปมาให้ตัด… (โหลดครั้งเดียว ตัดในเครื่อง ไม่ใช้เน็ตซ้ำ)")
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().height(320.dp),
                    factory = { c ->
                        VideoView(c).apply {
                            setVideoPath(f.absolutePath)
                            setOnPreparedListener { mp ->
                                durMs = mp.duration
                                startMs = 0f
                                endMs = mp.duration.toFloat()
                                seekTo(1)
                            }
                            vv[0] = this
                        }
                    },
                )
                if (durMs > 0) {
                    RangeSlider(
                        value = startMs..endMs,
                        onValueChange = { r ->
                            val seekStart = r.start != startMs
                            setRange(r.start, r.endInclusive, seekStart)
                        },
                        valueRange = 0f..durMs.toFloat(),
                    )
                    Text(
                        "เริ่ม ${fmtMs(startMs)}   จบ ${fmtMs(endMs)}   ยาว ${fmtMs(endMs - startMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { setRange(startMs - 500f, endMs, true) }) { Text("เริ่ม −0.5") }
                        OutlinedButton(onClick = { setRange(startMs + 500f, endMs, true) }) { Text("เริ่ม +0.5") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { setRange(startMs, endMs - 500f, false) }) { Text("จบ −0.5") }
                        OutlinedButton(onClick = { setRange(startMs, endMs + 500f, false) }) { Text("จบ +0.5") }
                    }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { playing = !playing },
                    ) { Text(if (playing) "หยุดดู" else "▶ ดูเฉพาะช่วงที่เลือก") }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !saving,
                        onClick = {
                            saving = true
                            playing = false
                            scope.launch {
                                val r = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val out = File(dir, "${item.tag.ifBlank { "clip" }}_trim_${System.currentTimeMillis()}.mp4")
                                        Trim.cut(f, startMs.toLong(), endMs.toLong(), out)
                                        Store.saveFile(ctx, out)
                                    }
                                }
                                saving = false
                                r.onSuccess { onSaved(it) }
                                    .onFailure { err = "ตัดไม่สำเร็จ: ${it.message}".take(300) }
                            }
                        },
                    ) { Text(if (saving) "กำลังตัด…" else "ตัดช่วงนี้แล้วบันทึก") }
                    Text(
                        "ตัดได้เฉพาะหัว-ท้าย ไม่เข้ารหัสใหม่ (เร็ว คุณภาพเท่าเดิม) • ต้นคลิปอาจเลยไปก่อนจุดที่เลือก 0–2 วินาที",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
