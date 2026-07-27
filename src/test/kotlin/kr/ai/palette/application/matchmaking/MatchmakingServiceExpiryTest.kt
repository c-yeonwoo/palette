package kr.ai.palette.application.matchmaking

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kr.ai.palette.application.billing.BillingService
import kr.ai.palette.domain.common.UserId
import kr.ai.palette.domain.matchmaker.MatchmakerRepository
import kr.ai.palette.domain.matchmaking.MatchmakingPolicy
import kr.ai.palette.domain.matchmaking.MatchmakingRequest
import kr.ai.palette.domain.matchmaking.MatchmakingRequestId
import kr.ai.palette.domain.matchmaking.MatchmakingRequestRepository
import kr.ai.palette.domain.matchmaking.MatchmakingRequestStatus
import kr.ai.palette.domain.notification.PaletteEvent
import kr.ai.palette.domain.user.UserRepository
import kr.ai.palette.persistence.billing.UserTicketBalanceEntity
import org.springframework.context.ApplicationEventPublisher
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

class MatchmakingServiceExpiryTest : DescribeSpec({

    val requestRepo = mockk<MatchmakingRequestRepository>()
    val matchmakerRepo = mockk<MatchmakerRepository>(relaxed = true)
    val userRepo = mockk<UserRepository>(relaxed = true)
    val billing = mockk<BillingService>()
    val events = mockk<ApplicationEventPublisher>(relaxed = true)

    val service = MatchmakingService(
        matchmakingRequestRepository = requestRepo,
        matchmakerRepository = matchmakerRepo,
        userRepository = userRepo,
        billingService = billing,
        eventPublisher = events,
    )

    beforeEach { clearMocks(requestRepo, billing, events, answers = false) }

    fun pending(createdAt: LocalDateTime, points: Int = 100): MatchmakingRequest {
        val requester = UserId(UUID.randomUUID())
        val target = UserId(UUID.randomUUID())
        val matchmaker = UserId(UUID.randomUUID())
        return MatchmakingRequest(
            id = MatchmakingRequestId(),
            requesterId = requester,
            targetUserId = target,
            matchmakerId = matchmaker,
            requesterMessage = null,
            matchmakerDecision = null,
            targetUserDecision = null,
            status = MatchmakingRequestStatus.PENDING,
            createdAt = createdAt,
            updatedAt = createdAt,
            pointsCharged = points,
        )
    }

    describe("expireStaleRequests") {
        it("TTL 지난 PENDING을 만료하고 환불한다") {
            val today = LocalDate.of(2026, 7, 27)
            val stale = pending(
                createdAt = today.minusDays(MatchmakingPolicy.STAGE_TTL_DAYS).atStartOfDay(),
                points = 100,
            )
            every { requestRepo.findByStatus(MatchmakingRequestStatus.PENDING) } returns listOf(stale)
            every { requestRepo.findByStatus(MatchmakingRequestStatus.MATCHMAKER_APPROVED) } returns emptyList()
            val saved = slot<MatchmakingRequest>()
            every { requestRepo.save(capture(saved)) } answers { saved.captured }
            every { billing.refund(any(), any(), any()) } returns mockk<UserTicketBalanceEntity>(relaxed = true)

            val published = slot<Any>()
            every { events.publishEvent(capture(published)) } returns Unit

            val count = service.expireStaleRequests(today)

            count shouldBe 1
            saved.captured.status shouldBe MatchmakingRequestStatus.EXPIRED
            verify(exactly = 1) {
                billing.refund(stale.requesterId.value.toString(), 100, any())
            }
            val expiredEvent = published.captured as PaletteEvent.MatchmakingExpired
            expiredEvent.refundedPoints shouldBe 100
            expiredEvent.requesterId shouldBe stale.requesterId.value.toString()
        }

        it("기한 안 PENDING은 건드리지 않는다") {
            val today = LocalDate.of(2026, 7, 27)
            val fresh = pending(createdAt = today.minusDays(3).atStartOfDay())
            every { requestRepo.findByStatus(MatchmakingRequestStatus.PENDING) } returns listOf(fresh)
            every { requestRepo.findByStatus(MatchmakingRequestStatus.MATCHMAKER_APPROVED) } returns emptyList()

            service.expireStaleRequests(today) shouldBe 0
            verify(exactly = 0) { requestRepo.save(any()) }
            verify(exactly = 0) { billing.refund(any(), any(), any()) }
        }
    }

    describe("remindPendingResponses") {
        it("D+2 PENDING 주선자에게 리마인더를 보낸다") {
            val today = LocalDate.of(2026, 7, 27)
            val onDay = pending(
                createdAt = today.minusDays(MatchmakingPolicy.REMINDER_AFTER_DAYS).atStartOfDay(),
                points = 0,
            )
            every { requestRepo.findByStatus(MatchmakingRequestStatus.PENDING) } returns listOf(onDay)
            every { requestRepo.findByStatus(MatchmakingRequestStatus.MATCHMAKER_APPROVED) } returns emptyList()
            val published = slot<Any>()
            every { events.publishEvent(capture(published)) } returns Unit

            service.remindPendingResponses(today) shouldBe 1
            val reminder = published.captured as PaletteEvent.MatchmakingReminder
            reminder.role shouldBe "MATCHMAKER"
            reminder.recipientId shouldBe onDay.matchmakerId.value.toString()
        }
    }
})
