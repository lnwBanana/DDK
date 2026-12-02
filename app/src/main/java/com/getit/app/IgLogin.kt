package com.getit.app

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File

/**
 * ล็อกอิน Instagram ในแอปเอง (WebView) แล้วเก็บ session ไว้ใช้
 * ข้อดี: session ถูกสร้างจากเครื่อง/เครือข่าย/User-Agent เดียวกับที่แอปใช้ดึงข้อมูล
 * Instagram จึงไม่ปฏิเสธเพราะ "cookies มาจากอีกอุปกรณ์" และไม่ต้องส่งออก cookies.txt เอง
 */
object IgSession {
    /** User-Agent แบบ Chrome (ตัดคำว่า wv ที่บอกว่าเป็น WebView ออก) */
    fun cleanUa(ctx: Context): String = WebSettings.getDefaultUserAgent(ctx).replace("; wv", "").replace(" Version/4.0", "")

    /** User-Agent ที่ใช้ตอนล็อกอิน (null ถ้ายังไม่เคยล็อกอินในแอป) */
    fun userAgent(ctx: Context): String? {
        val f = File(ctx.filesDir, "ig_ua.txt")
        return if (f.exists()) f.readText().trim().ifBlank { null } else null
    }

    /** แปลงคุกกี้จาก CookieManager เป็น cookies.txt (Netscape) ให้ทั้งแอปและ yt-dlp ใช้ร่วมกัน */
    fun save(ctx: Context, cookieHeader: String): Boolean {
        if ("sessionid=" !in cookieHeader) return false
        val exp = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        for (kv in cookieHeader.split(";").map { it.trim() }) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            sb.append(".instagram.com\tTRUE\t/\tTRUE\t").append(exp).append('\t')
                .append(kv.substring(0, i)).append('\t').append(kv.substring(i + 1)).append('\n')
        }
        File(ctx.filesDir, "cookies.txt").writeText(sb.toString())
        File(ctx.filesDir, "ig_ua.txt").writeText(cleanUa(ctx))
        return true
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun IgLoginScreen(modifier: Modifier = Modifier, onDone: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val web = remember { arrayOfNulls<WebView>(1) }
    val finished = remember { booleanArrayOf(false) }
    var status by remember { mutableStateOf("กำลังโหลดหน้า Instagram…") }
    DisposableEffect(Unit) { onDispose { web[0]?.destroy() } }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = { onDone(false) }) { Text("← ยกเลิก") }
            TextButton(onClick = {
                status = "กำลังโหลดหน้า Instagram…"
                web[0]?.loadUrl("https://www.instagram.com/accounts/login/")
            }) { Text("โหลดใหม่") }
            Button(onClick = {
                val cm = CookieManager.getInstance()
                cm.flush()
                val c = cm.getCookie("https://www.instagram.com").orEmpty()
                onDone(IgSession.save(ctx, c))
            }) { Text("กดตรงนี้ถ้าล็อกอินแล้วแต่ยังไม่ปิด") }
        }
        Text(status, modifier = Modifier.padding(horizontal = 12.dp), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        AndroidView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = IgSession.cleanUa(c)
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    setBackgroundColor(android.graphics.Color.WHITE)
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            status = "กำลังโหลด: ${url.orEmpty().take(60)}"
                        }

                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true) {
                                status = "โหลดหน้าไม่ได้: ${error?.description} (กด \"โหลดใหม่\")"
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (!finished[0]) status = "โหลดเสร็จ: ${url.orEmpty().take(60)}"
                            if (finished[0]) return
                            val cm = CookieManager.getInstance()
                            val c = cm.getCookie("https://www.instagram.com").orEmpty()
                            // ล็อกอินสำเร็จเมื่อมีทั้ง sessionid และ ds_user_id → เซฟเองเลย
                            if ("sessionid=" in c && "ds_user_id=" in c) {
                                cm.flush()
                                finished[0] = true
                                onDone(IgSession.save(ctx, c))
                            }
                        }
                    }
                    loadUrl("https://www.instagram.com/accounts/login/")
                    web[0] = this
                }
            },
        )
    }
}
