package com.getit.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

private const val TRIM_MAX_SEC = 600.0 // ตัดช่วงได้กับคลิปไม่เกิน 10 นาที (กันใช้เน็ต/พื้นที่เกินจำเป็น)

private fun durText(sec: Double): String {
    val t = sec.toInt()
    return "%d:%02d".format(t / 60, t % 60)
}

/** ตัวเลือกของคลิปหนึ่งอัน: ความละเอียดที่คลิปนั้นมีจริง + ภาพปก + เสียง */
private data class Choice(val label: String, val mode: Mode, val height: Int)

/** ความละเอียดที่คลิปมี (สูง→ต่ำ) */
private fun resList(item: Item, viaYtdlp: Boolean): List<Int> =
    if (viaYtdlp) {
        item.opts.mapNotNull { it.label.removeSuffix("p").toIntOrNull() }
    } else {
        item.opts.map { Media.resOf(it) }.filter { it > 0 }.distinct().sortedDescending()
    }

private fun choicesOf(item: Item, viaYtdlp: Boolean): List<Choice> {
    val res = resList(item, viaYtdlp)
    return buildList {
        add(Choice("แนะนำ • ชัดสุด" + (res.firstOrNull()?.let { " ${it}p" } ?: "") + " + เสียง", Mode.VIDEO_BEST, 0))
        res.drop(1).forEach { add(Choice("${it}p + เสียง", Mode.VIDEO_BEST, it)) }
        add(Choice("เฉพาะภาพปก", Mode.IMAGE_ONLY, 0))
        add(Choice(Mode.MP3.label, Mode.MP3, 0))
        add(Choice(Mode.WAV.label, Mode.WAV, 0))
    }
}

/**
 * หน้าสไลด์ผลลัพธ์ของลิงก์เดียว: ปัดดูทีละรายการ เห็นว่าเป็นคลิปหรือรูป และสถานะการโหลดของแต่ละอัน
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SessionScreen(
    url: String,
    a: Analysis,
    defaultMode: Mode,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val jobs by Downloads.jobs.collectAsState()
    val items = a.items

    val jobIds = remember { mutableStateMapOf<Int, Long>() }
    val picks = remember { mutableStateMapOf<Int, Int>() }
    val sizes = remember { mutableStateMapOf<Int, Int>() }
    val trimmed = remember { mutableStateMapOf<Int, String>() }
    var trimIdx by remember { mutableStateOf<Int?>(null) }
    val pager = rememberPagerState { items.size }

    BackHandler(enabled = trimIdx != null) { trimIdx = null }

    fun choicesFor(i: Int) = choicesOf(items[i], a.viaYtdlp)

    // ตัวเลือกที่เลือกอยู่ของแต่ละอัน (ค่าเริ่มต้นตามรูปแบบที่เลือกไว้หน้าหลัก ไม่งั้น = แนะนำ)
    fun pickOf(i: Int): Int =
        picks[i] ?: choicesFor(i).indexOfFirst { it.mode == defaultMode && it.height == 0 }.coerceAtLeast(0)

    fun jobOf(i: Int): Job? = jobIds[i]?.let { id -> jobs.firstOrNull { it.id == id } }

    fun start(i: Int) {
        val item = items[i]
        val ch = choicesFor(i)[pickOf(i)]
        jobIds[i] = Downloads.enqueueOne(ctx) { id ->
            when {
                a.viaYtdlp -> Job(id, url, ch.mode, height = ch.height)
                !item.video -> {
                    val o = item.opts[(sizes[i] ?: 0).coerceIn(0, item.opts.lastIndex)]
                    Job(id, url, Mode.IMAGE_ONLY, direct = o, isVideo = false, tag = item.tag)
                }
                ch.mode == Mode.IMAGE_ONLY ->
                    Job(id, url, ch.mode, direct = Opt("cover", item.thumb), isVideo = false, tag = item.tag)
                ch.mode == Mode.VIDEO_BEST ->
                    Job(id, url, ch.mode, direct = Media.pickVideo(item.opts, ch.height), isVideo = true, tag = item.tag)
                else -> Job(id, url, ch.mode, direct = item.opts.first(), isVideo = true, tag = item.tag)
            }
        }
    }

    val t = trimIdx
    if (t != null) {
        TrimmerScreen(
            url = url,
            item = items[t],
            viaYtdlp = a.viaYtdlp,
            onClose = { trimIdx = null },
            onSaved = { name -> trimmed[t] = name; trimIdx = null },
        )
        return
    }

    val doneCount = items.indices.count { jobOf(it)?.state == State.DONE || trimmed[it] != null }
    val videos = items.count { it.video }

    Column(modifier = modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← กลับ") }
            Text(
                "${pager.currentPage + 1}/${items.size} • คลิป $videos • รูป ${items.size - videos} • โหลดแล้ว $doneCount",
                style = MaterialTheme.typography.labelLarge,
            )
        }

        HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth(), pageSpacing = 12.dp) { i ->
            val choices = choicesFor(i)
            ItemCard(
                item = items[i],
                viaYtdlp = a.viaYtdlp,
                job = jobOf(i),
                trimmedName = trimmed[i],
                choices = choices,
                choiceIdx = pickOf(i).coerceIn(0, choices.lastIndex),
                sizeIdx = sizes[i] ?: 0,
                bestRes = resList(items[i], a.viaYtdlp).firstOrNull(),
                onChoice = { picks[i] = it },
                onSize = { sizes[i] = it },
                onDownload = { start(i) },
                onTrim = { trimIdx = i },
            )
        }

        if (items.size in 2..12) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                repeat(items.size) { i ->
                    val done = jobOf(i)?.state == State.DONE || trimmed[i] != null
                    Text(
                        text = if (i == pager.currentPage) "●" else if (done) "✓" else "○",
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }

        if (items.size > 1) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    items.indices.forEach { i ->
                        val st = jobOf(i)?.state
                        if (st == null || st == State.FAILED || st == State.CANCELED) start(i)
                    }
                },
            ) { Text("ดาวน์โหลดทั้งหมด (${items.size})") }
        }
    }
}

@Composable
private fun ItemCard(
    item: Item,
    viaYtdlp: Boolean,
    job: Job?,
    trimmedName: String?,
    choices: List<Choice>,
    choiceIdx: Int,
    sizeIdx: Int,
    bestRes: Int?,
    onChoice: (Int) -> Unit,
    onSize: (Int) -> Unit,
    onDownload: () -> Unit,
    onTrim: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val busy = job?.state == State.QUEUED || job?.state == State.RUNNING
    val mode = choices[choiceIdx].mode
    val canTrim = item.video && item.duration <= TRIM_MAX_SEC &&
        (viaYtdlp || item.opts.isNotEmpty()) && mode == Mode.VIDEO_BEST

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box {
                AsyncImage(
                    model = item.thumb,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 340.dp),
                )
                Surface(
                    modifier = Modifier.padding(6.dp).align(Alignment.TopStart),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    val label = if (item.video) {
                        "🎞 คลิป" +
                            (if (item.duration > 0) " • ${durText(item.duration)}" else "") +
                            (if (bestRes != null) " • ${bestRes}p" else "")
                    } else {
                        "🖼 รูป"
                    }
                    Text(
                        label,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (viaYtdlp && item.title.isNotBlank()) {
                Text(item.title, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
            }

            // สถานะ
            val status = when {
                job?.state == State.RUNNING -> "⏳ กำลังโหลด ${(job.progress * 100).toInt()}%"
                job?.state == State.QUEUED -> "⏳ รอคิว"
                job?.state == State.DONE -> "✓ โหลดแล้ว"
                job?.state == State.FAILED -> "✗ ไม่สำเร็จ"
                job?.state == State.CANCELED -> "ยกเลิก"
                trimmedName != null -> "✓ บันทึกคลิปที่ตัดแล้ว"
                else -> "ยังไม่ได้โหลด"
            }
            Text(status, style = MaterialTheme.typography.labelLarge)
            if (job?.state == State.RUNNING) {
                LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (job != null && job.state == State.FAILED && job.message.isNotBlank()) {
                Text(job.message, style = MaterialTheme.typography.bodySmall)
            }

            // เลือกรูปแบบ / ความละเอียด / ขนาดรูป
            val current = if (item.video) choices[choiceIdx].label else item.opts.getOrNull(sizeIdx)?.label.orEmpty()
            Box {
                OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                    Text("$current  ▾")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (item.video) {
                        choices.forEachIndexed { idx, c ->
                            DropdownMenuItem(text = { Text(c.label) }, onClick = { onChoice(idx); menu = false })
                        }
                    } else {
                        item.opts.forEachIndexed { idx, o ->
                            DropdownMenuItem(text = { Text(o.label) }, onClick = { onSize(idx); menu = false })
                        }
                    }
                }
            }

            Button(onClick = onDownload, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(
                    when {
                        job?.state == State.DONE -> "ดาวน์โหลดอีกครั้ง"
                        job?.state == State.FAILED -> "ลองใหม่"
                        item.video -> "ดาวน์โหลดคลิปนี้"
                        else -> "ดาวน์โหลดรูปนี้"
                    },
                )
            }
            if (item.video) {
                OutlinedButton(onClick = onTrim, enabled = canTrim && !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        when {
                            item.duration > TRIM_MAX_SEC -> "✂ ตัดช่วง (รองรับคลิปไม่เกิน 10 นาที)"
                            mode != Mode.VIDEO_BEST -> "✂ ตัดช่วง (เลือกรูปแบบวิดีโอก่อน)"
                            else -> "✂ ตัดช่วง"
                        },
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}
