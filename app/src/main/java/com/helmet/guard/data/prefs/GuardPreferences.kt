package com.helmet.guard.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import com.helmet.guard.core.detector.GuardMode
import com.helmet.guard.core.notification.AnnouncementSettingsSnapshot
import com.helmet.guard.domain.CommunicationSpeechMode
import com.helmet.guard.domain.ContentDetail
import com.helmet.guard.domain.RiderEventCategory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.guardDataStore by preferencesDataStore("guard_preferences_v2")

class GuardPreferences(private val context: Context) {
    internal object Keys {
        val autoStartOnConnect = booleanPreferencesKey("auto_start_on_connect")
        val uncommittedCancellations = stringSetPreferencesKey("uncommitted_cancellations")
        val guardRevision = longPreferencesKey("guard_revision")
        val monitoring = booleanPreferencesKey("monitoring_enabled")
        val boundAddress = stringPreferencesKey("bound_address")
        val boundName = stringPreferencesKey("bound_name")
        val countdown = intPreferencesKey("countdown_seconds")
        val simulation = booleanPreferencesKey("simulation_enabled")
        val smsSubscription = intPreferencesKey("sms_subscription_id")
        val riderName = stringPreferencesKey("rider_name")
        val riderPhone = stringPreferencesKey("rider_phone")
        val oemSetupConfirmed = booleanPreferencesKey("oem_setup_confirmed")
        val onboardingComplete = booleanPreferencesKey("onboarding_complete")
        val lastHeartbeat = longPreferencesKey("last_service_heartbeat")
        val announcementsEnabled = booleanPreferencesKey("announcements_enabled")
        val phoneTestPlayback = booleanPreferencesKey("phone_test_playback")
        val smsSpeechMode = stringPreferencesKey("sms_speech_mode")
        val callSpeechMode = stringPreferencesKey("call_speech_mode")
        val announcementMode = stringPreferencesKey("announcement_mode")
        val riderPackages = stringSetPreferencesKey("announcement_rider_packages")
        val announcementDetail = stringPreferencesKey("announcement_detail")
        val ttsVoiceName = stringPreferencesKey("tts_voice_name")
        val ttsSpeechRate = floatPreferencesKey("tts_speech_rate")
        val ttsPitch = floatPreferencesKey("tts_pitch")
        val helmetVolume = intPreferencesKey("helmet_volume")
        val announceCalls = booleanPreferencesKey("announce_calls")
        val announceSms = booleanPreferencesKey("announce_sms")
        val announceRiderApps = booleanPreferencesKey("announce_rider_apps")
        val announceRiderIncome = booleanPreferencesKey("announce_rider_income")
        val hideVerificationCodes = booleanPreferencesKey("hide_verification_codes")
        val mutedAnnouncementEvents = stringSetPreferencesKey("muted_announcement_events")
        val testModeEnabled = booleanPreferencesKey("test_collection_mode_enabled")
        val sensitivityMode = stringPreferencesKey("detector_sensitivity_mode")
        val recentFalseAlarmCount = intPreferencesKey("recent_false_alarm_count")
        val customEventTagsRaw = stringPreferencesKey("custom_road_event_tags_v1")
        val tagLookbackEnabled = booleanPreferencesKey("tag_lookback_enabled")
        val tagLookbackSeconds = intPreferencesKey("tag_lookback_seconds")
        val tagForwardSeconds = intPreferencesKey("tag_forward_seconds")
        val autoCheckUpdate = booleanPreferencesKey("auto_check_app_update")
        val customUpdateFeedUrl = stringPreferencesKey("custom_update_feed_url")
    }

    companion object {
        val DEFAULT_EVENT_TAGS = listOf("过坎", "减速带", "急刹车", "坑洼井盖", "急转弯", "摘放头盔")
    }

    private fun Preferences.mode() = GuardMode(
        this[Keys.monitoring] ?: false, this[Keys.testModeEnabled] ?: false, this[Keys.guardRevision] ?: 0L
    )
    internal val guardMode = context.guardDataStore.data.map { it.mode() }

    internal val uncommittedCancellations = context.guardDataStore.data.map { it[Keys.uncommittedCancellations].orEmpty() }

    internal suspend fun rememberCancellation(eventId: Long, pending: Boolean) {
        context.guardDataStore.edit {
            val ids = it[Keys.uncommittedCancellations].orEmpty()
            it[Keys.uncommittedCancellations] = if (pending) ids + eventId.toString() else ids - eventId.toString()
        }
    }

    internal val announcementSnapshot = context.guardDataStore.data.map(::announcementSnapshotOf)

    val autoStartOnConnect: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.autoStartOnConnect] ?: false }
    val monitoringEnabled: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.monitoring] ?: false }
    val boundAddress: Flow<String?> = context.guardDataStore.data.map { it[Keys.boundAddress] }
    val boundName: Flow<String?> = context.guardDataStore.data.map { it[Keys.boundName] }
    val countdownSeconds: Flow<Int> = context.guardDataStore.data.map { (it[Keys.countdown] ?: 15).coerceIn(5, 30) }
    val simulationEnabled: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.simulation] ?: false }
    val smsSubscriptionId: Flow<Int> = context.guardDataStore.data.map { it[Keys.smsSubscription] ?: -1 }
    val riderName: Flow<String> = context.guardDataStore.data.map { it[Keys.riderName] ?: "骑手" }
    val riderPhone: Flow<String> = context.guardDataStore.data.map { it[Keys.riderPhone] ?: "" }
    val oemSetupConfirmed: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.oemSetupConfirmed] ?: false }
    val onboardingComplete: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.onboardingComplete] ?: false }
    val lastServiceHeartbeat: Flow<Long> = context.guardDataStore.data.map { it[Keys.lastHeartbeat] ?: 0L }
    val announcementMode: Flow<String> = context.guardDataStore.data.map { it[Keys.announcementMode] ?: "PERSONAL" }
    val riderPackages: Flow<Set<String>> = context.guardDataStore.data.map { it[Keys.riderPackages] ?: emptySet() }
    val phoneTestPlayback: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.phoneTestPlayback] ?: false }
    val smsSpeechMode: Flow<String> = context.guardDataStore.data.map { it[Keys.smsSpeechMode] ?: "SOURCE" }
    val callSpeechMode: Flow<String> = context.guardDataStore.data.map { it[Keys.callSpeechMode] ?: "SOURCE" }
    val announcementsEnabled: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.announcementsEnabled] ?: false }
    val announcementDetail: Flow<String> = context.guardDataStore.data.map { it[Keys.announcementDetail] ?: "STANDARD" }
    val ttsVoiceName: Flow<String> = context.guardDataStore.data.map { it[Keys.ttsVoiceName] ?: "" }
    val ttsSpeechRate: Flow<Float> = context.guardDataStore.data.map { speechSetting(it[Keys.ttsSpeechRate]) }
    val ttsPitch: Flow<Float> = context.guardDataStore.data.map { speechSetting(it[Keys.ttsPitch]) }
    val helmetVolume: Flow<Int> = context.guardDataStore.data.map { (it[Keys.helmetVolume] ?: 60).coerceIn(0, 100) }
    val announceCalls: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.announceCalls] ?: true }
    val announceSms: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.announceSms] ?: true }
    val announceRiderApps: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.announceRiderApps] ?: true }
    val announceRiderIncome: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.announceRiderIncome] ?: true }
    val hideVerificationCodes: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.hideVerificationCodes] ?: true }
    val mutedAnnouncementEvents: Flow<Set<String>> = context.guardDataStore.data.map { it[Keys.mutedAnnouncementEvents] ?: emptySet() }
    /** Manual-only test collection mode: never auto-resets; suppresses alarms, countdowns, and SMS. */
    val testModeEnabled: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.testModeEnabled] ?: false }
    val sensitivityMode: Flow<com.helmet.guard.domain.SensitivityMode> = context.guardDataStore.data.map { prefs ->
        runCatching { com.helmet.guard.domain.SensitivityMode.valueOf(prefs[Keys.sensitivityMode].orEmpty()) }
            .getOrDefault(com.helmet.guard.domain.SensitivityMode.BALANCED)
    }
    val recentFalseAlarmCount: Flow<Int> = context.guardDataStore.data.map { it[Keys.recentFalseAlarmCount] ?: 0 }
    val eventTags: Flow<List<String>> = context.guardDataStore.data.map { prefs ->
        val raw = prefs[Keys.customEventTagsRaw]
        if (raw == null) DEFAULT_EVENT_TAGS
        else raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct().ifEmpty { DEFAULT_EVENT_TAGS }
    }
    val tagLookbackEnabled: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.tagLookbackEnabled] ?: true }
    val tagLookbackSeconds: Flow<Int> = context.guardDataStore.data.map { (it[Keys.tagLookbackSeconds] ?: 25).coerceIn(3, 45) }
    val tagForwardSeconds: Flow<Int> = context.guardDataStore.data.map { (it[Keys.tagForwardSeconds] ?: 8).coerceIn(3, 30) }
    val autoCheckUpdate: Flow<Boolean> = context.guardDataStore.data.map { it[Keys.autoCheckUpdate] ?: true }
    val customUpdateFeedUrl: Flow<String> = context.guardDataStore.data.map { it[Keys.customUpdateFeedUrl] ?: "" }

    suspend fun setAutoStartOnConnect(value: Boolean) = context.guardDataStore.edit { it[Keys.autoStartOnConnect] = value }
    suspend fun setMonitoringEnabled(value: Boolean) = context.guardDataStore.edit {
        it[Keys.guardRevision] = it.mode().changed(monitoring = value).revision
        it[Keys.monitoring] = value
    }
    suspend fun setCountdownSeconds(value: Int) = context.guardDataStore.edit { it[Keys.countdown] = value.coerceIn(5, 30) }
    suspend fun setSimulationEnabled(value: Boolean) = context.guardDataStore.edit { it[Keys.simulation] = value }
    suspend fun setSmsSubscriptionId(value: Int) = context.guardDataStore.edit { it[Keys.smsSubscription] = value }
    suspend fun setRider(name: String, phone: String) = context.guardDataStore.edit {
        it[Keys.riderName] = name.trim().ifBlank { "骑手" }
        it[Keys.riderPhone] = phone.trim()
    }
    suspend fun setOemSetupConfirmed(value: Boolean) = context.guardDataStore.edit { it[Keys.oemSetupConfirmed] = value }
    suspend fun setOnboardingComplete(value: Boolean) = context.guardDataStore.edit { it[Keys.onboardingComplete] = value }
    suspend fun setAnnouncementMode(value: String) = context.guardDataStore.edit { it[Keys.announcementMode] = if (value == "RIDER") "RIDER" else "PERSONAL" }
    suspend fun setRiderPackageEnabled(packageName: String, enabled: Boolean) = context.guardDataStore.edit { prefs ->
        val packages = (prefs[Keys.riderPackages] ?: emptySet()).toMutableSet()
        if (enabled) packages.add(packageName) else packages.remove(packageName)
        prefs[Keys.riderPackages] = packages
    }
    suspend fun setPhoneTestPlayback(value: Boolean) = context.guardDataStore.edit { it[Keys.phoneTestPlayback] = value }
    suspend fun setSmsSpeechMode(value: String) = context.guardDataStore.edit { it[Keys.smsSpeechMode] = value }
    suspend fun setCallSpeechMode(value: String) = context.guardDataStore.edit { it[Keys.callSpeechMode] = value }
    suspend fun setAnnouncementsEnabled(value: Boolean) = context.guardDataStore.edit { it[Keys.announcementsEnabled] = value }
    suspend fun setAnnouncementDetail(value: String) = context.guardDataStore.edit { it[Keys.announcementDetail] = value }
    suspend fun setTtsVoiceName(value: String) = context.guardDataStore.edit { it[Keys.ttsVoiceName] = value }
    suspend fun setTtsSpeechRate(value: Float) = context.guardDataStore.edit { it[Keys.ttsSpeechRate] = speechSetting(value) }
    suspend fun setTtsPitch(value: Float) = context.guardDataStore.edit { it[Keys.ttsPitch] = speechSetting(value) }
    suspend fun setHelmetVolume(value: Int) = context.guardDataStore.edit { it[Keys.helmetVolume] = value.coerceIn(0, 100) }
    suspend fun setAnnouncementSources(calls: Boolean, sms: Boolean, riderApps: Boolean) = context.guardDataStore.edit {
        it[Keys.announceCalls] = calls; it[Keys.announceSms] = sms; it[Keys.announceRiderApps] = riderApps
    }
    suspend fun setAnnounceRiderIncome(value: Boolean) = context.guardDataStore.edit { it[Keys.announceRiderIncome] = value }
    suspend fun setHideVerificationCodes(value: Boolean) = context.guardDataStore.edit { it[Keys.hideVerificationCodes] = value }
    suspend fun setAnnouncementEventEnabled(category: String, enabled: Boolean) = context.guardDataStore.edit { prefs ->
        val muted = (prefs[Keys.mutedAnnouncementEvents] ?: emptySet()).toMutableSet()
        if (enabled) muted.remove(category) else muted.add(category)
        prefs[Keys.mutedAnnouncementEvents] = muted
    }
    suspend fun heartbeat(now: Long = System.currentTimeMillis()) = context.guardDataStore.edit { it[Keys.lastHeartbeat] = now }

    suspend fun bindDevice(address: String, name: String) = context.guardDataStore.edit {
        it[Keys.boundAddress] = address
        it[Keys.boundName] = name
    }

    suspend fun clearDevice() = context.guardDataStore.edit {
        it.remove(Keys.boundAddress)
        it.remove(Keys.boundName)
    }

    suspend fun setTestModeEnabled(value: Boolean) = context.guardDataStore.edit {
        it[Keys.guardRevision] = it.mode().changed(testing = value).revision
        it[Keys.testModeEnabled] = value
    }

    suspend fun setSensitivityMode(mode: com.helmet.guard.domain.SensitivityMode) = context.guardDataStore.edit {
        it[Keys.sensitivityMode] = mode.name
        it[Keys.recentFalseAlarmCount] = 0
    }

    suspend fun incrementFalseAlarmCount(): Int {
        var updated = 0
        context.guardDataStore.edit {
            updated = (it[Keys.recentFalseAlarmCount] ?: 0) + 1
            it[Keys.recentFalseAlarmCount] = updated
        }
        return updated
    }

    suspend fun resetFalseAlarmCount() = context.guardDataStore.edit { it[Keys.recentFalseAlarmCount] = 0 }

    suspend fun saveEventTags(tags: List<String>) = context.guardDataStore.edit {
        val cleaned = tags.map { t -> t.trim().take(12) }.filter { t -> t.isNotEmpty() }.distinct()
        it[Keys.customEventTagsRaw] = cleaned.ifEmpty { DEFAULT_EVENT_TAGS }.joinToString("\n")
    }

    suspend fun setTagLookbackEnabled(enabled: Boolean) = context.guardDataStore.edit { it[Keys.tagLookbackEnabled] = enabled }
    suspend fun setTagLookbackSeconds(seconds: Int) = context.guardDataStore.edit { it[Keys.tagLookbackSeconds] = seconds.coerceIn(3, 45) }
    suspend fun setTagForwardSeconds(seconds: Int) = context.guardDataStore.edit { it[Keys.tagForwardSeconds] = seconds.coerceIn(3, 30) }
    suspend fun setAutoCheckUpdate(enabled: Boolean) = context.guardDataStore.edit { it[Keys.autoCheckUpdate] = enabled }
    suspend fun setCustomUpdateFeedUrl(url: String) = context.guardDataStore.edit { it[Keys.customUpdateFeedUrl] = url.trim() }
}

internal fun speechSetting(value: Float?): Float = value?.takeIf { it.isFinite() }?.coerceIn(.6f, 1.5f) ?: 1f

/** Project all privacy and routing fields from the same committed DataStore revision. */
internal fun announcementSnapshotOf(prefs: Preferences) = with(GuardPreferences.Keys) {
    AnnouncementSettingsSnapshot(
        enabled = prefs[announcementsEnabled] ?: false,
        phoneTestPlayback = prefs[phoneTestPlayback] ?: false,
        smsSpeechMode = CommunicationSpeechMode.entries.find { it.name == prefs[smsSpeechMode] } ?: CommunicationSpeechMode.SOURCE,
        callSpeechMode = CommunicationSpeechMode.entries.find { it.name == prefs[callSpeechMode] } ?: CommunicationSpeechMode.SOURCE,
        mode = prefs[announcementMode] ?: "PERSONAL",
        riderPackages = prefs[riderPackages]?.toSet().orEmpty(),
        detail = ContentDetail.entries.find { it.name == prefs[announcementDetail] } ?: ContentDetail.STANDARD,
        voiceName = prefs[ttsVoiceName].orEmpty(),
        speechRate = speechSetting(prefs[ttsSpeechRate]),
        pitch = speechSetting(prefs[ttsPitch]),
        volume = (prefs[helmetVolume] ?: 60).coerceIn(0, 100),
        calls = prefs[announceCalls] ?: true,
        sms = prefs[announceSms] ?: true,
        riderApps = prefs[announceRiderApps] ?: true,
        riderIncome = prefs[announceRiderIncome] ?: true,
        hideVerificationCodes = prefs[hideVerificationCodes] ?: true,
        mutedCategories = RiderEventCategory.entries.filter { it.name in prefs[mutedAnnouncementEvents].orEmpty() }.toSet()
    )
}
