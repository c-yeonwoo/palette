package kr.ai.palette.persistence.matchmaker

import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface NudgeJpaRepository : JpaRepository<NudgeEntity, UUID> {
    fun findByMatchmakerUserIdOrderByProposedAtDesc(matchmakerUserId: UUID): List<NudgeEntity>

    /**
     * 내가 **당사자**로 지목된 연결 제안. 제안자(주선자) 기준 조회만 있으면
     * 수신자가 제안을 볼 방법이 없어 능동 주선 경로가 끊긴다.
     */
    fun findByFromUserIdOrToUserIdOrderByProposedAtDesc(
        fromUserId: UUID,
        toUserId: UUID,
    ): List<NudgeEntity>
}
