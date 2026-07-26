package kr.ai.palette.application.admin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class MatchmakerFunnelMetricsTest {

    private val weekStart = Instant.parse("2026-07-20T00:00:00Z")
    private val recent = Instant.parse("2026-07-25T00:00:00Z")
    private val old = Instant.parse("2026-07-01T00:00:00Z")

    private fun row(
        status: String,
        matchmakerApproved: Boolean? = null,
        targetAccepted: Boolean? = null,
        sameAsRequester: Boolean = false,
        createdAt: Instant? = recent,
        updatedAt: Instant? = recent,
        matchmakerId: UUID = UUID.randomUUID(),
        requesterId: UUID = UUID.randomUUID(),
    ) = MatchmakerFunnelMetrics.RequestRow(
        requesterId = requesterId,
        matchmakerId = if (sameAsRequester) requesterId else matchmakerId,
        status = status,
        matchmakerApproved = matchmakerApproved,
        targetAccepted = targetAccepted,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    @Test
    fun `Palette Pick direct는 주선자 퍼널에서 제외한다`() {
        val result = MatchmakerFunnelMetrics.compute(
            listOf(
                row(status = "MATCHMAKER_APPROVED", sameAsRequester = true, matchmakerApproved = true),
                row(status = "PENDING"),
            ),
            weekStart,
        )
        assertEquals(1, result.funnel.first { it.stage == "reached" }.count)
        assertEquals(1, result.kpis["directPickExcluded"])
        assertEquals(1, result.kpis["humanRequestsTotal"])
    }

    @Test
    fun `해피패스 퍼널과 대기 큐를 집계한다`() {
        val mm = UUID.randomUUID()
        val rows = listOf(
            row(status = "PENDING"),
            row(status = "PENDING", matchmakerId = mm),
            row(status = "REJECTED_BY_MATCHMAKER", matchmakerApproved = false, matchmakerId = mm),
            row(status = "MATCHMAKER_APPROVED", matchmakerApproved = true, matchmakerId = mm),
            row(
                status = "REJECTED_BY_TARGET",
                matchmakerApproved = true,
                targetAccepted = false,
                matchmakerId = mm,
            ),
            row(
                status = "COMPLETED",
                matchmakerApproved = true,
                targetAccepted = true,
                matchmakerId = mm,
            ),
        )
        val result = MatchmakerFunnelMetrics.compute(rows, weekStart)

        assertEquals(6, stage(result, "reached"))
        assertEquals(4, stage(result, "decided")) // reject + approve + target reject + completed
        assertEquals(3, stage(result, "approved"))
        assertEquals(1, stage(result, "completed"))

        assertEquals(2, result.queue["pendingMatchmaker"])
        assertEquals(1, result.queue["rejectedByMatchmaker"])
        assertEquals(1, result.queue["pendingTarget"])
        assertEquals(1, result.queue["rejectedByTarget"])

        assertEquals(2, result.kpis["activeMatchmakersTotal"]) // mm + 다른 PENDING 1명
        assertEquals(2, result.kpis["activeMatchmakersLast7d"])
        assertFalse(result.viewTracked)
    }

    @Test
    fun `요청이 없으면 비율 KPI 는 null 이다`() {
        val result = MatchmakerFunnelMetrics.compute(emptyList(), weekStart)
        assertEquals(0, stage(result, "reached"))
        assertNull(result.kpis["responseRate"])
        assertNull(result.kpis["approvalRate"])
        assertNull(result.kpis["successRateOfReached"])
        assertEquals(0, result.kpis["activeMatchmakersTotal"])
    }

    @Test
    fun `7일 활동 주선자는 createdAt 또는 updatedAt 기준이다`() {
        val staleMm = UUID.randomUUID()
        val activeMm = UUID.randomUUID()
        val result = MatchmakerFunnelMetrics.compute(
            listOf(
                row(status = "COMPLETED", matchmakerApproved = true, matchmakerId = staleMm, createdAt = old, updatedAt = old),
                row(status = "PENDING", matchmakerId = activeMm, createdAt = recent, updatedAt = recent),
            ),
            weekStart,
        )
        assertEquals(2, result.kpis["activeMatchmakersTotal"])
        assertEquals(1, result.kpis["activeMatchmakersLast7d"])
    }

    private fun stage(result: MatchmakerFunnelMetrics.MatchmakerFunnelResult, name: String): Int =
        result.funnel.first { it.stage == name }.count
}
