package com.helmet.guard.core.audio

import android.content.Context
import android.os.SystemClock
import com.helmet.guard.core.ble.HelmetBleClient
import com.helmet.guard.core.diagnostics.DiagnosticLogger
import com.helmet.guard.core.notification.AnnouncementDelivery
import com.helmet.guard.core.notification.AnnouncementRepository
import com.helmet.guard.core.notification.AnnouncementSettingsState
import com.helmet.guard.domain.Announcement
import com.helmet.guard.domain.ConnectionPhase
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serializes notification announcements into the optional BLE audio service.
 * No automatic phone replay occurs after bytes are queued because playback is then unknown.
 */
class AnnouncementAudioCoordinator(
    context: Context,
    private val repository: AnnouncementRepository,
    private val settings: AnnouncementSettingsState,
    private val ble: HelmetBleClient,
    private val diagnostics: DiagnosticLogger
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _playbackState = kotlinx.coroutines.flow.MutableStateFlow("尚无播报记录")
    val playbackState: kotlinx.coroutines.flow.StateFlow<String> = _playbackState
    private var tts: LocalTtsSynthesizer? = null
    private val random = SecureRandom()
    private val phonePlayer = PhoneTestPlayer(appContext)
    private var job: Job? = null
    private var activeJob: Job? = null
    private var activeDelivery: AnnouncementDelivery? = null

    fun start() {
        if (job != null) return
        if (tts == null) tts = LocalTtsSynthesizer(appContext)
        job = scope.launch {
            coroutineScope {
                val wakeup = Channel<Unit>(Channel.CONFLATED)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repository.cancellations.collect { trace ->
                        val active = activeDelivery ?: return@collect
                        if ((trace == null || active.announcement.traceId == trace) && !repository.permits(active)) {
                            activeJob?.cancel()
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repository.announcements.collect { incoming ->
                        if (incoming.priority.rank > (activeDelivery?.announcement?.priority?.rank ?: Int.MAX_VALUE)) {
                            activeJob?.cancel()
                        }
                        wakeup.trySend(Unit)
                    }
                }
                wakeup.trySend(Unit)
                for (signal in wakeup) {
                    while (isActive && !repository.safetyBlocked) {
                        val delivery = repository.pollDelivery(SystemClock.elapsedRealtime()) ?: break
                        val next = delivery.announcement
                        activeDelivery = delivery
                        activeJob = launch {
                            try { process(delivery) }
                            catch (cancelled: CancellationException) {
                                log(next, "CANCELLED", "PREEMPTED_OR_REVOKED")
                                throw cancelled
                            } catch (error: Exception) {
                                log(next, "ERROR", error.javaClass.simpleName)
                            }
                        }
                        val playing = activeJob!!
                        val watch = launch {
                            while (playing.isActive) {
                                delay(150)
                                if (playing.isActive && !repository.permits(delivery)) {
                                    playing.cancel()
                                    repository.revoke(next.traceId)
                                }
                            }
                        }
                        playing.join()
                        watch.cancel()
                        activeJob = null
                        activeDelivery = null
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        activeJob = null
        activeDelivery = null
        tts?.shutdown()
        tts = null
    }

    private suspend fun process(delivery: AnnouncementDelivery) {
        val announcement = delivery.announcement
        val config = settings.state.value
        if (!repository.permits(delivery) || SystemClock.elapsedRealtime() >= announcement.expiresAtElapsedMs) return log(announcement, "NOT_PLAYED_CONFIRMED", "EXPIRED_OR_INCIDENT")
        if (!config.enabled || !config.allows(announcement.source)) return log(announcement, "NOT_PLAYED_CONFIRMED", "PROFILE_DISABLED")
        if (!helmetReady() && !config.phoneTestPlayback) return log(announcement, "NOT_PLAYED_CONFIRMED", "NO_HELMET_PHONE_TEST_OFF")

        val synthesizer = tts ?: return log(announcement, "NOT_PLAYED_CONFIRMED", "TTS_UNAVAILABLE")
        val synthesisStarted = SystemClock.elapsedRealtime()
        log(announcement, "TTS_STARTED", "LOCAL_SYNTHESIS")
        val pcm = try {
            withTimeoutOrNull(15_000) {
                synthesizer.synthesize(
                    announcement.speechText,
                    config.voiceName.ifBlank { null },
                    config.speechRate,
                    config.pitch,
                    HelmetAudioProtocol.SAMPLE_RATE_HZ
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "TTS_FAILED")
        } ?: return log(announcement, "NOT_PLAYED_CONFIRMED", "TTS_TIMEOUT")
        currentCoroutineContext().ensureActive()
        if (!repository.permits(delivery) || SystemClock.elapsedRealtime() >= announcement.expiresAtElapsedMs) return log(announcement, "NOT_PLAYED_CONFIRMED", "EXPIRED_OR_INCIDENT")
        if (!settings.state.value.enabled || !settings.state.value.allows(announcement.source)) return log(announcement, "NOT_PLAYED_CONFIRMED", "SOURCE_DISABLED")
        log(announcement, "TTS_COMPLETED", "LOCAL_SYNTHESIS", mapOf("durationMs" to SystemClock.elapsedRealtime() - synthesisStarted, "samples" to pcm.size))
        val limited = pcm.copyOf(minOf(pcm.size, HelmetAudioProtocol.SAMPLE_RATE_HZ * 12))
        if (!helmetReady()) {
            if (!settings.state.value.phoneTestPlayback) return log(announcement, "NOT_PLAYED_CONFIRMED", "PHONE_TEST_DISABLED")
            log(announcement, "PHONE_TEST_STARTED", "NO_READY_HELMET", mapOf("samples" to limited.size))
            val played = phonePlayer.play(limited, volume = config.volume) { settings.state.value.phoneTestPlayback && settings.state.value.enabled && settings.state.value.allows(announcement.source) && repository.permits(delivery) }
            log(announcement, "PHONE_TEST_PLAYED", "PLAYBACK_HEAD_COMPLETED", mapOf("playedSamples" to played))
            return
        }
        val capabilities = ble.audioCapabilities.value ?: return
        val mtu = ble.state.value.mtu ?: return
        val blocks = withContext(Dispatchers.Default) { ImaAdpcmCodec.encode(limited).map { it.toByteArray() } }
        if (blocks.isEmpty() || blocks.any { it.size > capabilities.maximumBlockBytes || it.size + HelmetAudioProtocol.DATA_FIXED_OVERHEAD_BYTES > mtu - 3 }) {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "ENCODED_BLOCK_TOO_LARGE")
        }

        val sessionId = randomNonZeroU32()
        val audioId = randomNonZeroU32()
        log(announcement, "TRANSFER_STARTED", "BLE_STREAM", mapOf("blocks" to blocks.size, "mtu" to mtu))
        val outcome = streamAudio(
            ble, sessionId, audioId, limited.size, blocks, config.volume, announcement.expiresAtElapsedMs,
            SystemClock::elapsedRealtime, { repository.permits(delivery) && helmetReady() }
        ) { status ->
            diagnostics.log(announcement.traceId, "ble", "STREAM_STATUS", "STATUS_${status.code}", metrics = mapOf(
                "stream" to sessionId, "clip" to audioId, "expected" to status.expectedSequence,
                "authorized" to status.authorizedThrough, "received" to status.receivedBlocks, "submitted" to status.submittedBlocks))
        }
        when (outcome) {
            StreamOutcome.PLAYED_CONFIRMED -> log(
                announcement,
                "PLAYED_CONFIRMED",
                "HELMET_COMPLETED_FINAL_CRC_AND_I2S",
                mapOf("blocks" to blocks.size, "samples" to pcm.size)
            )
            StreamOutcome.NOT_SENT -> log(announcement, "NOT_PLAYED_CONFIRMED", "SESSION_REJECTED")
            StreamOutcome.QUEUED_RESULT_UNKNOWN -> log(
                announcement,
                "PLAYBACK_RESULT_UNKNOWN",
                "BYTES_QUEUED_WITHOUT_COMPLETION_PROOF",
                mapOf("blocks" to blocks.size, "samples" to pcm.size)
            )
        }
    }

    private fun helmetReady(): Boolean {
        val cap = ble.audioCapabilities.value ?: return false
        val state = ble.state.value
        return state.phase == ConnectionPhase.READY && cap.canStream(state.mtu ?: 23)
    }

    private fun randomNonZeroU32(): Long {
        var value: Long
        do value = random.nextInt().toLong() and 0xffff_ffffL while (value == 0L)
        return value
    }

    private fun log(announcement: Announcement, result: String, reason: String, metrics: Map<String, Any?> = emptyMap()) {
        _playbackState.value = when {
            reason == "NO_HELMET_PHONE_TEST_OFF" -> "已捕获；无可用头盔，手机测试播报未开启"
            result == "PHONE_TEST_PLAYED" -> "手机测试播报已完成"
            result == "PHONE_TEST_STARTED" -> "正在手机上测试播报"
            result == "PLAYED_CONFIRMED" -> "头盔已确认播放完成"
            result == "PLAYBACK_RESULT_UNKNOWN" -> "头盔播放结果未确认"
            result == "TTS_STARTED" -> "正在生成离线语音"
            result == "CANCELLED" -> "提醒已被中断或撤销"
            reason == "TTS_TIMEOUT" -> "语音生成超时，请重试或切换音色"
            reason == "TTS_FAILED" -> "语音生成失败，请检查离线音色"
            result == "NOT_PLAYED_CONFIRMED" -> "本次提醒未播放（已过期、设置变化或头盔暂不可用）"
            result == "ERROR" -> "提醒失败，请导出诊断日志"
            else -> _playbackState.value
        }
        diagnostics.log(announcement.traceId, "audio", announcement.category.name, result, metrics = metrics + ("reason" to reason))
    }
}
