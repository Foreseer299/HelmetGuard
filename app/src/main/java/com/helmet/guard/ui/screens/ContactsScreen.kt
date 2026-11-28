package com.helmet.guard.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import com.helmet.guard.data.db.EmergencyContactEntity
import com.helmet.guard.ui.components.*
import com.helmet.guard.ui.theme.GuardBlue
import com.helmet.guard.ui.theme.GuardGreen
import com.helmet.guard.ui.theme.GuardOrange
import com.helmet.guard.ui.theme.GuardRed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun ContactsScreen(graph: AppGraph, back: () -> Unit) {
    val contacts by remember(graph) { graph.database.contacts().observeAll() }.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<EmergencyContactEntity?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<EmergencyContactEntity?>(null) }
    var busyIds by remember { mutableStateOf(emptySet<Long>()) }
    var deleteBusy by remember { mutableStateOf(false) }
    val enabledCount = contacts.count { it.enabled }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { insets ->
        LazyColumn(
            Modifier.padding(insets).statusBarsPadding().fillMaxSize().padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(top = 6.dp, bottom = 28.dp)
        ) {
            item {
                RefinedSubpageHeader(
                    title = "紧急联系人",
                    subtitle = "倒计时结束后自动向所有启用联系人发送求救定位短信",
                    onBack = back
                )
            }
            item {
                BrandBannerCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(44.dp).background(Color.White.copy(alpha = 0.16f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Outlined.Call, null, tint = Color.White, modifier = Modifier.size(22.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (enabledCount > 0) "已启用 $enabledCount 位求救接收人" else "尚未启用求救接收人",
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "请提前与对方约定收到报警短信后的联络与救援流程",
                                color = Color.White.copy(alpha = 0.82f),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Button(
                        onClick = { editing = null; showEditor = true },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF144299)),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("添加联系人", fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (contacts.isEmpty()) {
                item {
                    RefinedEmptyState(
                        icon = Icons.Outlined.Call,
                        title = "还没有接收求救的人",
                        detail = "添加家人或朋友的完整手机号并保持开启，事故发生时才能发出求救短信。",
                        tint = GuardBlue
                    )
                }
            } else {
                itemsIndexed(
                    contacts.sortedWith(compareBy<EmergencyContactEntity> { it.priority }.thenBy { it.id }),
                    key = { _, contact -> contact.id }
                ) { _, contact ->
                    RefinedGroup(verticalSpacing = 8.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Surface(
                                color = (if (contact.enabled) GuardBlue else MaterialTheme.colorScheme.outline).copy(alpha = 0.12f),
                                shape = CircleShape,
                                modifier = Modifier.size(42.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        "#${contact.priority + 1}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (contact.enabled) GuardBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(contact.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    if (contact.relationship.isNotBlank()) {
                                        StatusPill(contact.relationship, if (contact.enabled) GuardGreen else GuardOrange)
                                    }
                                }
                                Text(
                                    maskPhone(contact.phone) + if (contact.enabled) " · 已启用" else " · 已暂停",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = contact.enabled,
                                onCheckedChange = { value ->
                                    busyIds = busyIds + contact.id
                                    scope.launch {
                                        try {
                                            graph.database.contacts().setEnabled(contact.id, value)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            graph.runtime.postMessage("未能更新联系人，请重试")
                                        } finally {
                                            busyIds = busyIds - contact.id
                                        }
                                    }
                                },
                                enabled = contact.id !in busyIds
                            )
                        }
                        RefinedDivider(indented = true)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                onClick = { editing = contact; showEditor = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Outlined.Edit, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("编辑资料")
                            }
                            TextButton(
                                onClick = { deleting = contact },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Outlined.Delete, null, tint = GuardRed, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("删除", color = GuardRed)
                            }
                        }
                    }
                }
                item {
                    RefinedNote("序号越小越先提交发送，所有已启用的联系人都会收到求救短信；短信实测默认发给序号最靠前的启用联系人。")
                }
            }
        }
    }

    deleting?.let { contact ->
        AlertDialog(
            onDismissRequest = { if (!deleteBusy) deleting = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除 ${contact.name}？") },
            text = {
                Text(
                    if (contact.enabled && enabledCount == 1) "这是最后一位启用的联系人。删除后，求救短信将没有接收人。"
                    else "删除后，这位联系人不再接收求救短信。"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !deleteBusy,
                    onClick = {
                        deleteBusy = true
                        scope.launch {
                            try {
                                graph.database.contacts().delete(contact.id)
                                deleting = null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                graph.runtime.postMessage("删除失败，请重试")
                            } finally {
                                deleteBusy = false
                            }
                        }
                    }
                ) { Text(if (deleteBusy) "正在删除…" else "删除联系人", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !deleteBusy, onClick = { deleting = null }) { Text("保留") } }
        )
    }

    if (showEditor) {
        ContactEditor(editing, contacts, dismiss = { showEditor = false }, save = { entity -> graph.database.contacts().upsert(entity) })
    }
}

@Composable
private fun ContactEditor(
    original: EmergencyContactEntity?,
    contacts: List<EmergencyContactEntity>,
    dismiss: () -> Unit,
    save: suspend (EmergencyContactEntity) -> Unit
) {
    val scope = rememberCoroutineScope()
    var name by remember(original?.id) { mutableStateOf(original?.name.orEmpty()) }
    var phone by remember(original?.id) { mutableStateOf(original?.phone.orEmpty()) }
    var relationship by remember(original?.id) { mutableStateOf(original?.relationship.orEmpty()) }
    val nextPriority = ((contacts.maxOfOrNull { it.priority } ?: -1) + 1).coerceAtMost(99)
    var priority by remember(original?.id) { mutableStateOf(((original?.priority ?: nextPriority) + 1).toString()) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val normalized = normalizedEmergencyPhone(phone)
    val duplicate = normalized != null && contacts.any { it.id != original?.id && contactPhoneKey(it.phone) == contactPhoneKey(normalized) }
    val order = priority.toIntOrNull()
    val valid = name.isNotBlank() && normalized != null && !duplicate && order != null && order in 1..100

    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (original == null) "添加紧急联系人" else "编辑联系人") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(24) },
                    enabled = !saving,
                    label = { Text("姓名 / 称呼") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it.take(40) },
                    enabled = !saving,
                    label = { Text("接收短信的号码") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.fillMaxWidth(),
                    isError = phone.isNotBlank() && (normalized == null || duplicate),
                    supportingText = {
                        Text(
                            when {
                                duplicate -> "这个号码已经添加，请编辑已有联系人。"
                                phone.isNotBlank() && normalized == null -> "填写完整号码，可含国家区号，如 +86。"
                                else -> "可输入空格或短横线，保存时会自动整理。"
                            }
                        )
                    }
                )
                OutlinedTextField(
                    value = relationship,
                    onValueChange = { relationship = it.take(16) },
                    enabled = !saving,
                    label = { Text("关系（选填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = priority,
                    onValueChange = { priority = it.filter(Char::isDigit).take(3) },
                    enabled = !saving,
                    label = { Text("发送顺序") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    isError = order == null || order !in 1..100,
                    supportingText = { Text("1–100，数字越小越先发送；所有启用的人都会收到。") }
                )
                saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = valid && !saving,
                onClick = {
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            save(
                                EmergencyContactEntity(
                                    original?.id ?: 0,
                                    name.trim(),
                                    requireNotNull(normalized),
                                    relationship.trim(),
                                    requireNotNull(order) - 1,
                                    original?.enabled ?: true
                                )
                            )
                            dismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            saveError = "未能保存，内容已保留，请重试。"
                        } finally {
                            saving = false
                        }
                    }
                }
            ) { Text(if (saving) "正在保存…" else "保存联系人") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = dismiss) { Text("取消") } }
    )
}

private fun maskPhone(phone: String): String = if (phone.length <= 7) phone else "${phone.take(3)}••••${phone.takeLast(4)}"
