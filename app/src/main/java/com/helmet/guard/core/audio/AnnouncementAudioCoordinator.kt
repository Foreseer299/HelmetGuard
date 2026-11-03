package com.helmet.guard.core.audio

import android.content.Context
import android.os.SystemClock
import com.helmet.guard.core.ble.HelmetBleClient
import com.helmet.guard.core.diagnostics.DiagnosticLogger
import com.helmet.guard.core.notification.AnnouncementRepository
import com.helmet.guard.core.notification.AnnouncementSettingsState
import com.helmet.guard.domain.Announcement
import com.helmet.guard.domain.ConnectionPhase
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tts: LocalTtsSynthesizer? = null
    private val random = SecureRandom()
    private var job: Job? = null

    fun start() {
        if (job != null) return
        if (tts == null) tts = LocalTtsSynthesizer(appContext)
        job = scope.launch {
            repository.announcements.collect {
                while (true) {
                    val next = repository.poll(SystemClock.elapsedRealtime()) ?: break
                    process(next)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        tts?.shutdown()
        tts = null
    }

    private suspend fun process(announcement: Announcement) {
        val config = settings.state.value
        if (!config.enabled) return log(announcement, "NOT_PLAYED_CONFIRMED", "PROFILE_DISABLED")
        if (ble.state.value.phase != ConnectionPhase.READY) return log(announcement, "NOT_PLAYED_CONFIRMED", "HELMET_NOT_READY")
        val capabilities = ble.audioCapabilities.value
            ?: return log(announcement, "NOT_PLAYED_CONFIRMED", "AUDIO_CAPABILITIES_UNAVAILABLE")
        if (!capabilities.decoderSupported || !capabilities.outputReady) {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "HELMET_OUTPUT_UNAVAILABLE")
        }
        if (capabilities.codec != HelmetAudioProtocol.CODEC_IMA_ADPCM_BLOCK_V1 ||
            capabilities.sampleRateHz != HelmetAudioProtocol.SAMPLE_RATE_HZ ||
            capabilities.blockSamples != HelmetAudioProtocol.BLOCK_SAMPLES ||
            capabilities.startupBlocks < HelmetAudioProtocol.requiredBlocksForBuffer(HelmetAudioProtocol.DEFAULT_START_BUFFER_MS)
        ) return log(announcement, "NOT_PLAYED_CONFIRMED", "CAPABILITY_MISMATCH")
        val mtu = ble.state.value.mtu ?: return log(announcement, "NOT_PLAYED_CONFIRMED", "MTU_UNKNOWN")
        if (mtu < HelmetAudioProtocol.MINIMUM_DYNAMIC_AUDIO_MTU) {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "MTU_TOO_SMALL", mapOf("mtu" to mtu))
        }

        val synthesizer = tts ?: return log(announcement, "NOT_PLAYED_CONFIRMED", "TTS_UNAVAILABLE")
        val pcm = runCatching {
            withContext(Dispatchers.Main) {
                synthesizer.synthesize(
                    announcement.speechText,
                    config.voiceName.ifBlank { null },
                    config.speechRate,
                    config.pitch,
                    HelmetAudioProtocol.SAMPLE_RATE_HZ
                )
            }
        }.getOrElse {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "TTS_FAILED")
        }
        val blocks = ImaAdpcmCodec.encode(pcm).map { it.toByteArray() }
        if (blocks.isEmpty() || blocks.any { it.size > capabilities.maximumBlockBytes || it.size + HelmetAudioProtocol.DATA_FIXED_OVERHEAD_BYTES > mtu - 3 }) {
            return log(announcement, "NOT_PLAYED_CONFIRMED", "ENCODED_BLOCK_TOO_LARGE")
        }

        val sessionId = randomNonZeroU32()
        val audioId = randomNonZeroU32()
        val outcome = stream(sessionId, audioId, pcm.size, blocks, config.volume)
        when (outcome) {
            StreamOutcome.NOT_SENT -> log(announcement, "NOT_PLAYED_CONFIRMED", "SESSION_REJECTED")
            StreamOutcome.QUEUED_RESULT_UNKNOWN -> log(
                announcement,
                "PLAYBACK_RESULT_UNKNOWN",
                "BYTES_QUEUED_NO_FINAL_PROOF",
                mapOf("blocks" to blocks.size, "samples" to pcm.size)
            )
        }
    }

    private suspend fun stream(
        sessionId: Long,
        audioId: Long,
        totalSamples: Int,
        blocks: List<ByteArray>,
        volume: Int
    ): StreamOutcome = coroutineScope {
        val window = CumulativeAuthorizationWindow(0)
        val changes = Channel<Unit>(Channel.CONFLATED)
        var outputReady = false
        val statusJob = launch {
            ble.audioStatuses.collect { status ->
                if (status.sessionId == sessionId) {
                    outputReady = status.outputReady
                    window.updateAuthorizedThrough(status.authorizedThrough)
                    changes.trySend(Unit)
                }
            }
        }
        try {
            if (!ble.openAudioSession(sessionId)) return@coroutineScope StreamOutcome.NOT_SENT
            if (withTimeoutOrNull(2_500) { changes.receive() } == null || !outputReady) {
                return@coroutineScope StreamOutcome.NOT_SENT
            }
            val start = HelmetAudioProtocol.startPayload(
                totalSamples = totalSamples.toLong(),
                totalBlocks = blocks.size,
                totalEncodedBytes = blocks.sumOf { it.size }.toLong(),
                wholeCrc32 = HelmetAudioProtocol.wholeAudioCrc32(blocks),
                volume = volume
            )
            if (!ble.startAudio(sessionId, audioId, start)) return@coroutineScope StreamOutcome.NOT_SENT
            var blockIndex = 0
            while (blockIndex < blocks.size) {
                val sequence = window.claimNext()
                if (sequence == null) {
                    ble.queryAudioStatus(sessionId, audioId)
                    if (withTimeoutOrNull(750) { changes.receive() } == null) {
                        ble.abortAudio(sessionId, audioId)
                        return@coroutineScope StreamOutcome.QUEUED_RESULT_UNKNOWN
                    }
                    continue
                }
                val flags = if (blockIndex == blocks.lastIndex) 0x01 else 0
                val packet = HelmetAudioProtocol.encodeDataPacket(sessionId, audioId, sequence, flags, blocks[blockIndex])
                if (!ble.writeAudioPacket(packet)) {
                    ble.abortAudio(sessionId, audioId)
                    return@coroutineScope if (blockIndex == 0) StreamOutcome.NOT_SENT else StreamOutcome.QUEUED_RESULT_UNKNOWN
                }
                blockIndex++
            }
            // A final CRC/status protocol response is needed before claiming PLAYED. Until then the
            // safe state is unknown and no phone duplicate is emitted automatically.
            StreamOutcome.QUEUED_RESULT_UNKNOWN
        } finally {
            statusJob.cancel()
            changes.close()
        }
    }

    private fun randomNonZeroU32(): Long {
        var value: Long
        do value = random.nextInt().toLong() and 0xffff_ffffL while (value == 0L)
        return value
    }

    private fun log(announcement: Announcement, result: String, reason: String, metrics: Map<String, Any?> = emptyMap()) {
        diagnostics.log(announcement.traceId, "audio", announcement.category.name, result, metrics = metrics + ("reason" to reason))
    }

    private enum class StreamOutcome { NOT_SENT, QUEUED_RESULT_UNKNOWN }
}
