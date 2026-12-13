package com.helmet.guard.core.sms

import com.helmet.guard.data.db.SmsPartEntity
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.domain.SmsPartState

internal data class SmsReceipt(
    val eventId: Long, val contactId: Long, val partIndex: Int, val partCount: Int, val kind: String,
    val state: SmsPartState, val resultCode: Int, val detail: String
) {
    fun applyTo(plan: List<SmsPartEntity>, nowMs: Long): SmsPartEntity? {
        if (eventId <= 0 || contactId <= 0 || partIndex !in 0 until partCount) return null
        val previous = plan.singleOrNull {
            it.eventId == eventId && it.contactId == contactId && it.partIndex == partIndex &&
                it.partCount == partCount && it.kind == kind
        } ?: return null
        val allowed = when (kind) {
            "SENT" -> (previous.state == "QUEUED" || previous.state == "TIMED_OUT") &&
                (state == SmsPartState.SUBMITTED || state == SmsPartState.FAILED)
            "DELIVERED" -> previous.state == "QUEUED" &&
                (state == SmsPartState.DELIVERED || state == SmsPartState.FAILED || state == SmsPartState.QUEUED)
            else -> false
        }
        if (!allowed) return null
        return previous.copy(state = state.name, resultCode = resultCode, detail = detail, updatedAtMs = nowMs)
    }
}

internal data class SubmissionSummary(val stage: EmergencyStage, val detail: String)

internal fun submissionSummary(parts: List<SmsPartEntity>): SubmissionSummary {
    val sent = parts.filter { it.kind == "SENT" }
    val total = sent.size
    val accepted = sent.count { it.state == SmsPartState.SUBMITTED.name }
    return when {
        accepted == 0 -> SubmissionSummary(EmergencyStage.FAILED,
            "未收到短信提交成功回执。请检查系统短信确认，并立即手动拨打紧急电话。")
        total == accepted -> SubmissionSummary(EmergencyStage.SENT,
            "全部 $total 个短信分段已由运营商接受；送达状态将在历史记录中继续更新")
        else -> SubmissionSummary(EmergencyStage.PARTIAL_SUCCESS,
            "$accepted/$total 个短信分段已提交，部分提交未确认，请尝试电话求助")
    }
}

internal fun needsLateSummary(kind: String, currentStage: String): Boolean =
    kind == "SENT" && currentStage in setOf("FAILED", "PARTIAL_SUCCESS")
