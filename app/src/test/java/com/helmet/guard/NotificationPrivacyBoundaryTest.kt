package com.helmet.guard

import com.helmet.guard.core.notification.*
import com.helmet.guard.domain.*
import org.junit.Assert.*
import org.junit.Test

class NotificationPrivacyBoundaryTest {
    private val sources = NotificationSourceConfig(smsPackages = setOf("sms"), callPackages = setOf("dialer"))
    private val detailed = AnnouncementProfile(smsSpeechMode = CommunicationSpeechMode.CONTACT_BODY)
    private val summary = RawNotificationInput(
        "sms", "chat", null, "以前的联系人", "以前的正文", "更长的历史消息，绝不能读出",
        listOf("第一条消息", "第二条消息"), "msg", 3, 1, 2, false, false
    )

    private fun matched(raw: RawNotificationInput) = NotificationNormalizer.normalize(raw, sources)!!
        .copy(senderLabel = "小明", senderContactMatched = true)
    private fun speech(event: NotificationEvent) = AnnouncementPolicy.evaluate(event, detailed).announcement!!.speechText

    @Test fun latestMessageWinsOverEveryLongerSummaryField() {
        val latest = summary.latestOnly("小明", "已到")
        val event = matched(latest)
        assertEquals("小明", event.title)
        assertEquals("已到", event.text)
        assertEquals("小明发来短信：已到", speech(event))
    }

    @Test fun missingSenderOrEmptyLatestBodyDoesNotInheritConversationIdentityOrHistory() {
        val unknown = NotificationNormalizer.normalize(summary.latestOnly(null, "私密内容"), sources)!!
        assertTrue(unknown.title.isEmpty())
        assertEquals("未知来源短信", speech(unknown))
        assertEquals("小明发来短信", speech(matched(summary.latestOnly("小明", null))))
        assertEquals("未知来源短信", speech(NotificationNormalizer.normalize(summary.latestOnly(null, null), sources)!!))
    }

    @Test fun verificationMarkersAndMutedModeProtectEvenShortCodesForContacts() {
        for (body in listOf("one-time password 1234", "Your security code is 1234", "一次性密码 1234",
            "OTP: 12 34", "动态密码为1234", "1234 是你的验证码")) {
            val event = matched(summary.latestOnly("小明", body))
            assertEquals(body, "小明发来短信", speech(event))
            val muted = AnnouncementPolicy.evaluate(event, detailed.copy(announceVerificationCodePresence = false))
            assertNull(body, muted.announcement)
            assertEquals("VERIFICATION_CODE_MUTED", muted.reasonCode)
        }
    }

    @Test fun aShortHiddenMarkerOverridesLongerBodyAndMissingContactDisablesBody() {
        for (marker in listOf("内容已隐藏", "Content HIDDEN", "敏感通知")) {
            val event = matched(summary.copy(text = marker))
            assertFalse(event.bodyReadable)
            assertEquals("小明发来短信", speech(event))
        }
        val unknown = matched(summary.latestOnly("小明", "不可播报")).copy(senderContactMatched = false)
        assertEquals("小明发来短信", speech(unknown))
    }

    @Test fun conversationPrivacySignalsSurviveSenderReplacement() {
        val hidden = summary.copy(title = "内容已隐藏").latestOnly("小明", "私密正文")
        assertEquals("小明发来短信", speech(matched(hidden)))
        val code = summary.copy(title = "验证码").latestOnly("小明", "1234")
        assertEquals("小明发来短信", speech(matched(code)))
        assertNull(AnnouncementPolicy.evaluate(matched(code), detailed.copy(announceVerificationCodePresence = false)).announcement)
        assertEquals("未知来源短信", speech(matched(code).copy(senderLabel = "OTP 12 34")))
    }

    @Test fun formattedCallerNumberDoesNotBecomeAnIdentity() {
        val caller = summary.latestOnly("138 0013 8000", "来电").copy(packageName = "dialer", category = "call")
        assertEquals("有来电", speech(NotificationNormalizer.normalize(caller, sources)!!))
    }

    @Test fun clearingPrivacySettingsInvalidatesActiveAndQueuedBodiesButAllowsFreshNotice() {
        val repo = AnnouncementRepository()
        val first = matched(summary.latestOnly("小明", "第一条"))
        repo.submit(first, detailed)
        val active = repo.poll(3)!!
        val epoch = repo.epoch
        repo.submit(matched(summary.latestOnly("小明", "第二条")), detailed)
        repo.clear()
        assertNull(repo.poll(4))
        assertFalse(repo.permits(active.traceId, epoch))
        repo.submit(first.copy(traceId = "fresh"), detailed.copy(smsSpeechMode = CommunicationSpeechMode.NOTICE))
        assertEquals("收到短信", repo.poll(5)!!.speechText)
    }
}
