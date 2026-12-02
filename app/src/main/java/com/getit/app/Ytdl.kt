package com.getit.app

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File

/** ตัวช่วยเรียก yt-dlp (ใช้ร่วมกันระหว่างคิวโหลดกับตัวตัดช่วง) */
object Ytdl {
    private val MEDIA_EXT = setOf(
        "mp4", "mkv", "webm", "mov", "mp3", "wav", "m4a", "opus",
        "jpg", "jpeg", "png", "webp", "gif",
    )

    @Volatile
    private var triedUpdate = false

    /**
     * เว็บอย่าง TikTok/IG/YouTube เปลี่ยนระบบบ่อย → ถ้าพังเพราะ extractor เก่า
     * อัปเดต yt-dlp ให้เองหนึ่งครั้ง (ต่อการเปิดแอป) แล้วลองใหม่
     */
    private fun <T> withRetry(ctx: Context, block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            val t = (e.message ?: "").lowercase()
            val stale = listOf("unable to extract", "impersonat", "extractor", "403", "nonetype")
            if (!triedUpdate && stale.any { it in t }) {
                triedUpdate = true
                Engine.updateYtDlp(ctx)
                block()
            } else {
                throw e
            }
        }

    /** yt-dlp พ่นคำเตือนก่อน error จริง → ตัดคำเตือนทิ้ง เหลือบรรทัด ERROR ท้ายสุดให้อ่านรู้เรื่อง */
    fun cleanError(msg: String?): String {
        val lines = (msg ?: "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errs = lines.filter { it.startsWith("ERROR", ignoreCase = true) }
        val pick = errs.ifEmpty { lines.filterNot { it.startsWith("WARNING", ignoreCase = true) } }.ifEmpty { lines }
        return pick.takeLast(3).joinToString("\n")
    }

    private fun cookiesOpt(ctx: Context, req: YoutubeDLRequest, url: String = "") {
        val cookies = File(ctx.filesDir, "cookies.txt")
        if (cookies.exists()) req.addOption("--cookies", cookies.absolutePath)
        // ล็อกอิน IG ในแอปไว้ → ใช้ User-Agent เดียวกับตอนล็อกอิน ไม่งั้น IG อาจไม่ยอมรับ session
        if ("instagram.com" in url.lowercase()) {
            IgSession.userAgent(ctx)?.let { req.addOption("--user-agent", it) }
        }
    }

    /** ข้อมูลของลิงก์ (ชื่อ ภาพปก ความยาว) โดยยังไม่โหลดไฟล์ */
    fun info(ctx: Context, url: String): JSONObject {
        Engine.ensureInit(ctx)
        val req = YoutubeDLRequest(url).apply {
            addOption("-J"); addOption("-q"); addOption("--no-warnings"); addOption("--no-playlist")
        }
        cookiesOpt(ctx, req, url)
        return JSONObject(withRetry(ctx) { YoutubeDL.getInstance().execute(req, null, null).out })
    }

    /**
     * โหลดตามโหมด แล้วคืนไฟล์ที่ได้ในโฟลเดอร์ work
     * มาตรฐาน = ไม่เกิน 720p h264 + เสียง aac (รวมไฟล์เป็น mp4 ให้เสมอ → เสียงติดมาแน่นอน)
     * คมชัดสูง = ความละเอียดสูงสุด + เสียง
     */
    fun download(
        ctx: Context,
        url: String,
        mode: Mode,
        section: String?,
        work: File,
        outTemplate: String,
        procId: String,
        height: Int = 0,
        onProgress: (Float) -> Unit,
    ): List<File> {
        val req = YoutubeDLRequest(url)
        req.addOption("--no-playlist")
        req.addOption("--no-mtime")
        req.addOption("-o", outTemplate)
        cookiesOpt(ctx, req, url)
        when (mode) {
            Mode.VIDEO_BEST -> {
                // ภาพ+เสียงรวมกันเสมอ: ชัดสุดที่คลิปมี (หรือไม่เกิน height) → ถ้าชัดเท่ากันเลือก h264 ให้เปิดง่าย
                req.addOption("-f", "bv*+ba/b")
                req.addOption("-S", if (height > 0) "res:$height,vcodec:h264,acodec:m4a" else "res,vcodec:h264,acodec:m4a")
                req.addOption("--merge-output-format", "mp4/mkv")
            }
            Mode.IMAGE_ONLY -> {
                req.addOption("--skip-download")
                req.addOption("--write-thumbnail")
                req.addOption("--convert-thumbnails", "jpg")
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
        if (mode != Mode.IMAGE_ONLY && section != null) {
            req.addOption("--download-sections", "*$section")
            req.addOption("--force-keyframes-at-cuts")
        }
        withRetry(ctx) {
            YoutubeDL.getInstance().execute(req, procId) { progress, _, _ ->
                onProgress(progress.coerceIn(0f, 100f) / 100f)
            }
        }
        return work.listFiles()?.filter {
            it.isFile && it.extension.lowercase() in MEDIA_EXT &&
                !Regex("\\.f\\d+\\.").containsMatchIn(it.name)
        }.orEmpty()
    }

    fun cancel(procId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(procId)
        } catch (_: Exception) {
        }
    }
}

/** บันทึกไฟล์ในเครื่องเข้า Download/GetIt ผ่าน MediaStore (ไม่ต้องขอสิทธิ์ที่เก็บไฟล์) */
object Store {
    fun saveFile(ctx: Context, file: File): String {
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
        val resolver = ctx.contentResolver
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
}
