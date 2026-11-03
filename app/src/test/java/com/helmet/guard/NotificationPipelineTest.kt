package com.helmet.guard

import com.helmet.guard.core.notification.AnnouncementPolicy
import com.helmet.guard.core.notification.AnnouncementScheduler
import com.helmet.guard.core.notification.NotificationNormalizer
import com.helmet.guard.core.notification.NotificationSourceConfig
import com.helmet.guard.core.notification.RawNotificationInput
import com.helmet.guard.domain.AnnouncementDecision
import com.helmet.guard.domain.AnnouncementProfile
import com.helmet.guard.domain.AnnouncementSource
import com.helmet.guard.domain.ContentDetail
import com.helmet.guard.domain.RiderEventCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPipelineTest {
    private val config = NotificationSourceConfig(
        smsPackages = setOf("sms"),
        callPackages = setOf("dialer"),
        riderPackages = setOf("rider")
    )

    @Test
    fun `different reliable order ids are never merged as duplicates`() {
        val one = normalize("新订单", "订单号 A12345，请及时处理", 1_000)
        val two = normalize("新订单", "订单号 B98765，请及时处理", 1_100)
        assertEquals("A12345", one.businessKey)
        assertEquals("B98765", two.businessKey)
        val a = AnnouncementPolicy.evaluate(one).announcement!!
        val b = AnnouncementPolicy.evaluate(two).announcement!!
        assertNotEquals(a.fingerprint, b.fingerprint)
        val scheduler = AnnouncementScheduler()
        assertEquals(AnnouncementDecision.SPEAK, scheduler.enqueue(a, 1_000).decision)
        assertEquals(AnnouncementDecision.SPEAK, scheduler.enqueue(b, 1_100).decision)
    }

    @Test
    fun `notification key alone does not become business key`() {
        val event = NotificationNormalizer.normalize(raw("same-key", "新订单", "请查看订单", 2_000), config)!!
        assertNull(event.businessKey)
    }

    @Test
    fun `verification digits are never spoken`() {
        val event = NotificationNormalizer.normalize(
            raw("otp", "短信", "验证码 839204，五分钟内有效", 3_000, packageName = "sms"), config
        )!!
        val result = AnnouncementPolicy.evaluate(event)
        assertEquals(AnnouncementDecision.REDACTED_ONLY, result.decision)
        assertEquals(RiderEventCategory.SMS_MESSAGE, result.announcement!!.category)
        assertFalse(result.announcement!!.speechText.contains("839204"))
        assertTrue(result.announcement!!.speechText.contains("已隐藏"))
    }

    @Test
    fun `hidden caller identity results in safe generic incoming call`() {
        val event = NotificationNormalizer.normalize(
            raw("call", "正在来电", "来电", 4_000, packageName = "dialer"), config
        )!!
        val result = AnnouncementPolicy.evaluate(event)
        assertEquals(AnnouncementSource.CALL, event.source)
        assertEquals("有来电", result.announcement!!.speechText)
    }

    @Test
    fun `raw caller number is not spoken as identity`() {
        val event = NotificationNormalizer.normalize(
            raw("call-number", "13800138000", "正在来电", 4_100, packageName = "dialer"), config
        )!!
        assertEquals("有来电", AnnouncementPolicy.evaluate(event).announcement!!.speechText)
    }

    @Test
    fun `individual rider event can be disabled`() {
        val event = normalize("订单已取消", "订单号 A12345", 4_500)
        val profile = AnnouncementProfile(
            enabledCategories = RiderEventCategory.entries.toSet() - RiderEventCategory.CANCELLED
        )
        val result = AnnouncementPolicy.evaluate(event, profile)
        assertEquals(AnnouncementDecision.FILTERED, result.decision)
        assertEquals("EVENT_DISABLED_CANCELLED", result.reasonCode)
    }

    @Test
    fun `promotion is filtered`() {
        val event = normalize("限时优惠券", "直播间红包，立即领取", 5_000)
        assertEquals("PROMOTION", AnnouncementPolicy.evaluate(event).reasonCode)
    }

    @Test
    fun `hint profile does not invent distance or remaining time`() {
        val event = normalize("新订单", "订单号 A12345", 6_000)
        val result = AnnouncementPolicy.evaluate(
            event,
            AnnouncementProfile(detail = ContentDetail.HINT_ONLY, maxCharacters = 0)
        )
        assertEquals("有新订单", result.announcement!!.speechText)
        assertFalse(result.announcement!!.speechText.contains("分钟"))
        assertFalse(result.announcement!!.speechText.contains("公里"))
    }

    @Test
    fun `group summary and own notifications are ignored`() {
        assertNull(NotificationNormalizer.normalize(raw("g", "标题", "正文", 7_000, group = true), config))
        assertNull(NotificationNormalizer.normalize(raw("self", "标题", "正文", 7_000, packageName = "com.helmet.guard"), config))
    }

    private fun normalize(title: String, text: String, elapsed: Long) =
        NotificationNormalizer.normalize(raw("key-$elapsed", title, text, elapsed), config)!!

    private fun raw(
        key: String,
        title: String,
        text: String,
        elapsed: Long,
        packageName: String = "rider",
        group: Boolean = false
    ) = RawNotificationInput(
        packageName = packageName,
        notificationKey = key,
        channelId = "orders",
        title = title,
        text = text,
        bigText = null,
        textLines = emptyList(),
        category = null,
        importance = 3,
        postedAtMs = 100,
        receivedElapsedMs = elapsed,
        isGroupSummary = group,
        isOngoing = false
    )
}
