package kr.ai.palette.domain.matchmaking

import kr.ai.palette.domain.common.UserId
import java.time.LocalDateTime
import java.util.*

data class MatchmakingRequestId(val value: UUID = UUID.randomUUID())

data class MatchmakingRequest(
    val id: MatchmakingRequestId,
    val requesterId: UserId,
    val targetUserId: UserId,
    val matchmakerId: UserId,
    val requesterMessage: String?,              // 요청자가 주선자에게 보내는 메시지
    val matchmakerDecision: MatchmakerDecision?, // 주선자의 승인/거절 결정
    val targetUserDecision: TargetUserDecision?, // 피주선자의 수락/거절 결정
    val status: MatchmakingRequestStatus,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
    /** 생성 시 실제 차감된 물감. 0이면 베타무료/트라이얼. 거절·만료 환불 기준. */
    val pointsCharged: Int = 0,
    /** 운영자 메모 — 분쟁 대응 / 강제 변경 사유 기록 (ADR 0012) */
    val adminNote: String? = null,
    val adminLastUpdatedAt: LocalDateTime? = null,
    val adminLastUpdatedBy: UserId? = null,
) {
    companion object {
        fun create(
            requesterId: UserId,
            targetUserId: UserId,
            matchmakerId: UserId,
            requesterMessage: String?,
            pointsCharged: Int = 0,
        ): MatchmakingRequest {
            require(requesterId != targetUserId) { "자기 자신에게 소개를 요청할 수 없습니다" }
            require(matchmakerId != requesterId) { "요청자가 자신을 주선자로 지정할 수 없습니다" }
            require(matchmakerId != targetUserId) { "대상자를 주선자로 지정할 수 없습니다" }
            require(pointsCharged >= 0) { "pointsCharged 는 0 이상" }
            val now = LocalDateTime.now()
            return MatchmakingRequest(
                id = MatchmakingRequestId(),
                requesterId = requesterId,
                targetUserId = targetUserId,
                matchmakerId = matchmakerId,
                requesterMessage = requesterMessage,
                matchmakerDecision = null,
                targetUserDecision = null,
                status = MatchmakingRequestStatus.PENDING,
                createdAt = now,
                updatedAt = now,
                pointsCharged = pointsCharged,
            )
        }

        /**
         * 팔레트 Pick(AI) 직접 연결 — 주선자(사람) 단계를 생략하고 바로 대상자 응답 대기 상태로 생성.
         * 시스템(AI)이 주선자 역할을 대신하므로 주선자 승인 단계가 자동 처리된다.
         * matchmakerId 는 비-null 제약 충족용으로 요청자 본인을 placeholder 로 둔다(주선자 통계 미반영).
         */
        fun createDirect(
            requesterId: UserId,
            targetUserId: UserId,
            requesterMessage: String?,
            pointsCharged: Int = 0,
        ): MatchmakingRequest {
            require(requesterId != targetUserId) { "자기 자신에게 소개를 요청할 수 없습니다" }
            require(pointsCharged >= 0) { "pointsCharged 는 0 이상" }
            val now = LocalDateTime.now()
            return MatchmakingRequest(
                id = MatchmakingRequestId(),
                requesterId = requesterId,
                targetUserId = targetUserId,
                matchmakerId = requesterId,
                requesterMessage = requesterMessage,
                matchmakerDecision = MatchmakerDecision.approve("팔리 주선"),
                targetUserDecision = null,
                status = MatchmakingRequestStatus.MATCHMAKER_APPROVED,
                createdAt = now,
                updatedAt = now,
                pointsCharged = pointsCharged,
            )
        }
    }

    /**
     * 주선자가 주선 요청을 승인합니다.
     * 승인 후 상태는 MATCHMAKER_APPROVED로 변경되며, 피주선자의 응답을 대기합니다.
     */
    fun approveByMatchmaker(message: String?): MatchmakingRequest {
        require(status == MatchmakingRequestStatus.PENDING) {
            "주선 요청은 대기 중 상태일 때만 승인할 수 있습니다"
        }
        return copy(
            matchmakerDecision = MatchmakerDecision.approve(message),
            status = MatchmakingRequestStatus.MATCHMAKER_APPROVED,
            updatedAt = LocalDateTime.now()
        )
    }

    /**
     * 주선자가 주선 요청을 거절합니다.
     * 거절 시 매칭 플로우가 종료됩니다.
     */
    fun rejectByMatchmaker(message: String?): MatchmakingRequest {
        require(status == MatchmakingRequestStatus.PENDING) {
            "주선 요청은 대기 중 상태일 때만 거절할 수 있습니다"
        }
        return copy(
            matchmakerDecision = MatchmakerDecision.reject(message),
            status = MatchmakingRequestStatus.REJECTED_BY_MATCHMAKER,
            updatedAt = LocalDateTime.now()
        )
    }

    /**
     * 피주선자(target user)가 주선을 수락합니다.
     * 수락 시 매칭이 성사되며, 연락처 교환이 이루어집니다.
     */
    fun acceptByTarget(message: String?): MatchmakingRequest {
        require(status == MatchmakingRequestStatus.MATCHMAKER_APPROVED) {
            "피주선자는 주선자가 승인한 요청만 수락할 수 있습니다"
        }
        return copy(
            targetUserDecision = TargetUserDecision.accept(message),
            status = MatchmakingRequestStatus.COMPLETED,
            updatedAt = LocalDateTime.now()
        )
    }

    /**
     * 피주선자(target user)가 주선을 거절합니다.
     * 거절 시 매칭 플로우가 종료됩니다.
     */
    fun rejectByTarget(message: String?): MatchmakingRequest {
        require(status == MatchmakingRequestStatus.MATCHMAKER_APPROVED) {
            "피주선자는 주선자가 승인한 요청만 거절할 수 있습니다"
        }
        return copy(
            targetUserDecision = TargetUserDecision.reject(message),
            status = MatchmakingRequestStatus.REJECTED_BY_TARGET,
            updatedAt = LocalDateTime.now()
        )
    }

    /**
     * 단계별 응답 기한 초과로 만료. PENDING(주선자 대기) 또는 MATCHMAKER_APPROVED(수신자 대기)만.
     */
    fun expire(): MatchmakingRequest {
        require(
            status == MatchmakingRequestStatus.PENDING ||
                status == MatchmakingRequestStatus.MATCHMAKER_APPROVED
        ) { "대기 중인 요청만 만료할 수 있습니다" }
        return copy(
            status = MatchmakingRequestStatus.EXPIRED,
            updatedAt = LocalDateTime.now(),
        )
    }

    fun isTerminal(): Boolean = status in setOf(
        MatchmakingRequestStatus.COMPLETED,
        MatchmakingRequestStatus.REJECTED_BY_MATCHMAKER,
        MatchmakingRequestStatus.REJECTED_BY_TARGET,
        MatchmakingRequestStatus.CANCELLED_BY_ADMIN,
        MatchmakingRequestStatus.EXPIRED,
    )

    /** 팔레트 Pick placeholder — matchmakerId == requesterId */
    fun isDirectPick(): Boolean = matchmakerId == requesterId

    /**
     * 운영자가 매칭 요청을 강제 변경 — 분쟁 대응 / 정책 위반 시 사용.
     * note 는 필수 (audit 단서).
     * ADR: docs/DECISIONS/0012-admin-matching-pool.md
     */
    fun adminOverride(
        newStatus: MatchmakingRequestStatus,
        note: String,
        operatorId: UserId,
    ): MatchmakingRequest {
        require(note.isNotBlank()) { "운영자 변경 사유(note)는 필수입니다" }
        val now = LocalDateTime.now()
        return copy(
            status = newStatus,
            updatedAt = now,
            adminNote = note.take(1000),
            adminLastUpdatedAt = now,
            adminLastUpdatedBy = operatorId,
        )
    }

    /** 운영자 메모만 갱신 (status 변경 없음) */
    fun adminAttachNote(note: String, operatorId: UserId): MatchmakingRequest {
        require(note.isNotBlank()) { "메모는 비워둘 수 없습니다" }
        val now = LocalDateTime.now()
        return copy(
            adminNote = note.take(1000),
            adminLastUpdatedAt = now,
            adminLastUpdatedBy = operatorId,
            updatedAt = now,
        )
    }
}

enum class MatchmakingRequestStatus {
    PENDING,                    // 주선자 승인 대기
    MATCHMAKER_APPROVED,        // 주선자 승인 완료, 피주선자 응답 대기
    REJECTED_BY_MATCHMAKER,     // 주선자 거절 (종료)
    COMPLETED,                  // 매칭 성사 (피주선자 수락)
    REJECTED_BY_TARGET,         // 피주선자 거절 (종료)
    CANCELLED_BY_ADMIN,         // 운영자 강제 취소 (분쟁/정책 위반 — ADR 0012)
    EXPIRED,                    // 단계별 TTL 초과 자동 만료 (환불 대상)
}

/** 주선 요청 만료·리마인더 정책값 */
object MatchmakingPolicy {
    /** 각 단계(주선자 대기 / 수신자 대기) 응답 기한 */
    const val STAGE_TTL_DAYS: Long = 7

    /** 단계 진입 후 리마인더를 보내는 경과일 (정확일 매칭) */
    const val REMINDER_AFTER_DAYS: Long = 2
}
