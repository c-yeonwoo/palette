package kr.ai.palette.domain.matchmaker

import kr.ai.palette.domain.billing.PointPrice
import kr.ai.palette.domain.common.UserId
import java.time.Instant

data class Matchmaker(
    val id: MatchmakerId,
    val userId: UserId,
    val stats: MatchmakerStats,
    val level: MatchmakerLevel,
    val earnings: MatchmakerEarnings,
    val profilePhoto: MatchmakerPhoto?,
    val metadata: MatchmakerMetadata,
    val bio: String? = null,
    val specialties: List<String> = emptyList(),
    val isPublicProfile: Boolean = false,
    val averageRating: Double = 0.0,
    val totalReviews: Int = 0,
) {
    fun recordMatchRequest(): Matchmaker {
        return copy(
            stats = stats.incrementTotal(),
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    fun recordMatchApproval(): Matchmaker {
        return copy(
            stats = stats.incrementApproved(),
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    fun recordMatchRejection(): Matchmaker {
        return copy(
            stats = stats.incrementRejected(),
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    /**
     * 매칭 성사 처리 — 등급·통계만 갱신.
     *
     * 물감 보상은 이 메서드가 아니라 application 레이어가 성사 시
     * **고정 30 물감** 보너스로 지급한다 (`MatchmakingService.MATCH_SUCCESS_CREDIT_POINTS`).
     * [MatchmakerLevel.commissionRate] 는 등급 메타(표시·향후 분배 모델)이며
     * 현재 성사 적립액에 곱하지 않는다 (ADR 0064 무현금 — earnings 휴면).
     *
     * **등급 승급 시점**: 이번 성사를 stats 에 반영한 뒤 등급을 재계산한다.
     */
    fun recordMatchSuccess(): Matchmaker {
        val newStats = stats.incrementSuccess()
        val newLevel = MatchmakerLevel.calculateLevel(newStats)
        // 무현금 모델 (ADR 0064): 금전 분배 비활성 — 등급·명예(stats/level)만 반영.
        // earnings 도메인은 휴면 보존, 적립만 중단. 폐쇄형 크레딧은 MatchmakingService 경로.
        return copy(
            stats = newStats,
            level = newLevel,
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    fun recordMatchFailure(): Matchmaker {
        return copy(
            stats = stats.incrementFailed(),
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    fun uploadPhoto(photoUrl: String, hasProfile: Boolean): Matchmaker {
        // Profile이 있으면 Profile 대표 사진 사용
        if (hasProfile) {
            return this
        }

        return copy(
            profilePhoto = MatchmakerPhoto(
                url = photoUrl,
                uploadedAt = Instant.now()
            ),
            metadata = metadata.copy(updatedAt = Instant.now())
        )
    }

    fun canEarnCommission(): Boolean {
        return level.commissionRate > 0
    }

    fun updatePublicProfile(bio: String?, specialties: List<String>, isPublicProfile: Boolean): Matchmaker {
        return copy(bio = bio, specialties = specialties, isPublicProfile = isPublicProfile)
    }

    fun addReview(rating: Int): Matchmaker {
        val newTotal = totalReviews + 1
        val newAvg = ((averageRating * totalReviews) + rating) / newTotal
        return copy(averageRating = newAvg, totalReviews = newTotal)
    }
}
