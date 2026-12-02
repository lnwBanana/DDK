package com.getit.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import coil.compose.AsyncImage
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.ContentScale

private val URL_RE = Regex("https?://\\S+")

fun findUrls(text: String): List<String> =
    URL_RE.findAll(text).map { it.value.trimEnd('.', ',', ')') }.toList()

class MainActivity : ComponentActivity() {

    private val shared = mutableStateOf("")

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                Surface(modifier = Modifier.fillMaxWidth()) { Screen(shared) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) {
            i.getStringExtra(Intent.EXTRA_TEXT)?.let { shared.value = it }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Screen(shared: MutableState<String>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val jobs by Downloads.jobs.collectAsState()

    var text by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(Mode.VIDEO_BEST) }
    var menuOpen by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<Pair<String, Analysis>?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var showLogin by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = session != null) { session = null }
    BackHandler(enabled = showLogin) { showLogin = false }

    // ลิงก์ที่มาจากปุ่ม Share
    LaunchedEffect(shared.value) {
        if (shared.value.isNotBlank()) {
            text = shared.value
            shared.value = ""
        }
    }

    // เตรียม yt-dlp ล่วงหน้าเบื้องหลัง
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { Engine.ensureInit(ctx) } }
    }

    val pickCookies = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { i ->
                        File(ctx.filesDir, "cookies.txt").outputStream().use { o -> i.copyTo(o) }
                    }
                }.isSuccess
            }
            snack.showSnackbar(if (ok) "นำเข้า cookies.txt แล้ว\n" + Media.cookieReport(ctx) else "นำเข้าไม่สำเร็จ")
        }
    }

    errorText?.let { msg ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { errorText = null },
            title = { Text("โหลดไม่สำเร็จ") },
            text = {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        msg,
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("error", msg))
                    errorText = null
                }) { Text("คัดลอก") }
            },
            dismissButton = { TextButton(onClick = { errorText = null }) { Text("ปิด") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("GetIt") },
                actions = {
                    IconButton(onClick = { menuOpen = true }) { Text("⋮") }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("อัปเดต yt-dlp") }, onClick = {
                            menuOpen = false
                            scope.launch {
                                snack.showSnackbar("กำลังอัปเดต…")
                                val r = withContext(Dispatchers.IO) { Engine.updateYtDlp(ctx) }
                                snack.showSnackbar(r)
                            }
                        })
                        DropdownMenuItem(text = { Text("ล็อกอิน Instagram (ไม่ต้องใช้ไฟล์)") }, onClick = {
                            menuOpen = false
                            showLogin = true
                        })
                        DropdownMenuItem(text = { Text("นำเข้า cookies.txt") }, onClick = {
                            menuOpen = false
                            pickCookies.launch(arrayOf("*/*"))
                        })
                        DropdownMenuItem(text = { Text("ตรวจ cookies") }, onClick = {
                            menuOpen = false
                            scope.launch { snack.showSnackbar(withContext(Dispatchers.IO) { Media.cookieReport(ctx) }) }
                        })
                        DropdownMenuItem(text = { Text("ล้างรายการที่จบแล้ว") }, onClick = {
                            menuOpen = false
                            Downloads.clearFinished()
                        })
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        if (showLogin) {
            IgLoginScreen(modifier = Modifier.padding(pad)) { ok ->
                showLogin = false
                scope.launch {
                    if (!ok) {
                        snack.showSnackbar("ยังไม่ได้ล็อกอิน — ล็อกอินให้เสร็จก่อน")
                        return@launch
                    }
                    val me = withContext(Dispatchers.IO) { Media.whoAmI(ctx) }
                    if (me != null) {
                        snack.showSnackbar("ล็อกอินเป็น @$me แล้ว ลองโหลดสตอรี่ได้เลย")
                    } else {
                        snack.showSnackbar("Instagram ไม่ยอมรับ session นี้ — ล็อกอินใหม่อีกครั้ง")
                        showLogin = true
                    }
                }
            }
            return@Scaffold
        }
        val cur = session
        if (cur != null) {
            SessionScreen(
                url = cur.first,
                a = cur.second,
                defaultMode = mode,
                modifier = Modifier.padding(pad),
                onBack = { session = null },
            )
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier.padding(pad).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("วางลิงก์ IG / TikTok / YouTube / Facebook") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                            if (clip.isNotBlank()) text = clip
                        }) { Text("วางจากคลิปบอร์ด") }
                        TextButton(onClick = { text = "" }) { Text("ล้าง") }
                    }
                    Text("รูปแบบเริ่มต้น", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Mode.values().take(2).forEach { m ->
                            FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Mode.values().drop(2).forEach { m ->
                            FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
                        }
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !analyzing,
                        onClick = {
                            val urls = findUrls(text)
                            when {
                                urls.isEmpty() -> scope.launch { snack.showSnackbar("ไม่เจอลิงก์") }
                                urls.size > 1 -> {
                                    // หลายลิงก์: ลงคิวทั้งหมดด้วยรูปแบบเริ่มต้น
                                    Downloads.enqueue(ctx, urls, mode, null)
                                    text = ""
                                    scope.launch { snack.showSnackbar("เพิ่ม ${urls.size} ลิงก์ลงคิวแล้ว") }
                                }
                                else -> scope.launch {
                                    analyzing = true
                                    val r = withContext(Dispatchers.IO) { runCatching { Media.analyze(ctx, urls[0]) } }
                                    analyzing = false
                                    r.onSuccess { session = urls[0] to it }
                                        .onFailure {
                                            val m = it.message ?: "ตรวจลิงก์ไม่สำเร็จ"
                                            errorText = m + "\n\n" + hintFor(m)
                                        }
                                }
                            }
                        },
                    ) { Text(if (analyzing) "กำลังตรวจลิงก์…" else "ดาวน์โหลด") }
                    Text(
                        "ใส่ลิงก์เดียว: แอปตรวจเองว่าเป็นคลิป รูป อัลบั้ม หรือสตอรี่ แล้วโชว์เป็นสไลด์ให้เลือก/ตัดช่วงได้ " +
                            "• ใส่หลายลิงก์: ลงคิวโหลดทันที • สตอรี่ IG ต้องล็อกอินก่อน (⋮ > ล็อกอิน Instagram)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            items(jobs.reversed(), key = { it.id }) { j -> JobCard(j) }
        }
    }
}

@Composable
fun JobCard(j: Job) {
    val ctx = LocalContext.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(j.url, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val section = j.section?.let { " • ช่วง $it" }.orEmpty()
            Text(
                "${j.mode.label}$section • ${stateLabel(j.state)}",
                style = MaterialTheme.typography.labelMedium,
            )
            if (j.state == State.RUNNING) {
                LinearProgressIndicator(progress = { j.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (j.message.isNotBlank()) {
                Text(j.message, style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (j.state == State.QUEUED || j.state == State.RUNNING) {
                    TextButton(onClick = { Downloads.cancel(j.id) }) { Text("ยกเลิก") }
                }
                if (j.state == State.FAILED || j.state == State.CANCELED) {
                    TextButton(onClick = { Downloads.retry(ctx, j.id) }) { Text("ลองใหม่") }
                }
            }
        }
    }
}

private fun stateLabel(s: State) = when (s) {
    State.QUEUED -> "รอคิว"
    State.RUNNING -> "กำลังโหลด"
    State.DONE -> "เสร็จแล้ว"
    State.FAILED -> "ไม่สำเร็จ"
    State.CANCELED -> "ยกเลิก"
}
