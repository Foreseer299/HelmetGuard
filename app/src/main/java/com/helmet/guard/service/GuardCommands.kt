package com.helmet.guard.service

import com.helmet.guard.core.detector.GuardMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/** Enqueue in onStartCommand order before switching dispatchers. SOS and cancel bypass this queue. */
internal class GuardCommands(private val scope: CoroutineScope) {
    private val lock = Mutex()

    fun enqueue(action: suspend () -> Unit): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        lock.withLock {
            yield()
            action()
        }
    }
}

internal fun GuardMode.restoreConnection(): Boolean = monitoring || testing

internal suspend fun <T> Flow<T>.collectGuardEvents(onFailure: () -> Unit, consume: suspend (T) -> Unit) {
    collect { event -> optionalGuardOperation(onFailure) { consume(event) } }
}
