package com.helmet.guard.service

import android.app.NotificationManager
import androidx.room.withTransaction
import com.helmet.guard.core.sms.SmsReceipt
import com.helmet.guard.core.sms.submissionSummary
import com.helmet.guard.core.sms.needsLateSummary
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.helmet.guard.appGraph
import com.helmet.guard.core.location.LocationOutcome
import com.helmet.guard.core.location.NativeLocationProvider
import com.helmet.guard.core.sms.SmsPipeline
import com.helmet.guard.data.db.AccidentEntity
import com.helmet.guard.data.db.GuardDatabase
import com.helmet.guard.data.prefs.GuardPreferences
import com.helmet.guard.domain.DetectionFeatures
import com.helmet.guard.domain.EmergencyContact
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.domain.EmergencyUiState
import com.helmet.guard.domain.HardwareIncidentIdentity
import com.helmet.guard.domain.IncidentCandidate
import com.helmet.guard.domain.IncidentSource
import com.helmet.guard.domain.LocationFix
import com.helmet.guard.domain.SmsPartState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class IncidentCoordinator(
    private val context: Context,
    private val database: GuardDatabase,
    private val preferences: GuardPreferences,
    private val locationProvider: NativeLocationProvider,
    private val smsPipeline: SmsPipeline,
    private val onHardwareAck: (HardwareIncidentIdentity) -> Unit = { hardware ->
        val ble = context.appGraph.ble
        if (ble.state.value.device?.address == hardware.address) ble.acknowledge(hardware.eventId)
    },
    private val onHardwareCancel: (HardwareIncidentIdentity) -> Boolean = { hardware ->
        val ble = context.appGraph.ble
        ble.state.value.device?.address == hardware.address && ble.cancelAlarm(hardware.eventId)
    }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        context.appGraph.runtime.postMessage("事故处理未完成，请检查应用状态并手动求助；头盔未确认的事件会继续重发")
    })
    private val mutex = Mutex()
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val _state = MutableStateFlow(EmergencyUiState())
    val state: StateFlow<EmergencyUiState> = _state.asStateFlow()
    // Publish the safety gate synchronously with state changes. Separate service collectors
    // could apply an older idle state after a newer accident and briefly reopen announcements.
    private var currentState: EmergencyUiState
        get() = _state.value
        set(value) {
            val blocked = value.stage in ACTIVE_STAGES
            context.appGraph.announcements.setSafetyBlocked(blocked)
            if (blocked && _state.value.stage !in ACTIVE_STAGES) context.appGraph.ble.abortAudioForIncident()
            _state.value = value
        }

    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var sendImmediately = false

    fun trigger(incoming: IncidentCandidate, countdownSeconds: Int? = null, guardRevision: Long? = null) {
        scope.launch {
            var attemptedEventId: Long? = null
            try {
                mutex.withLock {
                    if (!incoming.isSimulation && incoming.source != IncidentSource.MANUAL) {
                        val mode = preferences.guardMode.first()
                        if (mode.testing || (guardRevision != null && (!mode.permitsAutomaticAlarm || mode.revision != guardRevision))) {
                            if (mode.testing) incoming.hardware?.let {
                                acknowledgeHardware(it)
                                cancelHardware(it)
                            }
                            if (incoming.source == IncidentSource.PHONE_ALGORITHM) context.appGraph.detector.reset()
                            return@withLock
                        }
                    }
                    val candidate = incoming.copy(eventId = maxOf(System.currentTimeMillis(), (database.accidents().maxEventId() ?: 0L) + 1))
                    val hardware = candidate.hardware
                    if (hardware != null) {
                        val existing = database.accidents().byHardwareId(hardware.deviceId, hardware.eventId)
                        if (existing != null) {
                            acknowledgeHardware(hardware)
                            if (existing.stage == EmergencyStage.CANCELLED.name) cancelHardware(hardware)
                            return@withLock
                        }
                    }
                    val current = _state.value
                    if (current.stage in ACTIVE_STAGES) {
                        if (current.isSimulation && !candidate.isSimulation) {
                            activeJob?.cancelAndJoin()
                            current.eventId?.let { database.accidents().updateStage(it, EmergencyStage.CANCELLED.name, "真实事件到达，演练已停止") }
                            releaseWakeLock()
                        } else {
                            // A hardware confirmation may belong to an already active phone detection.
                            // Persist its original wire identity before stopping firmware retransmission.
                            if (hardware != null && !current.isSimulation && current.eventId != null) {
                                val active = database.accidents().byId(current.eventId)
                                if (active != null && active.hardwareEventId == null) {
                                    database.accidents().attachHardware(active.eventId, hardware.deviceId, hardware.eventId, hardware.address)
                                    acknowledgeHardware(hardware)
                                }
                            }
                            return@withLock
                        }
                    }
                    attemptedEventId = candidate.eventId
                    val countdown = (countdownSeconds ?: preferences.countdownSeconds.first()).coerceIn(5, 30)
                    val deadline = System.currentTimeMillis() + countdown * 1_000L
                    val initialStage = EmergencyStage.COUNTDOWN
                    database.accidents().upsert(candidate.toEntity(initialStage, deadline))
                    hardware?.let { acknowledgeHardware(it) }
                    currentState = EmergencyUiState(
                        stage = initialStage,
                        eventId = candidate.eventId,
                        secondsLeft = countdown,
                        confidence = candidate.confidence,
                        detail = if (candidate.isSimulation) "模拟演练：不会发送真实短信" else "请确认是否安全；倒计时结束后将自动求救",
                        canCancel = true,
                        isSimulation = candidate.isSimulation
                    )
                    sendImmediately = false
                    notifyState()
                    acquireWakeLock()
                    activeJob = launchProcessing(candidate.eventId) { runCountdown(candidate, deadline) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val detail = "事故流程未能启动，请手动联系紧急联系人；检测器已恢复"
                attemptedEventId?.let { id ->
                    runCatching { database.accidents().updateStage(id, EmergencyStage.FAILED.name, detail) }
                    currentState = EmergencyUiState(stage = EmergencyStage.FAILED, eventId = id, detail = detail)
                    notifyState()
                    releaseWakeLock()
                }
                if (attemptedEventId != null || _state.value.stage !in ACTIVE_STAGES) {
                    context.appGraph.detector.reset()
                    context.appGraph.runtime.updateDetector(context.appGraph.detector.currentSnapshot())
                }
                context.appGraph.runtime.postMessage(detail)
            }
        }
    }

    fun triggerManual(isSimulation: Boolean = false) {
        val now = System.currentTimeMillis()
        trigger(
            IncidentCandidate(now, now, IncidentSource.MANUAL, 1f, DetectionFeatures(peakAccelerationG = 0f), isSimulation),
            countdownSeconds = 5
        )
    }

    fun cancel(eventId: Long? = _state.value.eventId) {
        scope.launch {
            mutex.withLock {
                val current = _state.value
                if (!current.acceptsCountdownAction(eventId)) return@withLock
                activeJob?.cancelAndJoin()
                val id = requireNotNull(current.eventId)
                val saved = saveCancellation(
                    { database.accidents().updateStage(id, EmergencyStage.CANCELLED.name, "用户确认安全并取消") },
                    { preferences.rememberCancellation(id, pending = true) }
                )
                val record = try {
                    database.accidents().byId(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    context.appGraph.runtime.postMessage("未能读取头盔事件，请长按头盔按键确认取消")
                    null
                }
                record?.hardwareIdentity()?.let { hardware -> cancelHardware(hardware) }
                val detail = when (saved) {
                    CancellationStorage.DATABASE -> "已确认安全，本次不会发送求救短信"
                    CancellationStorage.PREFERENCES -> "已取消倒计时，事故历史将在存储恢复后更新"
                    CancellationStorage.UNAVAILABLE -> "本次倒计时已停止，但取消记录未保存。请检查存储和头盔，重启后可能恢复提醒。"
                }
                currentState = current.copy(stage = EmergencyStage.CANCELLED, secondsLeft = 0, detail = detail, canCancel = false)
                notifyState()
                releaseWakeLock()
                if (saved != CancellationStorage.DATABASE) context.appGraph.runtime.postMessage(detail)
                if (!current.isSimulation) {
                    val count = preferences.incrementFalseAlarmCount()
                    val mode = preferences.sensitivityMode.first()
                    context.appGraph.thresholdSync.reportFalseAlarm(mode, count, record?.peakAccelerationG ?: 0f)
                }
            }
        }
    }

    fun sendNow(eventId: Long? = _state.value.eventId) {
        scope.launch {
            mutex.withLock {
                val current = _state.value
                if (!current.acceptsCountdownAction(eventId)) return@withLock
                sendImmediately = true
            }
        }
    }

    fun restorePending() {
        scope.launch {
            mutex.withLock {
                if (_state.value.stage in ACTIVE_STAGES) return@withLock
                val pending = database.accidents().pending() ?: return@withLock
                if (pending.stage == EmergencyStage.COUNTDOWN.name &&
                    cancelledBeforeRestart(pending.eventId, pending.stage, preferences.uncommittedCancellations.first())) {
                    val reconciled = persistCancellation {
                        database.accidents().updateStage(pending.eventId, EmergencyStage.CANCELLED.name, "用户确认安全并取消")
                    }
                    if (reconciled) preferences.rememberCancellation(pending.eventId, pending = false)
                    pending.hardwareIdentity()?.let { cancelHardware(it) }
                    return@withLock
                }
                if (currentState.eventId == pending.eventId && currentState.stage == EmergencyStage.CANCELLED) return@withLock
                val candidate = pending.toCandidate()
                val restoredRemaining = remainingCountdownMs(pending.countdownDeadlineMs, System.currentTimeMillis())
                val restoredStage = runCatching { EmergencyStage.valueOf(pending.stage) }.getOrDefault(EmergencyStage.FAILED)
                currentState = EmergencyUiState(
                    restoredStage, pending.eventId,
                    countdownSecondsLeft(restoredRemaining),
                    pending.confidence, "恢复上次未完成的事故处理", pending.stage == EmergencyStage.COUNTDOWN.name,
                    pending.isSimulation
                )
                sendImmediately = false
                notifyState()
                acquireWakeLock()
                activeJob = launchProcessing(candidate.eventId) {
                    val hasPlan = !pending.isSimulation && restoredStage == EmergencyStage.SENDING &&
                        database.smsParts().forEvent(pending.eventId).any { it.kind == "SENT" }
                    when (recoveryStep(restoredStage, pending.isSimulation, hasPlan)) {
                        RecoveryStep.COUNTDOWN -> runCountdown(candidate, pending.countdownDeadlineMs)
                        RecoveryStep.SIMULATION -> finish(candidate.eventId, EmergencyStage.SIMULATED, "演练完成：定位与短信均未真实执行", null)
                        // A persisted plan may already have reached the modem. Never resubmit.
                        RecoveryStep.RECEIPTS -> awaitSmsResults(pending.eventId, pending.locationFix())
                        RecoveryStep.DISPATCH -> dispatch(candidate)
                    }
                }
            }
        }
    }

    private fun launchProcessing(eventId: Long, block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val detail = "事故处理发生异常，请立即手动联系紧急联系人。"
            runCatching { database.accidents().updateStage(eventId, EmergencyStage.FAILED.name, detail) }
            currentState = _state.value.copy(
                stage = EmergencyStage.FAILED,
                eventId = eventId,
                secondsLeft = 0,
                detail = detail,
                canCancel = false
            )
            notifyState()
            context.appGraph.runtime.postMessage(detail)
            releaseWakeLock()
        }
    }

    private suspend fun runCountdown(candidate: IncidentCandidate, wallDeadlineMs: Long) {
        val remainingAtStart = remainingCountdownMs(wallDeadlineMs, System.currentTimeMillis())
        val elapsedDeadline = android.os.SystemClock.elapsedRealtime() + remainingAtStart
        while (true) {
            val leftMs = elapsedDeadline - android.os.SystemClock.elapsedRealtime()
            if (leftMs <= 0 || sendImmediately) break
            val seconds = countdownSecondsLeft(leftMs)
            currentState = _state.value.copy(secondsLeft = seconds)
            notifyState()
            delay(minOf(250L, leftMs))
        }
        if (candidate.isSimulation) {
            database.accidents().updateStage(candidate.eventId, EmergencyStage.SIMULATED.name, "模拟演练完成，未发送短信")
            currentState = _state.value.copy(stage = EmergencyStage.SIMULATED, secondsLeft = 0, detail = "演练完成：定位与短信均未真实执行", canCancel = false)
            notifyState()
            releaseWakeLock()
            return
        }
        mutex.withLock {
            currentState = _state.value.copy(stage = EmergencyStage.LOCATING, secondsLeft = 0, canCancel = false)
        }
        dispatch(candidate)
    }

    private suspend fun dispatch(candidate: IncidentCandidate) {
        // Also protects restoration of a simulation interrupted after countdown.
        if (candidate.isSimulation) {
            finish(candidate.eventId, EmergencyStage.SIMULATED, "演练完成：定位与短信均未真实执行", null)
            return
        }
        val eventId = candidate.eventId
        database.accidents().updateStage(eventId, EmergencyStage.LOCATING.name, "正在获取事故位置")
        currentState = _state.value.copy(stage = EmergencyStage.LOCATING, secondsLeft = 0, detail = "正在通过系统定位服务获取位置", canCancel = false)
        notifyState()
        promoteServiceForLocation()
        delay(150)
        val locationOutcome = locationProvider.locate(10_000)
        val fix: LocationFix? = (locationOutcome as? LocationOutcome.Success)?.fix
        val locationDetail = when (locationOutcome) {
            is LocationOutcome.Success -> if (locationOutcome.fix.historical) "使用最近一次有效位置" else "已获取事故位置"
            LocationOutcome.PermissionMissing -> "无定位权限"
            LocationOutcome.ProviderDisabled -> "系统定位已关闭"
            is LocationOutcome.Unavailable -> locationOutcome.reason
        }

        database.accidents().complete(
            eventId, EmergencyStage.SENDING.name, locationDetail,
            fix?.latitude, fix?.longitude, fix?.accuracyMeters, fix?.timeMs, fix?.provider
        )
        currentState = _state.value.copy(stage = EmergencyStage.SENDING, detail = "$locationDetail，正在发送求救短信")
        notifyState()

        val contacts = database.contacts().active().map {
            EmergencyContact(it.id, it.name, it.phone, it.relationship, it.priority, it.enabled)
        }
        try {
            val report = smsPipeline.sendEmergency(
                eventId = eventId,
                contacts = contacts,
                requestedSubscriptionId = preferences.smsSubscriptionId.first(),
                riderName = preferences.riderName.first(),
                riderPhone = preferences.riderPhone.first(),
                location = fix,
                confidence = candidate.confidence,
                detectedAtMs = candidate.detectedAtMs,
                isSimulation = false
            )
            if (!report.launched) {
                val detail = report.errors.joinToString("；").ifBlank { "短信发送未启动" }
                finish(eventId, EmergencyStage.FAILED, "$detail。请立即手动拨打紧急电话。", fix)
                return
            }

            currentState = _state.value.copy(detail = "已排队 ${report.queuedContacts} 位联系人、${report.queuedParts} 个短信分段，等待运营商回执")
            notifyState()
            awaitSmsResults(eventId, fix)
        } finally {
            smsPipeline.finishEmergencyConfirmation(eventId)
        }
    }

    private suspend fun awaitSmsResults(eventId: Long, fix: LocationFix?) {
        withTimeoutOrNull(20_000) {
            database.smsParts().observeForEvent(eventId).first { rows ->
                val submitted = rows.filter { it.kind == "SENT" }
                submitted.isNotEmpty() && submitted.none { it.state == SmsPartState.QUEUED.name }
            }
        }
        mutex.withLock {
            val summary = database.withTransaction {
                database.smsParts().markQueuedTimedOut(eventId, "20 秒内未收到系统回执")
                val result = submissionSummary(database.smsParts().forEvent(eventId))
                database.accidents().complete(eventId, result.stage.name, result.detail, fix?.latitude,
                    fix?.longitude, fix?.accuracyMeters, fix?.timeMs, fix?.provider)
                result
            }
            currentState = _state.value.copy(stage = summary.stage, detail = summary.detail, canCancel = false)
            notifyState()
            releaseWakeLock()
        }
    }

    // Serialize publication as well as the Room writes with timeout settlement. Never resend.
    internal suspend fun recordReceipt(receipt: SmsReceipt) = mutex.withLock {
        val eventId = receipt.eventId
        val summary = database.withTransaction {
            val incident = database.accidents().byId(eventId) ?: return@withTransaction null
            if (incident.isSimulation || incident.stage !in setOf("SENDING", "SENT", "PARTIAL_SUCCESS", "FAILED")) {
                return@withTransaction null
            }
            val parts = database.smsParts()
            val updated = receipt.applyTo(parts.forEvent(eventId), System.currentTimeMillis()) ?: return@withTransaction null
            parts.upsert(updated)
            if (!needsLateSummary(receipt.kind, incident.stage)) return@withTransaction null
            val result = submissionSummary(parts.forEvent(eventId))
            database.accidents().updateStage(eventId, result.stage.name, result.detail)
            result
        }
        if (summary != null && currentState.eventId == eventId && needsLateSummary(receipt.kind, currentState.stage.name)) {
            currentState = currentState.copy(stage = summary.stage, detail = summary.detail)
            notifyState()
        }
    }

    private suspend fun finish(eventId: Long, stage: EmergencyStage, detail: String, fix: LocationFix?) {
        database.accidents().complete(eventId, stage.name, detail, fix?.latitude, fix?.longitude, fix?.accuracyMeters, fix?.timeMs, fix?.provider)
        currentState = _state.value.copy(stage = stage, detail = detail, canCancel = false)
        notifyState()
        releaseWakeLock()
    }

    private fun notifyState() {
        runCatching {
            notifications?.notify(GuardNotifications.EMERGENCY_ID, GuardNotifications.emergency(context, _state.value))
        }.onFailure {
            context.appGraph.runtime.postMessage("无法显示事故通知，请检查通知权限")
        }
    }

    private fun promoteServiceForLocation() {
        val intent = Intent(context, HelmetGuardService::class.java).setAction(HelmetGuardService.ACTION_LOCATION_MODE)
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    @Suppress("WakelockTimeout")
    private fun acquireWakeLock() {
        releaseWakeLock()
        val manager = context.getSystemService(PowerManager::class.java) ?: return
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HelmetGuard:incident").apply {
            setReferenceCounted(false)
            acquire(70_000)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun IncidentCandidate.toEntity(stage: EmergencyStage, deadline: Long) = AccidentEntity(
        eventId, detectedAtMs, System.currentTimeMillis(), source.name, stage.name, confidence,
        features.peakAccelerationG, features.peakAngularSpeedDps, features.orientationChangeDeg,
        features.freeFallDurationMs, deadline,
        null, null, null, null, null,
        if (isSimulation) "模拟事故" else "等待用户确认", isSimulation,
        hardware?.deviceId, hardware?.eventId, hardware?.address
    )

    private fun AccidentEntity.toCandidate() = IncidentCandidate(
        eventId, detectedAtMs, runCatching { IncidentSource.valueOf(source) }.getOrDefault(IncidentSource.PHONE_ALGORITHM),
        confidence,
        DetectionFeatures(peakAccelerationG, peakAngularSpeedDps, orientationChangeDeg, freeFallDurationMs),
        isSimulation, hardwareIdentity()
    )

    private fun AccidentEntity.locationFix(): LocationFix? {
        return LocationFix(latitude ?: return null, longitude ?: return null, locationAccuracyMeters ?: 9999f,
            locationTimeMs ?: detectedAtMs, locationProvider ?: "unknown", historical = true)
    }

    private fun AccidentEntity.hardwareIdentity(): HardwareIncidentIdentity? {
        return HardwareIncidentIdentity(hardwareDeviceId ?: return null, hardwareEventId ?: return null, hardwareAddress ?: return null)
    }

    private fun acknowledgeHardware(hardware: HardwareIncidentIdentity) {
        runCatching { onHardwareAck(hardware) }
    }

    private fun cancelHardware(hardware: HardwareIncidentIdentity) {
        val queued = runCatching { onHardwareCancel(hardware) }.getOrDefault(false)
        if (!queued) context.appGraph.runtime.postMessage("手机已取消；头盔未连接，请长按头盔按键取消本地报警")
    }

    companion object {
        private val ACTIVE_STAGES = setOf(EmergencyStage.COUNTDOWN, EmergencyStage.LOCATING, EmergencyStage.SENDING)
    }
}
