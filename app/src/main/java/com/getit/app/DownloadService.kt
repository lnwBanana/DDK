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
        val procId = "job-${job.id}"
        try {
            val req = YoutubeDLRequest(job.url)
            req.addOption("--no-playlist")
            req.addOption("--no-mtime")
            req.addOption("-o", "${work.absolutePath}/%(uploader|unknown)s - %(title).80s [%(id)s].%(ext)s")
            val cookies = File(filesDir, "cookies.txt")
            if (cookies.exists()) req.addOption("--cookies", cookies.absolutePath)
            when (job.mode) {
                Mode.VIDEO_BEST -> {
                    req.addOption("-f", "bv*+ba/b")
                    req.addOption("--merge-output-format", "mp4/mkv")
                }
                Mode.VIDEO_H264 -> {
                    req.addOption("-S", "vcodec:h264,res,acodec:m4a")
                    req.addOption("--merge-output-format", "mp4")
                }
                Mode.MP3 -> {
                    req.addOption("-x")
                    req.addOption("--audio-format", "mp3")
                    req.addOption("--audio-quality", "0")
                }
                Mode.WAV -> {
                    req.addOption("-x")
                    req.addOption("--audio-format", "wav")
                }
            }
            job.section?.let {
                req.addOption("--download-sections", "*$it")
                req.addOption("--force-keyframes-at-cuts")
            }

            YoutubeDL.getInstance().execute(req, procId) { progress, _, _ ->
                val p = progress.coerceIn(0f, 100f) / 100f
                if (Downloads.get(job.id)?.state == State.RUNNING) {
                    Downloads.update(job.id) { it.copy(progress = p) }
                    notifyProgress(job, p)
                }
            }

            val files = work.listFiles()?.filter {
                it.isFile && it.extension.lowercase() in MEDIA_EXT &&
                    !Regex("\\.f\\d+\\.").containsMatchIn(it.name)
            }.orEmpty()
            if (files.isEmpty()) {
                finish(job.id, State.FAILED, "ไม่พบไฟล์ที่โหลดได้\n" + hintFor(""))
            } else {
                val names = files.map { saveToDownloads(it) }
                doneCount++
                finish(job.id, State.DONE, "✓ ${names.joinToString()}")
            }
        } catch (e: Exception) {
            if (Downloads.get(job.id)?.state != State.CANCELED) {
                finish(job.id, State.FAILED, (e.message ?: "โหลดไม่สำเร็จ").take(300) + "\n" + hintFor(e.message))
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun finish(id: Long, state: State, msg: String) {
        if (Downloads.get(id)?.state == State.CANCELED) return
        Downloads.update(id) {
            it.copy(state = state, message = msg, progress = if (state == State.DONE) 1f else it.progress)
        }
    }

    /** คัดลอกไฟล์เข้า Download/GetIt ผ่าน MediaStore (ไม่ต้องขอสิทธิ์ที่เก็บไฟล์) */
    private fun saveToDownloads(file: File): String {
        val mime = when (file.extension.lowercase()) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/x-wav"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/ogg"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GetIt")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("สร้างไฟล์ในโฟลเดอร์ดาวน์โหลดไม่ได้")
        resolver.openOutputStream(uri)!!.use { out ->
            file.inputStream().use { it.copyTo(out) }
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return file.name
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
