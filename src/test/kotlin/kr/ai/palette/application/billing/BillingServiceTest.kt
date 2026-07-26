package kr.ai.palette.application.billing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kr.ai.palette.domain.billing.PointPrice
import kr.ai.palette.domain.billing.TipDistribution
import kr.ai.palette.persistence.billing.TipTransactionEntity
import kr.ai.palette.persistence.billing.TipTransactionJpaRepository
import kr.ai.palette.persistence.billing.UserTicketBalanceEntity
import kr.ai.palette.persistence.billing.UserTicketBalanceJpaRepository
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * 머니 경로 회귀 — 잔액 소비 순서·환불·만료·팁 분배.
 * Spring 없이 mockk 로 저장소만 스텁 (레포 컨벤션: AiSignalPaymentVerifyTest).
 */
class BillingServiceTest : DescribeSpec({

    val balanceRepo = mockk<UserTicketBalanceJpaRepository>()
    val tipRepo = mockk<TipTransactionJpaRepository>()
    val service = BillingService(balanceRepo, tipRepo)
    val userId = UUID.randomUUID().toString()

    fun balance(
        bonus: Int = 0,
        paid: Int = 0,
        expiresAt: Instant? = null,
    ) = UserTicketBalanceEntity(
        userId = userId,
        paidPoints = paid,
        bonusPoints = bonus,
        bonusExpiresAt = expiresAt,
    )

    fun stubExisting(entity: UserTicketBalanceEntity) {
        every { balanceRepo.findById(userId) } returns Optional.of(entity)
        every { balanceRepo.save(any()) } answers { firstArg() }
    }

    beforeEach {
        io.mockk.clearMocks(balanceRepo, tipRepo)
    }

    describe("consume — 보너스 → 유료 순서") {
        it("보너스를 먼저 쓰고 부족분을 paid 에서 깎는다") {
            val b = balance(bonus = 30, paid = 20)
            stubExisting(b)

            service.consume(userId, 40, "intro_request")

            b.bonusPoints shouldBe 0
            b.paidPoints shouldBe 10
            verify(exactly = 1) { balanceRepo.save(b) }
        }

        it("잔액 부족이면 InsufficientBalanceException") {
            stubExisting(balance(bonus = 5, paid = 5))
            val ex = shouldThrow<InsufficientBalanceException> {
                service.consume(userId, 20, "view")
            }
            ex.required shouldBe 20
            ex.current shouldBe 10
        }
    }

    describe("grantBonus / creditPaidPoints") {
        it("grantBonus 는 bonus 만 올리고 만료를 설정한다") {
            val b = balance()
            stubExisting(b)

            service.grantBonus(userId, 30, validDays = 90, reason = "match_success")

            b.bonusPoints shouldBe 30
            b.paidPoints shouldBe 0
            b.bonusExpiresAt shouldNotBe null
        }

        it("creditPaidPoints 는 paid 만 올린다") {
            val b = balance(bonus = 10)
            stubExisting(b)

            service.creditPaidPoints(userId, 50, "TOSS", "pay-1")

            b.paidPoints shouldBe 50
            b.bonusPoints shouldBe 10
        }
    }

    describe("refund / refundCharge") {
        it("refund 는 항상 paid 로 복귀한다") {
            val b = balance(bonus = 0, paid = 10)
            stubExisting(b)

            service.refund(userId, 100, "matchmaker_rejected")

            b.paidPoints shouldBe 110
            b.bonusPoints shouldBe 0
        }

        it("refundCharge 는 paid 우선 차감하고 음수로 안 떨어진다") {
            val b = balance(bonus = 20, paid = 30)
            stubExisting(b)

            val result = service.refundCharge(userId, 100, "toss_refund")

            result.deductedFromPaid shouldBe 30
            result.deductedFromBonus shouldBe 20
            result.newPaidBalance shouldBe 0
            result.newBonusBalance shouldBe 0
            b.paidPoints shouldBe 0
            b.bonusPoints shouldBe 0
        }
    }

    describe("보너스 만료") {
        it("만료된 bonus 는 getOrCreateBalance 시 0 으로 리셋된다") {
            val b = balance(
                bonus = 90,
                paid = 10,
                expiresAt = Instant.now().minusSeconds(60),
            )
            stubExisting(b)

            val loaded = service.getOrCreateBalance(userId)

            loaded.bonusPoints shouldBe 0
            loaded.bonusExpiresAt shouldBe null
            loaded.paidPoints shouldBe 10
        }
    }

    describe("sendTip") {
        it("100 물감이면 수신자 90 / 플랫폼 10, 송신자 전액 차감") {
            val fromId = "from-user"
            val toId = "to-user"
            val from = UserTicketBalanceEntity(userId = fromId, paidPoints = 200, bonusPoints = 0)
            val to = UserTicketBalanceEntity(userId = toId, paidPoints = 0, bonusPoints = 0)

            every { balanceRepo.findById(fromId) } returns Optional.of(from)
            every { balanceRepo.findById(toId) } returns Optional.of(to)
            every { balanceRepo.save(any()) } answers { firstArg() }
            val tipSlot = slot<TipTransactionEntity>()
            every { tipRepo.save(capture(tipSlot)) } answers { firstArg() }

            val amount = 100
            service.sendTip(fromId, toId, amount, "thanks")

            from.paidPoints shouldBe 100
            to.paidPoints shouldBe TipDistribution.matchmakerShare(amount)
            tipSlot.captured.platformFee shouldBe TipDistribution.platformFee(amount)
            tipSlot.captured.matchmakerCredited + tipSlot.captured.platformFee shouldBe amount
        }

        it("자기 자신 팁은 거부") {
            shouldThrow<IllegalArgumentException> {
                service.sendTip(userId, userId, PointPrice.TIP_MIN, "self")
            }
        }
    }
})
