package com.getit.app

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Mode(val label: String) {
    VIDEO_BEST("แนะนำ: ชัดสุด + มีเสียง"),
    IMAGE_ONLY("เฉพาะรูป / ภาพปก"),
    MP3("เสียง MP3"),
    WAV("เสียง WAV"),
}

enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

data class Job(
    val id: Long,
    val url: String,
    val mode: Mode,
    val section: String? = null,
    val state: State = State.QUEUED,
    val progress: Float = 0f,
    val message: String = "",
    // โหลดไฟล์ตรง ๆ (จากหน้าสไลด์): direct = ไฟล์ที่เลือกแล้ว, isVideo = เป็นวิดีโอหรือรูป
    val direct: Opt? = null,
    val isVideo: Boolean = false,
    val tag: String = "",
    val height: Int = 0, // 0 = ชัดสุดที่คลิปมี, ไม่งั้นจำกัดความละเอียด (เช่น 720)
)

/** คิวโหลดกลางของแอป (UI อ่านจาก jobs, Service เป็นคนลงมือโหลด) */
object Downloads {
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs

    private var nextId = 1L

    fun get(id: Long): Job? = _jobs.value.firstOrNull { it.id == id }

    fun nextQueued(): Job? = _jobs.value.firstOrNull { it.state == State.QUEUED }

    fun update(id: Long, f: (Job) -> Job) {
        _jobs.update { list -> list.map { if (it.id == id) f(it) else it } }
    }

    fun enqueue(ctx: Context, urls: List<String>, mode: Mode, section: String?) {
        synchronized(this) {
            val added = urls.map { Job(nextId++, it, mode, section) }
            _jobs.update { it + added }
        }
        startService(ctx)
    }

    /** เพิ่มงานเดียว (ให้ผู้เรียกสร้าง Job จาก id) แล้วคืน id ไว้ติดตามสถานะ */
    fun enqueueOne(ctx: Context, make: (Long) -> Job): Long {
        val id = synchronized(this) {
            val n = nextId++
            _jobs.update { it + make(n) }
            n
        }
        startService(ctx)
        return id
    }

    fun cancel(id: Long) {
        val j = get(id) ?: return
        when (j.state) {
            State.QUEUED -> update(id) { it.copy(state = State.CANCELED, message = "ยกเลิกแล้ว") }
            State.RUNNING -> {
                update(id) { it.copy(state = State.CANCELED, message = "ยกเลิกแล้ว") }
                try {
                    YoutubeDL.getInstance().destroyProcessById("job-$id")
                } catch (_: Exception) {
                }
            }
            else -> {}
        }
    }

    fun retry(ctx: Context, id: Long) {
        update(id) { it.copy(state = State.QUEUED, progress = 0f, message = "") }
        startService(ctx)
    }

    fun clearFinished() {
        _jobs.update { list ->
            list.filter { it.state == State.QUEUED || it.state == State.RUNNING }
        }
    }

    private fun startService(ctx: Context) {
        ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
    }
}

/** แปลข้อความ error ของ yt-dlp เป็นคำแนะนำภาษาไทย (พอร์ตจาก hints() ในสคริปต์เดิม) */
fun hintFor(log: String?): String {
    val t = (log ?: "").lowercase()
    val h = mutableListOf<String>()
    if (listOf("sign in", "log in", "login", "cookies", "not a bot", "rate-limit", "empty media response")
            .any { it in t }
    ) h += "ต้องใช้คุกกี้: เมนู ⋮ > นำเข้า cookies.txt (ล็อกอินด้วยบัญชีสำรอง) แล้วลองใหม่"
    if ("javascript runtime" in t || "js runtime" in t) {
        h += "YouTube ต้องใช้ตัวรัน JavaScript: ลองเมนู ⋮ > อัปเดต yt-dlp"
    }
    if ("403" in t || "unable to extract" in t || "impersonat" in t) h += "ลองเมนู ⋮ > อัปเดต yt-dlp แล้วลองใหม่"
    if ("ffmpeg" in t) h += "ffmpeg มีปัญหา ลองติดตั้งแอปใหม่"
    if (h.isEmpty()) h += "ลองอัปเดต yt-dlp แล้วลองใหม่ และเช็กว่าลิงก์เปิดดูได้แบบสาธารณะ"
    return h.joinToString("\n")
}
