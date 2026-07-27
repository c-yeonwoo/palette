package kr.ai.palette.presentation.matchmaking

import kr.ai.palette.application.billing.BillingService
import kr.ai.palette.application.billing.InsufficientBalanceException
import kr.ai.palette.application.matchmaking.MatchmakingService
import kr.ai.palette.application.safety.BlockService
import kr.ai.palette.domain.auth.AuthUser
import kr.ai.palette.domain.billing.PointPrice
import kr.ai.palette.domain.common.UserId
import kr.ai.palette.domain.matchmaking.MatchmakingRequest
import kr.ai.palette.domain.matchmaking.MatchmakingRequestId
import kr.ai.palette.domain.matchmaking.MatchmakingRequestRepository
import kr.ai.palette.domain.matchmaking.MatchmakingRequestStatus
import kr.ai.palette.domain.notification.PaletteEvent
import kr.ai.palette.domain.profile.ProfileRepository
import kr.ai.palette.domain.user.UserRepository
import kr.ai.palette.infrastructure.beta.BetaPolicy
import kr.ai.palette.infrastructure.ratelimit.RateLimiter
import org.springframework.context.ApplicationEventPublisher
import java.time.Duration
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/matchmaking")
class MatchmakingController(
    private val matchmakingRequestRepository: MatchmakingRequestRepository,
    private val matchmakingService: MatchmakingService,
    private val userRepository: UserRepository,
    private val profileRepository: ProfileRepository,
    private val rateLimiter: RateLimiter,
    private val blockService: BlockService,
    private val billingService: BillingService,
    private val eventPublisher: ApplicationEventPublisher,
    private val betaPolicy: BetaPolicy,
) {

    @GetMapping("/cooltime-status")
    fun getCoolTimeStatus(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<CoolTimeStatusResponse> {
        val requesterId = authUser.userId
        val coolTimeDays = 5L  // 매칭 완료 후 다음 소개 요청까지 쿨타임

        val lastCompleted = matchmakingRequestRepository.findLatestCompletedByRequesterId(requesterId)

        if (lastCompleted == null) {
            return ResponseEntity.ok(CoolTimeStatusResponse(inCoolTime = false, remainingDays = 0, coolTimeDays = coolTimeDays.toInt()))
        }

        val coolTimeEnd = lastCompleted.updatedAt.plusDays(coolTimeDays)
        val now = java.time.LocalDateTime.now()

        return if (now.isBefore(coolTimeEnd)) {
            val remaining = java.time.temporal.ChronoUnit.DAYS.between(now, coolTimeEnd) + 1
            ResponseEntity.ok(CoolTimeStatusResponse(inCoolTime = true, remainingDays = remaining.toInt(), coolTimeDays = coolTimeDays.toInt()))
        } else {
            ResponseEntity.ok(CoolTimeStatusResponse(inCoolTime = false, remainingDays = 0, coolTimeDays = coolTimeDays.toInt()))
        }
    }

    @PostMapping("/request")
    @Transactional  // 이벤트 발행을 tx 안에서 → AFTER_COMMIT 알림 리스너 발화(주선자 새 요청 알림). 없으면 알림 유실.
    fun createMatchmakingRequest(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestBody request: CreateMatchmakingRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        val requesterId = authUser.userId

        // 어뷰징 방지: 매칭 요청 rate limit (ADR 0023)
        rateLimiter.enforce("match:${requesterId.value}", 10, Duration.ofDays(1), "매칭 요청이 너무 잦습니다. 잠시 후 다시 시도해주세요")

        // Check cooltime (10 days after last successful match)
        val coolTimeDays = 5L  // 매칭 완료 후 다음 소개 요청까지 쿨타임
        val lastCompleted = matchmakingRequestRepository.findLatestCompletedByRequesterId(requesterId)

        if (lastCompleted != null) {
            val coolTimeEnd = lastCompleted.updatedAt.plusDays(coolTimeDays)
            if (java.time.LocalDateTime.now().isBefore(coolTimeEnd)) {
                return ResponseEntity.status(429).build()
            }
        }

        val targetUserId = runCatching { UserId(UUID.fromString(request.targetUserId)) }
            .getOrElse { return ResponseEntity.badRequest().build() }
        val matchmakerId = runCatching { UserId(UUID.fromString(request.matchmakerId)) }
            .getOrElse { return ResponseEntity.badRequest().build() }

        // 자기 주선 / 자기 대상 차단
        if (requesterId == targetUserId ||
            matchmakerId == requesterId ||
            matchmakerId == targetUserId
        ) {
            return ResponseEntity.badRequest().build()
        }

        // 진행 중 요청만 중복 차단 — 만료·거절 후 재요청 허용
        if (matchmakingRequestRepository.existsActiveByRequesterIdAndTargetUserId(requesterId, targetUserId)) {
            return ResponseEntity.badRequest().build()
        }

        // 차단 관계(양방향)면 요청 차단 (ADR 0023)
        if (blockService.isBlockedBetween(requesterId.value, targetUserId.value)) {
            return ResponseEntity.status(403).build()
        }

        // 대상자가 소개/주선 받기를 꺼뒀거나 숨김이면 요청 차단 (ADR 0022)
        val targetProfile = profileRepository.findByUserId(targetUserId)
        if (targetProfile != null && !targetProfile.settings.canReceiveMatches()) {
            return ResponseEntity.status(403).build()
        }

        // 주선자 UUID 계약 — 실명 findAll 스캔 제거 (동명이인·전수 조회 리스크)
        val matchmaker = userRepository.findById(matchmakerId)
            ?: return ResponseEntity.badRequest().build()

        // ADR 0044 — 소개 요청 물감 차감. ADR 0045 — 무료 소개 1회 트라이얼 우선 소진.
        // 베타 기간(BetaPolicy)엔 차감/트라이얼 스킵 — 무료 (결제 유도 없음).
        val requesterIdStr = requesterId.value.toString()
        var pointsCharged = 0
        if (!betaPolicy.freeUnlock) {
            val freeViaTrial = billingService.tryConsumeFreeIntroRequest(requesterIdStr)
            if (!freeViaTrial) {
                try {
                    billingService.consume(
                        requesterIdStr,
                        PointPrice.INTRO_REQUEST,
                        "intro_request:to=${request.targetUserId}",
                    )
                    pointsCharged = PointPrice.INTRO_REQUEST
                } catch (e: InsufficientBalanceException) {
                    return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).build()
                }
            }
        }

        val matchmakingRequest = MatchmakingRequest.create(
            requesterId = requesterId,
            targetUserId = targetUserId,
            matchmakerId = matchmaker.id,
            requesterMessage = request.message,
            pointsCharged = pointsCharged,
        )

        val saved = matchmakingRequestRepository.save(matchmakingRequest)

        // 주선자에게 새 요청 알림 이벤트 발행
        val requesterName = userRepository.findById(requesterId)?.privateInfo?.realName
            ?: userRepository.findById(requesterId)?.publicInfo?.nickname ?: "요청자"
        val targetName = userRepository.findById(UserId(UUID.fromString(request.targetUserId)))
            ?.publicInfo?.nickname ?: "상대방"
        eventPublisher.publishEvent(
            PaletteEvent.MatchmakingRequested(
                requestId = saved.id.value.toString(),
                matchmakerId = matchmaker.id.value.toString(),
                requesterName = requesterName,
                targetName = targetName
            )
        )

        return ResponseEntity.ok(MatchmakingRequestResponse.from(saved))
    }

    /**
     * 팔레트 Pick — 팔리(시스템 주선자)가 바로 대상자에게 프로필 전달 (ADR 0078).
     * 주선자 단계를 자동 승인 처리하고 대상자 응답 대기 상태로 생성한다.
     */
    @PostMapping("/direct")
    @Transactional  // 이벤트 발행을 tx 안에서 → AFTER_COMMIT 알림 리스너 발화(대상자 "소개 요청 도착"). 없으면 팔레트픽 요청이 대상에게 무음.
    fun createDirectRequest(
        @AuthenticationPrincipal authUser: AuthUser,
        @RequestBody request: CreateDirectRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        val requesterId = authUser.userId

        // 어뷰징 방지: 매칭 요청 rate limit (ADR 0023) — 일반 요청과 동일 버킷
        rateLimiter.enforce("match:${requesterId.value}", 10, Duration.ofDays(1), "매칭 요청이 너무 잦습니다. 잠시 후 다시 시도해주세요")

        val targetUserId = runCatching { UserId(UUID.fromString(request.targetUserId)) }
            .getOrElse { return ResponseEntity.badRequest().build() }

        if (requesterId == targetUserId) {
            return ResponseEntity.badRequest().build()
        }
        if (matchmakingRequestRepository.existsActiveByRequesterIdAndTargetUserId(requesterId, targetUserId)) {
            return ResponseEntity.badRequest().build()
        }
        if (blockService.isBlockedBetween(requesterId.value, targetUserId.value)) {
            return ResponseEntity.status(403).build()
        }
        val targetProfile = profileRepository.findByUserId(targetUserId)
        if (targetProfile != null && !targetProfile.settings.canReceiveMatches()) {
            return ResponseEntity.status(403).build()
        }

        val saved = matchmakingRequestRepository.save(
            MatchmakingRequest.createDirect(
                requesterId = requesterId,
                targetUserId = targetUserId,
                requesterMessage = request.message,
            )
        )

        val requesterNickname = userRepository.findById(requesterId)?.publicInfo?.nickname
        // 대상자에게 바로 전달 — 팔리 주선 알림 (ADR 0078)
        eventPublisher.publishEvent(
            PaletteEvent.MatchmakingApproved(
                requestId = saved.id.value.toString(),
                requesterId = requesterId.value.toString(),
                targetUserId = targetUserId.value.toString(),
                matchmakerName = PALLI_DISPLAY_NAME,
                matchmakerMessage = request.message,
                requesterName = requesterNickname,
            )
        )

        return ResponseEntity.ok(
            MatchmakingRequestResponse.from(
                saved,
                requesterNickname = requesterNickname,
                requesterRealName = null,
                targetNickname = null,
                targetRealName = null,
                matchmakerName = PALLI_DISPLAY_NAME,
            )
        )
    }

    @GetMapping("/check/{targetUserId}")
    fun checkMatchmakingRequest(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable targetUserId: String
    ): ResponseEntity<CheckMatchmakingRequestResponse> {
        val exists = matchmakingRequestRepository.existsByRequesterIdAndTargetUserId(
            authUser.userId,
            UserId(UUID.fromString(targetUserId))
        )
        return ResponseEntity.ok(CheckMatchmakingRequestResponse(exists))
    }

    @GetMapping("/requests")
    fun getMatchmakingRequests(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MatchmakingRequestListResponse> {
        val requests = matchmakingRequestRepository.findByMatchmakerId(authUser.userId)
            .sortedByDescending { it.createdAt } // 최신순 정렬

        val enrichedRequests = requests.map { request ->
            val requester = userRepository.findById(request.requesterId)
            val target = userRepository.findById(request.targetUserId)
            val matchmaker = userRepository.findById(request.matchmakerId)

            MatchmakingRequestResponse.from(
                request,
                requesterNickname = requester?.publicInfo?.nickname,
                requesterRealName = requester?.privateInfo?.realName,
                targetNickname = target?.publicInfo?.nickname,
                targetRealName = target?.privateInfo?.realName,
                matchmakerName = resolveMatchmakerDisplayName(request, matchmaker)
            )
        }

        return ResponseEntity.ok(
            MatchmakingRequestListResponse(
                requests = enrichedRequests,
                totalCount = enrichedRequests.size
            )
        )
    }

    @GetMapping("/requests/pending")
    fun getPendingMatchmakingRequests(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MatchmakingRequestListResponse> {
        val pendingStatus = MatchmakingRequestStatus.PENDING
        val approvedStatus = MatchmakingRequestStatus.MATCHMAKER_APPROVED

        val pendingRequests = (matchmakingRequestRepository.findByRequesterIdAndStatus(authUser.userId, pendingStatus) +
            matchmakingRequestRepository.findByRequesterIdAndStatus(authUser.userId, approvedStatus))
            .sortedByDescending { it.createdAt }

        val enrichedRequests = pendingRequests.map { request ->
            val matchmaker = userRepository.findById(request.matchmakerId)
            val target = userRepository.findById(request.targetUserId)

            MatchmakingRequestResponse.from(
                request,
                requesterNickname = null,
                requesterRealName = null,
                targetNickname = target?.publicInfo?.nickname,
                targetRealName = target?.privateInfo?.realName,
                matchmakerName = resolveMatchmakerDisplayName(request, matchmaker)
            )
        }

        return ResponseEntity.ok(
            MatchmakingRequestListResponse(
                requests = enrichedRequests,
                totalCount = enrichedRequests.size
            )
        )
    }

    @PutMapping("/requests/{requestId}/matchmaker/approve")
    fun approveMatchmakingRequest(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable requestId: String,
        @RequestBody request: ApprovalRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        try {
            val approved = matchmakingService.approveByMatchmaker(
                requestId = MatchmakingRequestId(UUID.fromString(requestId)),
                matchmakerId = authUser.userId,
                message = request.message
            )
            return ResponseEntity.ok(MatchmakingRequestResponse.from(approved))
        } catch (e: IllegalArgumentException) {
            return ResponseEntity.badRequest().build()
        }
    }

    @PutMapping("/requests/{requestId}/matchmaker/reject")
    fun rejectMatchmakingRequest(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable requestId: String,
        @RequestBody request: RejectionRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        try {
            val rejected = matchmakingService.rejectByMatchmaker(
                requestId = MatchmakingRequestId(UUID.fromString(requestId)),
                matchmakerId = authUser.userId,
                message = request.message
            )
            return ResponseEntity.ok(MatchmakingRequestResponse.from(rejected))
        } catch (e: IllegalArgumentException) {
            return ResponseEntity.badRequest().build()
        }
    }

    @PutMapping("/requests/{requestId}/target/accept")
    fun acceptByTarget(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable requestId: String,
        @RequestBody request: ApprovalRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        try {
            val accepted = matchmakingService.acceptByTarget(
                requestId = MatchmakingRequestId(UUID.fromString(requestId)),
                targetUserId = authUser.userId,
                message = request.message
            )
            return ResponseEntity.ok(MatchmakingRequestResponse.from(accepted))
        } catch (e: IllegalArgumentException) {
            return ResponseEntity.badRequest().build()
        }
    }

    @PutMapping("/requests/{requestId}/target/reject")
    fun rejectByTarget(
        @AuthenticationPrincipal authUser: AuthUser,
        @PathVariable requestId: String,
        @RequestBody request: RejectionRequestDto
    ): ResponseEntity<MatchmakingRequestResponse> {
        try {
            val rejected = matchmakingService.rejectByTarget(
                requestId = MatchmakingRequestId(UUID.fromString(requestId)),
                targetUserId = authUser.userId,
                message = request.message
            )
            return ResponseEntity.ok(MatchmakingRequestResponse.from(rejected))
        } catch (e: IllegalArgumentException) {
            return ResponseEntity.badRequest().build()
        }
    }

    @GetMapping("/requests/target/pending")
    fun getPendingTargetRequests(
        @AuthenticationPrincipal authUser: AuthUser
    ): ResponseEntity<MatchmakingRequestListResponse> {
        val requests = matchmakingRequestRepository.findByTargetUserId(authUser.userId)
            .filter { it.status == MatchmakingRequestStatus.MATCHMAKER_APPROVED }
            .sortedByDescending { it.createdAt }

        val enrichedRequests = requests.map { request ->
            val requester = userRepository.findById(request.requesterId)
            val matchmaker = userRepository.findById(request.matchmakerId)

            MatchmakingRequestResponse.from(
                request,
                requesterNickname = requester?.publicInfo?.nickname,
                requesterRealName = requester?.privateInfo?.realName,
                targetNickname = null,
                targetRealName = null,
                matchmakerName = resolveMatchmakerDisplayName(request, matchmaker)
            )
        }

        return ResponseEntity.ok(
            MatchmakingRequestListResponse(
                requests = enrichedRequests,
                totalCount = enrichedRequests.size
            )
        )
    }

    companion object {
        /** ADR 0078 — Pick 경로 시스템 주선자 표시명 */
        const val PALLI_DISPLAY_NAME = "팔리"
    }

    /** direct(Pick) 요청은 matchmakerId==requesterId placeholder → 표시는 항상 팔리 */
    private fun resolveMatchmakerDisplayName(
        request: MatchmakingRequest,
        matchmaker: kr.ai.palette.domain.user.User?,
    ): String? {
        if (request.matchmakerId == request.requesterId) return PALLI_DISPLAY_NAME
        return matchmaker?.privateInfo?.realName ?: matchmaker?.publicInfo?.nickname
    }

}

/**
 * 사람 주선 경로 생성 DTO.
 * [matchmakerId] 는 UUID 문자열 — 실명 조회는 동명이인·전수 스캔 리스크로 폐기.
 */
data class CreateMatchmakingRequestDto(
    val targetUserId: String,
    val matchmakerId: String,
    val message: String? = null,
)

data class CreateDirectRequestDto(
    val targetUserId: String,
    val message: String? = null
)

data class CheckMatchmakingRequestResponse(
    val exists: Boolean
)

data class MatchmakingRequestResponse(
    val id: String,
    val requesterId: String,
    val requesterNickname: String?,
    val requesterRealName: String?,
    val targetUserId: String,
    val targetNickname: String?,
    val targetRealName: String?,
    val matchmakerId: String,
    val matchmakerName: String?,
    val message: String?,
    val status: String,
    val createdAt: String,
    val updatedAt: String
) {
    companion object {
        fun from(request: MatchmakingRequest): MatchmakingRequestResponse {
            return MatchmakingRequestResponse(
                id = request.id.value.toString(),
                requesterId = request.requesterId.value.toString(),
                requesterNickname = null,
                requesterRealName = null,
                targetUserId = request.targetUserId.value.toString(),
                targetNickname = null,
                targetRealName = null,
                matchmakerId = request.matchmakerId.value.toString(),
                matchmakerName = null,
                message = request.requesterMessage,
                status = request.status.name,
                createdAt = request.createdAt.toString(),
                updatedAt = request.updatedAt.toString()
            )
        }

        fun from(
            request: MatchmakingRequest,
            requesterNickname: String?,
            requesterRealName: String?,
            targetNickname: String?,
            targetRealName: String?,
            matchmakerName: String?
        ): MatchmakingRequestResponse {
            return MatchmakingRequestResponse(
                id = request.id.value.toString(),
                requesterId = request.requesterId.value.toString(),
                requesterNickname = requesterNickname,
                requesterRealName = requesterRealName,
                targetUserId = request.targetUserId.value.toString(),
                targetNickname = targetNickname,
                targetRealName = targetRealName,
                matchmakerId = request.matchmakerId.value.toString(),
                matchmakerName = matchmakerName,
                message = request.requesterMessage,
                status = request.status.name,
                createdAt = request.createdAt.toString(),
                updatedAt = request.updatedAt.toString()
            )
        }
    }
}

data class MatchmakingRequestListResponse(
    val requests: List<MatchmakingRequestResponse>,
    val totalCount: Int
)

data class ApprovalRequestDto(
    val message: String?
)

data class RejectionRequestDto(
    val message: String?
)

data class CoolTimeStatusResponse(
    val inCoolTime: Boolean,
    val remainingDays: Int,
    val coolTimeDays: Int
)
