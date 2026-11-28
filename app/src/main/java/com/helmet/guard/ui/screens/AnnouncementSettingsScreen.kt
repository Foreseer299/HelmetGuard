package com.helmet.guard.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.helmet.guard.AppGraph
import com.helmet.guard.core.audio.LocalTtsSynthesizer
import com.helmet.guard.core.audio.OfflineTtsEngineInfo
import com.helmet.guard.core.notification.HelmetNotificationListener
import com.helmet.guard.core.notification.NotificationListenerRecovery
import com.helmet.guard.domain.ContentDetail
import com.helmet.guard.domain.RiderEventCategory
import com.helmet.guard.service.AnnouncementService
import com.helmet.guard.ui.components.*
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardCyan
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardPurple
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AnnouncementPanel(val title: String, val subtitle: String) {
    OVERVIEW("通讯与播报", "本地离线合成语音，事故警报始终优先"),
    CALLS("来电提醒", "响铃播报，接听或挂断后立即停止"),
    SMS("短信提醒", "默认过滤陌生正文，自动隐去验证码数字"),
    RIDER("接单提醒", "仅播报你主动勾选的骑手配送应用"),
    VOICE("声音与试听", "离线语音模型合成，不上传通知内容"),
    DIAGNOSTICS("播报诊断", "排查服务连接、最近捕获与音频输出状态")
}

@Composable
fun AnnouncementSettingsScreen(graph: AppGraph, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var panelName by rememberSaveable { mutableStateOf(AnnouncementPanel.OVERVIEW.name) }
    val panel = AnnouncementPanel.valueOf(panelName)
    fun goBack() {
        if (panel == AnnouncementPanel.OVERVIEW) onBack() else panelName = AnnouncementPanel.OVERVIEW.name
    }
    BackHandler(panel != AnnouncementPanel.OVERVIEW) { goBack() }

    val mode by graph.preferences.announcementMode.collectAsState(initial = "PERSONAL")
    val enabled by graph.preferences.announcementsEnabled.collectAsState(initial = false)
    val calls by graph.preferences.announceCalls.collectAsState(initial = true)
    val sms by graph.preferences.announceSms.collectAsState(initial = true)
    val riderApps by graph.preferences.announceRiderApps.collectAsState(initial = true)
    val phoneTest by graph.preferences.phoneTestPlayback.collectAsState(initial = false)
    val callMode by graph.preferences.callSpeechMode.collectAsState(initial = "SOURCE")
    val smsMode by graph.preferences.smsSpeechMode.collectAsState(initial = "SOURCE")
    val packages by graph.preferences.riderPackages.collectAsState(initial = emptySet())
    val hideCodes by graph.preferences.hideVerificationCodes.collectAsState(initial = true)
    val connected by HelmetNotificationListener.connected.collectAsState()
    val recovery by NotificationListenerRecovery.state.collectAsState()
    val running by AnnouncementService.running.collectAsState()
    val revision = rememberSystemSettingsRevision()
    var permissionRevision by remember { mutableIntStateOf(0) }
    val phonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionRevision++
        if (enabled) AnnouncementService.start(context)
    }
    val contactsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionRevision++ }
    LaunchedEffect(revision) {
        permissionRevision++
        NotificationListenerRecovery.refresh(context)
    }
    fun has(permission: String) = permissionRevision.let {
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
    fun openNotifications() {
        runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            .onFailure { graph.runtime.postMessage("请在系统设置中搜索“通知使用权”，允许 HelmetGuard。") }
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { insets ->
        key(panel) {
            LazyColumn(
                Modifier.padding(insets).statusBarsPadding().fillMaxSize().padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(top = 6.dp, bottom = 28.dp)
            ) {
                item {
                    RefinedSubpageHeader(panel.title, panel.subtitle, ::goBack)
                }
                when (panel) {
                    AnnouncementPanel.OVERVIEW -> {
                        item {
                            RefinedGroup(verticalSpacing = 12.dp) {
                                AnnouncementSwitch(
                                    title = "启用通讯提醒",
                                    detail = if (enabled) "头盔音频连接就绪后自动播报提醒" else "开启后在骑行中语音播报重要通讯",
                                    checked = enabled
                                ) { value ->
                                    scope.launch {
                                        graph.preferences.setAnnouncementsEnabled(value)
                                        if (value) AnnouncementService.start(context) else AnnouncementService.stop(context)
                                    }
                                }
                                if (enabled && !running) {
                                    OutlinedButton(
                                        onClick = { AnnouncementService.start(context) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("重新启动提醒服务") }
                                }
                                RefinedDivider()
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("使用场景", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    SegmentedModeSelector(
                                        selectedMode = mode,
                                        onSelect = { chosen -> scope.launch { graph.preferences.setAnnouncementMode(chosen) } }
                                    )
                                    Text(
                                        if (mode == "RIDER") "播报来电、短信及你指定的骑手接单应用通知。"
                                        else "仅处理来电与短信，不读取任何第三方应用通知。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        item { RefinedSection("播报内容") }
                        item {
                            RefinedGroup {
                                RefinedRow(
                                    title = "来电提醒",
                                    detail = if (calls) if (callMode == "NOTICE") "简短提醒（仅报有来电）" else "播报来电联系人姓名" else "未开启",
                                    icon = Icons.Outlined.Call,
                                    iconTint = GuardGreen,
                                    valueText = if (calls) "已开启" else "已关闭",
                                    onClick = { panelName = AnnouncementPanel.CALLS.name }
                                )
                                RefinedDivider(indented = true)
                                RefinedRow(
                                    title = "短信提醒",
                                    detail = if (sms) smsSummary(smsMode) else "未开启",
                                    icon = GuardIcons.Sms,
                                    iconTint = GuardBlue,
                                    valueText = if (sms) "已开启" else "已关闭",
                                    onClick = { panelName = AnnouncementPanel.SMS.name }
                                )
                                if (mode == "RIDER") {
                                    RefinedDivider(indented = true)
                                    RefinedRow(
                                        title = "接单提醒",
                                        detail = if (riderApps) "已选 ${packages.size} 个应用 · 订单事件与详略设置" else "未开启",
                                        icon = GuardIcons.Bolt,
                                        iconTint = GuardOrange,
                                        valueText = if (riderApps) "${packages.size} 个应用" else "已关闭",
                                        onClick = { panelName = AnnouncementPanel.RIDER.name }
                                    )
                                }
                            }
                        }

                        item { RefinedSection("音色与试听") }
                        item {
                            RefinedGroup {
                                RefinedRow(
                                    title = "声音与试听",
                                    detail = "内置小雅中文女声 · 语速与播报音量调节",
                                    icon = GuardIcons.Speaker,
                                    iconTint = GuardCyan,
                                    onClick = { panelName = AnnouncementPanel.VOICE.name }
                                )
                                RefinedDivider(indented = true)
                                AnnouncementSwitch(
                                    title = "手机测试播报",
                                    detail = "未连接头盔时临时由手机扬声器外放，验证后建议关闭",
                                    checked = phoneTest
                                ) { scope.launch { graph.preferences.setPhoneTestPlayback(it) } }
                            }
                        }

                        item { RefinedSection("权限与状态排查") }
                        item {
                            RefinedGroup(verticalSpacing = 8.dp) {
                                RefinedRow(
                                    title = "通知使用权",
                                    detail = if (recovery.accessGranted) "系统已授权读取通知" else "尚未授权 · 点击前往系统开启",
                                    icon = Icons.Outlined.Notifications,
                                    iconTint = if (recovery.accessGranted) GuardGreen else GuardOrange,
                                    valueText = if (recovery.accessGranted) "已授权" else "去开启",
                                    onClick = ::openNotifications
                                )
                                Surface(
                                    color = if (connected) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            if (connected) "通知监听：运行中"
                                            else "通知监听：等待系统连接（需要关闭通知使用权再重新打开）",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (connected) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                                        )
                                        if (!connected && recovery.accessGranted) {
                                            TextButton(
                                                onClick = { NotificationListenerRecovery.reconnect(context, "USER_RETRY", manual = true) },
                                                contentPadding = PaddingValues(0.dp)
                                            ) { Text("重连通知监听") }
                                        }
                                    }
                                }
                                RefinedDivider()
                                RefinedRow(
                                    title = "播报诊断",
                                    detail = "查看服务连接、最近一条通知处理结果与日志导出",
                                    icon = GuardIcons.Waveform,
                                    iconTint = GuardPurple,
                                    onClick = { panelName = AnnouncementPanel.DIAGNOSTICS.name }
                                )
                            }
                        }
                    }

                    AnnouncementPanel.CALLS -> {
                        item {
                            RefinedGroup {
                                AnnouncementSwitch("提醒来电", "接听或挂断后立即停止待播语音", calls) {
                                    scope.launch { graph.preferences.setAnnouncementSources(it, sms, riderApps) }
                                }
                            }
                        }
                        item { RefinedSection("播报方式") }
                        item {
                            RefinedGroup {
                                AnnouncementChoice("简短提醒", "只说“有来电”", callMode == "NOTICE") {
                                    scope.launch { graph.preferences.setCallSpeechMode("NOTICE") }
                                }
                                RefinedDivider()
                                AnnouncementChoice("告诉我谁来电", "优先读联系人姓名；无法识别时说“有来电”", callMode == "SOURCE") {
                                    scope.launch { graph.preferences.setCallSpeechMode("SOURCE") }
                                }
                            }
                        }
                        if (!has(Manifest.permission.READ_PHONE_STATE)) {
                            item {
                                RefinedGroup(verticalSpacing = 8.dp) {
                                    Text("需要电话状态权限", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    RefinedNote("用于识别响铃、接听和挂断以停止播报，不会拨打电话。")
                                    Button(
                                        onClick = { phonePermission.launch(Manifest.permission.READ_PHONE_STATE) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("授权来电状态") }
                                    TextButton(onClick = {
                                        runCatching { context.startActivity(graph.reliability.appDetailsIntent()) }
                                            .onFailure { graph.runtime.postMessage("请在手机设置中找到 HelmetGuard 的应用权限。") }
                                    }) { Text("打开系统应用权限") }
                                }
                            }
                        }
                    }

                    AnnouncementPanel.SMS -> {
                        item {
                            RefinedGroup {
                                AnnouncementSwitch("提醒短信", "处理系统默认短信应用的新通知", sms) {
                                    scope.launch { graph.preferences.setAnnouncementSources(calls, it, riderApps) }
                                }
                            }
                        }
                        item { RefinedSection("播报方式") }
                        item {
                            RefinedGroup {
                                AnnouncementChoice("简短提醒", "只说“收到短信”", smsMode == "NOTICE") {
                                    scope.launch { graph.preferences.setSmsSpeechMode("NOTICE") }
                                }
                                RefinedDivider()
                                AnnouncementChoice("告诉我谁发来的", "如“小明发来短信”；陌生号码播报“未知来源短信”", smsMode == "SOURCE") {
                                    scope.launch { graph.preferences.setSmsSpeechMode("SOURCE") }
                                }
                                RefinedDivider()
                                AnnouncementChoice("通讯录联系人的内容", "仅对已存手机通讯录的联系人朗读简短正文", smsMode == "CONTACT_BODY") {
                                    scope.launch { graph.preferences.setSmsSpeechMode("CONTACT_BODY") }
                                    if (!has(Manifest.permission.READ_CONTACTS)) contactsPermission.launch(Manifest.permission.READ_CONTACTS)
                                }
                            }
                        }
                        item {
                            RefinedGroup {
                                AnnouncementSwitch("接收验证码提醒", "开启时仅提示收到验证码，绝不朗读数字；关闭则静音", hideCodes) {
                                    scope.launch { graph.preferences.setHideVerificationCodes(it) }
                                }
                            }
                        }
                        if (!has(Manifest.permission.READ_CONTACTS)) {
                            item {
                                RefinedGroup(verticalSpacing = 8.dp) {
                                    Text("通讯录未授权", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    RefinedNote("授权后才能核对已存联系人姓名；未授权时不会朗读短信正文。")
                                    Button(
                                        onClick = { contactsPermission.launch(Manifest.permission.READ_CONTACTS) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("授权通讯录匹配") }
                                }
                            }
                        }
                    }

                    AnnouncementPanel.RIDER -> item { RiderOptions(graph, calls, sms, riderApps) }
                    AnnouncementPanel.VOICE -> item { VoiceOptions(graph, mode) }
                    AnnouncementPanel.DIAGNOSTICS -> item { AnnouncementDiagnostics(graph) }
                }
            }
        }
    }
}

@Composable
private fun SegmentedModeSelector(selectedMode: String, onSelect: (String) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("PERSONAL" to "普通用户", "RIDER" to "骑手模式").forEach { (key, label) ->
                val active = selectedMode == key
                Surface(
                    onClick = { onSelect(key) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                    contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        label,
                        modifier = Modifier.padding(vertical = 8.dp),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun RiderOptions(graph: AppGraph, calls: Boolean, sms: Boolean, riderApps: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packages by graph.preferences.riderPackages.collectAsState(initial = emptySet())
    val income by graph.preferences.announceRiderIncome.collectAsState(initial = true)
    val muted by graph.preferences.mutedAnnouncementEvents.collectAsState(initial = emptySet())
    val detail by graph.preferences.announcementDetail.collectAsState(initial = ContentDetail.STANDARD.name)
    var showSources by rememberSaveable { mutableStateOf(false) }
    var sources by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf(false) }

    LaunchedEffect(showSources) {
        if (showSources) {
            loading = true
            loadError = false
            try {
                sources = withContext(Dispatchers.IO) {
                    context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                        .filter { it.activityInfo.packageName != context.packageName && it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
                        .map { it.activityInfo.packageName to it.loadLabel(context.packageManager).toString() }
                        .distinctBy { it.first }
                        .sortedBy { it.second }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loadError = true
            } finally {
                loading = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        RefinedGroup {
            AnnouncementSwitch("骑手应用", "仅接收已勾选的配送应用，不自动读取购物或社交软件", riderApps) {
                scope.launch { graph.preferences.setAnnouncementSources(calls, sms, it) }
            }
            RefinedDivider()
            RefinedRow(
                title = "选择接单应用",
                detail = if (packages.isEmpty()) "尚未选择应用 · 点击添加接单平台" else "已选 ${packages.size} 个应用 · 点击增删",
                icon = GuardIcons.Bolt,
                iconTint = GuardOrange,
                onClick = { showSources = true }
            )
        }
        RefinedSection("事件过滤", "关闭不需要播报的订单事件类型")
        RefinedGroup {
            RIDER_EVENTS.forEachIndexed { index, (category, title, description) ->
                if (index > 0) RefinedDivider()
                AnnouncementSwitch(title, description, category.name !in muted) {
                    scope.launch { graph.preferences.setAnnouncementEventEnabled(category.name, it) }
                }
            }
        }
        RefinedSection("播报详略")
        RefinedGroup {
            listOf(
                ContentDetail.HINT_ONLY to "仅提示事件",
                ContentDetail.BRIEF to "简洁",
                ContentDetail.STANDARD to "标准",
                ContentDetail.DETAILED to "较完整"
            ).forEachIndexed { index, (value, title) ->
                if (index > 0) RefinedDivider()
                val help = when (value) {
                    ContentDetail.HINT_ONLY -> "只说事件类型"
                    ContentDetail.BRIEF -> "约 3–5 秒"
                    ContentDetail.STANDARD -> "约 5–8 秒，包含主要任务信息"
                    else -> "最长约 12 秒，仍会过滤敏感信息"
                }
                AnnouncementChoice(title, help, detail == value.name) {
                    scope.launch { graph.preferences.setAnnouncementDetail(value.name) }
                }
            }
            RefinedDivider()
            AnnouncementSwitch("播报骑手收益", "朗读预计收入、配送费、奖励和补贴", income) {
                scope.launch { graph.preferences.setAnnounceRiderIncome(it) }
            }
        }
    }

    if (showSources) {
        AlertDialog(
            onDismissRequest = { showSources = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("选择骑手接单应用") },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    if (loading) item { Text("正在读取已安装应用…") }
                    else if (loadError) item { Text("无法读取应用列表，请关闭后重试。") }
                    else {
                        val rows = sources + packages.filter { pkg -> sources.none { it.first == pkg } }.map { it to "未安装或不可见的应用" }
                        if (rows.isEmpty()) item { Text("尚未发现已安装的第三方应用") }
                        items(rows, key = { it.first }) { (pkg, label) ->
                            AnnouncementSwitch(label, pkg, pkg in packages) {
                                scope.launch { graph.preferences.setRiderPackageEnabled(pkg, it) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSources = false }) { Text("完成") } }
        )
    }
}

@Composable
private fun VoiceOptions(graph: AppGraph, mode: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val selectedVoice by graph.preferences.ttsVoiceName.collectAsState(initial = "")
    val rate by graph.preferences.ttsSpeechRate.collectAsState(initial = 1f)
    val pitch by graph.preferences.ttsPitch.collectAsState(initial = 1f)
    val volume by graph.preferences.helmetVolume.collectAsState(initial = 60)
    val tts = remember { LocalTtsSynthesizer(context) }
    var voices by remember { mutableStateOf<List<android.speech.tts.Voice>>(emptyList()) }
    var info by remember { mutableStateOf<OfflineTtsEngineInfo?>(null) }
    var previewRunning by remember { mutableStateOf(false) }
    var previewResult by remember { mutableStateOf<String?>(null) }
    var localRate by remember(rate) { mutableFloatStateOf(rate) }
    var localPitch by remember(pitch) { mutableFloatStateOf(pitch) }
    var localVolume by remember(volume) { mutableFloatStateOf(volume.toFloat()) }

    LaunchedEffect(tts) {
        voices = tts.availableChineseVoices()
        info = tts.offlineEngineInfo()
    }
    DisposableEffect(tts) { onDispose { tts.shutdown() } }

    val embedded = selectedVoice.isBlank() || selectedVoice == LocalTtsSynthesizer.EMBEDDED_VOICE

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        RefinedSection("离线音色选择")
        RefinedGroup {
            AnnouncementChoice(
                title = "自动选择（推荐）",
                detail = "优先使用内置小雅中文女声，稳定清晰",
                selected = selectedVoice.isBlank()
            ) { scope.launch { graph.preferences.setTtsVoiceName("") } }

            if (info?.embeddedFallbackAvailable == true) {
                RefinedDivider()
                AnnouncementChoice(
                    title = "小雅 · 内置中文女声",
                    detail = "固定离线神经语音模型，调节语速不改变音高",
                    selected = selectedVoice == LocalTtsSynthesizer.EMBEDDED_VOICE
                ) { scope.launch { graph.preferences.setTtsVoiceName(LocalTtsSynthesizer.EMBEDDED_VOICE) } }
            }

            voices.forEach { voice ->
                RefinedDivider()
                AnnouncementChoice(
                    title = voice.name,
                    detail = "手机系统离线中文语音包",
                    selected = selectedVoice == voice.name
                ) { scope.launch { graph.preferences.setTtsVoiceName(voice.name) } }
            }
        }

        RefinedSection("语速与音量")
        RefinedGroup(verticalSpacing = 10.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("播报语速", style = MaterialTheme.typography.titleMedium)
                StatusPill("${"%.2f".format(localRate)}x", GuardBlue)
            }
            Slider(
                value = localRate,
                onValueChange = { localRate = it },
                valueRange = 0.6f..1.5f,
                onValueChangeFinished = { scope.launch { graph.preferences.setTtsSpeechRate(localRate) } }
            )
            if (!embedded) {
                RefinedDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("语音音调", style = MaterialTheme.typography.titleMedium)
                    StatusPill("%.2f".format(localPitch), GuardCyan)
                }
                Slider(
                    value = localPitch,
                    onValueChange = { localPitch = it },
                    valueRange = 0.6f..1.5f,
                    onValueChangeFinished = { scope.launch { graph.preferences.setTtsPitch(localPitch) } }
                )
            }
            RefinedDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("播报音量", style = MaterialTheme.typography.titleMedium)
                StatusPill("${localVolume.toInt()}%", GuardGreen)
            }
            Slider(
                value = localVolume,
                onValueChange = { localVolume = it },
                valueRange = 0f..100f,
                onValueChangeFinished = { scope.launch { graph.preferences.setHelmetVolume(localVolume.toInt()) } }
            )
            RefinedNote("同时作用于头盔音频与手机测试外放；0% 为静音。")
        }

        Button(
            onClick = {
                scope.launch {
                    previewRunning = true
                    previewResult = null
                    try {
                        val text = if (mode == "RIDER") "您有一条新订单，请注意骑行安全" else "您有一条新短信，请注意骑行安全"
                        val played = tts.speakPreview(text, selectedVoice.ifBlank { null }, localRate, localPitch, localVolume.toInt())
                        previewResult = if (played) "试听播放完成" else "未能完成试听，请检查系统媒体音量或切换音色。"
                    } finally {
                        previewRunning = false
                    }
                }
            },
            enabled = !previewRunning && (info?.embeddedFallbackAvailable == true || voices.isNotEmpty()),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Text(if (previewRunning) "正在合成试听…" else "在手机上试听离线音色", fontWeight = FontWeight.SemiBold)
        }
        previewResult?.let { RefinedNote(it) }
        if (info == null) RefinedNote("正在加载本地离线语音引擎…")
        else if (info?.embeddedFallbackAvailable != true && voices.isEmpty()) RefinedNote("当前没有可用的离线中文音色。")
    }
}

@Composable
private fun AnnouncementDiagnostics(graph: AppGraph) {
    val recent by graph.announcements.lastEvaluation.collectAsState()
    val playback by graph.announcementAudio.playbackState.collectAsState()
    val connected by HelmetNotificationListener.connected.collectAsState()
    val running by AnnouncementService.running.collectAsState()
    val ble by graph.ble.state.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        RefinedGroup {
            RefinedRow(
                "通讯提醒服务",
                if (running) "后台服务正常运行" else "服务未启动",
                trailing = { StatusPill(if (running) "运行中" else "未运行", if (running) GuardGreen else GuardOrange) }
            )
            RefinedDivider()
            RefinedRow(
                "系统通知监听",
                if (connected) "已绑定系统通知回调" else "请检查通知使用权并尝试重连",
                trailing = { StatusPill(if (connected) "已连接" else "未连接", if (connected) GuardGreen else GuardOrange) }
            )
            RefinedDivider()
            RefinedRow("头盔音频链路", ble.message)
        }
        RefinedSection("最近一次通知评估")
        RefinedGroup(verticalSpacing = 8.dp) {
            Text(
                recent?.let { if (it.announcement != null) "通知已捕获并进入播报队列" else "通知已过滤，未进入播报队列" } ?: "暂无通知处理记录",
                style = MaterialTheme.typography.titleMedium
            )
            Text(playback, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            recent?.takeIf { it.announcement == null }?.let { RefinedNote("过滤原因代码：${it.reasonCode}") }
        }
        RefinedNote("出现漏报时可先复现一次再导出诊断包；日志不含短信正文、姓名或音频。")
        DiagnosticExportButton(graph)
    }
}

@Composable
private fun AnnouncementSwitch(title: String, detail: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChecked)
    }
}

@Composable
private fun AnnouncementChoice(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected, onClick = null)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun smsSummary(mode: String) = when (mode) {
    "NOTICE" -> "简短提醒（仅报收到短信）"
    "CONTACT_BODY" -> "朗读通讯录联系人简短正文"
    else -> "播报发信人姓名或来源"
}

private val RIDER_EVENTS = listOf(
    Triple(RiderEventCategory.NEW_ORDER, "新订单", "新任务、抢单或接单成功"),
    Triple(RiderEventCategory.ASSIGNED, "指派", "平台分配新任务"),
    Triple(RiderEventCategory.REASSIGNED, "改派", "调度重新分配任务"),
    Triple(RiderEventCategory.CANCELLED, "取消", "客户、商家或平台取消"),
    Triple(RiderEventCategory.PICKUP_TIMEOUT, "取餐超时", "即将或已经超过取餐时限"),
    Triple(RiderEventCategory.DELIVERY_TIMEOUT, "配送超时", "即将或已经超过配送时限"),
    Triple(RiderEventCategory.ORDER_CHANGED, "订单变更", "地址、备注等发生变更"),
    Triple(RiderEventCategory.IMPORTANT_CONTACT, "重要联系", "顾客、商家或调度联系")
)
