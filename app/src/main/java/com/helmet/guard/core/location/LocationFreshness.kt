package com.helmet.guard.core.location

/** Prefer monotonic fix timestamps: changing the wall clock must not revive an old location. */
internal fun locationAgeMs(fixElapsedNanos: Long, nowElapsedNanos: Long, fixWallMs: Long, nowWallMs: Long): Long? {
    val age = if (fixElapsedNanos > 0) {
        if (fixElapsedNanos > nowElapsedNanos) return null
        (nowElapsedNanos - fixElapsedNanos) / 1_000_000
    } else {
        if (fixWallMs > nowWallMs) return null
        nowWallMs - fixWallMs
    }
    return age.takeIf { it >= 0 }
}

/** Serializes registration, callbacks and teardown. Callbacks queued before removal may arrive late. */
internal class LocationRegistration {
    private var finished = false

    @Synchronized fun whileOpen(action: () -> Unit) {
        if (!finished) action()
    }

    @Synchronized fun finish(remove: () -> Unit): Boolean {
        if (finished) return false
        finished = true
        remove()
        return true
    }
}
