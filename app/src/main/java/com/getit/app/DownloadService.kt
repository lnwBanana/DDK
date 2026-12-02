package com.getit.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var running = false
    private var doneCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotif("เตรียมโหลด…", -1f),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        val start = synchronized(lock) {
            if (running) false else { running = true; true }
        }
        if (start) scope.launch { loop() }
        return START_NOT_STICKY
    }

    private fun loop() {
        try {
            Engine.ensureInit(this)
        } catch (e: Exception) {
            // เริ่มเครื่องมือไม่ได้: ทำเครื่องหมายทุกงานที่รออยู่ว่าพัง
            while (true) {
                val j = Downloads.nextQueued() ?: break
                Downloads.update(j.id) {
                    it.copy(state = State.FAILED, message = "เริ่มเครื่องมือไม่ได้: ${e.message}")
                }
            }
        }
        while (true) {
            val job = synchronized(lock) {
                val j = Downloads.nextQueued()
                if (j == null) running = false
                j
            } ?: break
            Downloads.update(job.id) { it.copy(state = State.RUNNING, message = "กำลังโหลด…") }
            runJob(job)
        }
        if (doneCount > 0) notifyDone(doneCount)
        doneCount = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun runJob(job: Job) {
        val base = getExternalFilesDir(null) ?: cacheDir
        val work = File(base, "work/${job.id}").apply { deleteRecursively(); mkdirs() }
        try {
            Downloads.update(job.id) { it.copy(message = "ตรวจชนิดลิงก์…") }
            // ตรวจเองว่าเป็นวิดีโอ / รูป / สตอรี่ → null = ให้ yt-dlp จัดการ
            val d = job.direct
            val items = if (d != null) {
                listOf(Item(job.tag, d.url, listOf(d), job.isVideo, job.tag)) // เลือกไฟล์มาจากหน้าสไลด์แล้ว
            } else {
                Media.resolve(this, job.url, job.mode)
            }
            if (items != null) runDirect(job, items, work) else runYtDlp(job, work)
        } catch (e: Exception) {
            if (Downloads.get(job.id)?.state != State.CANCELED) {
                finish(job.id, State.FAILED, Ytdl.cleanError(e.message).ifBlank { "โหลดไม่สำเร็จ" }.take(300) + "\n" + hintFor(e.message))
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /** ทางที่ 1: ลิงก์วิดีโอทั่วไป (YouTube, TikTok วิดีโอ ฯลฯ) ผ่าน yt-dlp */
    private fun runYtDlp(job: Job, work: File) {
        val files = Ytdl.download(
            this, job.url, job.mode, job.section, work,
            "${work.absolutePath}/%(uploader|unknown)s - %(title).80s [%(id)s].%(ext)s", "job-${job.id}", height = job.height,
        ) { p ->
            if (Downloads.get(job.id)?.state == State.RUNNING) {
                Downloads.update(job.id) { it.copy(progress = p) }
                notifyProgress(job, p)
            }
        }
        if (files.isEmpty()) {
            finish(job.id, State.FAILED, "ไม่พบไฟล์ที่โหลดได้\n" + hintFor(""))
        } else {
            val names = files.map { Store.saveFile(this, it) }
            doneCount++
            finish(job.id, State.DONE, "✓ ${names.joinToString()}")
        }
    }

    /**
     * ทางที่ 2: ลิงก์ที่รู้รายการสื่อแล้ว (สตอรี่ IG, โพสต์/อัลบั้ม IG, โพสต์รูป TikTok)
     * ตัดสินใจต่อรายการตามโหมด:
     *  - อัตโนมัติ/h264 : วิดีโอ → โหลดคลิป (มีเสียง), รูป → โหลดรูปคมชัดสุด
     *  - เฉพาะรูป       : วิดีโอ → เอาแค่ภาพปก, รูป → โหลดรูป
     *  - MP3/WAV       : วิดีโอ → แยกเสียง, รูป → ข้าม
     */
    private fun runDirect(job: Job, items: List<Item>, work: File) {
        val videos = items.count { it.video }
        val summary = "พบ ${items.size} รายการ (วิดีโอ $videos, รูป ${items.size - videos})"
        Downloads.update(job.id) { it.copy(message = summary) }

        val audio = job.mode == Mode.MP3 || job.mode == Mode.WAV
        var ok = 0
        var skipped = 0
        var failed = 0
        var lastErr: String? = null

        for ((i, item) in items.withIndex()) {
            if (Downloads.get(job.id)?.state == State.CANCELED) break
            val tag = item.tag.ifBlank { "item_${i + 1}" }
            try {
                when {
                    job.mode == Mode.IMAGE_ONLY -> {
                        val u = item.thumb.ifBlank { item.opts.firstOrNull()?.url.orEmpty() }
                        if (u.isBlank()) skipped++ else { Media.save(this, Opt("img", u), tag); ok++ }
                    }
                    // วิดีโอ + (เสียงอย่างเดียว หรือ ตัดช่วง) → ส่ง URL ไฟล์ให้ yt-dlp+ffmpeg จัดการ
                    item.video && (audio || job.section != null) -> {
                        val sub = File(work, "$i").apply { mkdirs() }
                        val files = Ytdl.download(
                            this, item.opts.first().url, job.mode, job.section, sub,
                            "${sub.absolutePath}/$tag.%(ext)s", "job-${job.id}",
                        ) { }
                        if (files.isEmpty()) error("แปลงไฟล์ไม่สำเร็จ")
                        files.forEach { Store.saveFile(this, it) }
                        ok++
                    }
                    audio -> skipped++ // รูปในโหมดเสียง
                    else -> { Media.save(this, item.opts.first(), tag, item.video); ok++ }
                }
            } catch (e: Exception) {
                if (Downloads.get(job.id)?.state == State.CANCELED) break
                failed++
                lastErr = e.message
            }
            val p = (i + 1).toFloat() / items.size
            if (Downloads.get(job.id)?.state == State.RUNNING) {
                Downloads.update(job.id) { it.copy(progress = p) }
                notifyProgress(job, p)
            }
        }

        if (Downloads.get(job.id)?.state == State.CANCELED) return
        if (ok == 0) {
            error(lastErr ?: "ไม่มีรายการที่ตรงกับโหมดที่เลือก ($summary) — ลองเปลี่ยนโหมดเป็น อัตโนมัติ")
        }
        doneCount++
        val extra = buildString {
            if (skipped > 0) append("  • ข้าม $skipped")
            if (failed > 0) append("  • พลาด $failed")
        }
        finish(job.id, State.DONE, "✓ บันทึก $ok ไฟล์ → Download/GetIt$extra")
    }

    private fun finish(id: Long, state: State, msg: String) {
        if (Downloads.get(id)?.state == State.CANCELED) return
        Downloads.update(id) {
            it.copy(state = state, message = msg, progress = if (state == State.DONE) 1f else it.progress)
        }
    }

    // ------------------------------------------------------------ notifications
    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "การโหลด", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotif(text: String, progress: Float): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("GetIt")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (progress >= 0f) b.setProgress(100, (progress * 100).toInt(), false)
        else b.setProgress(0, 0, true)
        return b.build()
    }

    private fun notifyProgress(job: Job, p: Float) {
        val left = Downloads.jobs.value.count { it.state == State.QUEUED }
        val text = "กำลังโหลด ${(p * 100).toInt()}%" + if (left > 0) "  (รออีก $left)" else ""
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotif(text, p))
    }

    private fun notifyDone(n: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        val notif = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("GetIt")
            .setContentText("โหลดเสร็จ $n ไฟล์ → Download/GetIt")
            .setAutoCancel(true)
            .build()
        nm.notify(DONE_ID, notif)
    }

    override fun onDestroy() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "dl"
        private const val NOTIF_ID = 1
        private const val DONE_ID = 2
        private val MEDIA_EXT = setOf(
            "mp4", "mkv", "webm", "mov", "mp3", "wav", "m4a", "opus",
            "jpg", "jpeg", "png", "webp", "gif",
        )
    }
}
