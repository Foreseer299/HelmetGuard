package com.helmet.guard

import android.telephony.TelephonyManager.*
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.helmet.guard.core.call.CallSessionCoordinator
import com.helmet.guard.core.notification.*
import com.helmet.guard.data.prefs.*
import com.helmet.guard.domain.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnnouncementRaceTest {
    private var granted = true
    private val bus = AnnouncementRepository { granted }
    private val profile = AnnouncementProfile(smsSpeechMode = CommunicationSpeechMode.CONTACT_BODY)
    private val sms = NotificationEvent("sms", "sender", "key", null, "联系人", "正文", "msg",
        4, 0, 0, false, false, AnnouncementSource.SMS, senderLabel = "联系人", senderContactMatched = true)
    private val call = sms.copy(traceId = "call", source = AnnouncementSource.CALL, category = "call", text = "来电")
    private fun TestScope.calls() = CallSessionCoordinator(bus, backgroundScope, { currentTime })

    @Test fun settingsClearDuringLookupRejectsOldProfileEvenAfterReenable() {
        val epoch = bus.captureEpoch()!!
        bus.clear()
        assertNull(bus.submit(sms, profile, epoch).announcement)
        assertNull(bus.poll(1))
        assertTrue(bus.submit(sms, profile).announcement!!.speechText.contains("正文"))
    }

    @Test fun briefAccidentInvalidatesLookupAndRefusesNewWorkWhileBlocked() {
        val epoch = bus.captureEpoch()!!
        bus.setSafetyBlocked(true)
        assertNull(bus.captureEpoch())
        bus.setSafetyBlocked(false)
        assertNull(bus.submit(sms, profile, epoch).announcement)
    }

    @Test fun revokedBeforeCommitCannotEnqueueContactContent() {
        val epoch = bus.captureEpoch()!!
        granted = false
        assertEquals("CONTACT_PERMISSION_REVOKED", bus.submit(sms, profile, epoch).reasonCode)
        assertNull(bus.poll(1))
    }

    @Test fun revokedAfterCommitDropsQueuedContactButKeepsGenericNotice() {
        bus.submit(sms, profile)
        bus.submit(sms.copy(traceId = "generic", notificationKey = "other", receivedElapsedMs = 1,
            senderContactMatched = false, senderLabel = null), profile)
        granted = false
        assertEquals("未知来源短信", bus.poll(2)!!.speechText)
        assertNull(bus.poll(2))
    }

    @Test fun polledDeliveryRetainsEpochAndContactRequirementThroughoutPlayback() {
        bus.submit(sms, profile)
        val delivery = bus.pollDelivery(1)!!
        assertTrue(bus.permits(delivery))
        granted = false
        assertFalse(bus.permits(delivery))
        bus.clear()
        granted = true
        assertFalse(bus.permits(delivery))
        assertNull(bus.lastEvaluation.value)
    }

    @Test fun revokedTraceCannotBeResubmittedInSameEpoch() {
        bus.revoke(sms.traceId)
        assertNull(bus.submit(sms, profile).announcement)
    }

    @Test fun lookupFinishingAfterEndCannotNameNextRing() = runTest {
        val calls = calls()
        for (end in listOf(CALL_STATE_IDLE, CALL_STATE_OFFHOOK)) {
            val generation = calls.identityGeneration
            calls.onState(1, CALL_STATE_RINGING, currentTime)
            calls.onState(1, end, currentTime)
            calls.onState(1, CALL_STATE_RINGING, currentTime)
            calls.onDialerNotification(call, bus.epoch, generation)
            advanceTimeBy(701)
            assertEquals("有来电", bus.poll(currentTime)!!.speechText)
            calls.onState(1, CALL_STATE_IDLE, currentTime)
        }
    }

    @Test fun joinedIdentityIsClearedEvenBeforeDelayCompletes() = runTest {
        val calls = calls()
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        calls.onDialerNotification(call)
        calls.removePendingIdentity(call.notificationKey)
        advanceTimeBy(701)
        assertEquals("有来电", bus.poll(currentTime)!!.speechText)
    }

    @Test fun joinedContactRetainsPermissionRequirement() = runTest {
        val calls = calls()
        calls.onDialerNotification(call)
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(701)
        val delivery = bus.pollDelivery(currentTime)!!
        assertTrue(delivery.announcement.requiresContacts)
        granted = false
        assertFalse(bus.permits(delivery))
    }

    @Test fun incidentAndUnblockBeforeJoinTimerDoNotReviveOldCall() = runTest {
        val calls = calls()
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        calls.onDialerNotification(call)
        bus.setSafetyBlocked(true)
        bus.setSafetyBlocked(false)
        advanceTimeBy(701)
        assertNull(bus.poll(currentTime))
    }

    @Test fun staleIdentityCannotCrossSettingsRevision() = runTest {
        val calls = calls()
        calls.onDialerNotification(call)
        bus.clear()
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(701)
        assertEquals("有来电", bus.poll(currentTime)!!.speechText)
    }

    @Test fun defaultSourceSwitchIsRecheckedByPackageAndCategory() {
        val config = NotificationSourceConfig(setOf("new"), setOf("phone"), setOf("courier"))
        assertFalse(config.authorizes(AnnouncementSource.SMS, "old"))
        assertFalse(config.authorizes(AnnouncementSource.CALL, "new"))
        assertTrue(config.authorizes(AnnouncementSource.SMS, "new"))
        assertTrue(config.authorizes(AnnouncementSource.RIDER_APP, "courier"))
        assertFalse(config.authorizes(AnnouncementSource.UNKNOWN, "new"))
    }

    @Test fun verificationLabelIsNeverSpokenAsCaller() {
        val unsafe = call.copy(title = "OTP 1234", senderLabel = "OTP 1234")
        assertEquals("有来电", AnnouncementPolicy.evaluate(unsafe).announcement!!.speechText)
    }

    @Test fun shortOtpSignalCannotBeLostToLongerBody() {
        val raw = RawNotificationInput("sender", "key", null, "已存", "验证码", "新的号码 1234", emptyList(),
            "msg", 4, 0, 1, false, false)
        val event = NotificationNormalizer.normalize(raw, NotificationSourceConfig(smsPackages = setOf("sender")))!!
        assertFalse(event.bodyReadable)
        assertFalse(bus.submit(event.copy(senderContactMatched = true), profile).announcement!!.speechText.contains("1234"))
    }

    @Test fun onePreferenceRevisionIncludesAllSourceAndPrivacySwitches() {
        val prefs = mutablePreferencesOf()
        assertEquals(AnnouncementSettingsSnapshot(), announcementSnapshotOf(prefs))
        with(GuardPreferences.Keys) {
            prefs[announcementsEnabled] = true
            prefs[announceSms] = false
            prefs[announceCalls] = false
            prefs[announceRiderIncome] = false
            prefs[smsSpeechMode] = "CONTACT_BODY"
            prefs[announcementDetail] = "BRIEF"
            prefs[mutedAnnouncementEvents] = setOf("CANCELLED", "bad")
            prefs[ttsSpeechRate] = Float.NaN
            prefs[ttsPitch] = Float.POSITIVE_INFINITY
        }
        val state = announcementSnapshotOf(prefs)
        assertTrue(state.enabled)
        assertFalse(state.sms || state.calls || state.riderIncome)
        assertEquals(ContentDetail.BRIEF, state.detail)
        assertEquals(CommunicationSpeechMode.CONTACT_BODY, state.smsSpeechMode)
        assertEquals(setOf(RiderEventCategory.CANCELLED), state.mutedCategories)
        assertEquals(1f, state.pitch)
        assertEquals(1f, state.speechRate)
    }
}
