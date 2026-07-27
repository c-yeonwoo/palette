package kr.ai.palette.application.matchmaking

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 주선 요청 단계별 만료·미응답 리마인더.
 *
 * - 매일 11:00 — [MatchmakingPolicy.STAGE_TTL_DAYS]일 초과 PENDING / MATCHMAKER_APPROVED → EXPIRED (+환불)
 * - 같은 시각 — 단계 진입 D+[MatchmakingPolicy.REMINDER_AFTER_DAYS] 리마인더 이벤트
 *
 * 성사 후 retention nudge 는 [kr.ai.palette.application.notification.MatchFollowUpScheduler] (10:00).
 */
@Component
class MatchmakingExpiryScheduler(
    private val matchmakingService: MatchmakingService,
) {
    private val log = LoggerFactory.getLogger(MatchmakingExpiryScheduler::class.java)

    @Scheduled(cron = "0 0 11 * * *")
    fun expireAndRemind() {
        val expired = matchmakingService.expireStaleRequests()
        val reminded = matchmakingService.remindPendingResponses()
        log.info("[MatchExpiryScheduler] expired={} reminded={}", expired, reminded)
    }
}
