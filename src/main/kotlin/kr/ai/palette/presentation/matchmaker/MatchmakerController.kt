package kr.ai.palette.presentation.matchmaker

import kr.ai.palette.domain.auth.AuthUser
import kr.ai.palette.domain.common.UserId
import kr.ai.palette.domain.friendship.FriendshipRepository
import kr.ai.palette.domain.matchmaker.*
import kr.ai.palette.domain.notification.PaletteEvent
import kr.ai.palette.domain.profile.ProfileRepository
import kr.ai.palette.infrastructure.ratelimit.RateLimiter
import kr.ai.palette.infrastructure.seed.SeedUserPolicy
import kr.ai.palette.infrastructure.storage.FileStorageService
import kr.ai.palette.persistence.matchmaker.MatchmakerReviewEntity
import kr.ai.palette.persistence.matchmaker.MatchmakerReviewJpaRepository
import kr.ai.palette.persistence.matchmaker.NudgeEntity
import kr.ai.palette.persistence.matchmaker.NudgeJpaRepository
import kr.ai.palette.persistence.matchmaker.WithdrawalRequestJpaRepository
import kr.ai.palette.presentation.profile.ColorTypeDto
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.*

@RestController
@RequestMapping("/api/v1/matchmakers")
class MatchmakerController(
    private val matchmakerRepository: MatchmakerRepository,
    private val fileStorageService: FileStorageService,
    private val userRepository: kr.ai.palette.domain.user.UserRepository,
    private val matchmakerReviewJpaRepository: MatchmakerReviewJpaRepository,
    private val seedUserPolicy: SeedUserPolicy,
    private val friendshipRepository: FriendshipRepository,
    private val profileRepository: ProfileRepository,
    private val nudgeJpaRepository: NudgeJpaRepository,
    private val withdrawalRequestJpaRepository: WithdrawalRequestJpaRepository,
    // ADR 0044/0045/0046 — 1 물감 = 100원. 한도·최소 출금 모두 물감(P) 단위.
    @Value("\${app.withdrawal.holding-days:14}") private val withdrawalHoldingDays: Long,
    @Value("\${app.withdrawal.min-amount:50}") private val withdrawalMinAmount: Int,         // 50 물감 = 5,000원
    @Value("\${app.withdrawal.daily-limit:2000}") private val withdrawalDailyLimit: Int,     // 2,000 물감 = 200,000원
    @Value("\${app.withdrawal.monthly-limit:10000}") private val withdrawalMonthlyLimit: Int, // 10,000 물감 = 1,000,000원
    @Value("\${app.withdrawal.account-min-age-days:30}") private val withdrawalAccountMinAgeDays: Long, // ADR 0045 — 30일 cooling
    @Value("\${app.withdrawal.min-successful-matches:1}") private val withdrawalMinSuccessfulMatches: Int, // ADR 0046 — 매칭 1건 이상
    private val rateLimiter: RateLimiter,
    private val eventPublisher: ApplicationEventPublisher,
) {

    @GetMapping("/marketplace")
    fun getMarketplace(
        @AuthenticationPrincipal authUser: AuthUser?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ResponseEntity<List<MatchmakerPublicResponse>> {
        val matchmakers = matchmakerRepository.findPublicMatchmakers(page, size)
        // 시드 격리: 일반(non-seed) 가입자에게는 시드 주선자를 마켓플레이스에 노출 안 함
        val viewer = authUser?.let { userRepository.findById(it.userId) }
        val exposeSeed = viewer?.let { seedUserPolicy.shouldExposeSeedTo(it) } ?: false
        val filtered = if (exposeSeed) matchmakers
        else matchmakers.filter { !seedUserPolicy.isSeed(it.userId) }
        return ResponseEntity.ok(filtered.map { MatchmakerPublicResponse.from(it, fileStorageService) })
    }

    @GetMapping("/{matchmakerId}/public")
    fun getPublicMatchmaker(
        @PathVariable matchmakerId: UUID
    ): ResponseEntity<MatchmakerPublicResponse> {
        val matchmaker = matchmakerRepository.findById(MatchmakerId(matchmakerId))
            ?: return ResponseEntity.notFound().build()
        if (!matchmaker.isPublicProfile) {
            return ResponseEntity.notFound().build()
        }
        return ResponseEntity.ok(MatchmakerPublicResponse.from(matchmaker, fileStorageService))
    }

    @PutMapping("/me/public-profile")
    @Transactional
    fun updatePublicProfile(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestBody request: UpdatePublicProfileRequest
    ): ResponseEntity<MatchmakerPublicResponse> {
        val matchmaker = matchmakerRepository.findByUserId(authUser.userId)
            ?: return ResponseEntity.notFound().build()
        val updated = matchmaker.updatePublicProfile(
            bio = request.bio,
            specialties = request.specialties,
            isPublicProfile = request.isPublicProfile
        )
        val saved = matchmakerRepository.save(updated)
        return ResponseEntity.ok(MatchmakerPublicResponse.from(saved, fileStorageService))
    }

    @PostMapping("/{matchmakerId}/reviews")
    @Transactional
    fun createReview(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable matchmakerId: UUID,
        @RequestBody request: CreateReviewRequest
    ): ResponseEntity<Map<String, Any>> {
        if (request.rating < 1 || request.rating > 5) {
            return ResponseEntity.badRequest().body(mapOf("error" to "평점은 1~5 사이여야 합니다"))
        }
        val matchmaker = matchmakerRepository.findById(MatchmakerId(matchmakerId))
            ?: return ResponseEntity.notFound().build()
        val review = MatchmakerReviewEntity(
            id = UUID.randomUUID(),
            matchmakerId = matchmakerId,
            reviewerUserId = authUser.userId.value,
            rating = request.rating,
            comment = request.comment,
        )
        matchmakerReviewJpaRepository.save(review)
        val updatedMatchmaker = matchmaker.addReview(request.rating)
        matchmakerRepository.save(updatedMatchmaker)
        return ResponseEntity.ok(mapOf(
            "success" to true,
            "message" to "리뷰가 등록되었습니다",
            "newAverageRating" to updatedMatchmaker.averageRating,
            "totalReviews" to updatedMatchmaker.totalReviews
        ))
    }

    @PostMapping
    @Transactional
    fun createMatchmaker(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MatchmakerResponse> {
        // 사용자 조회
        val user = userRepository.findById(authUser.userId)
            ?: return ResponseEntity.notFound().build()

        // 핸드폰 인증 확인
        if (!user.canBeMatchmaker()) {
            return ResponseEntity.status(403).build()  // 403 Forbidden - 핸드폰 미인증
        }

        // 이미 Matchmaker가 존재하는지 확인
        if (matchmakerRepository.existsByUserId(authUser.userId)) {
            return ResponseEntity.badRequest().build()
        }

        // Matchmaker 생성
        val now = Instant.now()
        val matchmaker = Matchmaker(
            id = MatchmakerId(UUID.randomUUID()),
            userId = authUser.userId,
            stats = MatchmakerStats.initial(),
            level = MatchmakerLevel.initial(),
            earnings = MatchmakerEarnings.initial(),
            profilePhoto = null,
            metadata = MatchmakerMetadata(
                createdAt = now,
                updatedAt = now
            )
        )

        val savedMatchmaker = matchmakerRepository.save(matchmaker)

        return ResponseEntity.created(
            URI.create("/api/v1/matchmakers/${savedMatchmaker.id.value}")
        ).body(
            MatchmakerResponse(
                matchmakerId = savedMatchmaker.id.value.toString(),
                userId = savedMatchmaker.userId.value.toString(),
                level = savedMatchmaker.level.level,
                commissionRate = savedMatchmaker.level.commissionRate,
                totalPoints = savedMatchmaker.earnings.totalPoints,
                availablePoints = savedMatchmaker.earnings.getAvailablePoints(),
                withdrawnPoints = savedMatchmaker.earnings.withdrawnPoints,
                pendingPoints = savedMatchmaker.earnings.pendingPoints,
                totalMatchRequests = savedMatchmaker.stats.totalMatchRequests,
                approvedRequests = savedMatchmaker.stats.approvedRequests,
                rejectedRequests = savedMatchmaker.stats.rejectedRequests,
                successfulMatches = savedMatchmaker.stats.successfulMatches,
                failedMatches = savedMatchmaker.stats.failedMatches,
                successRate = savedMatchmaker.stats.getSuccessRate(),
                profilePhotoUrl = savedMatchmaker.profilePhoto?.url?.let { fileStorageService.getPresignedDownloadUrl(it) },
                createdAt = savedMatchmaker.metadata.createdAt
            )
        )
    }

    @GetMapping("/me")
    @Transactional
    fun getMyMatchmaker(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MatchmakerResponse> {
        val matchmaker = matchmakerRepository.findByUserId(authUser.userId)
            ?: run {
                val now = Instant.now()
                matchmakerRepository.save(
                    Matchmaker(
                        id = MatchmakerId(UUID.randomUUID()),
                        userId = authUser.userId,
                        stats = MatchmakerStats.initial(),
                        level = MatchmakerLevel.initial(),
                        earnings = MatchmakerEarnings.initial(),
                        profilePhoto = null,
                        metadata = MatchmakerMetadata(createdAt = now, updatedAt = now)
                    )
                )
            }

        return ResponseEntity.ok(
            MatchmakerResponse(
                matchmakerId = matchmaker.id.value.toString(),
                userId = matchmaker.userId.value.toString(),
                level = matchmaker.level.level,
                commissionRate = matchmaker.level.commissionRate,
                totalPoints = matchmaker.earnings.totalPoints,
                availablePoints = matchmaker.earnings.getAvailablePoints(),
                withdrawnPoints = matchmaker.earnings.withdrawnPoints,
                pendingPoints = matchmaker.earnings.pendingPoints,
                totalMatchRequests = matchmaker.stats.totalMatchRequests,
                approvedRequests = matchmaker.stats.approvedRequests,
                rejectedRequests = matchmaker.stats.rejectedRequests,
                successfulMatches = matchmaker.stats.successfulMatches,
                failedMatches = matchmaker.stats.failedMatches,
                successRate = matchmaker.stats.getSuccessRate(),
                profilePhotoUrl = matchmaker.profilePhoto?.url?.let { fileStorageService.getPresignedDownloadUrl(it) },
                createdAt = matchmaker.metadata.createdAt
            )
        )
    }

    @PostMapping("/me/withdraw")
    @Transactional
    fun requestWithdrawal(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestBody request: WithdrawRequest
    ): ResponseEntity<Map<String, Any>> {
        // 무현금 주선 모델 (ADR 0064 / CM-003): 출금 비활성.
        // WithdrawalRequest·earnings·한도 정책은 휴면 보존 — 현금 모델 복귀 시 재활성.
        return ResponseEntity.status(410).body(
            mapOf(
                "success" to false,
                "disabled" to true,
                "message" to "주선은 무현금 호의 모델로 전환되어 출금이 비활성화되었습니다. 주선 활동은 등급·명예로 반영돼요.",
            )
        )
    }

    /** 내 출금 요청 내역 (상태/지급예정일 확인). */
    @GetMapping("/me/withdrawals")
    fun getMyWithdrawals(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<List<Map<String, Any?>>> {
        val list = withdrawalRequestJpaRepository
            .findByMatchmakerUserIdOrderByRequestedAtDesc(authUser.userId.value)
            .map {
                mapOf(
                    "id" to it.id.toString(),
                    "amount" to it.amount,
                    "status" to it.status,
                    "requestedAt" to it.requestedAt.toString(),
                    "availableAt" to it.availableAt.toString(),
                    "processedAt" to it.processedAt?.toString(),
                )
            }
        return ResponseEntity.ok(list)
    }

    @PostMapping("/me/photo")
    @Transactional
    fun uploadProfilePhoto(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestParam("file") file: MultipartFile
    ): ResponseEntity<PhotoUploadResponse> {
        // 파일 유효성 검사
        if (file.isEmpty) {
            return ResponseEntity.badRequest().build()
        }

        // 이미지 파일인지 확인
        val contentType = file.contentType
        if (contentType == null || !contentType.startsWith("image/")) {
            return ResponseEntity.badRequest().build()
        }

        // 파일 크기 제한 (10MB)
        if (file.size > 10 * 1024 * 1024) {
            return ResponseEntity.badRequest().build()
        }

        val matchmaker = matchmakerRepository.findByUserId(authUser.userId)
            ?: return ResponseEntity.notFound().build()

        // 파일 저장
        val photoUrl = fileStorageService.storeFile(file)

        // 기존 사진 삭제 (있는 경우)
        matchmaker.profilePhoto?.let { oldPhoto ->
            fileStorageService.deleteFile(oldPhoto.url)
        }

        // Matchmaker 업데이트
        val updatedMatchmaker = matchmaker.uploadPhoto(photoUrl, hasProfile = false)
        matchmakerRepository.save(updatedMatchmaker)

        return ResponseEntity.ok(
            PhotoUploadResponse(
                photoUrl = photoUrl,
                uploadedAt = Instant.now()
            )
        )
    }

    /**
     * 내 지인(members) — 주선자가 연결해 줄 수 있는 1촌(승인된 친구) 목록.
     */
    @GetMapping("/me/members")
    fun getMyMembers(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MembersResponse> {
        val members = friendshipRepository.findAcceptedFriendshipsByUserId(authUser.userId)
            .mapNotNull { friendship ->
                val otherId = friendship.getOtherUserId(authUser.userId)
                toClientMember(otherId, friendship.acceptedAt)
            }
        return ResponseEntity.ok(MembersResponse(members))
    }

    /**
     * 내가 만든 연결 제안(Nudge) 목록.
     */
    @GetMapping("/me/nudges")
    fun getMyNudges(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<NudgesResponse> {
        val nudges = nudgeJpaRepository
            .findByMatchmakerUserIdOrderByProposedAtDesc(authUser.userId.value)
            .mapNotNull { nudge ->
                val from = toClientMember(UserId(nudge.fromUserId), null) ?: return@mapNotNull null
                val to = toClientMember(UserId(nudge.toUserId), null) ?: return@mapNotNull null
                NudgeProposalResponse(
                    id = nudge.id.toString(),
                    fromMember = from,
                    toMember = to,
                    message = nudge.message,
                    pointsSpent = nudge.pointsSpent,
                    status = nudge.status,
                    proposedAt = nudge.proposedAt.toString(),
                )
            }
        return ResponseEntity.ok(NudgesResponse(nudges))
    }

    /**
     * 연결 제안 생성 — 두 지인을 매칭시켜보자고 제안. 건당 50P 소모.
     */
    @PostMapping("/me/nudges")
    @Transactional
    fun createNudge(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestBody request: CreateNudgeRequest
    ): ResponseEntity<Map<String, Any?>> {
        // 어뷰징 방지: 연결 제안 rate limit (ADR 0023)
        rateLimiter.enforce("nudge:${authUser.userId.value}", 30, Duration.ofDays(1), "연결 제안이 너무 잦습니다. 잠시 후 다시 시도해주세요")

        // 주선자 자격 가드 (값은 미사용 — 연결 제안은 무료, ADR 0064)
        matchmakerRepository.findByUserId(authUser.userId)
            ?: return ResponseEntity.notFound().build()

        val fromUserId = runCatching { UUID.fromString(request.fromUserId) }.getOrNull()
            ?: return ResponseEntity.badRequest().body(mapOf("error" to "잘못된 fromUserId"))
        val toUserId = runCatching { UUID.fromString(request.toUserId) }.getOrNull()
            ?: return ResponseEntity.badRequest().body(mapOf("error" to "잘못된 toUserId"))
        if (fromUserId == toUserId) {
            return ResponseEntity.badRequest().body(mapOf("error" to "같은 사람을 연결할 수 없습니다"))
        }

        // 두 사람 모두 내 지인(1촌)인지 검증
        val myFriendIds = friendshipRepository.findFriendIdsByUserId(authUser.userId)
            .map { it.value }.toSet()
        if (fromUserId !in myFriendIds || toUserId !in myFriendIds) {
            return ResponseEntity.status(403).body(mapOf("error" to "내 지인만 연결 제안할 수 있습니다"))
        }

        // 무현금 주선 모델 (ADR 0064) — 연결 제안은 무료. 주선자에게 비용/보상 없음.
        val saved = nudgeJpaRepository.save(
            NudgeEntity(
                id = UUID.randomUUID(),
                matchmakerUserId = authUser.userId.value,
                fromUserId = fromUserId,
                toUserId = toUserId,
                message = request.message,
                pointsSpent = 0,
                status = NudgeEntity.STATUS_PENDING,
            )
        )

        // 양 당사자에게 제안 도착 알림. 이 발행이 없으면 제안이 저장만 되고 아무에게도 도달하지 않는다.
        eventPublisher.publishEvent(
            PaletteEvent.NudgeProposed(
                nudgeId = saved.id.toString(),
                matchmakerName = displayName(authUser.userId) ?: "지인",
                fromUserId = fromUserId.toString(),
                toUserId = toUserId.toString(),
                fromName = displayName(UserId(fromUserId)) ?: "상대방",
                toName = displayName(UserId(toUserId)) ?: "상대방",
                message = request.message,
            )
        )

        return ResponseEntity.ok(
            mapOf(
                "success" to true,
                "nudgeId" to saved.id.toString(),
                "pointsSpent" to 0,
            )
        )
    }

    /**
     * 내가 당사자로 지목된 연결 제안 목록 — 수신자 관점.
     */
    @GetMapping("/me/nudges/received")
    fun getReceivedNudges(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<ReceivedNudgesResponse> {
        val myId = authUser.userId.value
        val received = nudgeJpaRepository
            .findByFromUserIdOrToUserIdOrderByProposedAtDesc(myId, myId)
            .mapNotNull { nudge ->
                val iAmFrom = nudge.fromUserId == myId
                val partnerId = if (iAmFrom) nudge.toUserId else nudge.fromUserId
                val partner = toClientMember(UserId(partnerId), null) ?: return@mapNotNull null
                ReceivedNudgeResponse(
                    id = nudge.id.toString(),
                    matchmakerName = displayName(UserId(nudge.matchmakerUserId)) ?: "지인",
                    partner = partner,
                    message = nudge.message,
                    status = nudge.status,
                    myResponse = if (iAmFrom) nudge.fromAccepted else nudge.toAccepted,
                    proposedAt = nudge.proposedAt.toString(),
                )
            }
        return ResponseEntity.ok(ReceivedNudgesResponse(received))
    }

    /**
     * 연결 제안 응답 — 당사자만 호출 가능. 양쪽 수락 시 BOTH_ACCEPTED, 한쪽 거절 시 REJECTED.
     */
    @PostMapping("/me/nudges/{nudgeId}/respond")
    @Transactional  // 이벤트 발행을 tx 안에서 → AFTER_COMMIT 알림 리스너 발화
    fun respondToNudge(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable nudgeId: UUID,
        @RequestBody request: RespondNudgeRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val nudge = nudgeJpaRepository.findById(nudgeId).orElse(null)
            ?: return ResponseEntity.notFound().build()

        val myId = authUser.userId.value
        val iAmFrom = nudge.fromUserId == myId
        val iAmTo = nudge.toUserId == myId
        if (!iAmFrom && !iAmTo) {
            return ResponseEntity.status(403).body(mapOf("error" to "이 제안의 당사자가 아닙니다"))
        }
        if (nudge.status != NudgeEntity.STATUS_PENDING) {
            return ResponseEntity.status(409).body(mapOf("error" to "이미 처리된 제안입니다", "status" to nudge.status))
        }

        if (iAmFrom) nudge.fromAccepted = request.accept else nudge.toAccepted = request.accept

        if (!request.accept) {
            nudge.status = NudgeEntity.STATUS_REJECTED
        } else if (nudge.fromAccepted == true && nudge.toAccepted == true) {
            nudge.status = NudgeEntity.STATUS_BOTH_ACCEPTED
        }
        nudgeJpaRepository.save(nudge)

        when (nudge.status) {
            NudgeEntity.STATUS_REJECTED -> eventPublisher.publishEvent(
                PaletteEvent.NudgeDeclined(
                    nudgeId = nudge.id.toString(),
                    matchmakerUserId = nudge.matchmakerUserId.toString(),
                )
            )
            NudgeEntity.STATUS_BOTH_ACCEPTED -> eventPublisher.publishEvent(
                PaletteEvent.NudgeAccepted(
                    nudgeId = nudge.id.toString(),
                    matchmakerUserId = nudge.matchmakerUserId.toString(),
                    fromUserId = nudge.fromUserId.toString(),
                    toUserId = nudge.toUserId.toString(),
                )
            )
            // PENDING — 상대 응답 대기. 알림 없음(상대를 재촉하지 않는다).
            else -> Unit
        }

        return ResponseEntity.ok(
            mapOf(
                "success" to true,
                "status" to nudge.status,
            )
        )
    }

    /** 알림·목록 표기용 이름 (실명 우선, 없으면 닉네임). */
    private fun displayName(userId: UserId): String? {
        val user = userRepository.findById(userId) ?: return null
        return user.privateInfo.realName.ifBlank { user.publicInfo.nickname }.takeIf { it.isNotBlank() }
    }

    /**
     * userId → ClientMember 투영 (User + Profile). 사용자가 없으면 null.
     */
    private fun toClientMember(userId: UserId, joinedAt: Instant?): ClientMember? {
        val user = userRepository.findById(userId) ?: return null
        // 데이팅 프로필이 없는 지인(주선자 전용 등)은 지인 카드에서 제외한다.
        // 카드 탭 → ProfileDetail(데이팅 프로필) 404 dead-end 방지 (데이팅 프로필 있는 지인만 노출).
        val profile = profileRepository.findByUserId(userId) ?: return null
        val colorDto = profile.colorType?.let { ColorTypeDto.from(it) }
        val photoUrl = profile.photos.firstOrNull { it.isPrimary }?.url?.let {
            fileStorageService.getPresignedDownloadUrl(it)
        }
        return ClientMember(
            id = userId.value.toString(),
            userId = userId.value.toString(),
            name = user.privateInfo.realName.ifBlank { user.publicInfo.nickname },
            age = user.publicInfo.getAge(),
            gender = user.publicInfo.gender.name,
            region = profile.locationInfo?.sido ?: "",
            colorType = colorDto?.key,
            colorHex = colorDto?.hex,
            colorName = colorDto?.name,
            photoUrl = photoUrl,
            joinedAt = joinedAt?.toString() ?: "",
        )
    }
}

data class MatchmakerResponse(
    val matchmakerId: String,
    val userId: String,
    val level: Int,
    val commissionRate: Double,
    val totalPoints: Int,
    val availablePoints: Int,
    val withdrawnPoints: Int,
    val pendingPoints: Int,
    val totalMatchRequests: Int,
    val approvedRequests: Int,
    val rejectedRequests: Int,
    val successfulMatches: Int,
    val failedMatches: Int,
    val successRate: Double,
    val profilePhotoUrl: String?,
    val createdAt: Instant
)

data class PhotoUploadResponse(
    val photoUrl: String,
    val uploadedAt: Instant
)

data class WithdrawRequest(
    val amount: Int
)

data class UpdatePublicProfileRequest(
    val bio: String?,
    val specialties: List<String>,
    val isPublicProfile: Boolean,
)

data class CreateReviewRequest(
    val rating: Int,  // 1-5
    val comment: String,
)

data class CreateNudgeRequest(
    val fromUserId: String,
    val toUserId: String,
    val message: String?,
)

data class MembersResponse(
    val members: List<ClientMember>,
)

data class NudgesResponse(
    val nudges: List<NudgeProposalResponse>,
)

data class RespondNudgeRequest(
    val accept: Boolean,
)

data class ReceivedNudgesResponse(
    val nudges: List<ReceivedNudgeResponse>,
)

data class ReceivedNudgeResponse(
    val id: String,
    /** 제안한 주선자 이름 */
    val matchmakerName: String,
    /** 나와 연결하려는 상대 */
    val partner: ClientMember,
    val message: String?,
    val status: String,          // PENDING | BOTH_ACCEPTED | REJECTED
    /** 내 응답 — null 이면 아직 응답 안 함 */
    val myResponse: Boolean?,
    val proposedAt: String,
)

data class ClientMember(
    val id: String,
    val userId: String,
    val name: String,
    val age: Int,
    val gender: String,          // "MALE" | "FEMALE"
    val region: String,
    val colorType: String?,      // 컬러 key (orange/blue/...)
    val colorHex: String?,
    val colorName: String?,
    val photoUrl: String?,
    val joinedAt: String,        // ISO-8601, 없으면 ""
)

data class NudgeProposalResponse(
    val id: String,
    val fromMember: ClientMember,
    val toMember: ClientMember,
    val message: String?,
    val pointsSpent: Int,
    val status: String,          // PENDING | BOTH_ACCEPTED | REJECTED | MATCHED
    val proposedAt: String,
)

data class MatchmakerPublicResponse(
    val matchmakerId: String,
    val userId: String,
    val level: Int,
    val commissionRate: Double,
    val successfulMatches: Int,
    val bio: String?,
    val specialties: List<String>,
    val isPublicProfile: Boolean,
    val averageRating: Double,
    val totalReviews: Int,
    val profilePhotoUrl: String?,
) {
    companion object {
        fun from(
            matchmaker: Matchmaker,
            storage: FileStorageService? = null,
        ) = MatchmakerPublicResponse(
            matchmakerId = matchmaker.id.value.toString(),
            userId = matchmaker.userId.value.toString(),
            level = matchmaker.level.level,
            commissionRate = matchmaker.level.commissionRate,
            successfulMatches = matchmaker.stats.successfulMatches,
            bio = matchmaker.bio,
            specialties = matchmaker.specialties,
            isPublicProfile = matchmaker.isPublicProfile,
            averageRating = matchmaker.averageRating,
            totalReviews = matchmaker.totalReviews,
            profilePhotoUrl = matchmaker.profilePhoto?.url?.let {
                storage?.getPresignedDownloadUrl(it) ?: it
            },
        )
    }
}
