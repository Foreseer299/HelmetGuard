package com.helmet.guard.service

import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.domain.EmergencyUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal fun EmergencyUiState.acceptsCountdownAction(requestId: Long?): Boolean =
    stage == EmergencyStage.COUNTDOWN && eventId != null && eventId > 0L && eventId == requestId

internal fun remainingCountdownMs(deadline: Long, now: Long): Long =
    if (now < 0 || deadline <= now) 0 else (deadline - now).coerceAtMost(30_000L)

internal fun countdownSecondsLeft(remaining: Long): Int =
    ((remaining.coerceIn(0L, 30_000L) + 999L) / 1000L).toInt()

/** Retry only idempotent state writes, never SMS dispatch. */
internal suspend fun persistCancellation(write: suspend () -> Unit): Boolean {
    repeat(3) { attempt ->
        try {
            write()
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (attempt < 2) delay(100L shl attempt)
        }
    }
    return false
}

internal suspend fun optionalGuardOperation(onFailure: () -> Unit, action: suspend () -> Unit) {
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        onFailure()
    }
}

internal enum class RecoveryStep { COUNTDOWN, SIMULATION, RECEIPTS, DISPATCH }

internal fun recoveryStep(stage: EmergencyStage, simulation: Boolean, hasSubmissionPlan: Boolean): RecoveryStep = when {
    stage == EmergencyStage.COUNTDOWN -> RecoveryStep.COUNTDOWN
    simulation -> RecoveryStep.SIMULATION
    stage == EmergencyStage.SENDING && hasSubmissionPlan -> RecoveryStep.RECEIPTS
    else -> RecoveryStep.DISPATCH
}

internal enum class CancellationStorage { DATABASE, PREFERENCES, UNAVAILABLE }

/** A DB lock must not turn a cancelled countdown back into a dispatch after process death. */
internal suspend fun saveCancellation(
    updateStage: suspend () -> Unit, rememberId: suspend () -> Unit
): CancellationStorage {
    if (persistCancellation(updateStage)) return CancellationStorage.DATABASE
    return try {
        rememberId()
        CancellationStorage.PREFERENCES
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        CancellationStorage.UNAVAILABLE
    }
}

internal fun cancelledBeforeRestart(eventId: Long, stage: String, cancelled: Set<String>): Boolean =
    stage == EmergencyStage.COUNTDOWN.name && eventId.toString() in cancelled
