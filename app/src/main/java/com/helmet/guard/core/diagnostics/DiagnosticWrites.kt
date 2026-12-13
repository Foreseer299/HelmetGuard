package com.helmet.guard.core.diagnostics

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Per-process counters stay available even when the log database is unavailable. */
internal class DiagnosticWrites(scope: CoroutineScope, capacity: Int = 1024) {
    private val writes = Channel<suspend () -> Unit>(capacity)
    private val rejected = AtomicLong()
    private val failed = AtomicLong()
    val rejectedCount get() = rejected.get()
    val failedCount get() = failed.get()

    private val worker = scope.launch {
        for (write in writes) {
            try {
                write()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                failed.incrementAndGet()
            }
        }
    }.also { job -> job.invokeOnCompletion { writes.close() } }

    fun enqueue(block: suspend () -> Unit) {
        if (!writes.trySend(block).isSuccess) rejected.incrementAndGet()
    }

    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        val shutdown = worker.invokeOnCompletion { done.cancel(CancellationException("Logger stopped")) }
        try {
            writes.send { done.complete(Unit) }
            done.await()
        } finally {
            shutdown.dispose()
        }
    }
}

/** Bound the input before escaping so truncation cannot split an escape sequence. */
internal fun diagnosticJsonText(value: String): String = buildString {
    value.take(800).forEach { ch ->
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            in '\u0000'..'\u001f' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> append(ch)
        }
    }
}
