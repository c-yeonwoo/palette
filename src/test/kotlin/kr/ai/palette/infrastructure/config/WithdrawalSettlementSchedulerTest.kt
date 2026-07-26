package kr.ai.palette.infrastructure.config

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kr.ai.palette.domain.common.UserId
import kr.ai.palette.domain.matchmaker.Matchmaker
import kr.ai.palette.domain.matchmaker.MatchmakerEarnings
import kr.ai.palette.domain.matchmaker.MatchmakerId
import kr.ai.palette.domain.matchmaker.MatchmakerLevel
import kr.ai.palette.domain.matchmaker.MatchmakerMetadata
import kr.ai.palette.domain.matchmaker.MatchmakerRepository
import kr.ai.palette.domain.matchmaker.MatchmakerStats
import kr.ai.palette.persistence.matchmaker.WithdrawalRequestEntity
import kr.ai.palette.persistence.matchmaker.WithdrawalRequestJpaRepository
import java.time.Instant
import java.util.UUID

class WithdrawalSettlementSchedulerTest : DescribeSpec({

    val withdrawalRepo = mockk<WithdrawalRequestJpaRepository>()
    val matchmakerRepo = mockk<MatchmakerRepository>()
    val scheduler = WithdrawalSettlementScheduler(withdrawalRepo, matchmakerRepo)

    fun matchmaker(userId: UUID, pending: Int) = Matchmaker(
        id = MatchmakerId(UUID.randomUUID()),
        userId = UserId(userId),
        stats = MatchmakerStats.initial(),
        level = MatchmakerLevel.initial(),
        earnings = MatchmakerEarnings(totalPoints = 100, withdrawnPoints = 0, pendingPoints = pending),
        profilePhoto = null,
        metadata = MatchmakerMetadata(createdAt = Instant.now(), updatedAt = Instant.now()),
    )

    beforeEach { clearMocks(withdrawalRepo, matchmakerRepo) }

    describe("settleMaturedWithdrawals") {
        it("HOLD + availableAt 경과 + pending 충분 → PAID 확정") {
            val uid = UUID.randomUUID()
            val wr = WithdrawalRequestEntity(
                id = UUID.randomUUID(),
                matchmakerUserId = uid,
                amount = 50,
                status = "HOLD",
                availableAt = Instant.now().minusSeconds(60),
            )
            every {
                withdrawalRepo.findByStatusAndAvailableAtBefore("HOLD", any())
            } returns listOf(wr)
            every { matchmakerRepo.findByUserId(UserId(uid)) } returns matchmaker(uid, pending = 50)
            val savedMm = slot<Matchmaker>()
            every { matchmakerRepo.save(capture(savedMm)) } answers { firstArg() }
            every { withdrawalRepo.save(wr) } returns wr

            scheduler.settleMaturedWithdrawals()

            wr.status shouldBe "PAID"
            wr.processedAt.shouldNotBeNull()
            savedMm.captured.earnings.pendingPoints shouldBe 0
            savedMm.captured.earnings.withdrawnPoints shouldBe 50
            verify(exactly = 1) { withdrawalRepo.save(wr) }
        }

        it("pendingPoints < amount 이면 건너뛴다") {
            val uid = UUID.randomUUID()
            val wr = WithdrawalRequestEntity(
                id = UUID.randomUUID(),
                matchmakerUserId = uid,
                amount = 50,
                status = "HOLD",
                availableAt = Instant.now().minusSeconds(60),
            )
            every {
                withdrawalRepo.findByStatusAndAvailableAtBefore("HOLD", any())
            } returns listOf(wr)
            every { matchmakerRepo.findByUserId(UserId(uid)) } returns matchmaker(uid, pending = 10)

            scheduler.settleMaturedWithdrawals()

            wr.status shouldBe "HOLD"
            verify(exactly = 0) { matchmakerRepo.save(any()) }
            verify(exactly = 0) { withdrawalRepo.save(any()) }
        }

        it("matchmaker 없으면 건너뛴다") {
            val uid = UUID.randomUUID()
            val wr = WithdrawalRequestEntity(
                id = UUID.randomUUID(),
                matchmakerUserId = uid,
                amount = 50,
                status = "HOLD",
                availableAt = Instant.now().minusSeconds(60),
            )
            every {
                withdrawalRepo.findByStatusAndAvailableAtBefore("HOLD", any())
            } returns listOf(wr)
            every { matchmakerRepo.findByUserId(UserId(uid)) } returns null

            scheduler.settleMaturedWithdrawals()

            wr.status shouldBe "HOLD"
            verify(exactly = 0) { withdrawalRepo.save(any()) }
        }
    }
})
