package com.getit.app

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Opt(val label: String, val url: String)

/**
 * หนึ่งรายการสื่อ (รูป 1 รูป หรือวิดีโอ 1 คลิป)
 * - video = true  → opts คือไฟล์วิดีโอ (มีเสียงในตัว) เรียงจากคมชัดสุด, thumb คือภาพปกของวิดีโอนั้น
 * - video = false → opts คือรูปหลายขนาด, thumb คือรูปคมชัดสุด
 * - tag = ชื่อไว้ใช้ตั้งชื่อไฟล์ เช่น "someone_story_2"
 */
data class Item(
    val title: String,
    val thumb: String,
    val opts: List<Opt>,
    val video: Boolean = false,
    val tag: String = "",
    val duration: Double = 0.0,
)

/** ผลตรวจลิงก์: viaYtdlp = true หมายถึงเป็นวิดีโอเดี่ยวที่ให้ yt-dlp โหลด (opts ว่าง) */
data class Analysis(val title: String, val items: List<Item>, val viaYtdlp: Boolean)

/** ตรวจชนิดลิงก์ (วิดีโอ / รูป / สตอรี่) และดึงไฟล์รูปหรือสตอรี่โดยตรง (ไม่ผ่าน yt-dlp) */
object Media {
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
    private const val ABC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val IG_APP_ID = "936619743392459"

    // instagram.com/stories/<user>/<mediaId>/  หรือ  instagram.com/stories/highlights/<id>/
    private val IG_STORY = Regex("instagram\\.com/stories/(highlights/)?([^/?#]+)(?:/(\\d+))?", RegexOption.IGNORE_CASE)
    private val IG_POST = Regex("/(?:p|reel|reels|tv)/([\\w-]+)")

    // ------------------------------------------------------------------ entry points

    /**
     * ใช้กับปุ่ม "ดาวน์โหลด" ปุ่มเดียว: ตรวจว่าลิงก์นี้ควรไปทางไหน
     * - คืนรายการ Item  → โหลดไฟล์ตรง ๆ (สตอรี่ IG, โพสต์ IG, โพสต์รูป TikTok)
     * - คืน null       → ให้ yt-dlp จัดการ (YouTube, TikTok วิดีโอ, ฯลฯ)
     * ถ้าเป็นลิงก์สตอรี่แล้วทำไม่ได้ จะ throw พร้อมข้อความบอกสาเหตุ
     */
    fun resolve(ctx: Context, url: String, mode: Mode): List<Item>? {
        val u = url.lowercase()
        val audio = mode == Mode.MP3 || mode == Mode.WAV
        return when {
            "instagram.com" in u -> {
                val story = IG_STORY.find(url)
                when {
                    story != null -> igStory(ctx, story)
                    // โพสต์/รีล: ถ้ามี cookies ใช้ API (เห็นทั้งรูป วิดีโอ และอัลบั้ม) ถ้าพลาดค่อยถอยไปใช้ yt-dlp
                    IG_POST.containsMatchIn(url) && cookieHeader(ctx).isNotEmpty() ->
                        runCatching { igItems(ctx, url) }.getOrNull()
                    else -> null
                }
            }
            "tiktok.com" in u && !audio -> runCatching { ttItems(url) }.getOrNull()
            else -> null
        }
    }

    /** ตรวจลิงก์เดียวแล้วคืนรายการให้หน้าสไลด์แสดง (วิดีโอ/รูปต่อรายการ) */
    fun analyze(ctx: Context, url: String): Analysis {
        resolve(ctx, url, Mode.VIDEO_BEST)?.let { return Analysis("", it, false) }
        val o = Ytdl.info(ctx, url)
        val title = o.optString("title", "วิดีโอ")
        // ความละเอียดที่คลิปนี้มีจริง (เรียงสูง→ต่ำ) เช่น 1080p, 720p, 480p
        val fm = o.optJSONArray("formats")
        val heights = (0 until (fm?.length() ?: 0)).map { fm!!.getJSONObject(it) }
            .filter { it.optString("vcodec", "none") != "none" }
            .map {
                val w = it.optInt("width"); val h = it.optInt("height")
                if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
            }
            .filter { it > 0 }.distinct().sortedDescending()
        val item = Item(
            title = title,
            thumb = o.optString("thumbnail", ""),
            opts = heights.map { Opt("${it}p", it.toString()) },
            video = true,
            tag = "video",
            duration = o.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it },
        )
        return Analysis(title, listOf(item), true)
    }

    /** ความละเอียดแบบที่คนเรียก (1080p ฯลฯ) จากป้าย "กว้างxสูง" = ด้านสั้น */
    fun resOf(o: Opt): Int {
        val p = o.label.split('x')
        val w = p.getOrNull(0)?.toIntOrNull() ?: 0
        val h = p.getOrNull(1)?.toIntOrNull() ?: 0
        return if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
    }

    /** เลือกไฟล์วิดีโอ: height = 0 → ชัดสุด, ไม่งั้นชัดสุดที่ไม่เกิน height */
    fun pickVideo(opts: List<Opt>, height: Int): Opt =
        if (height <= 0) opts.first() else opts.firstOrNull { resOf(it) <= height } ?: opts.last()

    /** โหลดไฟล์ลงที่ dst พร้อมรายงานความคืบหน้า (ใช้กับตัวตัดช่วง) */
    fun download(url: String, dst: File, onProgress: (Float) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", UA)
        val total = c.contentLengthLong
        c.inputStream.use { i ->
            dst.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var sum = 0L
                while (true) {
                    val n = i.read(buf)
                    if (n <= 0) break
                    o.write(buf, 0, n)
                    sum += n
                    if (total > 0) onProgress(sum.toFloat() / total)
                }
            }
        }
    }

    // ------------------------------------------------------------------ http

    private fun get(
        url: String,
        h: Map<String, String> = emptyMap(),
        follow: Boolean = true,
    ): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.instanceFollowRedirects = follow
        c.setRequestProperty("User-Agent", UA)
        h.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val code = c.responseCode
        if (code !in 200..299) {
            error(
                when (code) {
                    301, 302, 401, 403 -> "เข้าไม่ได้ (HTTP $code) — cookies อาจหมดอายุ/ยังไม่ได้ล็อกอิน หรือเป็นบัญชีส่วนตัวที่คุณไม่ได้ติดตาม"
                    404 -> "ไม่พบเนื้อหา (HTTP 404) — ลิงก์อาจถูกลบ หรือสตอรี่หมดอายุแล้ว"
                    429 -> "ถูกจำกัดความถี่ (HTTP 429) — รอสักพักแล้วลองใหม่"
                    else -> "ดึงข้อมูลไม่สำเร็จ (HTTP $code)"
                },
            )
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    // ------------------------------------------------------------------ Instagram

    private fun cookieHeader(ctx: Context): String {
        val f = File(ctx.filesDir, "cookies.txt")
        if (!f.exists()) return ""
        return f.readLines().map { it.removePrefix("#HttpOnly_") }
            .filter { !it.startsWith("#") && it.split('\t').size >= 7 }
            .map { it.split('\t') }.filter { "instagram.com" in it[0] }
            .joinToString("; ") { "${it[5]}=${it[6]}" }
    }

    /** คืน Cookie header ของ IG หรือ throw ถ้ายังไม่ได้นำเข้า/ยังไม่ได้ล็อกอิน */
    private fun requireIgLogin(ctx: Context): String {
        val ck = cookieHeader(ctx)
        if (ck.isEmpty()) error("IG ต้องนำเข้า cookies.txt ก่อน (⋮ > นำเข้า cookies.txt)")
        if ("sessionid=" !in ck) error("cookies.txt ไม่มี sessionid — ต้องล็อกอิน instagram.com ก่อนส่งออก cookies")
        return ck
    }

    /**
     * เรียก API ของ IG ด้วย cookies ของผู้ใช้
     * หมายเหตุ: ทั้งไฟล์นี้ "อ่านอย่างเดียว" ไม่เคยเรียก endpoint ที่ใช้ทำเครื่องหมายว่า "ดูสตอรี่แล้ว"
     * (stories/reel/seen) เจ้าของสตอรี่จึงไม่เห็นชื่อบัญชีที่ใช้ cookies นี้ในรายชื่อคนดู
     */
    private fun igGet(url: String, ck: String): String {
        val csrf = Regex("csrftoken=([^;]+)").find(ck)?.groupValues?.get(1).orEmpty()
        return get(
            url,
            mapOf(
                "Cookie" to ck,
                "X-CSRFToken" to csrf,
                "X-IG-App-ID" to IG_APP_ID,
                "X-Requested-With" to "XMLHttpRequest",
            ),
            follow = false,
        )
    }

    private fun cands(a: JSONArray?): List<Opt> =
        (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }
            .sortedByDescending { it.optInt("width") }.distinctBy { it.optInt("width") }
            .map { Opt("${it.optInt("width")}x${it.optInt("height")}", it.getString("url")) }

    /** แปลง media object ของ IG (โพสต์/สตอรี่) เป็น Item รูปหรือวิดีโอ */
    private fun toItem(n: JSONObject, label: String, tag: String): Item {
        val img = cands(n.optJSONObject("image_versions2")?.optJSONArray("candidates"))
        val vid = cands(n.optJSONArray("video_versions"))
        return Item(
            label, img.firstOrNull()?.url.orEmpty(), vid.ifEmpty { img }, vid.isNotEmpty(), tag,
            n.optDouble("video_duration", 0.0).let { if (it.isNaN()) 0.0 else it },
        )
    }

    private fun igItems(ctx: Context, url: String): List<Item> {
        val code = IG_POST.find(url)?.groupValues?.get(1)
            ?: error("ลิงก์ IG นี้ไม่ใช่โพสต์")
        val ck = requireIgLogin(ctx)
        var id = BigInteger.ZERO
        for (ch in code.take(11)) id = id.multiply(BigInteger.valueOf(64)).add(BigInteger.valueOf(ABC.indexOf(ch).toLong()))
        val j = JSONObject(igGet("https://www.instagram.com/api/v1/media/$id/info/", ck))
        val m = j.getJSONArray("items").getJSONObject(0)
        val list = m.optJSONArray("carousel_media")
            ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: listOf(m)
        return list.mapIndexed { i, n -> toItem(n, "${i + 1}", "ig_${code}_${i + 1}") }
    }

    private fun igUserId(ck: String, username: String): String {
        val j = JSONObject(
            igGet(
                "https://www.instagram.com/api/v1/users/web_profile_info/?username=" +
                    URLEncoder.encode(username, "UTF-8"),
                ck,
            ),
        )
        return j.getJSONObject("data").getJSONObject("user").getString("id")
    }

    /** สตอรี่ของบัญชี (ทั้งหมด หรือเฉพาะอันที่ลิงก์ชี้) หรือ Highlight */
    private fun igStory(ctx: Context, m: MatchResult): List<Item> {
        val ck = requireIgLogin(ctx)
        val isHighlight = m.groupValues[1].isNotEmpty()
        val who = m.groupValues[2]
        val onlyId = m.groupValues[3]

        val reelId = if (isHighlight) "highlight:$who" else igUserId(ck, who)
        val j = JSONObject(
            igGet(
                "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=" + URLEncoder.encode(reelId, "UTF-8"),
                ck,
            ),
        )
        val reel = j.optJSONArray("reels_media")?.optJSONObject(0)
            ?: j.optJSONObject("reels")?.optJSONObject(reelId)
        val arr = reel?.optJSONArray("items")
        var list = (0 until (arr?.length() ?: 0)).map { arr!!.getJSONObject(it) }
        if (list.isEmpty()) {
            error("ไม่พบสตอรี่ (หมดอายุ 24 ชม. แล้ว หรือเป็นบัญชีส่วนตัวที่บัญชีใน cookies ไม่ได้ติดตาม)")
        }
        if (onlyId.isNotEmpty()) {
            val one = list.filter { it.optString("pk") == onlyId || it.optString("id").startsWith("${onlyId}_") }
            if (one.isNotEmpty()) list = one
        }
        val base = (if (isHighlight) "highlight_$who" else who) + "_story"
        return list.mapIndexed { i, n -> toItem(n, "${i + 1}", "${base}_${i + 1}") }
    }

    // ------------------------------------------------------------------ TikTok / อื่น ๆ

    /** TikTok โพสต์รูป (ถ้าเป็นวิดีโอจะ throw → ผู้เรียกถอยไปใช้ yt-dlp) */
    private fun ttItems(url: String): List<Item> {
        val html = get(url)
        val js = Regex("id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: error("อ่านหน้า TikTok ไม่ได้")
        val s = JSONObject(js).getJSONObject("__DEFAULT_SCOPE__").getJSONObject("webapp.video-detail")
            .getJSONObject("itemInfo").getJSONObject("itemStruct")
        val imgs = s.optJSONObject("imagePost")?.getJSONArray("images") ?: error("ไม่ใช่โพสต์รูป")
        return (0 until imgs.length()).map { i ->
            val u = imgs.getJSONObject(i).getJSONObject("imageURL").getJSONArray("urlList").getString(0)
            Item("${i + 1}", u, listOf(Opt("ต้นฉบับ", u)), tag = "tiktok_${i + 1}")
        }
    }

    // ------------------------------------------------------------------ save

    /**
     * ดาวน์โหลดไฟล์ตรง ๆ แล้วบันทึกลง Download/GetIt (วิดีโอ) หรือ Download/GetIt/Images (รูป)
     * @param name ชื่อไฟล์ (ไม่ต้องมีนามสกุล) ถ้าไม่ใส่จะตั้งชื่อให้เอง
     * @param video ใช้เดานามสกุลเมื่อ URL ไม่บอก (true → mp4, false → jpg)
     */
    fun save(ctx: Context, o: Opt, name: String? = null, video: Boolean = false): String {
        val ext = Regex("\\.(jpe?g|png|webp|gif|mp4|mov|heic)").findAll(o.url.substringBefore('?'))
            .lastOrNull()?.groupValues?.get(1)?.lowercase() ?: if (video) "mp4" else "jpg"
        val mime = when (ext) {
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "image/$ext"
        }
        val ts = System.currentTimeMillis()
        val base = (name ?: "GetIt_${o.label}").replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val file = "${base}_$ts.$ext"
        val folder = if (mime.startsWith("video")) "/GetIt" else "/GetIt/Images"
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("สร้างไฟล์ไม่ได้")
        try {
            val c = URL(o.url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", UA)
            c.inputStream.use { i -> r.openOutputStream(uri)!!.use { i.copyTo(it) } }
        } catch (e: Exception) {
            r.delete(uri, null, null)
            throw e
        }
        v.clear()
        v.put(MediaStore.MediaColumns.IS_PENDING, 0)
        r.update(uri, v, null, null)
        return file
    }
}
