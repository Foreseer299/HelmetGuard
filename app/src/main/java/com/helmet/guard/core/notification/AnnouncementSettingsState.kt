package com.helmet.guard.core.notification

import com.helmet.guard.data.prefs.GuardPreferences
import com.helmet.guard.domain.AnnouncementProfile
import com.helmet.guard.domain.AnnouncementSource
import com.helmet.guard.domain.ContentDetail
import com.helmet.guard.domain.CommunicationSpeechMode
import com.helmet.guard.domain.RiderEventCategory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AnnouncementSettingsSnapshot(
    val enabled: Boolean = false,
    val phoneTestPlayback: Boolean = false,
    val smsSpeechMode: CommunicationSpeechMode = CommunicationSpeechMode.SOURCE,
    val callSpeechMode: CommunicationSpeechMode = CommunicationSpeechMode.SOURCE,
    val mode: String = "PERSONAL",
    val riderPackages: Set<String> = emptySet(),
    val detail: ContentDetail = ContentDetail.STANDARD,
    val voiceName: String = "",
    val speechRate: Float = 1f,
    val pitch: Float = 1f,
    val volume: Int = 60,
    val calls: Boolean = true,
    val sms: Boolean = true,
    val riderApps: Boolean = true,
    val riderIncome: Boolean = true,
    val hideVerificationCodes: Boolean = true,
    val mutedCategories: Set<RiderEventCategory> = emptySet()
) {
    fun allows(source: AnnouncementSource): Boolean = when (source) {
        AnnouncementSource.CALL -> calls
        AnnouncementSource.SMS -> sms
        AnnouncementSource.RIDER_APP -> mode == "RIDER" && riderApps
        AnnouncementSource.UNKNOWN -> false
    }

    fun profile(): AnnouncementProfile {
        val max = when (detail) {
            ContentDetail.HINT_ONLY -> 0
            ContentDetail.BRIEF -> 24
            ContentDetail.STANDARD -> 48
            ContentDetail.DETAILED, ContentDetail.CUSTOM -> 90
        }
        return AnnouncementProfile(
            enabled = enabled,
            smsSpeechMode = smsSpeechMode,
            callSpeechMode = callSpeechMode,
            detail = detail,
            maxCharacters = max,
            announceVerificationCodePresence = hideVerificationCodes,
            announceRiderIncome = riderIncome,
            enabledCategories = RiderEventCategory.entries.toSet() - mutedCategories
        )
    }
}

class AnnouncementSettingsState(preferences: GuardPreferences, repository: AnnouncementRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(AnnouncementSettingsSnapshot())
    val state: StateFlow<AnnouncementSettingsSnapshot> = _state.asStateFlow()

    init {
        scope.launch {
            preferences.announcementSnapshot.collect { next ->
                synchronized(repository) {
                    if (_state.value != next) {
                        _state.value = next
                        repository.clear()
                    }
                }
            }
        }
    }
}
