package kr.ai.palette.application.admin

import java.time.Instant
import java.util.UUID

/**
 * 주선자 측 퍼널·KPI — admin metrics 용 순수 집계.
 *
 * 요청자 퍼널(`activationFunnel`)과 축이 다르다:
 *  · 요청자: 유니크 유저 누적 (가입→…→성사)
 *  · 주선자: **요청 건수** + 활동 주선자 수 (공급 병목 관측)
 *
 * Palette Pick direct(`matchmakerId == requesterId`)는 실제 주선자가 없으므로 제외.
 * "열람(opened)"은 이벤트가 없어 추적 불가 — [MatchmakerFunnelResult.viewTracked] = false.
 */
object MatchmakerFunnelMetrics {

    data class RequestRow(
        val requesterId: UUID,
        val matchmakerId: UUID,
        val status: String,
        val matchmakerApproved: Boolean?,
        val targetAccepted: Boolean?,
        val createdAt: Instant?,
        val updatedAt: Instant?,
    )

    data class FunnelStage(
        val stage: String,
        val label: String,
        val count: Int,
        val convFromPrev: Double,
    )

    data class MatchmakerFunnelResult(
        val funnel: List<FunnelStage>,
        val queue: Map<String, Int>,
        val kpis: Map<String, Any?>,
        /** 주선자가 요청을 열어봤는지 — 현재 이벤트 없어 항상 false */
        val viewTracked: Boolean = false,
    )

    fun compute(rows: List<RequestRow>, weekStart: Instant): MatchmakerFunnelResult {
        val human = rows.filter { it.matchmakerId != it.requesterId }

        val reached = human.size
        val pendingMatchmaker = human.count { it.status == "PENDING" }
        val rejectedByMatchmaker = human.count {
            it.status == "REJECTED_BY_MATCHMAKER" || it.matchmakerApproved == false
        }
        val approvedByMatchmaker = human.count {
            it.matchmakerApproved == true ||
                it.status in APPROVED_OR_LATER
        }
        // decided = 주선자가 응답한 건 (승인·거절). PENDING 제외.
        val decided = approvedByMatchmaker + rejectedByMatchmaker
        val pendingTarget = human.count {
            it.matchmakerApproved == true && it.targetAccepted == null &&
                it.status == "MATCHMAKER_APPROVED"
        }
        val rejectedByTarget = human.count {
            it.status == "REJECTED_BY_TARGET" || it.targetAccepted == false
        }
        val completed = human.count { it.status == "COMPLETED" }

        fun conv(n: Int, base: Int): Double =
            if (base == 0) 0.0 else (n.toDouble() / base * 1000).toInt() / 1000.0

        // 해피패스 퍼널 (건수): 도달 → 주선자 응답 → 승인 → 성사
        val funnel = listOf(
            FunnelStage("reached", "주선자 도달", reached, 1.0),
            FunnelStage("decided", "주선자 응답", decided, conv(decided, reached)),
            FunnelStage("approved", "주선자 승인", approvedByMatchmaker, conv(approvedByMatchmaker, decided)),
            FunnelStage("completed", "성사", completed, conv(completed, approvedByMatchmaker)),
        )

        val queue = mapOf(
            "pendingMatchmaker" to pendingMatchmaker,
            "rejectedByMatchmaker" to rejectedByMatchmaker,
            "pendingTarget" to pendingTarget,
            "rejectedByTarget" to rejectedByTarget,
        )

        val activeTotal = human.map { it.matchmakerId }.distinct().size
        val activeLast7d = human
            .filter { row ->
                listOfNotNull(row.createdAt, row.updatedAt).any { it.isAfter(weekStart) }
            }
            .map { it.matchmakerId }
            .distinct()
            .size

        val approvalRate = if (decided == 0) null else conv(approvedByMatchmaker, decided)
        val successRateOfReached = if (reached == 0) null else conv(completed, reached)
        val responseRate = if (reached == 0) null else conv(decided, reached)

        val kpis = mapOf(
            "activeMatchmakersTotal" to activeTotal,
            "activeMatchmakersLast7d" to activeLast7d,
            "responseRate" to responseRate,
            "approvalRate" to approvalRate,
            "successRateOfReached" to successRateOfReached,
            "humanRequestsTotal" to reached,
            "directPickExcluded" to (rows.size - reached),
        )

        return MatchmakerFunnelResult(
            funnel = funnel,
            queue = queue,
            kpis = kpis,
            viewTracked = false,
        )
    }

    private val APPROVED_OR_LATER = setOf(
        "MATCHMAKER_APPROVED",
        "COMPLETED",
        "REJECTED_BY_TARGET",
    )
}
