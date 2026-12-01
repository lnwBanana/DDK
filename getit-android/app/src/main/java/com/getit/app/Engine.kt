package com.getit.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.ffmpeg.FFmpeg

/** เตรียม yt-dlp + ffmpeg ที่ฝังมากับแอป (ครั้งแรกใช้เวลาไม่กี่วินาที) */
object Engine {
    @Volatile
    private var ready = false

    @Synchronized
    fun ensureInit(ctx: Context) {
        if (ready) return
        val app = ctx.applicationContext
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        ready = true
    }

    /** อัปเดต yt-dlp จาก GitHub (เรียกจากเธรดพื้นหลังเท่านั้น) */
    fun updateYtDlp(ctx: Context): String {
        return try {
            ensureInit(ctx)
            val r = YoutubeDL.getInstance()
                .updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            "yt-dlp: ${r?.name ?: "เสร็จแล้ว"}"
        } catch (e: Exception) {
            "อัปเดตไม่สำเร็จ: ${e.message}"
        }
    }
}
