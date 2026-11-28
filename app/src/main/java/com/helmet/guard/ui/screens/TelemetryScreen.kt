package com.helmet.guard.ui.screens

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.core.detector.MockScenario
import com.helmet.guard.domain.RecordingChannels
import com.helmet.guard.domain.RecordingLabel
import com.helmet.guard.service.HelmetGuardService
import com.helmet.guard.ui.components.*
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardCyan
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardPurple
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun TelemetryScreen(
    graph: AppGraph,
    startMonitoring: () -> Unit,
    runServiceAction: (String, Intent.() -> Unit) -> Unit
) {
    val recording by graph.recorder.state.collectAsState()
    val connection by graph.ble.state.collectAsState()
    var showRecordDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LazyColumn(
        Modifier.statusBarsPadding().padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header") {
            TelemetryHeader(graph = graph, recordingActive = recording.isRecording, sampleCount = recording.sampleCount)
        }

        item(key = "record-btn") {
            if (recording.isRecording) {
                Button(
                    onClick = { scope.launch { graph.recorder.stop() } },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = GuardRed)
                ) {
                    Icon(Icons.Outlined.Close, null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("停止并保存实验记录（${recording.sampleCount} 帧）", fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = { showRecordDialog = true },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Text("开始参数记录", fontWeight = FontWeight.Bold)
                }
            }
        }

        item(key = "live-charts") {
            TelemetryLiveCharts(graph = graph)
        }

        item(key = "attitude-features") {
            TelemetryAttitudeAndFeatures(graph = graph)
        }

        item(key = "lab-title") { RefinedSection("算法模拟演练", "断开头盔后可回放标准实验波形，绝不会发送真实短信") }
        item(key = "lab-card") {
            InfoCard {
                val nonCrash = remember { MockScenario.entries.filter { it != MockScenario.CRASH } }
                nonCrash.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEach { scenario ->
                            OutlinedButton(
                                onClick = {
                                    startMonitoring()
                                    runServiceAction(HelmetGuardService.ACTION_RUN_SIMULATION) {
                                        putExtra(HelmetGuardService.EXTRA_SCENARIO, scenario.name)
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Outlined.PlayArrow, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(scenario.displayName, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                FilledTonalButton(
                    onClick = {
                        startMonitoring()
                        runServiceAction(HelmetGuardService.ACTION_RUN_SIMULATION) {
                            putExtra(HelmetGuardService.EXTRA_SCENARIO, MockScenario.CRASH.name)
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp)
                ) {
                    Icon(Icons.Outlined.Warning, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("运行：${MockScenario.CRASH.displayName}（触发演练倒计时）", fontWeight = FontWeight.SemiBold)
                }
                RefinedNote("减速带与头盔掉落用于验证误报排除；如需导出波形，请先开启上方“开始参数记录”并勾选“标记为模拟数据”。")
            }
        }
    }

    if (showRecordDialog) {
        RecordingDialog(
            onDismiss = { showRecordDialog = false },
            onStart = { label, notes, channels, simulation ->
                showRecordDialog = false
                startMonitoring()
                scope.launch {
                    graph.recorder.start(label, notes, channels, connection.device?.name ?: "未连接/模拟", simulation)
                }
            }
        )
    }
}

@Composable
private fun TelemetryHeader(graph: AppGraph, recordingActive: Boolean, sampleCount: Int) {
    val sample by graph.runtime.telemetry.collectAsState()
    var active by remember { mutableStateOf(false) }
    LaunchedEffect(sample?.receivedElapsedMs) {
        val ts = sample?.receivedElapsedMs
        if (ts == null) {
            active = false
        } else {
            val remaining = 5_000L - (SystemClock.elapsedRealtime() - ts)
            if (remaining <= 0L) active = false
            else {
                active = true
                delay(remaining + 100L)
                active = false
            }
        }
    }
    RefinedHeader(
        title = "实时数据",
        subtitle = "最近 120 帧滚动波形与碰撞特征分析",
        trailing = {
            StatusPill(
                when {
                    recordingActive -> "记录 $sampleCount 帧"
                    active -> "实时传输"
                    else -> "等待设备"
                },
                when {
                    recordingActive -> GuardRed
                    active -> GuardGreen
                    else -> GuardOrange
                }
            )
        }
    )
}

@Composable
private fun TelemetryLiveCharts(graph: AppGraph) {
    val sample by graph.runtime.telemetry.collectAsState()
    var stale by remember { mutableStateOf(true) }
    var accHistory by remember { mutableStateOf(emptyList<Float>()) }
    var gyroHistory by remember { mutableStateOf(emptyList<Float>()) }

    LaunchedEffect(sample?.receivedElapsedMs) {
        val current = sample ?: run { stale = true; return@LaunchedEffect }
        val remaining = 5_000L - (SystemClock.elapsedRealtime() - current.receivedElapsedMs)
        if (remaining <= 0L) {
            stale = true
        } else {
            stale = false
            accHistory = (accHistory + current.accelerationG).takeLast(120)
            gyroHistory = (gyroHistory + current.angularSpeedDps).takeLast(120)
            delay(remaining + 100L)
            stale = true
        }
    }

    val liveSample = if (!stale) sample else null

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        InfoCard {
            SectionTitle("三轴加速度", "单位：g · 波形展示合加速度")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AxisTile("X 轴", liveSample?.ax, "g", GuardBlue, Modifier.weight(1f))
                AxisTile("Y 轴", liveSample?.ay, "g", GuardCyan, Modifier.weight(1f))
                AxisTile("Z 轴", liveSample?.az, "g", GuardPurple, Modifier.weight(1f))
                AxisTile("合计", liveSample?.accelerationG, "g", GuardRed, Modifier.weight(1f))
            }
            MiniLineChart(
                accHistory,
                GuardBlue,
                Modifier.fillMaxWidth().height(126.dp),
                emptyHint = "连接头盔或运行下方演练后显示加速度波形"
            )
        }

        InfoCard {
            SectionTitle("三轴角速度", "单位：°/s · 波形展示合角速度")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AxisTile("X 轴", liveSample?.gx, "°/s", GuardBlue, Modifier.weight(1f))
                AxisTile("Y 轴", liveSample?.gy, "°/s", GuardCyan, Modifier.weight(1f))
                AxisTile("Z 轴", liveSample?.gz, "°/s", GuardPurple, Modifier.weight(1f))
                AxisTile("合计", liveSample?.angularSpeedDps, "°/s", GuardOrange, Modifier.weight(1f))
            }
            MiniLineChart(
                gyroHistory,
                GuardCyan,
                Modifier.fillMaxWidth().height(126.dp),
                emptyHint = "连接头盔或运行下方演练后显示角速度波形"
            )
        }
    }
}

@Composable
private fun TelemetryAttitudeAndFeatures(graph: AppGraph) {
    val sample by graph.runtime.telemetry.collectAsState()
    val detector by graph.runtime.detector.collectAsState()
    var stale by remember { mutableStateOf(true) }
    LaunchedEffect(sample?.receivedElapsedMs) {
        val ts = sample?.receivedElapsedMs ?: run { stale = true; return@LaunchedEffect }
        val remaining = 5_000L - (SystemClock.elapsedRealtime() - ts)
        if (remaining <= 0L) stale = true
        else {
            stale = false
            delay(remaining + 100L)
            stale = true
        }
    }
    val liveSample = if (!stale) sample else null

    InfoCard {
        SectionTitle("姿态倾角与检测特征", detector.label)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AngleTile("横滚 Roll", liveSample?.roll, Modifier.weight(1f))
            AngleTile("俯仰 Pitch", liveSample?.pitch, Modifier.weight(1f))
            AngleTile("航向 Yaw", liveSample?.yaw, Modifier.weight(1f))
        }
        RefinedDivider()
        FeatureRow("冲击峰值", "%.2f g".format(detector.features.peakAccelerationG))
        FeatureRow("角速度峰值", "%.0f °/s".format(detector.features.peakAngularSpeedDps))
        FeatureRow("姿态变化角", "%.1f°".format(detector.features.orientationChangeDeg))
        FeatureRow("碰撞前运动分", "%.2f".format(detector.features.preImpactMotionScore))
        FeatureRow("碰撞后方差 / RMS", "%.3f / %.1f".format(detector.features.postImpactAccVariance, detector.features.postImpactGyroRms))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordingDialog(
    onDismiss: () -> Unit,
    onStart: (RecordingLabel, String, RecordingChannels, Boolean) -> Unit
) {
    var label by remember { mutableStateOf(RecordingLabel.NORMAL_RIDE) }
    var notes by remember { mutableStateOf("") }
    var acceleration by remember { mutableStateOf(true) }
    var gyroscope by remember { mutableStateOf(true) }
    var attitude by remember { mutableStateOf(true) }
    var device by remember { mutableStateOf(true) }
    var features by remember { mutableStateOf(true) }
    var simulation by remember { mutableStateOf(false) }
    val channels = RecordingChannels(acceleration, gyroscope, attitude, device, features)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("新建实验记录") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("场景标签", fontWeight = FontWeight.SemiBold)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RecordingLabel.entries.forEach {
                        FilterChip(selected = label == it, onClick = { label = it }, label = { Text(it.displayName) })
                    }
                }
                Text("采集通道", fontWeight = FontWeight.SemiBold)
                ChannelCheck("加速度", acceleration) { acceleration = it }
                ChannelCheck("角速度", gyroscope) { gyroscope = it }
                ChannelCheck("姿态倾角", attitude) { attitude = it }
                ChannelCheck("设备状态", device) { device = it }
                ChannelCheck("检测器特征", features) { features = it }
                ChannelCheck("标记为模拟数据", simulation) { simulation = it }
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it.take(120) },
                    label = { Text("实验备注（可选）") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 2
                )
            }
        },
        confirmButton = {
            Button(onClick = { onStart(label, notes, channels, simulation) }, enabled = channels.hasAny) {
                Text("开始记录")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun ChannelCheck(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun AxisTile(label: String, value: Float?, unit: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = color.copy(alpha = 0.08f),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
            Text(if (value == null) "--" else "%.2f".format(value), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AngleTile(label: String, value: Float?, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value?.let { "%.1f°".format(it) } ?: "--", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun FeatureRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
