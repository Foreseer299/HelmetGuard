package com.helmet.guard.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.helmet.guard.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun DiagnosticExportButton(graph: AppGraph, modifier: Modifier = Modifier.fillMaxWidth()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingPath by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val file = pendingPath?.let(::File)
        pendingPath = null
        if (uri != null && file != null) {
            exporting = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val stream = requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                        stream.use { output -> file.inputStream().use { it.copyTo(output) } }
                        graph.diagnosticExporter.markSaved(file)
                    }
                    graph.runtime.postMessage("诊断日志已保存，下次将从本次记录之后继续导出。")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    graph.runtime.postMessage("保存未完成，日志仍保留，请重新导出。")
                } finally {
                    exporting = false
                }
            }
        }
    }
    OutlinedButton(
        onClick = {
            exporting = true
            scope.launch {
                try {
                    val file = graph.diagnosticExporter.export()
                    pendingPath = file.absolutePath
                    destination.launch(file.name)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    pendingPath = null
                    graph.runtime.postMessage("诊断导出失败，日志仍保留，请检查存储空间。")
                } finally {
                    exporting = false
                }
            }
        },
        enabled = !exporting && pendingPath == null,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Icon(Icons.Outlined.Share, null, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (exporting) "正在整理日志…" else "导出诊断 ZIP")
    }
}
