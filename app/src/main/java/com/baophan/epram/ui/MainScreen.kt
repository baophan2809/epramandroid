package com.baophan.epram.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baophan.epram.BuildConfig
import com.baophan.epram.DataMode
import com.baophan.epram.FillEngine
import com.baophan.epram.Fmt
import com.baophan.epram.RunRecord
import com.baophan.epram.Settings
import com.baophan.epram.Snapshot
import com.baophan.epram.SpeedMode
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val Tabular = TextStyle(fontFeatureSettings = "tnum")

@Composable
fun MainScreen() {
    val snap = FillEngine.snapshot
    val settings = FillEngine.settings
    val history = FillEngine.history
    val busy = FillEngine.busy

    // Keep the display awake while memory is held so the run is not interrupted by the lock screen.
    val view = LocalView.current
    val keepOn = snap.running || snap.filled > 0
    DisposableEffect(keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Palette.Bg) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            if (maxWidth >= 840.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Header(snap)
                        HeroCard(snap)
                        ActionsCard(snap, busy)
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SettingsCard(settings, enabled = !snap.running && !busy)
                        HistoryCard(history)
                        Footer()
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Header(snap)
                    HeroCard(snap)
                    ActionsCard(snap, busy)
                    SettingsCard(settings, enabled = !snap.running && !busy)
                    HistoryCard(history)
                    Footer()
                }
            }
        }
    }
}

@Composable
private fun Header(s: Snapshot) {
    val label: String
    val dot: Color
    when {
        s.running -> {
            label = "Đang ép"
            dot = Palette.Accent
        }
        s.filled > 0 -> {
            label = "Đang giữ"
            dot = Palette.Good
        }
        else -> {
            label = "Sẵn sàng"
            dot = Palette.Muted
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Ép RAM", color = Palette.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Palette.Card)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dot)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                label,
                color = Palette.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.testTag("txt_state"),
            )
        }
    }
}

@Composable
private fun HeroCard(s: Snapshot) {
    Panel {
        Text("ĐÃ ÉP", color = Palette.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)
        Row {
            Text(
                Fmt.gbNumber(s.filled),
                color = Palette.Text,
                fontSize = 76.sp,
                fontWeight = FontWeight.Bold,
                style = Tabular,
                modifier = Modifier
                    .alignByBaseline()
                    .testTag("txt_filled"),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "GB",
                color = Palette.Muted,
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.alignByBaseline(),
            )
        }
        Text(
            statusLine(s),
            color = if (s.running) Palette.Accent else Palette.Muted,
            fontSize = 15.sp,
            style = Tabular,
            modifier = Modifier.testTag("txt_status"),
        )
        Spacer(Modifier.height(18.dp))
        MemoryBar(s)
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Palette.Line)
        )
        Spacer(Modifier.height(10.dp))
        if (s.memTotal > 0) StatRow("Tổng RAM", Fmt.size(s.memTotal))
        if (s.swapTotal > 0) {
            val swapUsed = (s.swapTotal - s.swapFree.coerceAtLeast(0)).coerceAtLeast(0)
            StatRow("Swap (zRAM + RAM ảo) đã dùng", "${Fmt.size(swapUsed)} / ${Fmt.size(s.swapTotal)}")
            StatRow("Phần của app bị đẩy sang swap", Fmt.size(s.selfSwap.coerceAtLeast(0)))
        } else {
            StatRow("Swap (zRAM + RAM ảo)", "Không có")
        }
    }
}

private fun statusLine(s: Snapshot): String = when {
    s.running -> {
        val limit = if (s.limitBps > 0) "giới hạn ${Fmt.rate(s.limitBps)}" else "không giới hạn"
        "Đang ép ${Fmt.rate(s.speedBps)} · $limit"
    }
    s.allocFailed ->
        if (FillEngine.is64Bit) {
            "Hệ thống không cấp thêm bộ nhớ được"
        } else {
            "Đã chạm giới hạn của app 32-bit, không xin thêm được"
        }
    s.filled > 0 -> "Đang giữ · ép mất ${Fmt.duration(s.activeMs)}"
    else -> "Chưa ép gì"
}

@Composable
private fun MemoryBar(s: Snapshot) {
    if (s.memTotal <= 0 || s.memAvail < 0) return
    val total = s.memTotal.toFloat()
    val used = (s.memTotal - s.memAvail).coerceAtLeast(0L)
    val mine = s.selfRss.coerceIn(0L, used)
    val others = used - mine
    val fMine = (mine / total).coerceIn(0f, 1f)
    val fOthers = (others / total).coerceIn(0f, 1f)
    val fFree = (1f - fMine - fOthers).coerceIn(0f, 1f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(16.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.Track)
    ) {
        if (fMine > 0.002f) {
            Box(
                Modifier
                    .weight(fMine)
                    .fillMaxHeight()
                    .background(Palette.Accent)
            )
        }
        if (fOthers > 0.002f) {
            Box(
                Modifier
                    .weight(fOthers)
                    .fillMaxHeight()
                    .background(Palette.Other)
            )
        }
        if (fFree > 0.002f) Spacer(Modifier.weight(fFree))
    }
    Spacer(Modifier.height(12.dp))
    LegendRow(Palette.Accent, "App này đang chiếm", Fmt.size(mine))
    LegendRow(Palette.Other, "App khác và hệ thống", Fmt.size(others))
    LegendRow(Palette.Track, "Còn trống", Fmt.size(s.memAvail), outlined = true)
}

@Composable
private fun LegendRow(color: Color, label: String, value: String, outlined: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The free segment has the same colour as the bar's track, so its marker gets an outline to stay visible.
        val marker = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(color)
        Box(if (outlined) marker.border(1.dp, Palette.Muted, CircleShape) else marker)
        Spacer(Modifier.width(8.dp))
        Text(label, color = Palette.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Text(value, color = Palette.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, style = Tabular)
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Palette.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Text(value, color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium, style = Tabular)
    }
}

@Composable
private fun ActionsCard(s: Snapshot, busy: Boolean) {
    Panel {
        if (s.running) {
            Button(
                onClick = { FillEngine.stop() },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .testTag("btn_stop"),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Palette.Danger,
                    contentColor = Color.White,
                    disabledContainerColor = Palette.Track,
                    disabledContentColor = Palette.Muted,
                ),
            ) {
                Text("DỪNG", fontSize = 18.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
            }
        } else {
            Button(
                onClick = { FillEngine.fill(-1) },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .testTag("btn_fill"),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Palette.Accent,
                    contentColor = Palette.OnAccent,
                    disabledContainerColor = Palette.Track,
                    disabledContentColor = Palette.Muted,
                ),
            ) {
                Text(
                    if (s.filled > 0) "ÉP TIẾP TỚI KHI VĂNG" else "ÉP TỚI KHI VĂNG",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AddButton("+100 MB", 100 * FillEngine.MB, !s.running && !busy, "btn_add_100", Modifier.weight(1f))
            AddButton("+500 MB", 500 * FillEngine.MB, !s.running && !busy, "btn_add_500", Modifier.weight(1f))
            AddButton("+1 GB", 1024 * FillEngine.MB, !s.running && !busy, "btn_add_1024", Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = { FillEngine.release() },
            enabled = (s.filled > 0 || s.running) && !busy,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("btn_release"),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.CardHi,
                contentColor = Palette.Good,
                disabledContainerColor = Palette.Track,
                disabledContentColor = Palette.Muted,
            ),
        ) {
            Text("Giải phóng hết", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Khi RAM cạn, các app đang chạy nền sẽ bị tắt và cuối cùng app này cũng văng. " +
                "Hãy lưu việc dang dở ở app khác trước khi ép.",
            color = Palette.Muted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

@Composable
private fun AddButton(label: String, bytes: Long, enabled: Boolean, tag: String, modifier: Modifier) {
    Button(
        onClick = { FillEngine.fill(bytes) },
        enabled = enabled,
        modifier = modifier
            .height(52.dp)
            .testTag(tag),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Palette.CardHi,
            contentColor = Palette.Text,
            disabledContainerColor = Palette.Track,
            disabledContentColor = Palette.Muted,
        ),
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun SettingsCard(settings: Settings, enabled: Boolean) {
    Panel {
        SectionTitle("Tốc độ ép")
        Segmented(SpeedMode.entries.map { it.label }, settings.speed.ordinal, enabled, "speed_") {
            FillEngine.setSpeed(SpeedMode.entries[it])
        }
        Hint(
            when (settings.speed) {
                SpeedMode.AUTO -> "Ép hết ga khi RAM còn trống nhiều, tự giảm tốc khi RAM sắp cạn để máy kịp dọn."
                SpeedMode.FULL -> "Không giới hạn tốc độ. Văng nhanh nhất, máy có thể đơ ở đoạn cuối."
                SpeedMode.MANUAL -> "Giữ một tốc độ cố định do bạn chọn."
            }
        )
        if (settings.speed == SpeedMode.MANUAL) {
            var pos by remember { mutableFloatStateOf(rateToPos(settings.manualMbps)) }
            LaunchedEffect(settings.manualMbps) {
                if (posToRate(pos) != settings.manualMbps) pos = rateToPos(settings.manualMbps)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Giới hạn", color = Palette.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(
                    "${settings.manualMbps} MB/s",
                    color = Palette.Text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = Tabular,
                )
            }
            Slider(
                value = pos,
                onValueChange = {
                    pos = it
                    FillEngine.setManualMbps(posToRate(it))
                },
                enabled = enabled,
                colors = SliderDefaults.colors(
                    thumbColor = Palette.Accent,
                    activeTrackColor = Palette.Accent,
                    inactiveTrackColor = Palette.Track,
                ),
                modifier = Modifier.testTag("slider_rate"),
            )
        }

        Spacer(Modifier.height(18.dp))
        SectionTitle("Dữ liệu ghi vào RAM")
        Segmented(DataMode.entries.map { it.label }, settings.data.ordinal, enabled, "data_") {
            FillEngine.setData(DataMode.entries[it])
        }
        Hint(
            when (settings.data) {
                DataMode.RANDOM -> "Dữ liệu không nén được nên chiếm RAM thật. Dùng khi muốn ép thật sự."
                DataMode.TOUCH -> "Dữ liệu nén được gần hết. Con số ép được sẽ rất lớn vì zRAM nén lại."
            }
        )

        Spacer(Modifier.height(18.dp))
        SectionTitle("Số luồng")
        val options = threadOptions()
        val selected = options.indexOfFirst { it.first == settings.threads }.let { if (it < 0) options.lastIndex else it }
        Segmented(options.map { it.second }, selected, enabled, "threads_") {
            FillEngine.setThreads(options[it].first)
        }
        Hint("Máy có ${FillEngine.cpuCount} nhân CPU. Nhiều luồng thì ép nhanh hơn lúc RAM còn trống.")
    }
}

/** Thread choices as (value, label); value 0 means every core. */
private fun threadOptions(): List<Pair<Int, String>> {
    val cores = FillEngine.cpuCount
    val fixed = listOf(1, 2, 4).filter { it < cores }.map { it to it.toString() }
    return fixed + (0 to "Tất cả ($cores)")
}

// The manual limit slider is logarithmic: 16 MB/s on the left, 4096 MB/s on the right.
private const val RATE_MIN = 16.0
private const val RATE_MAX = 4096.0

private fun posToRate(pos: Float): Int {
    val raw = RATE_MIN * (RATE_MAX / RATE_MIN).pow(pos.coerceIn(0f, 1f).toDouble())
    val step = when {
        raw < 64 -> 4
        raw < 256 -> 16
        raw < 1024 -> 32
        else -> 128
    }
    return ((raw / step).roundToInt() * step).coerceIn(RATE_MIN.toInt(), RATE_MAX.toInt())
}

private fun rateToPos(mbps: Int): Float {
    val clamped = mbps.toDouble().coerceIn(RATE_MIN, RATE_MAX)
    return (ln(clamped / RATE_MIN) / ln(RATE_MAX / RATE_MIN)).toFloat()
}

@Composable
private fun HistoryCard(history: List<RunRecord>) {
    val context = LocalContext.current
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Các lần ép gần đây", Modifier.weight(1f))
            TextButton(onClick = { copyReport(context) }, modifier = Modifier.testTag("btn_copy")) {
                Text("Sao chép nhật ký", color = Palette.Accent, fontSize = 13.sp)
            }
        }
        if (history.isEmpty()) {
            Text(
                "Chưa có lần ép nào. Kết quả sẽ hiện ở đây, kể cả khi app bị văng.",
                color = Palette.Muted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        } else {
            val best = history.maxOf { it.bytes }
            history.take(6).forEachIndexed { index, record ->
                if (index > 0) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(Palette.Line)
                    )
                }
                RecordRow(record, isBest = record.bytes == best && history.size > 1)
            }
        }
    }
}

@Composable
private fun RecordRow(r: RunRecord, isBest: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(Fmt.size(r.bytes), color = Palette.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, style = Tabular)
            if (isBest) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "cao nhất",
                    color = Palette.OnAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Palette.Accent)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(Fmt.time(r.endedAt), color = Palette.Muted, fontSize = 13.sp, style = Tabular)
        }
        Spacer(Modifier.height(2.dp))
        Text(FillEngine.describe(r), color = Palette.Muted, fontSize = 13.sp, lineHeight = 18.sp)
        val ending = if (r.killed) {
            if (r.reason.isNotEmpty()) "Văng: ${r.reason}" else "Văng"
        } else {
            "Đã giải phóng"
        }
        Text(ending, color = if (r.killed) Palette.Accent else Palette.Good, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

private fun copyReport(context: Context) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Ép RAM", FillEngine.buildReport()))
    // Android 13+ shows its own confirmation when the clipboard changes.
    if (Build.VERSION.SDK_INT < 33) {
        Toast.makeText(context, "Đã sao chép nhật ký", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun Footer() {
    Text(
        "Ép RAM ${BuildConfig.VERSION_NAME} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · " +
            "${FillEngine.cpuCount} nhân · ${FillEngine.bitsLabel()}",
        color = Palette.Muted,
        fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

// ---- small building blocks ----

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Palette.Card)
            .padding(20.dp),
        content = content,
    )
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = Palette.Text,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(bottom = 10.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        color = Palette.Muted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.padding(top = 8.dp),
    )
}

/** Single-choice row; each option is exposed to accessibility as a radio button. */
@Composable
private fun Segmented(
    options: List<String>,
    selected: Int,
    enabled: Boolean,
    tagPrefix: String,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.Track)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = index == selected
            val fill = when {
                !isSelected -> Color.Transparent
                enabled -> Palette.Accent
                else -> Palette.Accent.copy(alpha = 0.28f)
            }
            val textColor = when {
                isSelected && enabled -> Palette.OnAccent
                isSelected -> Palette.Text
                enabled -> Palette.Text
                else -> Palette.Muted
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(fill)
                    .selectable(
                        selected = isSelected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 6.dp, vertical = 8.dp)
                    .testTag(tagPrefix + index),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = textColor,
                    fontSize = 14.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        }
    }
}
