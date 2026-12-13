package com.helmet.guard.core.ble

import com.helmet.guard.domain.ConnectionPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The ownership check and timeout must be serialized with GATT replacement. */
internal fun <T : Any> CoroutineScope.watchConnection(
    owner: T,
    lock: Any,
    current: () -> T?,
    phase: () -> ConnectionPhase,
    autoAttached: Boolean = false,
    onTimeout: () -> Unit
) = launch {
    delay(if (autoAttached) 8_000L else 20_000L)
    synchronized(lock) {
        if (current() !== owner) return@synchronized
        when (phase()) {
            ConnectionPhase.CONNECTING, ConnectionPhase.NEGOTIATING,
            ConnectionPhase.DISCOVERING, ConnectionPhase.SUBSCRIBING -> onTimeout()
            else -> Unit
        }
    }
}

/** The caller installs the job in its queue before starting it. */
internal fun CoroutineScope.operationTimeout(
    lock: Any,
    operations: OperationGeneration,
    token: Long,
    onTimeout: () -> Unit
) = launch(start = CoroutineStart.LAZY) {
    delay(5_000)
    synchronized(lock) {
        if (operations.finish(token)) onTimeout()
    }
}
