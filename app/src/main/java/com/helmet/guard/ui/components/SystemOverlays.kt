package com.helmet.guard.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.core.update.UpdateUiState
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardRed

@Composable
fun LowBatteryDialog(graph: AppGraph) {
    val alert by graph.runtime.lowBatteryAlert.collectAsState()
    val emergency by graph.incidents.state.collectAsState()
    val current = alert ?: return
    if (emergency.stage == EmergencyStage.COUNTDOWN) return

    val accent = if (current.percent <= 5) GuardRed else GuardOrange
    AlertDialog(
        onDismissRequest = { graph.runtime.dismissLowBatteryAlert() },
        shape = RoundedCornerShape(26.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Box(
                Modifier.size(64.dp).background(accent.copy(alpha = 0.12f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(GuardIcons.Battery, null, tint = accent, modifier = Modifier.size(30.dp))
            }
        },
        title = {
            Text("头盔电量过低（${current.percent}%）", fontWeight = FontWeight.Bold)
        },
        text = {
            Text(
                "${current.deviceName} 当前电量已低于 10%。为避免骑行途中安全监测、传感器采集与蓝牙播报中断，请尽快充电。",
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(
                onClick = { graph.runtime.dismissLowBatteryAlert() },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = accent),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) {
                Text("知道了", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
fun AppUpdateDialog(graph: AppGraph) {
    val updateState by graph.updater.state.collectAsState()
    val emergency by graph.incidents.state.collectAsState()
    if (emergency.stage == EmergencyStage.COUNTDOWN) return

    when (val state = updateState) {
        UpdateUiState.Idle, UpdateUiState.Checking -> return
        is UpdateUiState.Available -> {
            val sizeText = state.info.sizeBytes?.let { " · 约 %.1f MB".format(it / 1_048_576f) }.orEmpty()
            AlertDialog(
                onDismissRequest = { graph.updater.dismissForSession() },
                shape = RoundedCornerShape(26.dp),
                title = { Text("发现新版本 v${state.info.versionName}", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusPill("${state.info.sourceLabel}$sizeText", GuardBlue)
                        Text(state.info.notes, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "支持直接覆盖安装，保留现有紧急联系人、设置与实验记录。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { graph.updater.downloadAndInstall(state.info) },
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("立即更新", fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { graph.updater.dismissForSession() }) { Text("稍后提醒") }
                }
            )
        }
        is UpdateUiState.Downloading -> {
            AlertDialog(
                onDismissRequest = { graph.updater.cancelDownload() },
                shape = RoundedCornerShape(26.dp),
                title = { Text("正在下载 v${state.info.versionName}", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        LinearProgressIndicator(
                            progress = { (state.progressPercent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                            color = GuardBlue
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${state.progressPercent}%", fontWeight = FontWeight.SemiBold)
                            Text(
                                state.totalMb?.let { "%.1f / %.1f MB".format(state.downloadedMb, it) }
                                    ?: "已下载 %.1f MB".format(state.downloadedMb),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { graph.updater.cancelDownload() }) { Text("取消下载") }
                }
            )
        }
        is UpdateUiState.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = { graph.updater.dismissForSession() },
                shape = RoundedCornerShape(26.dp),
                title = { Text("更新包已准备就绪", fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        if (state.needsInstallPermission) {
                            "首次应用内自动更新需要开启系统「允许安装未知应用」权限。点击下方前往开启后返回本页，将自动拉起安装界面（无需重新下载）。"
                        } else {
                            "v${state.info.versionName} 下载并校验完成，点击立即覆盖安装。"
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (state.needsInstallPermission) graph.updater.openInstallPermissionSettings()
                            else graph.updater.launchPackageInstaller(state.apkFile)
                        },
                        shape = RoundedCornerShape(14.dp)
                    ) { Text(if (state.needsInstallPermission) "去开启安装权限" else "立即安装") }
                },
                dismissButton = {
                    TextButton(onClick = { graph.updater.dismissForSession() }) { Text("稍后") }
                }
            )
        }
        is UpdateUiState.Error -> {
            AlertDialog(
                onDismissRequest = { graph.updater.dismissForSession() },
                shape = RoundedCornerShape(26.dp),
                title = { Text("自动更新未完成", fontWeight = FontWeight.Bold) },
                text = { Text(state.message, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    if (state.info != null) {
                        Button(onClick = { graph.updater.downloadAndInstall(state.info) }) { Text("重试下载") }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { graph.updater.dismissForSession() }) { Text("关闭") }
                }
            )
        }
    }
}
