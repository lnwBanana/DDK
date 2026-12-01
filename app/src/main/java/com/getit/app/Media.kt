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

data class Opt(val label: String, val url: String)
data class Item(val title: String, val thumb: String, val opts: List<Opt>, val video: Boolean = false)

/** ดึงรายการรูป/ไฟล์ของลิงก์ให้เลือกขนาด แล้วโหลดทีละไฟล์ (ไม่ผ่าน yt-dlp) */
object Media {
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
    private const val ABC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun load(ctx: Context, url: String): List<Item> {
        val u = url.lowercase()
        return when {
            "instagram.com" in u -> igItems(ctx, url)
            "tiktok.com" in u -> runCatching { ttItems(url) }.getOrElse { ytItems(ctx, url) }
            else -> ytItems(ctx, url)
        }
    }

    private fun get(url: String, h: Map<String, String> = emptyMap()): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("User-Agent", UA)
        h.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun cookieHeader(ctx: Context): String {
        val f = File(ctx.filesDir, "cookies.txt")
        if (!f.exists()) return ""
        return f.readLines().map { it.removePrefix("#HttpOnly_") }
            .filter { !it.startsWith("#") && it.split('\t').size >= 7 }
            .map { it.split('\t') }.filter { "instagram.com" in it[0] }
            .joinToString("; ") { "${it[5]}=${it[6]}" }
    }

    // ---- Instagram (ต้องมี cookies.txt) ----
    private fun cands(a: JSONArray?): List<Opt> =
        (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }
            .sortedByDescending { it.optInt("width") }.distinctBy { it.optInt("width") }
            .map { Opt("${it.optInt("width")}x${it.optInt("height")}", it.getString("url")) }

    private fun igItems(ctx: Context, url: String): List<Item> {
        val code = Regex("/(?:p|reel|reels|tv)/([\\w-]+)").find(url)?.groupValues?.get(1)
            ?: error("ลิงก์ IG นี้ไม่ใช่โพสต์")
        val ck = cookieHeader(ctx)
        if (ck.isEmpty()) error("IG ต้องนำเข้า cookies.txt ก่อน (⋮ > นำเข้า cookies.txt)")
        var id = BigInteger.ZERO
        for (ch in code.take(11)) id = id.multiply(BigInteger.valueOf(64)).add(BigInteger.valueOf(ABC.indexOf(ch).toLong()))
        val csrf = Regex("csrftoken=([^;]+)").find(ck)?.groupValues?.get(1).orEmpty()
        val j = JSONObject(
            get(
                "https://www.instagram.com/api/v1/media/$id/info/",
                mapOf("Cookie" to ck, "X-CSRFToken" to csrf, "X-IG-App-ID" to "936619743392459",
                    "X-Requested-With" to "XMLHttpRequest"),
            ),
        )
        val m = j.getJSONArray("items").getJSONObject(0)
        val list = m.optJSONArray("carousel_media")
            ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: listOf(m)
        return list.mapIndexed { i, n ->
            val img = cands(n.optJSONObject("image_versions2")?.optJSONArray("candidates"))
            val vid = cands(n.optJSONArray("video_versions"))
            Item("${i + 1}", img.firstOrNull()?.url.orEmpty(), vid.ifEmpty { img }, vid.isNotEmpty())
        }
    }

    // ---- TikTok โพสต์รูป ----
    private fun ttItems(url: String): List<Item> {
        val html = get(url)
        val js = Regex("id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: error("อ่านหน้า TikTok ไม่ได้")
        val s = JSONObject(js).getJSONObject("__DEFAULT_SCOPE__").getJSONObject("webapp.video-detail")
            .getJSONObject("itemInfo").getJSONObject("itemStruct")
        val imgs = s.optJSONObject("imagePost")?.getJSONArray("images") ?: error("ไม่ใช่โพสต์รูป")
        return (0 until imgs.length()).map { i ->
            val u = imgs.getJSONObject(i).getJSONObject("imageURL").getJSONArray("urlList").getString(0)
            Item("${i + 1}", u, listOf(Opt("ต้นฉบับ", u)))
        }
    }

    // ---- YouTube / อื่น ๆ: ภาพปกหลายขนาดจาก yt-dlp ----
    private fun ytItems(ctx: Context, url: String): List<Item> {
        Engine.ensureInit(ctx)
        val req = YoutubeDLRequest(url).apply { addOption("-J"); addOption("-q"); addOption("--no-warnings"); addOption("--no-playlist") }
        val o = JSONObject(YoutubeDL.getInstance().execute(req, null, null).out)
        val t = o.optJSONArray("thumbnails")
        val opts = (0 until (t?.length() ?: 0)).map { t!!.getJSONObject(it) }
            .filter { it.optInt("width") > 0 && it.getString("url").substringBefore('?').endsWith(".jpg") }
            .sortedByDescending { it.optInt("width") }.distinctBy { it.optInt("width") }
            .map { Opt("${it.optInt("width")}x${it.optInt("height")}", it.getString("url")) }
            .ifEmpty { listOf(Opt("ภาพปก", o.getString("thumbnail"))) }
        return listOf(Item(o.optString("title", "ภาพปก"), opts.first().url, opts))
    }

    // ---- บันทึกไฟล์ลง Download/GetIt/Images ----
    fun save(ctx: Context, o: Opt): String {
        val ext = Regex("\\.(jpe?g|png|webp|gif|mp4|heic)").findAll(o.url.substringBefore('?'))
            .lastOrNull()?.groupValues?.get(1) ?: "jpg"
        val mime = when (ext) { "mp4" -> "video/mp4"; "jpg", "jpeg" -> "image/jpeg"; else -> "image/$ext" }
        val name = "GetIt_${System.currentTimeMillis()}_${o.label}.$ext"
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GetIt/Images")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("สร้างไฟล์ไม่ได้")
        try {
            val c = URL(o.url).openConnection() as HttpURLConnection
            c.setRequestProperty("User-Agent", UA)
            c.inputStream.use { i -> r.openOutputStream(uri)!!.use { i.copyTo(it) } }
        } catch (e: Exception) {
            r.delete(uri, null, null)
            throw e
        }
        v.clear()
        v.put(MediaStore.MediaColumns.IS_PENDING, 0)
        r.update(uri, v, null, null)
        return name
    }
}
