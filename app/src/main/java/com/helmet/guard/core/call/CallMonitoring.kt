package com.helmet.guard.core.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.helmet.guard.core.notification.AnnouncementRepository
import com.helmet.guard.domain.AnnouncementSource
import com.helmet.guard.domain.NotificationEvent
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** API 31+ multi-SIM call-state monitor. Notification content is used only as optional identity. */
class MultiSimCallMonitor(
    private val context: Context,
    private val onState: (subscriptionId: Int, state: Int, elapsedMs: Long) -> Unit
) {
    private val callbacks = mutableMapOf<Int, Pair<TelephonyManager, CallCallback>>()
    private val executor = ContextCompat.getMainExecutor(context)

    @Synchronized
    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            stop()
            return false
        }
        val subscriptionManager = context.getSystemService(SubscriptionManager::class.java) ?: return false
        val base = context.getSystemService(TelephonyManager::class.java) ?: return false
        val subscriptions = runCatching { subscriptionManager.activeSubscriptionInfoList }.getOrNull().orEmpty()
        val ids = subscriptions.map { it.subscriptionId }.ifEmpty { listOf(SubscriptionManager.DEFAULT_SUBSCRIPTION_ID) }
        val activeIds = ids.toSet()
        (callbacks.keys - activeIds).forEach { id ->
            callbacks.remove(id)?.let { (manager, callback) ->
                runCatching { manager.unregisterTelephonyCallback(callback) }
                onState(id, TelephonyManager.CALL_STATE_IDLE, SystemClock.elapsedRealtime())
            }
        }
        activeIds.filterNot { it in callbacks }.forEach { id ->
            val manager = if (id == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID) base else base.createForSubscriptionId(id)
            val callback = CallCallback(id)
            runCatching { manager.registerTelephonyCallback(executor, callback) }
                .onSuccess { callbacks[id] = manager to callback }
        }
        isMonitoring = callbacks.isNotEmpty()
        return isMonitoring
    }

    @Synchronized
    fun stop() {
        callbacks.values.forEach { (manager, callback) -> runCatching { manager.unregisterTelephonyCallback(callback) } }
        callbacks.clear()
        isMonitoring = false
    }

    companion object {
        @Volatile var isMonitoring: Boolean = false
            private set
    }

    private inner class CallCallback(private val subscriptionId: Int) : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            synchronized(this@MultiSimCallMonitor) {
                if (callbacks[subscriptionId]?.second !== this) return
                onState(subscriptionId, state, SystemClock.elapsedRealtime())
            }
        }
    }
}

/**
 * Joins Telephony lifecycle with dialer notification identity. A short delay gives the dialer
 * notification time to arrive; if it does not, the safe text is simply “有来电”.
 */
class CallSessionCoordinator(
    private val announcements: AnnouncementRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val elapsedTime: () -> Long = { SystemClock.elapsedRealtime() },
    private val profile: () -> com.helmet.guard.domain.AnnouncementProfile = { com.helmet.guard.domain.AnnouncementProfile() }) {
    private data class Identity(
        val key: String, val label: String?, val matched: Boolean, val received: Long, val epoch: Long
    )

    private data class Session(
        val subscriptionId: Int,
        val traceId: String,
        val startedElapsedMs: Long,
        val epoch: Long,
        var identity: Identity? = null,
        var emitted: Boolean = false,
        var emitJob: Job? = null
    )

    private val sessions = linkedMapOf<Int, Session>()
    private var pendingIdentity: Identity? = null
    @Volatile var identityGeneration = 0L
        private set
    @Synchronized
    fun clear() {
        identityGeneration++
        sessions.values.forEach { it.emitJob?.cancel(); announcements.revoke(it.traceId) }
        sessions.clear()
        pendingIdentity = null
    }

    @Synchronized
    fun onState(subscriptionId: Int, state: Int, elapsedMs: Long) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                val existing = sessions[subscriptionId]
                if (existing != null) return
                val epoch = announcements.captureEpoch() ?: return
                val session = Session(subscriptionId, UUID.randomUUID().toString(), elapsedMs, epoch)
                sessions[subscriptionId] = session
                if (sessions.size > 1) sessions.values.forEach { it.identity = null }
                else session.identity = pendingIdentity?.takeIf { it.epoch == epoch && elapsedMs - it.received in 0..5000 }
                pendingIdentity = null
                session.emitJob = scope.launch {
                    delay(700)
                    emitIfActive(session)
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK,
            TelephonyManager.CALL_STATE_IDLE -> {
                identityGeneration++
                pendingIdentity = null
                sessions.remove(subscriptionId)?.let { it.emitJob?.cancel(); announcements.revoke(it.traceId) }
            }
        }
    }

    @Synchronized
    fun removePendingIdentity(key: String) {
        if (pendingIdentity?.key == key) pendingIdentity = null
        sessions.values.filter { it.identity?.key == key }.forEach {
            it.identity = null
            if (it.emitted) announcements.revoke(it.traceId)
        }
    }

    @Synchronized
    fun onDialerNotification(
        event: NotificationEvent, startedEpoch: Long = announcements.epoch, generation: Long = identityGeneration
    ) {
        if (generation != identityGeneration || !announcements.permits(event.traceId, startedEpoch)) return
        if (!com.helmet.guard.core.notification.IncomingCallNotificationPolicy.canDescribeIncomingCall(event.category, event.title, event.text)) return
        val identity = Identity(event.notificationKey, extractIdentity(event), event.senderContactMatched, event.receivedElapsedMs, startedEpoch)
        if (sessions.isEmpty()) { pendingIdentity = identity; return }
        val candidates = sessions.values.filter { event.receivedElapsedMs - it.startedElapsedMs in -1_000L..5_000L }
        if (candidates.size != 1) { candidates.forEach { it.identity = null }; return }
        val session = candidates.single()
        if (session.epoch == startedEpoch) session.identity = identity
    }

    @Synchronized
    private fun emitIfActive(session: Session) {
        val subscriptionId = session.subscriptionId
        if (sessions[subscriptionId] !== session) return
        if (session.emitted) return
        session.emitted = true
        val now = elapsedTime()
        announcements.submit(
            NotificationEvent(
                traceId = session.traceId,
                packageName = "system.telephony.subscription.$subscriptionId",
                notificationKey = "call:${session.traceId}",
                channelId = null,
                title = session.identity?.label.orEmpty(),
                text = "来电",
                category = android.app.Notification.CATEGORY_CALL,
                importance = android.app.NotificationManager.IMPORTANCE_HIGH,
                postedAtMs = System.currentTimeMillis(),
                receivedElapsedMs = now,
                isGroupSummary = false,
                isOngoing = false,
                source = AnnouncementSource.CALL,
                senderLabel = session.identity?.label,
                senderContactMatched = session.identity?.matched == true
            ), profile(), session.epoch
        )
    }

    private fun extractIdentity(event: NotificationEvent): String? {
        event.senderLabel?.let { return it }
        val candidates = listOf(event.title, event.text)
        return candidates.firstOrNull { text ->
            text.isNotBlank() && text.length <= 40 && !text.contains("正在来电") && !text.equals("来电", true)
        }?.replace(Regex("(正在)?来电|电话"), "")?.trim()
            ?.takeIf { it.isNotBlank() && it.count(Char::isDigit) < 5 }
    }
}
