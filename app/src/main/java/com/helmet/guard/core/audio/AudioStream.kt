package com.helmet.guard.core.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

interface AudioTransport {
    val audioStatuses: Flow<AudioStatus>
    fun openAudioSession(sessionId: Long): Boolean
    fun startAudio(sessionId: Long, audioId: Long, payload: ByteArray): Boolean
    fun queryAudioStatus(sessionId: Long, audioId: Long = 0): Boolean
    fun writeAudioPacket(packet: ByteArray): Boolean
    fun abortAudio(sessionId: Long, audioId: Long = 0): Boolean
}

internal enum class StreamOutcome { PLAYED_CONFIRMED, NOT_SENT, QUEUED_RESULT_UNKNOWN }

private val terminalCodes = setOf(
    HelmetAudioProtocol.STATUS_COMPLETED, HelmetAudioProtocol.STATUS_CANCELLED,
    HelmetAudioProtocol.STATUS_INTEGRITY_ERROR, HelmetAudioProtocol.STATUS_MALFORMED,
    HelmetAudioProtocol.STATUS_EXPIRED, HelmetAudioProtocol.STATUS_START_REJECTED,
    HelmetAudioProtocol.STATUS_SESSION_MISMATCH
)

internal fun AudioStatus.confirmsCompletion(total: Int): Boolean =
    code == HelmetAudioProtocol.STATUS_COMPLETED && outputReady && expectedSequence == total &&
        (receivedBlocks == null || receivedBlocks == total) && (submittedBlocks == null || submittedBlocks == total)

internal fun AudioCapabilities.canStream(mtu: Int): Boolean =
    decoderSupported && outputReady && channels == 1 && codec == HelmetAudioProtocol.CODEC_IMA_ADPCM_BLOCK_V1 &&
        sampleRateHz == HelmetAudioProtocol.SAMPLE_RATE_HZ && blockSamples == HelmetAudioProtocol.BLOCK_SAMPLES &&
        startupBlocks >= HelmetAudioProtocol.requiredBlocksForBuffer(HelmetAudioProtocol.DEFAULT_START_BUFFER_MS) &&
        maximumBlockBytes >= 8 + blockSamples / 2 && mtu >= HelmetAudioProtocol.MINIMUM_DYNAMIC_AUDIO_MTU

/** One sender owns OPEN through COMPLETED. Only progress resets the status-query clock. */
internal suspend fun streamAudio(
    transport: AudioTransport, sessionId: Long, audioId: Long, totalSamples: Int, blocks: List<ByteArray>,
    volume: Int, expiresAt: Long, nowMs: () -> Long, permitted: () -> Boolean,
    onStatus: (AudioStatus) -> Unit = {}
): StreamOutcome = coroutineScope {
    val cursor = ReliableAudioSendCursor(blocks.size, nowMs = nowMs)
    val statuses = Channel<AudioStatus>(Channel.CONFLATED)
    var opened = false
    var completed = false
    var queued = false
    fun unconfirmed() = if (queued) StreamOutcome.QUEUED_RESULT_UNKNOWN else StreamOutcome.NOT_SENT
    val listener = launch(start = CoroutineStart.UNDISPATCHED) {
        var terminal = false
        transport.audioStatuses.collect { status ->
            if (!terminal && status.sessionId == sessionId) {
                terminal = status.code in terminalCodes
                statuses.trySend(status)
            }
        }
    }
    try {
        currentCoroutineContext().ensureActive()
        if (!permitted() || nowMs() >= expiresAt) return@coroutineScope StreamOutcome.NOT_SENT
        opened = transport.openAudioSession(sessionId)
        if (!opened) return@coroutineScope StreamOutcome.NOT_SENT
        val ready = withTimeoutOrNull(2_500) { statuses.receive() }
        if (ready == null || !ready.outputReady || ready.code != HelmetAudioProtocol.STATUS_OPEN ||
            ready.expectedSequence != 0 || nowMs() >= expiresAt || !permitted()) return@coroutineScope StreamOutcome.NOT_SENT

        val duration = totalSamples * 1000L / HelmetAudioProtocol.SAMPLE_RATE_HZ
        val payload = HelmetAudioProtocol.startPayload(
            totalSamples.toLong(), blocks.size, blocks.sumOf { it.size.toLong() },
            HelmetAudioProtocol.wholeAudioCrc32(blocks), volume = volume,
            expiryAfterAcceptMs = (duration + 10_000).coerceIn(15_000, 60_000).toInt()
        )
        currentCoroutineContext().ensureActive()
        if (!transport.startAudio(sessionId, audioId, payload)) return@coroutineScope StreamOutcome.NOT_SENT
        val deadline = nowMs() + duration.coerceAtLeast(1_000) + 10_000
        var queryAt = nowMs() + 750
        var lastExpected = 0
        var probed = false
        while (nowMs() < deadline) {
            currentCoroutineContext().ensureActive()
            if (!permitted()) throw CancellationException("Playback revoked")
            if (!queued && nowMs() >= expiresAt) return@coroutineScope StreamOutcome.NOT_SENT
            if (nowMs() >= queryAt) {
                if (!transport.queryAudioStatus(sessionId, audioId)) return@coroutineScope unconfirmed()
                queryAt = nowMs() + 750
                probed = true
            }
            val wait = minOf(queryAt, deadline) - nowMs()
            val status = withTimeoutOrNull(wait) { statuses.receive() } ?: continue
            onStatus(status)
            if (status.code in terminalCodes) {
                completed = cursor.allFreshBlocksSent() && status.confirmsCompletion(blocks.size)
                return@coroutineScope if (completed) StreamOutcome.PLAYED_CONFIRMED else unconfirmed()
            }
            if (!status.outputReady) return@coroutineScope unconfirmed()
            // OPEN alone does not authorize sending before START has been accepted.
            when (status.code) {
                HelmetAudioProtocol.STATUS_BUFFERING, HelmetAudioProtocol.STATUS_PLAYING,
                HelmetAudioProtocol.STATUS_SEQUENCE_GAP, HelmetAudioProtocol.STATUS_UNDERRUN -> Unit
                else -> continue
            }
            val expected = status.expectedSequence
            if (expected !in lastExpected..cursor.sentCount) continue
            if (status.receivedBlocks != null && status.receivedBlocks != expected) continue
            if (status.submittedBlocks != null && status.submittedBlocks > expected) continue
            if (expected > lastExpected) {
                queryAt = nowMs() + 750
                lastExpected = expected
                probed = false
            }
            // A lost tail packet has no successor to elicit a NACK. A stalled status probe
            // can request only previously sent blocks, never new speculative credit.
            val code = if (probed && expected < cursor.sentCount) HelmetAudioProtocol.STATUS_SEQUENCE_GAP else status.code
            probed = false
            if (!cursor.onStatus(code, expected)) return@coroutineScope unconfirmed()
            cursor.updateAuthorization(status.authorizedThrough)
            while (true) {
                val claim = cursor.nextClaim() ?: break
                currentCoroutineContext().ensureActive()
                if (!permitted()) throw CancellationException("Playback revoked")
                if (!queued && nowMs() >= expiresAt) return@coroutineScope StreamOutcome.NOT_SENT
                val flags = if (claim.blockIndex == blocks.lastIndex) 1 else 0
                val packet = HelmetAudioProtocol.encodeDataPacket(sessionId, audioId, claim.sequence, flags, blocks[claim.blockIndex])
                if (!transport.writeAudioPacket(packet)) return@coroutineScope unconfirmed()
                queued = true
                queryAt = nowMs() + 750
            }
            if (cursor.exhausted) return@coroutineScope unconfirmed()
        }
        unconfirmed()
    } finally {
        listener.cancel()
        statuses.close()
        if (opened && !completed) transport.abortAudio(sessionId, audioId)
    }
}
