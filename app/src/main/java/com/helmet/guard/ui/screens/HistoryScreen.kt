package com.helmet.guard.ui.screens

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.data.db.AccidentEntity
import com.helmet.guard.data.db.TelemetrySampleEntity
import com.helmet.guard.domain.RecordingSession
import com.helmet.guard.ui.components.*
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.incidentMetrics
import com.helmet.guard.ui.incidentSourceText
import com.helmet.guard.ui.incidentStageText
import com.helmet.guard.ui.smsStateText
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(graph: AppGraph) {
    val sessions by graph.recorder.sessions.collectAsState()
    val accidentFlow = remember(graph) { graph.database.accidents().observeAll() }
    val accidents by accidentFlow.collectAsState(initial = emptyList())
    var tab by rememberSaveable { mutableStateOf(0) }
    var includeSimulations by rememberSaveable { mutableStateOf(true) }
    var selectedSessionId by remember { mutableStateOf<Long?>(null) }
    val selectedSession = sessions.firstOrNull { it.id == selectedSessionId }
    var pendingDelete by remember { mutableStateOf<RecordingSession?>(null) }
    var exportBusy by remember { mutableStateOf(false) }
    var samplesLoading by remember { mutableStateOf(false) }
    var samplesError by remember { mutableStateOf(false) }
    val visibleSessions = remember(sessions, includeSimulations) { sessions.filter { includeSimulations || !it.isSimulation } }
    val visibleAccidents = remember(accidents, includeSimulations) { accidents.filter { includeSimulations || !it.isSimulation } }
    var sessionSamples by remember { mutableStateOf<List<TelemetrySampleEntity>>(emptyList()) }
    var selectedAccidentId by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LazyColumn(
        Modifier.statusBarsPadding().padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            RefinedHeader(
                title = "历史记录",
                subtitle = if (tab == 0) "轻点记录查看曲线并导出 CSV" else "轻点事件查看处理流程与短信回执",
                trailing = {
                    FilterChip(
                        selected = includeSimulations,
                        onClick = { includeSimulations = !includeSimulations },
                        label = { Text("含演练") }
                    )
                }
            )
        }

        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("参数记录 ${sessions.size}", "事故事件 ${accidents.size}").forEachIndexed { index, label ->
                        val active = tab == index
                        Surface(
                            onClick = { tab = index },
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                            contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                label,
                                modifier = Modifier.padding(vertical = 9.dp),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }

        if (tab == 0) {
            if (visibleSessions.isEmpty()) {
                item {
                    RefinedEmptyState(
                        icon = GuardIcons.Waveform,
                        title = if (sessions.isEmpty()) "暂无参数记录" else "暂无真实设备记录",
                        detail = "前往“数据”页可开始录制传感器波形；勾选右上角“含演练”可查看模拟记录。"
                    )
                }
            } else {
                items(visibleSessions, key = { it.id }) { session ->
                    RefinedGroup(
                        modifier = Modifier.testTag("session-${session.id}"),
                        onClick = { selectedSessionId = session.id },
                        verticalSpacing = 8.dp
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Surface(color = GuardBlue.copy(alpha = 0.11f), shape = RoundedCornerShape(12.dp)) {
                                Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                                    Icon(GuardIcons.Waveform, null, tint = GuardBlue, modifier = Modifier.size(20.dp))
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(session.label.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(formatTime(session.startedAtMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            StatusPill(
                                if (session.endedAtMs == null) "记录中" else "${session.sampleCount} 帧",
                                if (session.endedAtMs == null) GuardRed else GuardGreen
                            )
                        }
                        if (session.notes.isNotBlank()) {
                            Text(session.notes, style = MaterialTheme.typography.bodyMedium)
                        }
                        RefinedDivider(indented = true)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${session.deviceName} · ${channelText(session)}${if (session.isSimulation) " · 模拟" else ""}${if (session.eventSummary.isNotBlank()) " · ${session.eventSummary}" else ""}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        if (!exportBusy) scope.launch {
                                            exportBusy = true
                                            try { exportSession(context, graph, session.id) } finally { exportBusy = false }
                                        }
                                    },
                                    enabled = !exportBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Icon(Icons.Outlined.Share, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("导出 CSV")
                                }
                                IconButton(
                                    onClick = { pendingDelete = session },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(Icons.Outlined.Delete, "删除这条参数记录", tint = GuardRed, modifier = Modifier.size(19.dp))
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (visibleAccidents.isEmpty()) {
                item {
                    RefinedEmptyState(
                        icon = GuardIcons.ShieldCheck,
                        title = "暂无事故事件",
                        detail = "真实求救与模拟演练的处理结果会记录在这里，骑行平安是最好的消息。",
                        tint = GuardGreen
                    )
                }
            } else {
                items(visibleAccidents, key = { it.eventId }) { accident ->
                    val accent = stageColor(accident.stage)
                    RefinedGroup(
                        onClick = { selectedAccidentId = accident.eventId },
                        verticalSpacing = 8.dp
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Surface(color = accent.copy(alpha = 0.12f), shape = RoundedCornerShape(12.dp)) {
                                Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                                    Icon(GuardIcons.Sms, null, tint = accent, modifier = Modifier.size(20.dp))
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    if (accident.isSimulation) "模拟事故演练" else "疑似事故事件",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(formatTime(accident.detectedAtMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            StatusPill(incidentStageText(accident.stage), accent)
                        }
                        Text(accident.detail, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            incidentMetrics(accident.confidence, accident.peakAccelerationG, accident.orientationChangeDeg),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val latitude = accident.latitude
                        val longitude = accident.longitude
                        if (latitude != null && longitude != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(Icons.Outlined.LocationOn, null, tint = GuardBlue, modifier = Modifier.size(15.dp))
                                    Text(
                                        "%.5f, %.5f".format(latitude, longitude) +
                                            (accident.locationAccuracyMeters?.let { " · 精度约 %.0f 米".format(it) } ?: " · 精度未确认"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(selectedSession?.id, selectedSession?.endedAtMs) {
        sessionSamples = emptyList()
        val session = selectedSession ?: return@LaunchedEffect
        do {
            samplesLoading = sessionSamples.isEmpty()
            samplesError = false
            try {
                sessionSamples = graph.recorder.loadSamples(session.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                samplesError = true
            } finally {
                samplesLoading = false
            }
            if (session.endedAtMs != null || samplesError) break
            delay(1_000)
        } while (true)
    }

    selectedSession?.let { session ->
        SessionDetailDialog(session, sessionSamples, samplesLoading, samplesError, exportBusy, { selectedSessionId = null }) {
            if (!exportBusy) scope.launch {
                exportBusy = true
                try { exportSession(context, graph, session.id) } finally { exportBusy = false }
            }
        }
    }

    pendingDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除这条参数记录？") },
            text = {
                Text(
                    "${session.label.displayName} · ${formatTime(session.startedAtMs)}\n" +
                        if (session.endedAtMs == null) "这条记录仍在采集，确认后会停止采集并删除已有数据。此操作不可撤销。"
                        else "会删除这次采集的数据。已导出的 CSV 文件不会受影响，此操作不可撤销。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        try {
                            graph.recorder.delete(session.id)
                            if (selectedSessionId == session.id) selectedSessionId = null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            graph.runtime.postMessage("删除未完成，请稍后重试。")
                        }
                    }
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("保留记录") } }
        )
    }

    accidents.find { it.eventId == selectedAccidentId }?.let {
        AccidentDetailDialog(graph, it) { selectedAccidentId = null }
    }
}

@Composable
private fun SessionDetailDialog(
    session: RecordingSession,
    rows: List<TelemetrySampleEntity>,
    loading: Boolean,
    loadError: Boolean,
    exporting: Boolean,
    dismiss: () -> Unit,
    export: () -> Unit
) {
    val acceleration = rows.mapNotNull { it.accelerationG }
    val gyro = rows.mapNotNull { it.angularSpeedDps }
    val taggedCounts = remember(rows) {
        rows.filter { !it.eventTag.isNullOrBlank() }
            .groupBy { it.eventMarkerId to it.eventTag.orEmpty() }
            .map { (_, group) ->
                val tag = group.first().eventTag.orEmpty()
                val peak = group.maxOfOrNull { it.accelerationG ?: 1f } ?: 1f
                "$tag（峰值 %.2fg · %d帧）".format(peak, group.size)
            }
    }
    val alarmRows = remember(rows) {
        rows.filter { !it.alarmTriggered.isNullOrBlank() }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(session.label.displayName) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${session.sampleCount} 帧 · ${duration(session)} · ${formatTime(session.startedAtMs)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (alarmRows.isNotEmpty()) {
                    Surface(
                        color = GuardRed.copy(alpha = 0.08f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("报警触发记录（共 ${alarmRows.size} 次）", style = MaterialTheme.typography.labelMedium, color = GuardRed)
                            alarmRows.take(8).forEach { r ->
                                val src = when (r.alarmTriggered) {
                                    "HELMET_HARDWARE" -> "头盔硬件触发"
                                    "PHONE_ALGORITHM" -> "手机算法触发"
                                    "PHONE_AND_HARDWARE" -> "手机+头盔同时触发"
                                    else -> r.alarmTriggered.orEmpty()
                                }
                                Text(
                                    "• $src · %.2fg${r.eventTag?.let { " · 标签[$it]" }.orEmpty()}".format(r.accelerationG ?: r.impactPeakG ?: 1f),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
                if (taggedCounts.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("已标定路况波动", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            taggedCounts.forEach { line ->
                                Text("• $line", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (loading) Text("正在读取数据…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (loadError) Text("数据读取失败，请关闭后重新打开。", color = MaterialTheme.colorScheme.error)
                Text("加速度曲线", fontWeight = FontWeight.SemiBold)
                MiniLineChart(acceleration.downsample(), GuardBlue, Modifier.fillMaxWidth().height(96.dp), emptyHint = "暂无加速度采样点")
                Text(
                    "峰值 ${acceleration.maxOrNull()?.let { "%.2fg".format(it) } ?: "--"} · 平均 ${acceleration.takeIf { it.isNotEmpty() }?.average()?.let { "%.2fg".format(it) } ?: "--"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("角速度曲线", fontWeight = FontWeight.SemiBold)
                MiniLineChart(gyro.downsample(), GuardOrange, Modifier.fillMaxWidth().height(96.dp), emptyHint = "暂无角速度采样点")
                Text(
                    "峰值 ${gyro.maxOrNull()?.let { "%.0f°/s".format(it) } ?: "--"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (session.notes.isNotBlank()) Text("备注：${session.notes}", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = export, enabled = !exporting) { Text(if (exporting) "正在导出…" else "导出 CSV") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } }
    )
}

@Composable
private fun AccidentDetailDialog(graph: AppGraph, accident: AccidentEntity, dismiss: () -> Unit) {
    val partsFlow = remember(graph, accident.eventId) { graph.database.smsParts().observeForEvent(accident.eventId) }
    val parts by partsFlow.collectAsState(initial = emptyList())
    AlertDialog(
        onDismissRequest = dismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (accident.isSimulation) "模拟演练详情" else "事故与短信回执") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FeatureLine("处理状态", incidentStageText(accident.stage))
                FeatureLine("检测来源", incidentSourceText(accident.source))
                FeatureLine("可信度", "${(accident.confidence * 100).toInt()}%")
                FeatureLine("冲击 / 旋转", "%.2fg / %.0f°/s".format(accident.peakAccelerationG, accident.peakAngularSpeedDps))
                Text(accident.detail, style = MaterialTheme.typography.bodyMedium)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("短信回执", style = MaterialTheme.typography.titleSmall)
                RefinedNote("提交成功表示运营商已接受；送达成功需对方网络回执。无回执不等于发送失败。")
                if (parts.isEmpty()) {
                    Text(
                        if (accident.isSimulation) "模拟演练未发送真实短信" else "暂无短信分段回执",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                parts.forEach { part ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "${part.contactName} · ${if (part.kind == "SENT") "提交回执" else "送达回执"} ${part.partIndex + 1}/${part.partCount}：${smsStateText(part.state)}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(part.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("完成") } }
    )
}

@Composable
private fun FeatureLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(value, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
    }
}

private val timeFormatter = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA) }
private fun formatTime(ms: Long): String = timeFormatter.get()!!.format(Date(ms))
private fun duration(session: RecordingSession): String = session.endedAtMs?.let { "${((it - session.startedAtMs) / 1_000).coerceAtLeast(0)} 秒" } ?: "进行中"
private fun channelText(session: RecordingSession): String = buildList {
    if (session.channels.acceleration) add("加速度")
    if (session.channels.gyroscope) add("角速度")
    if (session.channels.attitude) add("姿态")
    if (session.channels.detectorFeatures) add("特征")
}.joinToString("/")
private fun List<Float>.downsample(): List<Float> {
    if (size <= 180) return this
    val step = size / 180f
    return List(180) { this[(it * step).toInt().coerceAtMost(lastIndex)] }
}
private fun stageColor(stage: String) = when (stage) {
    "SENT" -> GuardGreen
    "FAILED" -> GuardRed
    "CANCELLED", "SIMULATED", "PARTIAL_SUCCESS" -> GuardOrange
    else -> GuardBlue
}

private suspend fun exportSession(context: android.content.Context, graph: AppGraph, sessionId: Long) {
    try {
        val intent = graph.recorder.createCsvShareIntent(sessionId)
        if (intent == null) graph.runtime.postMessage("这条记录已不存在")
        else context.startActivity(Intent.createChooser(intent, "导出 CSV"))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        graph.runtime.postMessage("无法导出记录，请检查可用存储空间和分享应用")
    }
}
