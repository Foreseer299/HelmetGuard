package com.helmet.guard.ui.screens

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.domain.ConnectionPhase
import com.helmet.guard.domain.DetectorStage
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.service.HelmetGuardService
import com.helmet.guard.ui.components.InfoCard
import com.helmet.guard.ui.components.MetricCard
import com.helmet.guard.ui.components.RefinedHeader
import com.helmet.guard.ui.components.SectionTitle
import com.helmet.guard.ui.components.StatusPill
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.icons.HealthAndSafety
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardCyan
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardHeroGradient
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    graph: AppGraph,
    requestPermissions: (afterResult: () -> Unit) -> Unit,
    startMonitoring: () -> Unit,
    stopMonitoring: () -> Unit,
    openTelemetry: () -> Unit,
    openContacts: () -> Unit,
    runServiceAction: (String, Intent.() -> Unit) -> Unit
) {
    val connection by graph.ble.state.collectAsState()
    val emergency by graph.incidents.state.collectAsState()
    val monitoring by graph.preferences.monitoringEnabled.collectAsState(initial = false)
    val contactsFlow = remember(graph) { graph.database.contacts().observeAll() }
    val contacts by contactsFlow.collectAsState(initial = emptyList())
    val recording by graph.recorder.state.collectAsState()
    val selectedSim by graph.preferences.smsSubscriptionId.collectAsState(initial = -1)
    val oemConfirmed by graph.preferences.oemSetupConfirmed.collectAsState(initial = false)
    var confirmSos by remember { mutableStateOf(false) }
    val systemRevision = rememberSystemSettingsRevision()
    val guide = remember(graph) { graph.reliability.guide() }
    val enabledContacts = remember(contacts) { contacts.count { it.enabled } }
    var failedChecks by remember { mutableStateOf(0) }

    // Offload Android system IPCs (Notification/Bluetooth/Power/Permission checks) from the UI thread.
    LaunchedEffect(systemRevision, enabledContacts, selectedSim, oemConfirmed) {
        failedChecks = withContext(Dispatchers.IO) {
            val subscriptions = graph.sms.availableSubscriptions()
            val simReady = subscriptions.any { it.first == selectedSim } || (selectedSim < 0 && subscriptions.size == 1)
            graph.reliability.checks(enabledContacts, simReady, oemConfirmed).count { it.required && !it.passed }
        }
    }

    LazyColumn(
        Modifier.statusBarsPadding().padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header") {
            RefinedHeader(
                title = "骑行守护",
                subtitle = "每一程，都安心抵达",
                trailing = {
                    StatusPill(
                        if (monitoring) "守护中" else "未启动",
                        if (monitoring) GuardGreen else GuardOrange
                    )
                }
            )
        }

        item(key = "hero") {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = Color.Transparent
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(GuardHeroGradient)
                        .padding(22.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                            modifier = Modifier.size(54.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.HealthAndSafety, null, tint = Color.White, modifier = Modifier.size(30.dp))
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                when {
                                    emergency.stage in setOf(EmergencyStage.COUNTDOWN, EmergencyStage.LOCATING, EmergencyStage.SENDING) -> "正在处理紧急事件"
                                    connection.phase == ConnectionPhase.READY -> {
                                        val name = connection.device?.name ?: "头盔在线"
                                        if (monitoring) "$name · 安全监测中" else "$name · 守护未开启"
                                    }
                                    monitoring -> "守护服务运行中"
                                    else -> "开启守护后自动监测骑行安全"
                                },
                                color = Color.White,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                connection.message,
                                color = Color.White.copy(alpha = 0.82f),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusPill(
                            if (connection.isReady) "蓝牙数据就绪" else "等待蓝牙数据",
                            if (connection.isReady) GuardCyan else Color.White,
                            onHero = true
                        )
                        if (recording.isRecording) {
                            StatusPill("记录 ${recording.sampleCount} 帧", GuardRed, onHero = true)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = {
                            if (monitoring) stopMonitoring()
                            else requestPermissions { startMonitoring() }
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF144299)
                        )
                    ) {
                        Text(
                            if (monitoring) "结束本次守护" else "开启骑行守护",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        item(key = "metrics") {
            HomeLiveMetrics(graph = graph, bleReady = connection.isReady)
        }

        item(key = "detector") {
            HomeDetectorCard(graph = graph, openTelemetry = openTelemetry)
        }

        item(key = "contacts") {
            Surface(
                onClick = openContacts,
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val ready = failedChecks == 0
                    val tint = if (ready) GuardGreen else GuardOrange
                    Surface(color = tint.copy(alpha = 0.12f), shape = RoundedCornerShape(12.dp)) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            Icon(
                                if (ready) Icons.Outlined.CheckCircle else Icons.Outlined.Warning,
                                null,
                                tint = tint,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            if (ready) "求救链路准备就绪" else "还有 $failedChecks 项求救设置待完善",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            "管理紧急联系人（当前启用 $enabledContacts 位）· ${guide.systemName}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        null,
                        tint = MaterialTheme.colorScheme.outline
                    )
                }
            }
        }

        item(key = "sos") {
            Surface(
                onClick = { confirmSos = true },
                shape = RoundedCornerShape(18.dp),
                color = GuardRed.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, GuardRed.copy(alpha = 0.28f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(vertical = 14.dp, horizontal = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Warning, null, tint = GuardRed, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("手动触发紧急求救", color = GuardRed, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    if (confirmSos) {
        AlertDialog(
            onDismissRequest = { confirmSos = false },
            shape = RoundedCornerShape(24.dp),
            icon = { Icon(Icons.Outlined.Warning, null, tint = GuardRed) },
            title = { Text("启动紧急求救？") },
            text = { Text("将进入 5 秒倒计时。倒计时结束后会定位并向所有启用的紧急联系人发送真实短信。") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmSos = false
                        requestPermissions {
                            startMonitoring()
                            runServiceAction(HelmetGuardService.ACTION_MANUAL_SOS) {
                                putExtra(HelmetGuardService.EXTRA_SIMULATION, false)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GuardRed)
                ) { Text("开始倒计时") }
            },
            dismissButton = { TextButton(onClick = { confirmSos = false }) { Text("返回") } }
        )
    }
}

@Composable
private fun HomeLiveMetrics(graph: AppGraph, bleReady: Boolean) {
    val sample by graph.runtime.telemetry.collectAsState()
    var expiryTick by remember { mutableStateOf(0L) }

    LaunchedEffect(sample?.receivedElapsedMs) {
        if (sample != null) {
            delay(5_100L)
            expiryTick = SystemClock.elapsedRealtime()
        }
    }

    val now = maxOf(SystemClock.elapsedRealtime(), sample?.receivedElapsedMs ?: 0L, expiryTick)
    val liveSample = sample?.takeIf { now - it.receivedElapsedMs in 0..5_000 }
    val batterySample = liveSample?.takeIf { bleReady && it.batteryValid }
    val powerFault = liveSample?.let { it.powerReported && !it.powerValid } == true
    val (powerValue, powerUnit) = when {
        liveSample == null -> "--" to "未上报"
        powerFault -> "异常" to "0x40"
        liveSample.powerReported && liveSample.powerValid && liveSample.powerMw != null -> liveSample.formattedPowerMetric()
        bleReady -> "--" to "待上报"
        else -> "--" to "未上报"
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard(
                icon = GuardIcons.Bolt,
                label = "合加速度",
                value = liveSample?.let { String.format("%.2f", it.accelerationG) } ?: "--",
                unit = "g",
                accent = GuardBlue,
                modifier = Modifier.weight(1f)
            )
            MetricCard(
                icon = GuardIcons.Gyro,
                label = "角速度",
                value = liveSample?.let { String.format("%.0f", it.angularSpeedDps) } ?: "--",
                unit = "°/s",
                accent = GuardCyan,
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard(
                icon = GuardIcons.Battery,
                label = "头盔电量",
                value = batterySample?.batteryPercent?.toString() ?: "--",
                unit = if (batterySample != null) "%" else "未上报",
                accent = GuardGreen,
                modifier = Modifier.weight(1f)
            )
            MetricCard(
                icon = GuardIcons.Power,
                label = "头盔功率",
                value = powerValue,
                unit = powerUnit,
                accent = if (powerFault) GuardRed else GuardOrange,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun HomeDetectorCard(graph: AppGraph, openTelemetry: () -> Unit) {
    val detector by graph.runtime.detector.collectAsState()
    InfoCard {
        SectionTitle("检测引擎", detector.label) {
            StatusPill(
                when (detector.stage) {
                    DetectorStage.IDLE -> "监测中"
                    DetectorStage.CANDIDATE, DetectorStage.OBSERVING -> "复核冲击"
                    DetectorStage.VERIFYING_STILLNESS -> "确认状态"
                    DetectorStage.COOLDOWN -> "事故处理中"
                },
                if (detector.confidence > 0.65f) GuardRed else GuardGreen
            )
        }
        LinearProgressIndicator(
            progress = { detector.confidence },
            modifier = Modifier.fillMaxWidth().height(7.dp).clip(CircleShape),
            color = if (detector.confidence > 0.65f) GuardRed else GuardBlue,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "峰值 %.2fg · 旋转 %.0f°/s · 姿态 %.0f°".format(
                    detector.features.peakAccelerationG,
                    detector.features.peakAngularSpeedDps,
                    detector.features.orientationChangeDeg
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(
                onClick = openTelemetry,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) {
                Text("实时曲线 →", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
