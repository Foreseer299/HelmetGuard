package com.helmet.guard.ui.screens

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.helmet.guard.AppGraph
import com.helmet.guard.domain.ConnectionPhase
import com.helmet.guard.domain.HelmetDevice
import com.helmet.guard.domain.TelemetrySample
import com.helmet.guard.ui.components.*
import com.helmet.guard.ui.connectionPhaseText
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardCyan
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardPurple
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DeviceScreen(
    graph: AppGraph,
    requestPermissions: (afterResult: () -> Unit) -> Unit,
    startConnectionService: () -> Unit,
    associateCompanion: () -> Unit
) {
    val connection by graph.ble.state.collectAsState()
    val devices by graph.ble.devices.collectAsState()
    val loss by graph.ble.packetLoss.collectAsState()
    val boundAddress by graph.preferences.boundAddress.collectAsState(initial = null)
    val autoStart by graph.preferences.autoStartOnConnect.collectAsState(initial = false)
    val boundName by graph.preferences.boundName.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val systemRevision = rememberSystemSettingsRevision()

    var btEnabled by remember { mutableStateOf(true) }
    var locationAvailable by remember { mutableStateOf(false) }
    var activeSystemHelmets by remember { mutableStateOf<List<HelmetDevice>>(emptyList()) }

    // Query OS Bluetooth/Location state off the main UI thread so scrolling stays 60/120fps.
    LaunchedEffect(systemRevision, connection.phase, boundAddress) {
        val (enabled, locOk, activeHelmets) = withContext(Dispatchers.IO) {
            Triple(
                graph.ble.isBluetoothEnabled(),
                graph.location.hasForegroundPermission() && graph.location.isLocationEnabled(),
                graph.ble.activeSystemConnectedHelmets()
            )
        }
        btEnabled = enabled
        locationAvailable = locOk
        activeSystemHelmets = if (enabled) activeHelmets else emptyList()

        if (enabled && !graph.ble.isExplicitlyDisconnected &&
            connection.phase in setOf(ConnectionPhase.UNBOUND, ConnectionPhase.DISCONNECTED)
        ) {
            val matched = activeHelmets.firstOrNull { !boundAddress.isNullOrBlank() && it.address.equals(boundAddress, ignoreCase = true) }
                ?: activeHelmets.firstOrNull()
            if (matched != null) {
                startConnectionService()
                graph.ble.connect(matched.address, matched.name, autoAttachedFromSystem = true)
            }
        }
    }

    val effectivePhase = if (!btEnabled) ConnectionPhase.BLUETOOTH_OFF else connection.phase
    val busy = btEnabled && effectivePhase in setOf(
        ConnectionPhase.CONNECTING,
        ConnectionPhase.NEGOTIATING,
        ConnectionPhase.DISCOVERING,
        ConnectionPhase.SUBSCRIBING
    )
    val scanning = btEnabled && effectivePhase == ConnectionPhase.SCANNING
    var showOtherDevices by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showCalibration by remember { mutableStateOf(false) }
    var showForget by remember { mutableStateOf(false) }

    val mergedDevices = remember(btEnabled, devices, activeSystemHelmets) {
        if (!btEnabled) emptyList()
        else {
            val extras = activeSystemHelmets.filter { active -> devices.none { it.address.equals(active.address, ignoreCase = true) } }
            (extras + devices).sortedWith(compareByDescending<HelmetDevice> { it.isCompatible }.thenByDescending { it.rssi ?: -999 })
        }
    }
    val compatibleDevices = remember(mergedDevices) { mergedDevices.filter { it.isCompatible } }
    val visibleDevices = if (showOtherDevices) mergedDevices else compatibleDevices

    fun scan() {
        requestPermissions {
            if (graph.ble.hasPermissions()) {
                startConnectionService()
                graph.ble.startScan()
            } else {
                graph.runtime.postMessage("请先允许附近设备权限，再扫描头盔。")
            }
        }
    }

    LazyColumn(
        Modifier.statusBarsPadding().padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header") { RefinedHeader("我的头盔", "蓝牙连接、传感器状态与硬件维护") }

        item(key = "hero") {
            BrandBannerCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(
                        Modifier.size(48.dp).background(Color.White.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(GuardIcons.Helmet, null, tint = Color.White, modifier = Modifier.size(26.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            connection.device?.name ?: boundName ?: "智能骑行头盔",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            when {
                                !btEnabled -> "手机蓝牙已关闭，请开启蓝牙后再连接头盔"
                                connection.isReady -> connection.device?.batteryPercent?.let { "实时同步 · 电量 $it%" }
                                    ?: "蓝牙服务已连接 · 电量未上报"
                                busy || scanning -> connection.message
                                boundAddress != null -> if (autoStart) "已记住设备 · 连接后自动开启守护" else "已记住设备 · 连接后在首页开启守护"
                                else -> "支持系统蓝牙已连头盔（Hel*）自动接入或应用内扫描"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.84f)
                        )
                    }
                    StatusPill(
                        connectionPhaseText(effectivePhase),
                        if (btEnabled && connection.isReady) GuardGreen else GuardOrange,
                        onHero = true
                    )
                }

                if (busy || scanning) {
                    LinearProgressIndicator(
                        Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.22f)
                    )
                }

                if (!(btEnabled && connection.isReady)) {
                    when {
                        busy -> {
                            OutlinedButton(
                                onClick = { graph.ble.disconnect() },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("取消连接") }
                        }
                        scanning -> {
                            Button(
                                onClick = { graph.ble.stopScan() },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF144299)),
                                modifier = Modifier.fillMaxWidth().height(46.dp)
                            ) { Text("停止扫描", fontWeight = FontWeight.Bold) }
                        }
                        effectivePhase == ConnectionPhase.STALE -> {
                            Button(
                                onClick = { graph.ble.disconnect(); scan() },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF144299)),
                                modifier = Modifier.fillMaxWidth().height(46.dp)
                            ) { Text("断开后重新扫描", fontWeight = FontWeight.Bold) }
                        }
                        else -> {
                            Button(
                                onClick = ::scan,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF144299)),
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) {
                                Icon(Icons.Outlined.Search, null, modifier = Modifier.size(19.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("扫描附近头盔", fontWeight = FontWeight.Bold)
                            }
                            if (effectivePhase == ConnectionPhase.BLUETOOTH_OFF) {
                                TextButton(
                                    onClick = {
                                        requestPermissions {
                                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                                                runCatching { context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                                                    .onFailure { graph.runtime.postMessage("请在手机系统设置中开启蓝牙。") }
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                                ) { Text("开启手机蓝牙 →") }
                            }
                        }
                    }
                }
            }
        }

        if (!(btEnabled && connection.isReady) && !busy) {
            item(key = "nearby-title") {
                RefinedSection(
                    "附近设备",
                    when {
                        !btEnabled -> "请先开启手机蓝牙"
                        scanning -> "正在搜索，约 12 秒后自动结束"
                        else -> "${compatibleDevices.size} 台兼容头盔 · 轻点即可接入"
                    }
                )
            }
            if (visibleDevices.isEmpty()) {
                item(key = "nearby-empty") {
                    RefinedEmptyState(
                        icon = GuardIcons.Bluetooth,
                        title = when {
                            !btEnabled -> "手机蓝牙未开启"
                            scanning -> "正在搜索附近头盔…"
                            else -> "尚未发现附近头盔"
                        },
                        detail = if (!btEnabled) "打开手机蓝牙后，再点击上方“扫描附近头盔”或通过系统蓝牙连接 Hel* 头盔。"
                        else "请确认头盔已开机并靠近手机；若已在手机系统蓝牙实际连接了 Hel* 头盔，进入应用会自动接入。"
                    )
                }
            } else {
                items(visibleDevices, key = { it.address }) { device ->
                    RefinedGroup {
                        RefinedRow(
                            title = device.name,
                            detail = "${if (device.isCompatible) "兼容头盔" else "其他蓝牙设备"} · ${signalLabel(device.rssi)} · ${device.address}",
                            icon = if (device.isCompatible) GuardIcons.Helmet else GuardIcons.Bluetooth,
                            iconTint = if (device.isCompatible) GuardBlue else MaterialTheme.colorScheme.outline,
                            onClick = if (device.isConnectable) ({
                                requestPermissions {
                                    if (graph.ble.hasConnectPermission()) {
                                        startConnectionService()
                                        graph.ble.connect(device.address, device.name)
                                    }
                                }
                            }) else null,
                            trailing = {
                                StatusPill(
                                    if (device.isConnectable) "连接" else "不可连",
                                    if (device.isConnectable) GuardBlue else GuardOrange
                                )
                            }
                        )
                    }
                }
            }
            if (btEnabled && mergedDevices.any { !it.isCompatible }) {
                item(key = "toggle-other") {
                    TextButton(onClick = { showOtherDevices = !showOtherDevices }) {
                        Text(if (showOtherDevices) "仅显示兼容头盔" else "显示其他蓝牙设备（${mergedDevices.size - compatibleDevices.size}）")
                    }
                }
            }
        }

        item(key = "health-title") { RefinedSection("硬件与链路健康检查", "仅在实时收到当前帧时判定为正常") }
        item(key = "health-card") {
            DeviceHealthCard(
                graph = graph,
                phase = effectivePhase,
                lastPacketElapsedMs = connection.lastPacketElapsedMs,
                loss = loss,
                locationAvailable = locationAvailable
            )
        }

        item(key = "actions-title") { RefinedSection("设备维护操作") }
        item(key = "actions-card") {
            RefinedGroup {
                if (btEnabled && connection.isReady) {
                    RefinedRow(
                        "响铃查找",
                        "触发头盔蜂鸣器响铃约 5 秒",
                        GuardIcons.Speaker,
                        iconTint = GuardCyan,
                        onClick = {
                            graph.runtime.postMessage(
                                if (graph.ble.findHelmet()) "查找指令已发送，请留意头盔蜂鸣声。" else "指令未发出，请检查蓝牙连接。"
                            )
                        }
                    )
                    RefinedDivider(indented = true)
                    RefinedRow(
                        "校准传感器",
                        "将头盔静置在平稳桌面，修正零点漂移",
                        GuardIcons.Gyro,
                        iconTint = GuardBlue,
                        onClick = { showCalibration = true }
                    )
                    RefinedDivider(indented = true)
                }
                RefinedRow(
                    "后台连接关联",
                    "向系统注册配套设备，提升锁屏后台重连稳定性",
                    GuardIcons.ShieldCheck,
                    iconTint = GuardPurple,
                    onClick = associateCompanion
                )
                if (btEnabled && (connection.isReady || connection.phase == ConnectionPhase.STALE)) {
                    RefinedDivider(indented = true)
                    RefinedRow(
                        "断开当前连接",
                        "断开蓝牙链路，保留绑定记录",
                        GuardIcons.Bluetooth,
                        iconTint = GuardOrange,
                        onClick = { graph.ble.disconnect() }
                    )
                }
                if (boundAddress != null) {
                    RefinedDivider(indented = true)
                    RefinedRow(
                        "忘记这顶头盔",
                        "清除保存的设备记录，历史数据不受影响",
                        Icons.Outlined.Delete,
                        destructive = true,
                        onClick = { showForget = true }
                    )
                }
            }
        }

        item(key = "help") {
            TextButton(onClick = { showHelp = !showHelp }) {
                Icon(Icons.Outlined.Info, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (showHelp) "收起连接排障说明" else "连接遇到问题？")
            }
            if (showHelp) {
                RefinedNote("1. 确认头盔电源已开启且未连接其他手机；2. 若手机系统蓝牙已实际连上 Hel* 头盔，打开本应用会自动接入；3. 若偶发搜不到，可关闭再打开手机蓝牙后重试。")
            }
        }
    }

    if (showCalibration) {
        AlertDialog(
            onDismissRequest = { showCalibration = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("静置头盔后开始校准") },
            text = { Text("请将头盔平放在稳固桌面并保持静止，发出指令后观察“零偏校准”变为正常。") },
            confirmButton = {
                Button(onClick = {
                    showCalibration = false
                    graph.runtime.postMessage(if (graph.ble.calibrate()) "校准指令已提交，请保持头盔静止。" else "校准未开始，请重新连接头盔。")
                }) { Text("开始校准") }
            },
            dismissButton = { TextButton(onClick = { showCalibration = false }) { Text("取消") } }
        )
    }

    if (showForget) {
        AlertDialog(
            onDismissRequest = { showForget = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("忘记这顶头盔？") },
            text = { Text("将断开当前蓝牙连接并清除已保存的头盔地址。参数记录与事故记录会完整保留。") },
            confirmButton = {
                TextButton(onClick = {
                    showForget = false
                    graph.ble.disconnect(forgetTarget = true)
                    scope.launch { graph.preferences.clearDevice() }
                }) { Text("忘记设备", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showForget = false }) { Text("保留") } }
        )
    }
}

private data class DeviceHealthUiSnapshot(
    val isReady: Boolean,
    val imuHealthy: Boolean,
    val calibrated: Boolean,
    val hasLiveStream: Boolean,
    val loss: Long,
    val powerReported: Boolean,
    val powerValid: Boolean,
    val powerSummary: String,
    val batteryValid: Boolean,
    val batteryPercent: Int
)

@Composable
private fun DeviceHealthCard(
    graph: AppGraph,
    phase: ConnectionPhase,
    lastPacketElapsedMs: Long,
    loss: Long,
    locationAvailable: Boolean
) {
    val telemetry by graph.runtime.telemetry.collectAsState()
    var expiryTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(phase, lastPacketElapsedMs) {
        if (phase == ConnectionPhase.READY && lastPacketElapsedMs > 0) {
            delay(5_100L)
            expiryTick = SystemClock.elapsedRealtime()
        }
    }
    // Always evaluate against a monotonic clock >= incoming packet timestamps so synchronous
    // recompositions on 25Hz BLE packet arrival never compute a negative age and flicker to null.
    val snapshot by remember(phase, lastPacketElapsedMs, telemetry, expiryTick, loss) {
        derivedStateOf {
            val now = maxOf(
                SystemClock.elapsedRealtime(),
                lastPacketElapsedMs,
                telemetry?.receivedElapsedMs ?: 0L,
                expiryTick
            )
            val live = freshDeviceSample(phase, lastPacketElapsedMs, telemetry, now)
            DeviceHealthUiSnapshot(
                isReady = phase == ConnectionPhase.READY,
                imuHealthy = live?.imuHealthy == true,
                calibrated = live?.calibrated == true,
                hasLiveStream = live != null,
                loss = loss,
                powerReported = live?.powerReported == true,
                powerValid = live?.powerValid == true,
                powerSummary = live?.formattedPowerSummary().orEmpty(),
                batteryValid = live?.batteryValid == true,
                batteryPercent = live?.batteryPercent ?: 0
            )
        }
    }

    RefinedGroup(verticalSpacing = 4.dp) {
        CheckLine("头盔协议连接", snapshot.isReady, if (snapshot.isReady) "GATT 服务与数据通知已就绪" else "接入头盔后自动核验")
        RefinedDivider()
        CheckLine(
            "运动传感器 (IMU)",
            snapshot.imuHealthy,
            when {
                !snapshot.hasLiveStream -> "等待实时传感数据"
                snapshot.imuHealthy -> "六轴加速度与陀螺仪工作正常"
                else -> "传感器状态异常，请检查硬件"
            }
        )
        RefinedDivider()
        CheckLine(
            "零偏校准",
            snapshot.calibrated,
            when {
                !snapshot.hasLiveStream -> "连接后读取校准标志"
                snapshot.calibrated -> "静止基准有效"
                else -> "请平放头盔执行校准"
            }
        )
        RefinedDivider()
        val (powerPillText, powerPillColor, powerDetail) = when {
            !snapshot.hasLiveStream -> Triple("待检查", GuardOrange, "连接后核验 0x40 电压与分流电流")
            snapshot.powerReported && snapshot.powerValid -> Triple("正常", GuardGreen, "0x40 正常 · ${snapshot.powerSummary}")
            snapshot.powerReported -> Triple("异常", GuardRed, "INA219 (0x40) 通信异常或量程溢出")
            snapshot.batteryValid -> Triple("基础上报", GuardCyan, "已上报电量 ${snapshot.batteryPercent}% · 扩展 28B 帧后显示电压与电流")
            else -> Triple("待上报", GuardOrange, "当前为 24B 基础帧，未携带 0x40 功率字段")
        }
        RefinedRow(
            title = "功率检测 (INA219)",
            detail = powerDetail,
            trailing = { StatusPill(powerPillText, powerPillColor) }
        )
        RefinedDivider()
        CheckLine(
            "实时帧流",
            snapshot.hasLiveStream,
            if (snapshot.hasLiveStream) "持续接收 · 累计疑似丢帧 ${snapshot.loss}" else "当前无实时帧输入"
        )
        RefinedDivider()
        CheckLine("事故定位权限", locationAvailable, if (locationAvailable) "触发求救时可获取手机坐标" else "请授予位置权限并开启系统定位")
    }
}

/** Prevents a disconnected helmet's cached readings from appearing as a current health check. */
internal fun freshDeviceSample(phase: ConnectionPhase, lastPacketElapsedMs: Long, sample: TelemetrySample?, now: Long): TelemetrySample? =
    sample?.takeIf {
        phase == ConnectionPhase.READY && lastPacketElapsedMs > 0 &&
            now - lastPacketElapsedMs in 0..5_000 && now - it.receivedElapsedMs in 0..5_000 &&
            kotlin.math.abs(lastPacketElapsedMs - it.receivedElapsedMs) <= 1_000
    }

@Composable
private fun CheckLine(title: String, passed: Boolean, detail: String) {
    RefinedRow(
        title = title,
        detail = detail,
        trailing = {
            StatusPill(if (passed) "正常" else "待检查", if (passed) GuardGreen else GuardOrange)
        }
    )
}

private fun signalLabel(rssi: Int?): String = when {
    rssi == null -> "信号待确认"
    rssi >= -55 -> "信号强"
    rssi >= -70 -> "信号良好"
    rssi >= -85 -> "信号一般"
    else -> "信号较弱"
}
