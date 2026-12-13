package com.helmet.guard.core.update

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A cancelled blocking read may still return. Only the current request can publish results. */
internal class UpdateWork {
    private var generation = 0L
    private val transfers = Mutex()

    @Synchronized fun next(): Long = ++generation

    @Synchronized fun publish(request: Long, action: () -> Unit): Boolean {
        if (request != generation) return false
        action()
        return true
    }

    suspend fun transfer(request: Long, action: suspend () -> Unit) = transfers.withLock {
        currentCoroutineContext().ensureActive()
        if (!publish(request) {}) throw CancellationException("Update superseded")
        action()
    }
}

internal suspend fun copyUpdate(
    input: InputStream, output: OutputStream, expected: Long?, progress: (Long) -> Unit
): Long {
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        currentCoroutineContext().ensureActive()
        if (n == -1) break
        check(n > 0)
        total += n
        check(expected == null || total <= expected) { "更新包长度异常" }
        output.write(buffer, 0, n)
        progress(total)
    }
    check(total > 0 && (expected == null || total == expected)) { "更新包不完整" }
    return total
}

internal suspend fun withUpdateFile(dir: File, block: suspend (File) -> Boolean) {
    val file = File.createTempFile("HelmetGuard-", ".apk", dir)
    var keep = false
    try {
        keep = block(file)
    } finally {
        if (!keep) file.delete()
    }
}
