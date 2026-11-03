package com.helmet.guard.core.notification

import com.helmet.guard.domain.Announcement
import com.helmet.guard.domain.AnnouncementDecision
import com.helmet.guard.domain.AnnouncementEvaluation
import com.helmet.guard.domain.AnnouncementProfile
import com.helmet.guard.domain.NotificationEvent
import java.util.PriorityQueue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-local privacy-preserving announcement bus. It never persists notification body text.
 * Queue ordering is by priority then creation time; exact duplicates are suppressed for 60 seconds.
 */
class AnnouncementRepository {
    private val _announcements = MutableSharedFlow<Announcement>(extraBufferCapacity = 32)
    val announcements: SharedFlow<Announcement> = _announcements.asSharedFlow()
    private val _lastEvaluation = MutableStateFlow<AnnouncementEvaluation?>(null)
    val lastEvaluation: StateFlow<AnnouncementEvaluation?> = _lastEvaluation.asStateFlow()
    private val scheduler = AnnouncementScheduler()

    @Synchronized
    fun submit(event: NotificationEvent, profile: AnnouncementProfile = AnnouncementProfile()): AnnouncementEvaluation {
        val evaluated = AnnouncementPolicy.evaluate(event, profile)
        val announcement = evaluated.announcement
        val result = if (announcement != null) scheduler.enqueue(announcement, event.receivedElapsedMs) else evaluated
        _lastEvaluation.value = result
        result.announcement?.let { _announcements.tryEmit(it) }
        return result
    }

    @Synchronized
    fun poll(nowElapsedMs: Long): Announcement? = scheduler.poll(nowElapsedMs)

    @Synchronized
    fun clear() = scheduler.clear()
}

class AnnouncementScheduler(
    private val duplicateWindowMs: Long = 60_000,
    private val maximumQueueSize: Int = 32
) {
    private val queue = PriorityQueue<Announcement>(
        compareByDescending<Announcement> { it.priority.rank }.thenBy { it.createdElapsedMs }
    )
    private val fingerprints = linkedMapOf<String, Long>()

    @Synchronized
    fun enqueue(item: Announcement, nowElapsedMs: Long): AnnouncementEvaluation {
        prune(nowElapsedMs)
        val previous = fingerprints[item.fingerprint]
        if (previous != null && nowElapsedMs - previous <= duplicateWindowMs) {
            return AnnouncementEvaluation(AnnouncementDecision.DUPLICATE, "EXACT_DUPLICATE")
        }
        fingerprints[item.fingerprint] = nowElapsedMs
        queue += item
        if (queue.size > maximumQueueSize) {
            val removable = queue.minWithOrNull(compareBy<Announcement> { it.priority.rank }.thenByDescending { it.createdElapsedMs })
            if (removable != null) queue.remove(removable)
        }
        return AnnouncementEvaluation(AnnouncementDecision.SPEAK, "QUEUED", item)
    }

    @Synchronized
    fun poll(nowElapsedMs: Long): Announcement? {
        prune(nowElapsedMs)
        return queue.poll()
    }

    @Synchronized
    fun clear() {
        queue.clear()
        fingerprints.clear()
    }

    private fun prune(nowElapsedMs: Long) {
        queue.removeIf { nowElapsedMs > it.expiresAtElapsedMs }
        val iterator = fingerprints.entries.iterator()
        while (iterator.hasNext()) {
            if (nowElapsedMs - iterator.next().value > duplicateWindowMs) iterator.remove()
        }
    }
}
