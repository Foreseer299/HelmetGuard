package com.helmet.guard.ui.screens

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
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
import com.helmet.guard.core.detector.ThresholdSyncPayload
import com.helmet.guard.core.detector.toDetectorConfig
import com.helmet.guard.data.prefs.GuardPreferences
import com.helmet.guard.domain.RecordingChannels
import com.helmet.guard.domain.RecordingLabel
import com.helmet.guard.domain.SensitivityMode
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TelemetryScreen(
    graph: AppGraph,
    startMonitoring: () -> Unit,
    runServiceAction: (String, Intent.() -> Unit) -> Unit
) {
    val recording by graph.recorder.state.collectAsState()
    val connection by graph.ble.state.collectAsState()
    val testMode by graph.preferences.testModeEnabled.collectAsState(initial = false)
    val sensitivityMode by graph.preferences.sensitivityMode.collectAsState(initial = SensitivityMode.BALANCED)
    val recentFalseAlarms by graph.preferences.recentFalseAlarmCount.collectAsState(initial = 0)
    val syncState by graph.thresholdSync.state.collectAsState()
    val eventTags by graph.preferences.eventTags.collectAsState(initial = GuardPreferences.DEFAULT_EVENT_TAGS)
    val tagLookbackEnabled by graph.preferences.tagLookbackEnabled.collectAsState(initial = true)
    val tagLookbackSeconds by graph.preferences.tagLookbackSeconds.collectAsState(initial = 25)
    val tagForwardSeconds by graph.preferences.tagForwardSeconds.collectAsState(initial = 8)

    var showSpecialRecordDialog by remember { mutableStateOf(false) }
    var showTagManagerDialog by remember { mutableStateOf(false) }
    var showAlignWindowDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LazyColumn(
        Modifier.statusBarsPadding().padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header") {
            TelemetryHeader(
                graph = graph,
                recordingActive = recording.isRecording,
                sampleCount = recording.sampleCount,
                testMode = testMode
            )
        }

        // Unified Data Collection, Test Silence Mode & Dual-Tagging Workbench (matches InfoCard style)
        item(key = "collection-workbench") {
            InfoCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("测试采集模式", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            if (testMode) "通知栏常驻提醒中 · 不报警不发短信（仅手动关闭）"
                            else "人工路测搜集数据时开启，屏蔽报警倒计时与发短信",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (testMode) GuardCyan else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = testMode,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                graph.preferences.setTestModeEnabled(enabled)
                                if (enabled) {
                                    runServiceAction(HelmetGuardService.ACTION_SYNC_TEST_MODE) {}
                                } else {
                                    runServiceAction(HelmetGuardService.ACTION_DISABLE_TEST_MODE) {}
                                }
                            }
                        }
                    )
                }

                RefinedDivider()

                if (!recording.isRecording) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                runServiceAction(HelmetGuardService.ACTION_CONNECT_ONLY) {}
                                scope.launch {
                                    graph.recorder.start(
                                        label = RecordingLabel.ROAD_SURVEY,
                                        notes = "路测连续采集",
                                        channels = RecordingChannels(),
                                        deviceName = connection.device?.name ?: "未连接/待机",
                                        isSimulation = false
                                    )
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1.4f).height(48.dp)
                        ) {
                            Text("开始参数记录", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { showSpecialRecordDialog = true },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).height(48.dp)
                        ) {
                            Text("专项短实验", fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            if (tagLookbackEnabled) "对齐窗口：前 ${tagLookbackSeconds}s + 后 ${tagForwardSeconds}s"
                            else "对齐窗口：仅捕获按下后 ${tagForwardSeconds}s（适合提前按）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Row {
                            TextButton(
                                onClick = { showAlignWindowDialog = true },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) { Text("对齐窗口") }
                            TextButton(
                                onClick = { showTagManagerDialog = true },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) { Text("管理标签") }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatusPill("${recording.label.displayName} · ${recording.sampleCount} 帧", GuardRed)
                                if (recording.suppressedAlerts > 0) {
                                    StatusPill("已拦截 ${recording.suppressedAlerts} 次报警", GuardCyan)
                                }
                            }
                            Text(
                                if (tagLookbackEnabled) "对齐窗口：前 ${tagLookbackSeconds}s + 后 ${tagForwardSeconds}s（点右侧可调）"
                                else "对齐窗口：仅捕获按下后 ${tagForwardSeconds}s 内波动",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = { scope.launch { graph.recorder.stop() } },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = GuardRed),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Outlined.Close, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("停止保存", fontWeight = FontWeight.Bold)
                        }
                    }

                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        eventTags.forEach { tag ->
                            val isPending = recording.pendingForwardTag == tag
                            FilledTonalButton(
                                onClick = {
                                    scope.launch {
                                        val feedback = graph.recorder.markRoadEvent(
                                            tag = tag,
                                            lookbackEnabled = tagLookbackEnabled,
                                            lookbackSeconds = tagLookbackSeconds,
                                            forwardSeconds = tagForwardSeconds
                                        )
                                        graph.runtime.postMessage(feedback)
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = if (isPending) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = GuardOrange.copy(alpha = 0.18f),
                                        contentColor = GuardOrange
                                    )
                                } else ButtonDefaults.filledTonalButtonColors(),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(if (isPending) "⏳ $tag" else tag, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        OutlinedButton(
                            onClick = { showAlignWindowDialog = true },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text("窗口 ${if (tagLookbackEnabled) "${tagLookbackSeconds}/${tagForwardSeconds}s" else "后${tagForwardSeconds}s"}")
                        }
                        OutlinedButton(
                            onClick = { showTagManagerDialog = true },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Outlined.Edit, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("增改")
                        }
                    }

                    if (recording.markers.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                recording.markers.take(4).forEach { marker ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            if (marker.pendingForward) "• [${marker.tag}] 正在捕获前方波动…"
                                            else "• [${marker.tag}] 峰值 %.2fg · 对齐 %.1fs 前（%d帧）".format(
                                                marker.peakAccG,
                                                marker.offsetSeconds.coerceAtLeast(0f),
                                                marker.frameCount
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(
                                            onClick = { scope.launch { graph.recorder.undoMarker(marker.markerId) } },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(24.dp)
                                        ) {
                                            Text("撤销", style = MaterialTheme.typography.labelSmall, color = GuardRed)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "live-charts") {
            TelemetryLiveCharts(graph = graph)
        }

        item(key = "attitude-features") {
            TelemetryAttitudeAndFeatures(graph = graph)
        }

        // Sensitivity Mode & Reserved Cloud/Firmware Sync Section inside the Lab / Threshold area
        item(key = "sensitivity-card") {
            val cfg = sensitivityMode.toDetectorConfig()
            InfoCard {
                SectionTitle("触发阈值模式", syncState.label) {
                    StatusPill(sensitivityMode.displayName, GuardBlue)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SensitivityMode.entries.forEach { mode ->
                        FilterChip(
                            selected = sensitivityMode == mode,
                            onClick = {
                                scope.launch {
                                    graph.preferences.setSensitivityMode(mode)
                                    graph.thresholdSync.syncProfile(ThresholdSyncPayload(mode, mode.toDetectorConfig(), 0))
                                }
                            },
                            label = { Text(mode.displayName) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text(
                    "${sensitivityMode.shortDesc}（冲击 ≥ %.1fg · 强冲击 ≥ %.1fg · 旋转 ≥ %.0f°/s · 触发分 %.2f）".format(
                        cfg.impactThresholdG,
                        cfg.hardImpactThresholdG,
                        cfg.rotationThresholdDps,
                        cfg.triggerScore
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (recentFalseAlarms >= 3 && sensitivityMode != SensitivityMode.RELAXED) {
                    Surface(
                        color = GuardOrange.copy(alpha = 0.10f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "近期已累计 $recentFalseAlarms 次误触发，建议切换为宽松模式",
                                style = MaterialTheme.typography.bodySmall,
                                color = GuardOrange,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                scope.launch {
                                    val target = if (sensitivityMode == SensitivityMode.STRICT) SensitivityMode.BALANCED else SensitivityMode.RELAXED
                                    graph.preferences.setSensitivityMode(target)
                                    graph.thresholdSync.syncProfile(ThresholdSyncPayload(target, target.toDetectorConfig(), 0))
                                }
                            }) { Text("一键切换") }
                        }
                    }
                }
            }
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
                RefinedNote("减速带与头盔掉落用于验证误报排除；如需录制模拟曲线，请点击上方“专项短实验”并勾选“标记为模拟数据”。")
            }
        }
    }

    if (showSpecialRecordDialog) {
        SpecialExperimentRecordingDialog(
            onDismiss = { showSpecialRecordDialog = false },
            onStart = { label, notes, channels, simulation ->
                showSpecialRecordDialog = false
                if (simulation) startMonitoring() else runServiceAction(HelmetGuardService.ACTION_CONNECT_ONLY) {}
                scope.launch {
                    graph.recorder.start(label, notes, channels, connection.device?.name ?: "未连接/模拟", simulation)
                }
            }
        )
    }

    if (showTagManagerDialog) {
        EventTagManagerDialog(
            currentTags = eventTags,
            onDismiss = { showTagManagerDialog = false },
            onSave = { updated ->
                scope.launch { graph.preferences.saveEventTags(updated) }
                showTagManagerDialog = false
            }
        )
    }

    if (showAlignWindowDialog) {
        TagAlignmentWindowDialog(
            initialLookbackEnabled = tagLookbackEnabled,
            initialLookbackSeconds = tagLookbackSeconds,
            initialForwardSeconds = tagForwardSeconds,
            onDismiss = { showAlignWindowDialog = false },
            onSave = { lbEnabled, lbSec, fwSec ->
                scope.launch {
                    graph.preferences.setTagLookbackEnabled(lbEnabled)
                    graph.preferences.setTagLookbackSeconds(lbSec)
                    graph.preferences.setTagForwardSeconds(fwSec)
                }
                showAlignWindowDialog = false
            }
        )
    }
}

@Composable
private fun TagAlignmentWindowDialog(
    initialLookbackEnabled: Boolean,
    initialLookbackSeconds: Int,
    initialForwardSeconds: Int,
    onDismiss: () -> Unit,
    onSave: (Boolean, Int, Int) -> Unit
) {
    var lookbackEnabled by remember(initialLookbackEnabled) { mutableStateOf(initialLookbackEnabled) }
    var lookbackSlider by remember(initialLookbackSeconds) { mutableFloatStateOf(initialLookbackSeconds.toFloat()) }
    var forwardSlider by remember(initialForwardSeconds) { mutableFloatStateOf(initialForwardSeconds.toFloat()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("标签波动自动对齐窗口") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("匹配按下前的历史波动", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            if (lookbackEnabled) "适合过坎之后再掏手机补按标签"
                            else "已关闭：每次仅捕获按下之后的未来波动（适合提前按标签）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = lookbackEnabled, onCheckedChange = { lookbackEnabled = it })
                }

                if (lookbackEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("往前（过去）查找时长", style = MaterialTheme.typography.bodyMedium)
                            StatusPill("${lookbackSlider.toInt()} 秒", GuardBlue)
                        }
                        Slider(
                            value = lookbackSlider,
                            onValueChange = { lookbackSlider = it },
                            valueRange = 3f..45f
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("往后（未来）捕获时长", style = MaterialTheme.typography.bodyMedium)
                        StatusPill("${forwardSlider.toInt()} 秒", GuardCyan)
                    }
                    Slider(
                        value = forwardSlider,
                        onValueChange = { forwardSlider = it },
                        valueRange = 3f..30f
                    )
                    Text(
                        "拖动滑块调节按下标签后等待过坎/急刹波动的时间窗口（3～30 秒）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(lookbackEnabled, lookbackSlider.toInt(), forwardSlider.toInt()) }) {
                Text("保存设置")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun TelemetryHeader(graph: AppGraph, recordingActive: Boolean, sampleCount: Int, testMode: Boolean) {
    val sample by graph.runtime.telemetry.collectAsState()
    var expiryTick by remember { mutableStateOf(0L) }
    LaunchedEffect(sample?.receivedElapsedMs) {
        if (sample != null) {
            delay(5_100L)
            expiryTick = SystemClock.elapsedRealtime()
        }
    }
    val now = maxOf(SystemClock.elapsedRealtime(), sample?.receivedElapsedMs ?: 0L, expiryTick)
    val active = sample?.let { now - it.receivedElapsedMs in 0..5_000 } == true
    RefinedHeader(
        title = "实时数据",
        subtitle = "最近 120 帧滚动波形与碰撞特征分析",
        trailing = {
            StatusPill(
                when {
                    recordingActive -> "记录 $sampleCount 帧"
                    testMode -> "测试模式"
                    active -> "实时传输"
                    else -> "等待设备"
                },
                when {
                    recordingActive -> GuardRed
                    testMode -> GuardCyan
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
    var expiryTick by remember { mutableStateOf(0L) }
    var accHistory by remember { mutableStateOf(emptyList<Float>()) }
    var gyroHistory by remember { mutableStateOf(emptyList<Float>()) }

    LaunchedEffect(graph) {
        graph.runtime.telemetry.collect { incoming ->
            if (incoming != null && SystemClock.elapsedRealtime() - incoming.receivedElapsedMs in -500L..5_000L) {
                accHistory = (accHistory + incoming.accelerationG).takeLast(120)
                gyroHistory = (gyroHistory + incoming.angularSpeedDps).takeLast(120)
            }
        }
    }
    LaunchedEffect(sample?.receivedElapsedMs) {
        if (sample != null) {
            delay(5_100L)
            expiryTick = SystemClock.elapsedRealtime()
        }
    }

    val now = maxOf(SystemClock.elapsedRealtime(), sample?.receivedElapsedMs ?: 0L, expiryTick)
    val liveSample = sample?.takeIf { now - it.receivedElapsedMs in 0..5_000 }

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
    var expiryTick by remember { mutableStateOf(0L) }
    LaunchedEffect(sample?.receivedElapsedMs) {
        if (sample != null) {
            delay(5_100L)
            expiryTick = SystemClock.elapsedRealtime()
        }
    }
    val now = maxOf(SystemClock.elapsedRealtime(), sample?.receivedElapsedMs ?: 0L, expiryTick)
    val liveSample = sample?.takeIf { now - it.receivedElapsedMs in 0..5_000 }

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
        FeatureRow(
            "供电与功率 (INA219)",
            when {
                liveSample == null -> "--"
                liveSample.powerReported && liveSample.powerValid -> liveSample.formattedPowerSummary()
                liveSample.powerReported -> "0x40 通信异常"
                else -> "24B 基础帧（待固件上报）"
            }
        )
    }
}

@Composable
private fun EventTagManagerDialog(
    currentTags: List<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit
) {
    var tags by remember(currentTags) { mutableStateOf(currentTags) }
    var newTag by remember { mutableStateOf("") }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var editingText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("自定义路况打标") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "预设或增改骑行路况标签；骑行遇到坑坎、减速带前后点按即可自动对齐波动峰值。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newTag,
                        onValueChange = { newTag = it.take(12) },
                        label = { Text("新增标签（如：石板路）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = newTag.isNotBlank() && newTag.trim() !in tags,
                        onClick = {
                            tags = tags + newTag.trim()
                            newTag = ""
                        }
                    ) {
                        Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                tags.forEachIndexed { idx, tag ->
                    if (editingIndex == idx) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = editingText,
                                onValueChange = { editingText = it.take(12) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                val cleaned = editingText.trim()
                                if (cleaned.isNotEmpty()) {
                                    tags = tags.toMutableList().also { it[idx] = cleaned }.distinct()
                                }
                                editingIndex = null
                            }) { Text("确定") }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(tag, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Row {
                                IconButton(
                                    onClick = { editingIndex = idx; editingText = tag },
                                    modifier = Modifier.size(32.dp)
                                ) { Icon(Icons.Outlined.Edit, "修改", modifier = Modifier.size(17.dp)) }
                                if (tags.size > 1) {
                                    IconButton(
                                        onClick = { tags = tags.filterIndexed { i, _ -> i != idx } },
                                        modifier = Modifier.size(32.dp)
                                    ) { Icon(Icons.Outlined.Delete, "删除", tint = GuardRed, modifier = Modifier.size(17.dp)) }
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = { tags = GuardPreferences.DEFAULT_EVENT_TAGS }) {
                    Text("恢复默认预设")
                }
            }
        },
        confirmButton = { Button(onClick = { onSave(tags) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpecialExperimentRecordingDialog(
    onDismiss: () -> Unit,
    onStart: (RecordingLabel, String, RecordingChannels, Boolean) -> Unit
) {
    var label by remember { mutableStateOf(RecordingLabel.CRASH_TEST) }
    var notes by remember { mutableStateOf("") }
    var acceleration by remember { mutableStateOf(true) }
    var gyroscope by remember { mutableStateOf(true) }
    var attitude by remember { mutableStateOf(true) }
    var device by remember { mutableStateOf(true) }
    var features by remember { mutableStateOf(true) }
    var simulation by remember { mutableStateOf(false) }
    val channels = RecordingChannels(acceleration, gyroscope, attitude, device, features)
    val specialLabels = remember { RecordingLabel.entries.filter { it != RecordingLabel.ROAD_SURVEY } }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("新建专项实验记录") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "适合专门进行的单次碰撞、摔头盔等短期实验（整段记录归为同一场景）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("场景标签", fontWeight = FontWeight.SemiBold)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    specialLabels.forEach {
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
