package com.getit.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.layout.ContentScale

private val SECTION_RE = Regex("^\\d+(:\\d+){0,2}(\\.\\d+)?-\\d+(:\\d+){0,2}(\\.\\d+)?$")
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
    var section by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var picks by remember { mutableStateOf<List<Item>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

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
            snack.showSnackbar(if (ok) "นำเข้า cookies.txt แล้ว" else "นำเข้าไม่สำเร็จ")
        }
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
                        DropdownMenuItem(text = { Text("นำเข้า cookies.txt") }, onClick = {
                            menuOpen = false
                            pickCookies.launch(arrayOf("*/*"))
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
        LazyColumn(
            modifier = Modifier.padding(pad).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("วางลิงก์ (วางได้หลายลิงก์)") },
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
                    OutlinedTextField(
                        value = section,
                        onValueChange = { section = it },
                        label = { Text("ตัดเฉพาะช่วง เช่น 0:10-0:15 (เว้นว่าง = ทั้งหมด)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val urls = findUrls(text)
                            val sec = section.trim()
                            when {
                                urls.isEmpty() -> scope.launch { snack.showSnackbar("ไม่เจอลิงก์") }
                                sec.isNotEmpty() && !SECTION_RE.matches(sec) ->
                                    scope.launch { snack.showSnackbar("รูปแบบช่วงเวลาไม่ถูก เช่น 0:10-0:15") }
                                else -> {
                                    Downloads.enqueue(ctx, urls, mode, sec.ifEmpty { null })
                                    text = ""
                                }
                            }
                        },
                    ) { Text("เพิ่มลงคิวโหลด") }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !loading,
                        onClick = {
                            val u = findUrls(text).firstOrNull()
                            if (u == null) scope.launch { snack.showSnackbar("ไม่เจอลิงก์") }
                            else scope.launch {
                                loading = true
                                picks = emptyList()
                                val r = withContext(Dispatchers.IO) { runCatching { Media.load(ctx, u) } }
                                loading = false
                                r.onSuccess { picks = it }
                                    .onFailure { snack.showSnackbar((it.message ?: "ดึงรายการไม่สำเร็จ").take(200)) }
                            }
                        },
                    ) { Text(if (loading) "กำลังดึง…" else "ดูรูป / เลือกขนาด") }
                }
            }

            items(picks) { p ->
                PickCard(p) { o ->
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { Media.save(ctx, o) } }
                        snack.showSnackbar(
                            if (r.isSuccess) "บันทึกแล้ว → Download/GetIt/Images"
                            else "โหลดไม่สำเร็จ: ${r.exceptionOrNull()?.message}".take(200),
                        )
                    }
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
            if (j.message.isNotBlank() && j.state != State.RUNNING) {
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

@Composable
fun PickCard(item: Item, onSave: (Opt) -> Unit) {
    var sel by remember { mutableStateOf(item.opts.first()) }
    var open by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AsyncImage(
                model = item.thumb,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            )
            Box {
                OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(sel.label + "  ▾")
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    item.opts.forEach { o ->
                        DropdownMenuItem(text = { Text(o.label) }, onClick = { sel = o; open = false })
                    }
                }
            }
            Button(onClick = { onSave(sel) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (item.video) "ดาวน์โหลดวิดีโอ" else "ดาวน์โหลดภาพ")
            }
        }
    }
}
