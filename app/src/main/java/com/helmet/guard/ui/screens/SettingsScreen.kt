package com.helmet.guard.ui.screens

import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.BuildConfig
import com.helmet.guard.core.sms.SmsConfirmationService
import com.helmet.guard.ui.components.BrandBannerCard
import com.helmet.guard.ui.components.DiagnosticExportButton
import com.helmet.guard.ui.components.RefinedDivider
import com.helmet.guard.ui.components.RefinedGroup
import com.helmet.guard.ui.components.RefinedHeader
import com.helmet.guard.ui.components.RefinedNote
import com.helmet.guard.ui.components.RefinedRow
import com.helmet.guard.ui.components.RefinedSection
import com.helmet.guard.ui.components.RefinedSubpageHeader
import com.helmet.guard.ui.components.StatusPill
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardCyan
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardPurple
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.helmet.guard.core.detector.ThresholdSyncPayload
import com.helmet.guard.core.detector.toDetectorConfig
import com.helmet.guard.domain.SensitivityMode
import com.helmet.guard.service.HelmetGuardService

@Composable
fun SettingsScreen(
    graph: AppGraph,
    requestPermissions: (afterResult: () -> Unit) -> Unit,
    openContacts: () -> Unit,
    openAnnouncements: () -> Unit,
    runServiceAction: (String, Intent.() -> Unit) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val autoStart by graph.preferences.autoStartOnConnect.collectAsState(initial = false)
    val contactsFlow = remember(graph) { graph.database.contacts().observeAll() }
    val contacts by contactsFlow.collectAsState(initial = emptyList())
    val selectedSim by graph.preferences.smsSubscriptionId.collectAsState(initial = -1)
    val countdown by graph.preferences.countdownSeconds.collectAsState(initial = 15)
    val riderName by graph.preferences.riderName.collectAsState(initial = "骑手")
    val riderPhone by graph.preferences.riderPhone.collectAsState(initial = "")
    val announcementsEnabled by graph.preferences.announcementsEnabled.collectAsState(initial = false)
    val testMode by graph.preferences.testModeEnabled.collectAsState(initial = false)
    val sensitivityMode by graph.preferences.sensitivityMode.collectAsState(initial = SensitivityMode.BALANCED)
    val recentFalseAlarms by graph.preferences.recentFalseAlarmCount.collectAsState(initial = 0)
    val syncState by graph.thresholdSync.state.collectAsState()
    val autoCheckUpdate by graph.preferences.autoCheckUpdate.collectAsState(initial = true)
    val customUpdateUrl by graph.preferences.customUpdateFeedUrl.collectAsState(initial = "")
    val updateUiState by graph.updater.state.collectAsState()
    val oemConfirmed by graph.preferences.oemSetupConfirmed.collectAsState(initial = false)
    val systemRevision = rememberSystemSettingsRevision()
    var permissionRevision by remember { mutableStateOf(0) }
    val subscriptions = remember(systemRevision, permissionRevision) { graph.sms.availableSubscriptions() }
    var page by rememberSaveable { mutableStateOf<String?>(null) }

    fun openSystem(intent: Intent) {
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { context.startActivity(graph.reliability.appDetailsIntent()) }
                .onFailure { graph.runtime.postMessage("无法打开该系统页面，请在手机设置中找到 HelmetGuard。") }
        }
    }

    val guide = remember(graph) { graph.reliability.guide() }
    val enabledContacts = remember(contacts) { contacts.count { it.enabled } }
    val simReady = remember(subscriptions, selectedSim) {
        subscriptions.any { it.first == selectedSim } || (selectedSim < 0 && subscriptions.size == 1)
    }
    val checks = remember(systemRevision, permissionRevision, enabledContacts, simReady, oemConfirmed) {
        graph.reliability.checks(enabledContacts, simReady, oemConfirmed)
    }
    val passedChecks = remember(checks) { checks.count { it.passed } }
    val allPassed = passedChecks == checks.size

    var localCountdown by remember(countdown) { mutableFloatStateOf(countdown.toFloat()) }
    var editRider by remember { mutableStateOf(false) }
    val testContact = contacts.filter { it.enabled && graph.sms.isTestRecipient(it.phone) }.minByOrNull { it.priority }
    var showSmsTest by remember { mutableStateOf(false) }
    var showSmsAssistConsent by remember { mutableStateOf(false) }
    val smsAssistConnected by SmsConfirmationService.connected.collectAsState()
    var testRunning by remember { mutableStateOf(false) }
    var testDelay by remember { mutableStateOf(0) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testJob by remember { mutableStateOf<Job?>(null) }

    fun startSmsTest(phone: String, seconds: Int, assistConfirmation: Boolean) {
        if (testRunning) return
        showSmsTest = false
        testRunning = true
        testResult = null
        testDelay = seconds
        val testSim = selectedSim
        testJob = scope.launch {
            try {
                if (seconds > 0) {
                    val power = context.getSystemService(PowerManager::class.java)
                    val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HelmetGuard:sms-test")
                    wakeLock.acquire(15_000)
                    try {
                        while (testDelay > 0) {
                            delay(1_000)
                            testDelay--
                        }
                        testResult = graph.sms.sendTest(phone, testSim, requireScreenOff = true, assistConfirmation = assistConfirmation)
                    } finally {
                        if (wakeLock.isHeld) wakeLock.release()
                    }
                } else {
                    testResult = graph.sms.sendTest(phone, testSim, assistConfirmation = assistConfirmation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                testResult = "系统拒绝提交短信，请检查发送短信权限。"
            } catch (_: RuntimeException) {
                testResult = "测试短信提交失败，请检查 SIM 和系统短信设置。"
            } finally {
                testRunning = false
                testDelay = 0
            }
        }
    }

    fun returnToSettings() {
        if (testDelay > 0) {
            testJob?.cancel()
            testResult = "已取消本次测试。"
        }
        page = null
    }

    BackHandler(page != null) { returnToSettings() }

    key(page) {
        LazyColumn(
            Modifier.statusBarsPadding().padding(horizontal = 18.dp),
            contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (page == null) {
                item {
                    RefinedHeader("设置", "集中管理事故求救、骑行播报与系统可靠性")
                }
                item {
                    BrandBannerCard(onClick = { page = "permissions" }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(
                                Modifier.size(44.dp).background(Color.White.copy(alpha = 0.16f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(GuardIcons.ShieldCheck, null, tint = Color.White, modifier = Modifier.size(24.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("使用前检查", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    "已完成 $passedChecks/${checks.size} 项权限与后台保护 · ${guide.systemName}",
                                    color = Color.White.copy(alpha = 0.82f),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            StatusPill(
                                if (allPassed) "已就绪" else "待完善",
                                if (allPassed) GuardGreen else GuardOrange,
                                onHero = true
                            )
                            Icon(
                                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                null,
                                tint = Color.White.copy(alpha = 0.85f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        LinearProgressIndicator(
                            progress = { if (checks.isEmpty()) 1f else passedChecks.toFloat() / checks.size },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                            color = Color.White,
                            trackColor = Color.White.copy(alpha = 0.22f)
                        )
                    }
                }

                item { RefinedSection("事故求救") }
                item {
                    RefinedGroup {
                        RefinedRow(
                            title = "紧急联系人",
                            detail = if (enabledContacts > 0) "倒计时结束后接收定位与求救短信" else "请至少添加并启用 1 位接收人",
                            icon = Icons.Outlined.Call,
                            iconTint = GuardRed,
                            valueText = if (enabledContacts > 0) "$enabledContacts 位启用" else "未配置",
                            onClick = openContacts
                        )
                        RefinedDivider(indented = true)
                        RefinedRow(
                            title = "短信发送与无障碍",
                            detail = if (smsAssistConnected) "确认辅助已连接 · SIM 选择与发送实测" else "SIM 卡选择、弹窗确认辅助与锁屏实测",
                            icon = GuardIcons.Sms,
                            iconTint = GuardBlue,
                            valueText = if (simReady) "SIM 就绪" else "待选卡",
                            onClick = { page = "sms" }
                        )
                        RefinedDivider(indented = true)
                        RefinedRow(
                            title = "求救资料与倒计时",
                            detail = "短信署名、回拨电话与误报缓冲时间",
                            icon = Icons.Outlined.Info,
                            iconTint = GuardOrange,
                            valueText = "${riderName.ifBlank { "骑手" }} · ${countdown}秒",
                            onClick = { page = "rescue" }
                        )
                        RefinedDivider(indented = true)
                        RefinedRow(
                            title = "检测灵敏度与测试模式",
                            detail = if (testMode) "当前处于测试采集模式（不报警不发短信）" else "宽松 / 中等 / 严格阈值切换与测试静音开关",
                            icon = GuardIcons.Radar,
                            iconTint = if (testMode) GuardCyan else GuardPurple,
                            valueText = if (testMode) "测试模式" else sensitivityMode.displayName,
                            onClick = { page = "sensitivity" }
                        )
                    }
                }

                item { RefinedSection("骑行与播报") }
                item {
                    RefinedGroup {
                        RefinedRow(
                            title = "通讯与语音",
                            detail = "来电、短信、接单播报与本地离线音色",
                            icon = GuardIcons.Speaker,
                            iconTint = GuardCyan,
                            valueText = if (announcementsEnabled) "已开启" else "已关闭",
                            onClick = openAnnouncements
                        )
                        RefinedDivider(indented = true)
                        RefinedRow(
                            title = "连接后自动开启守护",
                            detail = if (autoStart) "头盔蓝牙就绪后自动开启安全监测" else "连接头盔后在首页手动开启安全监测",
                            icon = GuardIcons.Helmet,
                            iconTint = GuardPurple,
                            trailing = {
                                Switch(
                                    checked = autoStart,
                                    onCheckedChange = { value -> scope.launch { graph.preferences.setAutoStartOnConnect(value) } }
                                )
                            }
                        )
                    }
                }

                item { RefinedSection("排障与支持") }
                item {
                    RefinedGroup(verticalSpacing = 10.dp) {
                        RefinedRow(
                            title = "版本与自动更新",
                            detail = "当前 v${BuildConfig.VERSION_NAME} · 支持自有域名与 GitHub 自动检测更新",
                            icon = GuardIcons.ShieldCheck,
                            iconTint = GuardGreen,
                            valueText = if (updateUiState is com.helmet.guard.core.update.UpdateUiState.Checking) "检查中…" else "检查更新",
                            onClick = { page = "update" }
                        )
                        RefinedDivider(indented = true)
                        RefinedRow(
                            title = "增量诊断日志",
                            detail = "仅导出上次保存后的运行记录，不含短信正文、号码或音频",
                            icon = GuardIcons.Tune,
                            iconTint = GuardBlue
                        )
                        DiagnosticExportButton(graph)
                    }
                }

                item {
                    Text(
                        "HelmetGuard v${BuildConfig.VERSION_NAME} · 每一次出发，都有回应",
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                item {
                    RefinedSubpageHeader(
                        title = when (page) {
                            "sms" -> "短信发送与无障碍"
                            "rescue" -> "求救资料与倒计时"
                            "sensitivity" -> "检测灵敏度与测试模式"
                            "update" -> "版本与自动更新"
                            else -> "使用前检查 · 权限与后台"
                        },
                        subtitle = when (page) {
                            "sms" -> "选定求救 SIM 卡，并验证亮屏与锁屏自动发送"
                            "rescue" -> "完善短信署名信息与误报取消缓冲时间"
                            "sensitivity" -> "根据骑行习惯调节触发阈值，或开启纯数据采集模式"
                            "update" -> "打开应用自动检测新版本，一键下载并覆盖安装"
                            else -> "返回本页后会自动刷新系统授权状态"
                        },
                        onBack = ::returnToSettings
                    )
                }

                if (page == "update") {
                    item {
                        var urlDraft by remember(customUpdateUrl) { mutableStateOf(customUpdateUrl) }
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            RefinedGroup(verticalSpacing = 10.dp) {
                                RefinedRow(
                                    title = "当前版本 v${BuildConfig.VERSION_NAME}",
                                    detail = "双通道热更新：优先请求域名节点（helmetguard.seersgarden.top），自动回退 GitHub Releases",
                                    icon = GuardIcons.ShieldCheck,
                                    iconTint = GuardGreen
                                )
                                Button(
                                    onClick = {
                                        graph.updater.checkForUpdates(
                                            customFeedUrl = customUpdateUrl,
                                            manual = true,
                                            onResultMessage = { msg -> graph.runtime.postMessage(msg) }
                                        )
                                    },
                                    enabled = updateUiState !is com.helmet.guard.core.update.UpdateUiState.Checking &&
                                        updateUiState !is com.helmet.guard.core.update.UpdateUiState.Downloading,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                ) {
                                    Text(
                                        if (updateUiState is com.helmet.guard.core.update.UpdateUiState.Checking) "正在检查新版本…"
                                        else "立即检查更新",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                RefinedDivider()
                                RefinedRow(
                                    title = "启动时自动检查更新",
                                    detail = "每次打开应用在后台静默检查，发现新版自动弹窗提醒",
                                    trailing = {
                                        Switch(
                                            checked = autoCheckUpdate,
                                            onCheckedChange = { scope.launch { graph.preferences.setAutoCheckUpdate(it) } }
                                        )
                                    }
                                )
                            }

                            RefinedSection("自定义服务器 / 域名更新源（可选）")
                            RefinedGroup(verticalSpacing = 10.dp) {
                                OutlinedTextField(
                                    value = urlDraft,
                                    onValueChange = { urlDraft = it.take(200) },
                                    label = { Text("自定义 latest.json 地址（留空使用默认双源）") },
                                    placeholder = { Text(com.helmet.guard.core.update.AppUpdateManager.DEFAULT_DOMAIN_FEED) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                graph.preferences.setCustomUpdateFeedUrl(urlDraft)
                                                graph.runtime.postMessage("更新源地址已保存")
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) { Text("保存地址") }
                                    if (urlDraft.isNotBlank()) {
                                        TextButton(onClick = {
                                            urlDraft = ""
                                            scope.launch { graph.preferences.setCustomUpdateFeedUrl("") }
                                        }) { Text("恢复默认") }
                                    }
                                }
                                RefinedNote("默认同时连接 https://helmetguard.seersgarden.top/update/latest.json 与 GitHub Releases，发布新 Release 后所有安装端均可自动收到更新。")
                            }
                        }
                    }
                }

                if (page == "sensitivity") {
                    item {
                        RefinedSection("人工路测采集模式", "开启后常驻通知栏提示，绝不自动关闭，只能手动开关")
                    }
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            RefinedRow(
                                title = "开启测试采集模式",
                                detail = "开启期间彻底屏蔽报警弹窗、倒计时与求救短信，仅计算检测特征并录制传感器数据",
                                icon = GuardIcons.Waveform,
                                iconTint = GuardCyan,
                                trailing = {
                                    Switch(
                                        checked = testMode,
                                        onCheckedChange = { enabled ->
                                            scope.launch {
                                                graph.preferences.setTestModeEnabled(enabled)
                                                if (enabled) {
                                                    requestPermissions {
                                                        runServiceAction(HelmetGuardService.ACTION_SYNC_TEST_MODE) {}
                                                    }
                                                } else {
                                                    runServiceAction(HelmetGuardService.ACTION_DISABLE_TEST_MODE) {}
                                                }
                                            }
                                        }
                                    )
                                }
                            )
                            if (testMode) {
                                Surface(
                                    color = GuardCyan.copy(alpha = 0.10f),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        "测试采集模式运行中：通知栏已常驻显示提醒。头盔硬件报警包与手机算法触发均会被静默拦截并记入 CSV 的 alarmTriggered 列，绝不消耗短信费用。",
                                        modifier = Modifier.padding(12.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = GuardCyan
                                    )
                                }
                            }
                        }
                    }

                    item {
                        RefinedSection("报警触发灵敏度档位", "适应不同骑手路况与驾驶习惯")
                    }
                    item {
                        RefinedGroup(verticalSpacing = 8.dp) {
                            SensitivityMode.entries.forEachIndexed { index, mode ->
                                if (index > 0) RefinedDivider()
                                val cfg = mode.toDetectorConfig()
                                val selected = sensitivityMode == mode
                                RefinedRow(
                                    title = mode.displayName,
                                    detail = "${mode.shortDesc}\n冲击 ≥ %.1fg · 强冲击 ≥ %.1fg · 旋转 ≥ %.0f°/s · 触发分 %.2f".format(
                                        cfg.impactThresholdG,
                                        cfg.hardImpactThresholdG,
                                        cfg.rotationThresholdDps,
                                        cfg.triggerScore
                                    ),
                                    onClick = {
                                        scope.launch {
                                            graph.preferences.setSensitivityMode(mode)
                                            graph.thresholdSync.syncProfile(ThresholdSyncPayload(mode, cfg, 0))
                                        }
                                    },
                                    trailing = {
                                        RadioButton(
                                            selected = selected,
                                            onClick = {
                                                scope.launch {
                                                    graph.preferences.setSensitivityMode(mode)
                                                    graph.thresholdSync.syncProfile(ThresholdSyncPayload(mode, cfg, 0))
                                                }
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }

                    item { RefinedSection("自适应校准与云端/硬件同步接口") }
                    item {
                        RefinedGroup(verticalSpacing = 8.dp) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("同步网关状态", style = MaterialTheme.typography.titleMedium)
                                StatusPill("接口已预留", GuardBlue)
                            }
                            Text(syncState.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                "近期累计误触发反馈：$recentFalseAlarms 次（连续 ≥ 3 次误触发时系统会自动推荐下调一档灵敏度；后端上线后可通过 ThresholdSyncGateway 同步个体骑行画像与硬件阈值）。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (page == "permissions") {
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            Button(
                                onClick = { requestPermissions { permissionRevision++ } },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) { Text("检查并申请必要权限", fontWeight = FontWeight.SemiBold) }
                            RefinedDivider()
                            RefinedRow(
                                "打开系统应用设置",
                                "若曾选择“不再询问”，或需开启始终允许定位",
                                Icons.Outlined.Lock,
                                onClick = { openSystem(graph.reliability.appDetailsIntent()) }
                            )
                            RefinedDivider(indented = true)
                            RefinedRow(
                                "通知设置",
                                "保持事故警报通知开启，以便锁屏及时取消误报",
                                Icons.Outlined.Notifications,
                                iconTint = GuardOrange,
                                onClick = { openSystem(graph.reliability.notificationSettingsIntent()) }
                            )
                        }
                    }

                    item {
                        RefinedSection(
                            "检查清单（$passedChecks/${checks.size}）",
                            "未完成项已置顶；全部就绪后仍建议做一次短信实测"
                        )
                    }
                    item {
                        val orderedChecks = checks.sortedBy { it.passed }
                        RefinedGroup(verticalSpacing = 4.dp) {
                            orderedChecks.forEachIndexed { index, check ->
                                if (index > 0) RefinedDivider(indented = true)
                                RefinedRow(
                                    title = check.title,
                                    detail = check.detail,
                                    icon = if (check.passed) Icons.Outlined.CheckCircle else Icons.Outlined.Warning,
                                    iconTint = if (check.passed) GuardGreen else GuardOrange,
                                    trailing = {
                                        StatusPill(
                                            if (check.passed) "已设置" else "待设置",
                                            if (check.passed) GuardGreen else GuardOrange
                                        )
                                    }
                                )
                            }
                        }
                    }

                    item { RefinedSection("${guide.brand} 后台保活指引") }
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            guide.steps.forEachIndexed { index, step ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                        shape = CircleShape,
                                        modifier = Modifier.size(22.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                "${index + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    Text(step, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                }
                            }
                            RefinedNote(guide.caution)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { openSystem(graph.reliability.batteryOptimizationIntent()) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) { Text("忽略电池优化") }
                                graph.reliability.launchManufacturerManager()?.let { intent ->
                                    OutlinedButton(
                                        onClick = { openSystem(intent) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) { Text("系统后台管理") }
                                }
                            }
                            RefinedDivider()
                            RefinedRow(
                                "已完成后台设置",
                                "按上方品牌指引逐项开启后勾选确认",
                                trailing = {
                                    Switch(oemConfirmed, { scope.launch { graph.preferences.setOemSetupConfirmed(it) } })
                                }
                            )
                        }
                    }
                }

                if (page == "rescue") {
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            RefinedRow(
                                title = "我的求救资料",
                                detail = "${riderName.ifBlank { "骑手" }} · ${riderPhone.ifBlank { "尚未填写本人回拨电话" }}",
                                icon = Icons.Outlined.Info,
                                iconTint = GuardBlue,
                                valueText = "编辑",
                                onClick = { editRider = true }
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("求救短信预览摘要", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    Text(
                                        "【HelmetGuard紧急求救】${riderName.ifBlank { "骑手" }}疑似发生事故…${if (riderPhone.isNotBlank()) " 本人电话：$riderPhone。" else ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            RefinedDivider()
                            RefinedRow(
                                title = "紧急联系人",
                                detail = "管理接收求救短信的家人或朋友",
                                icon = Icons.Outlined.Call,
                                iconTint = GuardRed,
                                valueText = "$enabledContacts 位启用",
                                onClick = openContacts
                            )
                        }
                    }

                    item { RefinedSection("误报取消时间") }
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("自动求救倒计时", style = MaterialTheme.typography.titleMedium)
                                StatusPill("${localCountdown.toInt()} 秒", GuardOrange)
                            }
                            Slider(
                                value = localCountdown,
                                onValueChange = { localCountdown = it },
                                valueRange = 5f..30f,
                                steps = 24,
                                onValueChangeFinished = { scope.launch { graph.preferences.setCountdownSeconds(localCountdown.toInt()) } }
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(10, 15, 20, 30).forEach { preset ->
                                    FilterChip(
                                        selected = localCountdown.toInt() == preset,
                                        onClick = {
                                            localCountdown = preset.toFloat()
                                            scope.launch { graph.preferences.setCountdownSeconds(preset) }
                                        },
                                        label = { Text("${preset}秒") }
                                    )
                                }
                            }
                            RefinedNote("检测到冲击后先启动倒计时与警报，未取消时才会定位并发送求救短信。")
                        }
                    }
                }

                if (page == "sms") {
                    item { RefinedSection("1. 选择求救 SIM 卡") }
                    item {
                        RefinedGroup(verticalSpacing = 8.dp) {
                            if (subscriptions.isEmpty()) {
                                RefinedNote("未读取到可用 SIM 卡，请检查电话权限与插卡状态。")
                                OutlinedButton(
                                    onClick = { requestPermissions { permissionRevision++ } },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("检查电话与短信权限") }
                            } else {
                                subscriptions.forEachIndexed { index, (id, name) ->
                                    if (index > 0) RefinedDivider(indented = true)
                                    val chosen = selectedSim == id || (selectedSim < 0 && subscriptions.size == 1)
                                    RefinedRow(
                                        title = name,
                                        detail = if (chosen) "当前求救发送卡" else "轻点设为求救发送卡",
                                        icon = GuardIcons.SimCard,
                                        iconTint = if (chosen) GuardGreen else GuardBlue,
                                        onClick = { scope.launch { graph.preferences.setSmsSubscriptionId(id) } },
                                        trailing = {
                                            RadioButton(
                                                selected = chosen,
                                                onClick = { scope.launch { graph.preferences.setSmsSubscriptionId(id) } }
                                            )
                                        }
                                    )
                                }
                                RefinedNote("双卡手机需明确指定 SIM 卡；换卡后请重新确认。")
                            }
                        }
                    }

                    item { RefinedSection("2. 短信确认辅助（按需）") }
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("短信确认辅助", style = MaterialTheme.typography.titleMedium)
                                StatusPill(
                                    if (smsAssistConnected) "辅助已连接" else "辅助未连接",
                                    if (smsAssistConnected) GuardGreen else GuardOrange
                                )
                            }
                            RefinedNote("若手机每次发短信都弹窗要求手动点“发送”，可开启此无障碍服务自动确认本应用的求救短信。")
                            OutlinedButton(
                                onClick = { showSmsAssistConsent = true },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("管理短信确认辅助") }
                        }
                    }

                    item { RefinedSection("3. 发送前真机实测", "测试短信标有“无需救援”，可能产生普通短信资费") }
                    item {
                        RefinedGroup(verticalSpacing = 10.dp) {
                            if (testContact == null) {
                                RefinedRow(
                                    "先添加紧急联系人",
                                    "启用一位号码完整的联系人后即可发送测试短信",
                                    Icons.Outlined.Call,
                                    iconTint = GuardRed,
                                    onClick = openContacts
                                )
                            } else {
                                RefinedRow(
                                    "测试接收人：${testContact.name}",
                                    "尾号 ${testContact.phone.filter(Char::isDigit).takeLast(4)} · 建议先测亮屏再测锁屏",
                                    GuardIcons.Sms,
                                    iconTint = GuardBlue
                                )
                            }
                            Button(
                                onClick = { showSmsTest = true },
                                enabled = testContact != null && !testRunning,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) { Text("测试求救短信发送", fontWeight = FontWeight.SemiBold) }

                            if (testDelay > 0 || testRunning || testResult != null) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (testDelay > 0) {
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text("${testDelay} 秒后提交测试短信，请立即锁屏", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                                TextButton(onClick = {
                                                    if (testDelay > 0) {
                                                        testJob?.cancel()
                                                        testResult = "已取消本次测试。"
                                                    }
                                                }) { Text("取消测试") }
                                            }
                                        } else if (testRunning) {
                                            Text("正在等待运营商提交回执，请留意系统是否有弹窗…")
                                        }
                                        testResult?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                                    }
                                }
                            }
                            TextButton(onClick = { openSystem(graph.reliability.appDetailsIntent()) }) {
                                Text("打开 HelmetGuard 系统权限设置")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSmsAssistConsent) {
        AlertDialog(
            onDismissRequest = { showSmsAssistConsent = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("求救短信确认辅助") },
            text = {
                Text("开启后，无障碍服务会在 HelmetGuard 提交真实求救短信时读取当前系统确认框，并在识别到本应用的短信提示后点击“发送”。测试短信可单独选择是否使用。屏幕内容只在手机内即时判断，系统权限页可随时关闭。")
            },
            confirmButton = {
                Button(onClick = {
                    showSmsAssistConsent = false
                    openSystem(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }) { Text("去系统设置") }
            },
            dismissButton = { TextButton(onClick = { showSmsAssistConsent = false }) { Text("返回") } }
        )
    }

    if (showSmsTest && testContact != null) {
        var delayed by remember { mutableStateOf(false) }
        var assistTest by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showSmsTest = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("发送一条测试短信") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("收件人是 ${testContact.name}（尾号 ${testContact.phone.filter(Char::isDigit).takeLast(4)}）。将用求救 SIM 发送一条标有“无需救援”的短信，可能产生普通短信费用。")
                    FilterChip(delayed, { delayed = !delayed }, label = { Text("延时 10 秒，测试锁屏发送") })
                    if (smsAssistConnected) {
                        FilterChip(assistTest, { assistTest = !assistTest }, label = { Text("本次测试使用确认辅助") })
                    }
                    if (delayed) {
                        Text(
                            "确认后请留在本页并锁屏。收件人收到前，请勿手动点系统“发送”。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { startSmsTest(testContact.phone, if (delayed) 10 else 0, assistTest && smsAssistConnected) }) {
                    Text("确认测试")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSmsTest = false }) { Text("取消") }
            }
        )
    }

    if (editRider) {
        var name by remember { mutableStateOf(riderName) }
        var phone by remember { mutableStateOf(riderPhone) }
        AlertDialog(
            onDismissRequest = { editRider = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("我的求救资料") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(20) },
                        label = { Text("姓名 / 称呼") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it.take(30) },
                        label = { Text("本人电话（供联系人回拨）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch { graph.preferences.setRider(name.trim().ifBlank { "骑手" }, phone.trim()) }
                    editRider = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editRider = false }) { Text("取消") } }
        )
    }
}
