package com.getit.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.VideoView
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Composition
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
 * ตัดแบบ "เป๊ะ": ใช้ Media3 Transformer ตัดตรงตามเวลาที่เลือก (ระดับเฟรม)
 * เปิดโหมดเพิ่มประสิทธิภาพการตัด → เข้ารหัสใหม่เฉพาะช่วงหัวคลิปจนถึง keyframe ถัดไป ที่เหลือคัดลอกตรง ๆ
 * ไม่บังคับ codec ปลายทาง (ใช้ตามไฟล์ต้นฉบับ) เพราะบังคับ codec อื่นจะทำให้ใช้โหมดเร็วไม่ได้ ต้องเข้ารหัสใหม่ทั้งคลิป
 * ถ้าโหมดเร็วใช้ไม่ได้กับไฟล์นั้น Transformer จะถอยไปเข้ารหัสใหม่ทั้งคลิปเอง (ช้ากว่าแต่ยังเป๊ะ)
 */
@androidx.annotation.OptIn(UnstableApi::class)
object Exact {
    suspend fun cut(ctx: Context, src: File, startMs: Long, endMs: Long, dst: File, onProgress: (Float) -> Unit) {
        suspendCancellableCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            var transformer: Transformer? = null
            var finished = false
            main.post {
                try {
                    val clip = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                        .setEndPositionMs(endMs)
                        .build()
                    val mi = MediaItem.Builder()
                        .setUri(Uri.fromFile(src))
                        .setClippingConfiguration(clip)
                        .build()
                    val t = Transformer.Builder(ctx)
                        .experimentalSetTrimOptimizationEnabled(true)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                finished = true
                                if (cont.isActive) cont.resume(Unit)
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                finished = true
                                if (cont.isActive) cont.resumeWithException(exportException)
                            }
                        })
                        .build()
                    transformer = t
                    t.start(EditedMediaItem.Builder(mi).build(), dst.absolutePath)
                    val holder = ProgressHolder()
                    val poll = object : Runnable {
                        override fun run() {
                            if (finished) return
                            if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                            main.postDelayed(this, 300)
                        }
                    }
                    main.postDelayed(poll, 300)
                } catch (e: Exception) {
                    finished = true
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
            cont.invokeOnCancellation { main.post { try { transformer?.cancel() } catch (_: Exception) { } } }
        }
    }
}

/**
 * อ่านเสียงในไฟล์เป็น "คลื่นเสียง": ถอดรหัสเป็น PCM แล้วเก็บค่าสูงสุดทุก ๆ 20 มิลลิวินาที
 * คืน null ถ้าไฟล์ไม่มีแทร็กเสียง
 */
object Wave {
    const val BUCKET_MS = 20

    fun peaks(file: File): FloatArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(file.absolutePath)
            var track = -1
            for (i in 0 until ex.trackCount) {
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i; break
                }
            }
            if (track < 0) return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            var channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()

            val out = ArrayList<Float>(4096)
            var bucketFrames = rate * BUCKET_MS / 1000
            var frames = 0
            var curMax = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val ii = c.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = c.getInputBuffer(ii)!!
                        val n = ex.readSampleData(ib, 0)
                        if (n < 0) {
                            c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    val ob = c.getOutputBuffer(oi)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val n = sb.remaining()
                        val ch = max(1, channels)
                        var i = 0
                        while (i + ch <= n) {
                            var m = 0
                            for (k in 0 until ch) {
                                val s = abs(sb.get(i + k).toInt())
                                if (s > m) m = s
                            }
                            i += ch
                            if (m > curMax) curMax = m
                            frames++
                            if (frames >= bucketFrames) {
                                out.add(curMax / 32768f)
                                curMax = 0
                                frames = 0
                            }
                        }
                    }
                    c.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = c.outputFormat
                    if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        rate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        bucketFrames = rate * BUCKET_MS / 1000
                    }
                }
            }
            if (frames > 0) out.add(curMax / 32768f)
            if (out.isEmpty()) return FloatArray(0)

            // ปรับระดับให้เต็มความสูง + ดึงเสียงเบาให้เห็นชัดขึ้นนิดหน่อย
            var top = 0f
            for (v in out) if (v > top) top = v
            if (top < 0.001f) top = 1f
            return FloatArray(out.size) { Math.pow((out[it] / top).toDouble(), 0.7).toFloat() }
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            ex.release()
        }
    }
}

// ---------- ไทม์ไลน์แบบ CapCut ----------

private const val RULER_H = 22f
private const val VIDEO_H = 64f
private const val ROW_GAP = 8f
private const val AUDIO_H = 44f
private const val TIMELINE_H = RULER_H + VIDEO_H + ROW_GAP + AUDIO_H + 6f
private const val MIN_GAP_MS = 500f

private enum class Drag { SCRUB, START, END }

private fun fmtTick(sec: Float): String {
    val whole = sec.toInt()
    val half = sec - whole > 0.01f
    return "%d:%02d%s".format(whole / 60, whole % 60, if (half) ".5" else "")
}

/**
 * ไทม์ไลน์: หัวเล่น (เส้นขาว) อยู่กลางจอ ลากไทม์ไลน์เพื่อเลื่อนเวลา, ลากแท่งขาวซ้าย/ขวาเพื่อตัดหัว-ท้าย,
 * บีบสองนิ้วเพื่อซูม แถวบนเป็นเฟรมภาพต่อเนื่อง แถวล่างเป็นคลื่นเสียง
 */
@Composable
private fun Timeline(
    durMs: Int,
    posMs: Float,
    startMs: Float,
    endMs: Float,
    pps: Float,
    aspect: Float,
    thumbs: Map<Int, ImageBitmap>,
    thumbStepMs: Int,
    peaks: FloatArray?,
    label: String,
    onTouchDown: () -> Unit,
    onZoom: (Float) -> Unit,
    onScrubBy: (Float) -> Unit,
    onFling: (Float) -> Unit,
    onTrim: (Boolean, Float) -> Unit,
    onTrimEnd: (Boolean) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val curPos by rememberUpdatedState(posMs)
    val curStart by rememberUpdatedState(startMs)
    val curEnd by rememberUpdatedState(endMs)
    val curPps by rememberUpdatedState(pps)
    val cbDown by rememberUpdatedState(onTouchDown)
    val cbZoom by rememberUpdatedState(onZoom)
    val cbScrub by rememberUpdatedState(onScrubBy)
    val cbFling by rememberUpdatedState(onFling)
    val cbTrim by rememberUpdatedState(onTrim)
    val cbTrimEnd by rememberUpdatedState(onTrimEnd)

    val tickStyle = remember { TextStyle(color = Color(0xFF9A9A9A), fontSize = 10.sp) }
    val labelStyle = remember { TextStyle(color = Color.White, fontSize = 11.sp) }
    val steps = remember { floatArrayOf(0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f, 600f) }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(TIMELINE_H.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    cbDown()
                    val d = density
                    val cx = size.width / 2f
                    val handleW = 14f * d
                    val slop = 30f * d
                    fun pxs() = curPps * d
                    fun xOf(t: Float) = cx + (t - curPos) / 1000f * pxs()

                    val vTop = RULER_H * d
                    val vBot = vTop + VIDEO_H * d
                    val inVideo = down.position.y in (vTop - 6f * d)..(vBot + 6f * d)
                    val sx = xOf(curStart)
                    val ex = xOf(curEnd)
                    val nearS = inVideo && abs(down.position.x - (sx - handleW / 2f)) < slop
                    val nearE = inVideo && abs(down.position.x - (ex + handleW / 2f)) < slop
                    val mode = when {
                        nearS && nearE -> if (down.position.x < (sx + ex) / 2f) Drag.START else Drag.END
                        nearS -> Drag.START
                        nearE -> Drag.END
                        else -> Drag.SCRUB
                    }

                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var pinched = false
                    while (true) {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            pinched = true
                            val z = ev.calculateZoom()
                            if (z != 1f) cbZoom(z)
                            ev.changes.forEach { it.consume() }
                            continue
                        }
                        if (pinched) {
                            ev.changes.forEach { it.consume() }
                            continue
                        }
                        val c = pressed[0]
                        when (mode) {
                            Drag.SCRUB -> {
                                val dx = c.position.x - c.previousPosition.x
                                cbScrub(-dx / pxs() * 1000f)
                                tracker.addPosition(c.uptimeMillis, c.position)
                            }
                            Drag.START, Drag.END -> {
                                val t = curPos + (c.position.x - cx) / pxs() * 1000f
                                cbTrim(mode == Drag.START, t)
                            }
                        }
                        c.consume()
                    }
                    if (!pinched) {
                        if (mode == Drag.SCRUB) {
                            val v = tracker.calculateVelocity().x
                            if (abs(v) > 200f) cbFling(v)
                        } else {
                            cbTrimEnd(mode == Drag.START)
                        }
                    }
                }
            },
    ) {
        val d = density
        val pxs = pps * d
        val w = size.width
        val cx = w / 2f
        val x0 = cx - posMs / 1000f * pxs
        val xEnd = x0 + durMs / 1000f * pxs
        fun xOf(t: Float) = x0 + t / 1000f * pxs

        val vTop = RULER_H * d
        val vH = VIDEO_H * d
        val aTop = vTop + vH + ROW_GAP * d
        val aH = AUDIO_H * d

        // ไม้บรรทัดเวลา
        val stepS = steps.firstOrNull { it * pxs >= 64f * d } ?: 600f
        val tL = max(0f, (0f - x0) / pxs)
        val tR = min(durMs / 1000f, (w - x0) / pxs)
        var k = floor(tL / stepS).toInt()
        val kMax = floor(tR / stepS).toInt()
        while (k <= kMax) {
            val sec = k * stepS
            val x = x0 + sec * pxs
            val tl = measurer.measure(fmtTick(sec), tickStyle)
            drawText(tl, topLeft = Offset(x - tl.size.width / 2f, 2f * d))
            drawCircle(Color(0xFF6A6A6A), radius = 1.5f * d, center = Offset(x + stepS * pxs / 2f, RULER_H * d / 2f))
            k++
        }

        // แถวภาพ: เฟรมต่อเนื่อง
        drawRect(Color(0xFF262626), Offset(x0, vTop), Size(max(0f, xEnd - x0), vH))
        val tileW = vH * aspect
        clipRect(left = max(x0, 0f), top = vTop, right = min(xEnd, w), bottom = vTop + vH) {
            val k0 = max(0, floor((0f - x0) / tileW).toInt())
            val k1 = floor((w - x0) / tileW).toInt()
            for (n in k0..k1) {
                val left = x0 + n * tileW
                val tMid = ((left + tileW / 2f - x0) / pxs * 1000f).coerceIn(0f, durMs.toFloat())
                val idx = (tMid / thumbStepMs).roundToInt()
                var img: ImageBitmap? = null
                var j = idx
                while (j >= 0 && img == null && idx - j < 40) {
                    img = thumbs[j]
                    j--
                }
                if (img != null) {
                    drawImage(
                        img,
                        dstOffset = IntOffset(left.roundToInt(), vTop.roundToInt()),
                        dstSize = IntSize(ceil(tileW).toInt() + 1, vH.roundToInt()),
                    )
                }
            }
        }

        // แถวเสียง: คลื่นเสียง
        drawRoundRect(Color(0xFF2B4A52), Offset(x0, aTop), Size(max(0f, xEnd - x0), aH), CornerRadius(6f * d))
        clipRect(left = max(x0, 0f), top = aTop, right = min(xEnd, w), bottom = aTop + aH) {
            when {
                peaks == null -> {
                    val tl = measurer.measure("กำลังอ่านคลื่นเสียง…", labelStyle)
                    drawText(tl, topLeft = Offset(max(x0, 0f) + 10f * d, aTop + (aH - tl.size.height) / 2f))
                }
                peaks.isEmpty() -> {
                    val tl = measurer.measure("คลิปนี้ไม่มีเสียง", labelStyle)
                    drawText(tl, topLeft = Offset(max(x0, 0f) + 10f * d, aTop + (aH - tl.size.height) / 2f))
                }
                else -> {
                    val barStep = 3f * d
                    val barW = 2f * d
                    val msPerBar = barStep / pxs * 1000f
                    val first = max(0, floor((0f - x0) / barStep).toInt())
                    val last = floor((min(w, xEnd) - x0) / barStep).toInt()
                    val col = Color(0xFF00B8D4)
                    for (n in first..last) {
                        val t = n * msPerBar
                        val b0 = (t / Wave.BUCKET_MS).toInt()
                        if (b0 >= peaks.size) break
                        val b1 = min(min(((t + msPerBar) / Wave.BUCKET_MS).toInt(), peaks.size - 1), b0 + 300)
                        var m = 0f
                        var b = b0
                        while (b <= b1) {
                            if (peaks[b] > m) m = peaks[b]
                            b++
                        }
                        val h = max(2f * d, m * aH * 0.86f)
                        drawRect(col, Offset(x0 + n * barStep, aTop + (aH - h) / 2f), Size(barW, h))
                    }
                    val tl = measurer.measure(label, labelStyle)
                    drawText(tl, topLeft = Offset(max(x0, 0f) + 8f * d, aTop + 3f * d))
                }
            }
        }

        // ทำให้ช่วงที่จะถูกตัดทิ้งมืดลง
        val sx = xOf(startMs)
        val ex = xOf(endMs)
        val dim = Color(0x99000000)
        for ((top, h) in listOf(vTop to vH, aTop to aH)) {
            drawRect(dim, Offset(x0, top), Size(max(0f, sx - x0), h))
            drawRect(dim, Offset(ex, top), Size(max(0f, xEnd - ex), h))
        }

        // กรอบสีขาว + แท่งจับซ้าย/ขวา
        val white = Color.White
        val bw = 3f * d
        val hw = 14f * d
        drawRect(white, Offset(sx, vTop), Size(max(0f, ex - sx), bw))
        drawRect(white, Offset(sx, vTop + vH - bw), Size(max(0f, ex - sx), bw))
        drawRoundRect(white, Offset(sx - hw, vTop), Size(hw, vH), CornerRadius(5f * d))
        drawRoundRect(white, Offset(ex, vTop), Size(hw, vH), CornerRadius(5f * d))
        val grip = Color(0xFF8A8A8A)
        drawLine(grip, Offset(sx - hw / 2f, vTop + vH * 0.3f), Offset(sx - hw / 2f, vTop + vH * 0.7f), strokeWidth = 2f * d)
        drawLine(grip, Offset(ex + hw / 2f, vTop + vH * 0.3f), Offset(ex + hw / 2f, vTop + vH * 0.7f), strokeWidth = 2f * d)

        // หัวเล่น
        drawLine(white, Offset(cx, 0f), Offset(cx, size.height), strokeWidth = 2f * d)
    }
}

/**
 * หน้าตัดช่วง: โหลดคลิป (มาตรฐาน มีเสียง) มาครั้งเดียว → ตัดด้วยไทม์ไลน์ → ตัดในเครื่อง
 * ไม่ต้องโหลดซ้ำตอนบันทึก (ใช้เน็ตครั้งเดียว)
 */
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
    val density = ctx.resources.displayMetrics.density
    val screenDp = LocalConfiguration.current.screenWidthDp

    var src by remember { mutableStateOf<File?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var err by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var exactMode by remember { mutableStateOf(true) }
    var cutProgress by remember { mutableFloatStateOf(0f) }

    var durMs by remember { mutableIntStateOf(0) }
    var startMs by remember { mutableFloatStateOf(0f) }
    var endMs by remember { mutableFloatStateOf(0f) }
    var posMs by remember { mutableFloatStateOf(0f) }
    var pps by remember { mutableFloatStateOf(60f) }
    var playing by remember { mutableStateOf(false) }
    var aspect by remember { mutableFloatStateOf(0.56f) }
    var peaks by remember { mutableStateOf<FloatArray?>(null) }
    val thumbs = remember { mutableStateMapOf<Int, ImageBitmap>() }
    val thumbStep = remember(durMs) { max(250, durMs / 120) }
    val vv = remember { arrayOfNulls<VideoView>(1) }
    val lastSeek = remember { floatArrayOf(-1000f) }
    var flingJob by remember { mutableStateOf<Job?>(null) }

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

    // ซูมเริ่มต้น: ให้เห็นทั้งคลิปพอดี ๆ (คลิปยาวมากจะไม่เล็กเกินไป)
    LaunchedEffect(durMs) {
        if (durMs > 0) pps = ((screenDp * 0.8f) / (durMs / 1000f)).coerceIn(14f, 120f)
    }

    // เฟรมภาพสำหรับแถบภาพ (ทยอยโหลด)
    LaunchedEffect(src, durMs) {
        val f = src ?: return@LaunchedEffect
        if (durMs <= 0) return@LaunchedEffect
        thumbs.clear()
        val mr = MediaMetadataRetriever()
        try {
            val th = 160
            val tw = withContext(Dispatchers.IO) {
                mr.setDataSource(f.absolutePath)
                val vw = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 16
                val vh = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 9
                val rot = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val a = (if (rot == 90 || rot == 270) vh.toFloat() / vw else vw.toFloat() / vh).coerceIn(0.4f, 2.2f)
                aspect = a
                (th * a).toInt().coerceAtLeast(16)
            }
            val n = durMs / thumbStep + 1
            for (i in 0 until n) {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        mr.getScaledFrameAtTime(i * thumbStep * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tw, th)
                    }.getOrNull()
                }
                if (bmp != null) thumbs[i] = bmp.asImageBitmap()
            }
        } finally {
            try { mr.release() } catch (_: Exception) { }
        }
    }

    // คลื่นเสียง
    LaunchedEffect(src) {
        val f = src ?: return@LaunchedEffect
        peaks = withContext(Dispatchers.IO) { runCatching { Wave.peaks(f) }.getOrNull() ?: FloatArray(0) }
    }

    // เล่นตัวอย่างเฉพาะช่วงที่เลือก (หัวเล่นวิ่งตามเวลาจริง)
    LaunchedEffect(playing) {
        val v = vv[0] ?: return@LaunchedEffect
        if (!playing) {
            v.pause()
            return@LaunchedEffect
        }
        if (posMs < startMs || posMs >= endMs - 50f) {
            posMs = startMs
            v.seekTo(startMs.toInt())
            delay(150)
        } else {
            v.seekTo(posMs.toInt())
            delay(150)
        }
        v.start()
        var waited = 0
        while (playing) {
            val p = v.currentPosition.toFloat()
            if (p >= endMs) break
            if (!v.isPlaying && waited > 400) break
            if (p >= posMs - 100f) posMs = p
            waited += 30
            delay(30)
        }
        v.pause()
        if (playing) posMs = min(endMs, durMs.toFloat())
        playing = false
    }

    fun scrubBy(deltaMs: Float) {
        playing = false
        val np = (posMs + deltaMs).coerceIn(0f, durMs.toFloat())
        posMs = np
        if (abs(np - lastSeek[0]) > 40f) {
            vv[0]?.seekTo(np.toInt())
            lastSeek[0] = np
        }
    }

    fun seekTo(ms: Float) {
        posMs = ms
        lastSeek[0] = ms
        vv[0]?.seekTo(ms.toInt())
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
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    factory = { c ->
                        VideoView(c).apply {
                            setVideoPath(f.absolutePath)
                            setOnPreparedListener { mp ->
                                durMs = mp.duration
                                startMs = 0f
                                endMs = mp.duration.toFloat()
                                posMs = 0f
                                seekTo(1)
                            }
                            vv[0] = this
                        }
                    },
                )
                if (durMs > 0) {
                    // แถบควบคุม: เล่น / เวลา / ซูม
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(onClick = { playing = !playing }) { Text(if (playing) "⏸ หยุด" else "▶ เล่น") }
                        Text(
                            "${fmtMs(posMs)} / ${fmtMs(durMs.toFloat())}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).padding(top = 12.dp),
                        )
                        OutlinedButton(onClick = { pps = (pps * 0.7f).coerceIn(4f, 400f) }) { Text("−") }
                        OutlinedButton(onClick = { pps = (pps * 1.4f).coerceIn(4f, 400f) }) { Text("+") }
                    }

                    Timeline(
                        durMs = durMs,
                        posMs = posMs,
                        startMs = startMs,
                        endMs = endMs,
                        pps = pps,
                        aspect = aspect,
                        thumbs = thumbs,
                        thumbStepMs = thumbStep,
                        peaks = peaks,
                        label = "เสียงจากคลิป",
                        onTouchDown = { flingJob?.cancel() },
                        onZoom = { z -> pps = (pps * z).coerceIn(4f, 400f) },
                        onScrubBy = { scrubBy(it) },
                        onFling = { v ->
                            flingJob = scope.launch {
                                var last = 0f
                                AnimationState(0f, v).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                                    val delta = value - last
                                    last = value
                                    scrubBy(-delta / (pps * density) * 1000f)
                                }
                            }
                        },
                        onTrim = { isStart, t ->
                            playing = false
                            if (isStart) {
                                startMs = t.coerceIn(0f, max(0f, endMs - MIN_GAP_MS))
                                vv[0]?.seekTo(startMs.toInt())
                            } else {
                                endMs = t.coerceIn(min(durMs.toFloat(), startMs + MIN_GAP_MS), durMs.toFloat())
                                vv[0]?.seekTo(endMs.toInt())
                            }
                        },
                        onTrimEnd = { isStart -> seekTo(if (isStart) startMs else endMs) },
                    )

                    Text(
                        "เริ่ม ${fmtMs(startMs)}   จบ ${fmtMs(endMs)}   ยาว ${fmtMs(endMs - startMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                playing = false
                                startMs = posMs.coerceIn(0f, max(0f, endMs - MIN_GAP_MS))
                            },
                        ) { Text("✂ เริ่มตรงหัวเล่น") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                playing = false
                                endMs = posMs.coerceIn(min(durMs.toFloat(), startMs + MIN_GAP_MS), durMs.toFloat())
                            },
                        ) { Text("✂ จบตรงหัวเล่น") }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Switch(checked = exactMode, onCheckedChange = { exactMode = it }, enabled = !saving)
                        Text(
                            if (exactMode) "ตัดเป๊ะ (ตรงเฟรม) — ช้ากว่านิดหน่อย" else "ตัดเร็ว (ไม่เข้ารหัสใหม่) — ต้นคลิปอาจเลยไป 0–2 วินาที",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).padding(top = 12.dp),
                        )
                    }
                    if (saving && exactMode) {
                        LinearProgressIndicator(progress = { cutProgress }, modifier = Modifier.fillMaxWidth())
                    }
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
                                        if (exactMode) {
                                            cutProgress = 0f
                                            Exact.cut(ctx, f, startMs.toLong(), endMs.toLong(), out) { cutProgress = it }
                                        } else {
                                            Trim.cut(f, startMs.toLong(), endMs.toLong(), out)
                                        }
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
                        "ลากไทม์ไลน์เพื่อเลื่อน • ลากแท่งขาวซ้าย/ขวาเพื่อตัดหัว-ท้าย • บีบสองนิ้วเพื่อซูม\n" +
                            "โหมดตัดเป๊ะจะเข้ารหัสใหม่เฉพาะช่วงหัวคลิป ที่เหลือคัดลอกตรง ๆ จึงยังคุณภาพดีและไม่ช้ามาก",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
