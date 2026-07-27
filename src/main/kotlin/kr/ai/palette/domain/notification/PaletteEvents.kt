package kr.ai.palette.domain.notification

/**
 * 서비스 내 도메인 이벤트 정의.
 * Spring ApplicationEventPublisher로 발행하며
 * NotificationEventListener가 처리해 Notification을 생성한다.
 */
sealed class PaletteEvent {

    // ── 주선 요청 이벤트 ──────────────────────────────────────────────

    /** 요청자 → 주선자에게 새 주선 요청 */
    data class MatchmakingRequested(
        val requestId: String,
        val matchmakerId: String,
        val requesterName: String,
        val targetName: String
    ) : PaletteEvent()

    /** 주선자 승인: 요청자에게 승인 알림 + 피주선자에게 소개 도착 알림 */
    data class MatchmakingApproved(
        val requestId: String,
        val requesterId: String,
        val targetUserId: String,
        val matchmakerName: String,
        val matchmakerMessage: String?,
        /** 수신 알림 카피용 (팔리 주선: "팔리가 ○○님을 소개…") */
        val requesterName: String? = null,
    ) : PaletteEvent()

    /** 주선자 거절: 요청자에게 거절 알림 */
    data class MatchmakingRejectedByMatchmaker(
        val requestId: String,
        val requesterId: String,
        val matchmakerName: String
    ) : PaletteEvent()

    /** 피주선자 수락(매칭 성사): 요청자 + 주선자에게 알림 */
    data class MatchmakingCompleted(
        val requestId: String,
        val requesterId: String,
        val matchmakerId: String,
        val partnerName: String
    ) : PaletteEvent()

    /** 피주선자 거절: 요청자에게 알림 */
    data class MatchmakingRejectedByTarget(
        val requestId: String,
        val requesterId: String
    ) : PaletteEvent()

    /** 단계 TTL 초과 만료: 요청자에게 알림 (+ 환불은 서비스에서 선처리) */
    data class MatchmakingExpired(
        val requestId: String,
        val requesterId: String,
        val stage: String, // PENDING | MATCHMAKER_APPROVED
        val refundedPoints: Int,
    ) : PaletteEvent()

    /**
     * 미응답 리마인더.
     * @param recipientId 알림 수신자 (주선자 또는 대상)
     * @param role MATCHMAKER | TARGET
     */
    data class MatchmakingReminder(
        val requestId: String,
        val recipientId: String,
        val role: String,
        val counterpartName: String,
    ) : PaletteEvent()

    // ── 연결 제안(Nudge) 이벤트 ────────────────────────────────────────

    /**
     * 주선자가 자신의 두 지인을 연결하자고 제안 — **양 당사자**에게 알림.
     *
     * 이 이벤트가 없으면 제안이 저장만 되고 아무에게도 도달하지 않는다 (능동 주선 경로 단절).
     */
    data class NudgeProposed(
        val nudgeId: String,
        val matchmakerName: String,
        val fromUserId: String,
        val toUserId: String,
        val fromName: String,
        val toName: String,
        val message: String?,
    ) : PaletteEvent()

    /** 연결 제안 양쪽 수락 — 주선자와 두 당사자에게 알림 */
    data class NudgeAccepted(
        val nudgeId: String,
        val matchmakerUserId: String,
        val fromUserId: String,
        val toUserId: String,
    ) : PaletteEvent()

    /** 연결 제안 불성립 — 주선자에게만 알림. 누가 거절했는지는 알리지 않는다. */
    data class NudgeDeclined(
        val nudgeId: String,
        val matchmakerUserId: String,
    ) : PaletteEvent()

    // ── 친구 요청 이벤트 ──────────────────────────────────────────────

    /** 친구 요청 도착: 피요청자에게 알림 */
    data class FriendRequested(
        val friendshipId: String,
        val targetUserId: String,
        val requesterName: String
    ) : PaletteEvent()

    /** 친구 요청 수락: 원래 요청자에게 알림 */
    data class FriendAccepted(
        val friendshipId: String,
        val requesterId: String,
        val accepterName: String
    ) : PaletteEvent()
}
