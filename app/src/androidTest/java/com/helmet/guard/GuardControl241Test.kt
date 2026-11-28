package com.helmet.guard

import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.helmet.guard.domain.*
import com.helmet.guard.service.HelmetGuardService
import com.helmet.guard.ui.screens.SettingsScreen
import com.helmet.guard.ui.theme.HelmetGuardTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.zip.ZipFile

class GuardControl241Test {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val graph get() = context.appGraph

    @Test fun settingsExposesAutoStartAndExportOnRootPage() = runBlocking<Unit> {
        graph.preferences.setAutoStartOnConnect(false)
        compose.setContent { HelmetGuardTheme { SettingsScreen(graph, {}, {}, {}) } }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("连接后自动开启守护"))
        compose.onNode(isToggleable()).performClick()
        withTimeout(5000) { graph.preferences.autoStartOnConnect.first { it } }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("导出诊断 ZIP"))
        compose.onNodeWithText("导出诊断 ZIP").assertIsDisplayed()
        graph.preferences.setAutoStartOnConnect(false)
    }

    @Test fun connectionOnlyDoesNotDetectUntilUserStartsGuard() = runBlocking<Unit> {
        graph.preferences.setMonitoringEnabled(false)
        graph.preferences.setAutoStartOnConnect(false)
        graph.preferences.clearDevice()
        try {
            ContextCompat.startForegroundService(context, Intent(context, HelmetGuardService::class.java).setAction(HelmetGuardService.ACTION_CONNECT_ONLY))
            @Suppress("UNCHECKED_CAST")
            val samples = graph.ble.javaClass.getDeclaredField("_telemetry").apply { isAccessible = true }.get(graph.ble) as MutableSharedFlow<TelemetrySample>
            withTimeout(5000) { while (samples.subscriptionCount.value == 0) delay(20) }
            val sample = TelemetrySample.STATIC.copy(receivedElapsedMs = SystemClock.elapsedRealtime(), receivedAtMs = System.currentTimeMillis(), az = 7f, gx = 500f, imuHealthy = true, calibrated = true)
            samples.emit(sample)
            withTimeout(5000) { graph.runtime.telemetry.first { it == sample } }
            assertFalse(graph.preferences.monitoringEnabled.first())
            withTimeout(5000) { graph.runtime.detector.first { it.label == "守护未开启" } }
            assertEquals("守护未开启", graph.runtime.detector.value.label)
            assertEquals(0f, graph.runtime.detector.value.confidence)
            ContextCompat.startForegroundService(context, Intent(context, HelmetGuardService::class.java).setAction(HelmetGuardService.ACTION_START))
            withTimeout(5000) { graph.preferences.monitoringEnabled.first { it } }
            val next = sample.copy(receivedElapsedMs = sample.receivedElapsedMs + 50)
            samples.emit(next)
            withTimeout(5000) { graph.runtime.telemetry.first { it == next } }
            withTimeout(5000) { graph.runtime.detector.first { it.confidence > 0f } }
            assertTrue(graph.runtime.detector.value.confidence > 0f)
        } finally {
            context.stopService(Intent(context, HelmetGuardService::class.java))
            graph.preferences.setMonitoringEnabled(false)
            graph.detector.reset()
            graph.runtime.updateDetector(DetectorSnapshot())
        }
    }

    @Test fun readyConnectionHonorsOptIn() = runBlocking<Unit> {
        @Suppress("UNCHECKED_CAST")
        val state = graph.ble.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(graph.ble) as MutableStateFlow<ConnectionState>
        graph.preferences.setMonitoringEnabled(false)
        graph.preferences.setAutoStartOnConnect(false)
        state.value = ConnectionState()
        try {
            ContextCompat.startForegroundService(context, Intent(context, HelmetGuardService::class.java).setAction(HelmetGuardService.ACTION_CONNECT_ONLY))
            delay(300)
            val ready = ConnectionState(phase = ConnectionPhase.READY, device = HelmetDevice("test", "00:11:22:33:44:55"))
            state.value = ready
            withTimeout(5000) { graph.preferences.boundAddress.first { it != null } }
            assertFalse(graph.preferences.monitoringEnabled.first())
            state.value = ConnectionState()
            delay(100)
            graph.preferences.setAutoStartOnConnect(true)
            state.value = ready
            withTimeout(5000) { graph.preferences.monitoringEnabled.first { it } }
        } finally {
            context.stopService(Intent(context, HelmetGuardService::class.java))
            state.value = ConnectionState()
            graph.preferences.setMonitoringEnabled(false)
            graph.preferences.setAutoStartOnConnect(false)
            graph.preferences.clearDevice()
        }
    }

    @Test fun exportCursorAdvancesOnlyAfterSavedAndIncludesLaterLogs() = runBlocking<Unit> {
        val marker = "export_" + System.nanoTime()
        graph.diagnostics.log(marker, "test", "before", "OK")
        val first = graph.diagnosticExporter.export()
        fun events(file: java.io.File): String = ZipFile(file).use { zip -> zip.getInputStream(zip.getEntry("events.ndjson")).bufferedReader().readText() }
        assertTrue(events(first).contains(marker))
        // Creating/cancelling a file chooser must not consume records.
        val again = graph.diagnosticExporter.export()
        assertTrue(events(again).contains(marker))
        graph.diagnosticExporter.markSaved(again)
        graph.diagnostics.log(marker + "_new", "test", "after", "OK")
        val next = events(graph.diagnosticExporter.export())
        assertFalse(next.contains("trace=$marker;"))
        assertTrue(next.contains(marker + "_new"))
    }

    @Test fun exportIncludesDetectorAndGuardStateWithoutNotifications() = runBlocking<Unit> {
        graph.preferences.setAutoStartOnConnect(false)
        val file = graph.diagnosticExporter.export()
        ZipFile(file).use { zip ->
            val snapshot = JSONObject(zip.getInputStream(zip.getEntry("ble-firmware-status.json")).bufferedReader().readText())
            assertTrue(snapshot.has("monitoringEnabled"))
            assertFalse(snapshot.getBoolean("autoStartOnConnect"))
            assertTrue(snapshot.has("detectorStage"))
            assertTrue(snapshot.has("detectorConfidence"))
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("diagnostic-manifest.json")).bufferedReader().readText())
            assertFalse(manifest.getBoolean("containsNotificationBody"))
        }
    }
}
