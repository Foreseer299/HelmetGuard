package com.helmet.guard.core.diagnostics

import com.helmet.guard.data.db.SystemLogEntity
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A truncated archive must never become eligible to advance the saved cursor. */
internal suspend fun writeEventPages(
    afterId: Long,
    throughId: Long,
    count: Int,
    page: suspend (Long, Long) -> List<SystemLogEntity>,
    write: (SystemLogEntity) -> Unit
) {
    var last = afterId
    var written = 0
    while (last < throughId) {
        currentCoroutineContext().ensureActive()
        val rows = page(last, throughId)
        check(rows.isNotEmpty()) { "Incomplete diagnostic snapshot" }
        for (row in rows) {
            check(row.id > last && row.id <= throughId) { "Invalid diagnostic page" }
            write(row)
            last = row.id
            written++
        }
    }
    check(written == count) { "Diagnostic event count changed" }
}

/** Some providers report a failed write only on close. */
internal suspend fun saveDiagnosticZip(file: File, destination: OutputStream, markSaved: suspend (File) -> Unit) {
    destination.use { output ->
        currentCoroutineContext().ensureActive()
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
            }
        }
    }
    currentCoroutineContext().ensureActive()
    markSaved(file)
}

internal fun java.io.Reader.readTextLimited(limit: Int): String {
    val buffer = CharArray(limit)
    var used = 0
    while (used < limit) {
        val read = read(buffer, used, limit - used)
        if (read <= 0) break
        used += read
    }
    return String(buffer, 0, used)
}

/** A failed SharedPreferences commit can already have changed its in-memory value. */
internal class SavedDiagnosticCursor(initial: Long, private val commit: (Long) -> Boolean) {
    @Volatile var value = initial
        private set

    @Synchronized fun advance(throughId: Long) {
        if (throughId <= value) return
        if (!commit(throughId)) {
            // Restore the preference cache as well as keeping the last confirmed process cursor.
            commit(value)
            error("Cannot save export cursor")
        }
        value = throughId
    }
}

internal suspend fun buildDiagnosticFile(output: File, write: suspend () -> Unit): File {
    var complete = false
    try {
        write()
        currentCoroutineContext().ensureActive()
        complete = true
        return output
    } finally {
        if (!complete) output.delete()
    }
}
