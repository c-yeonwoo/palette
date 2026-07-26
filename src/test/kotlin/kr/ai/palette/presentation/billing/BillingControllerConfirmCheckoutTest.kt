package kr.ai.palette.presentation.billing

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kr.ai.palette.application.billing.BillingService
import kr.ai.palette.domain.auth.AuthUser
import kr.ai.palette.domain.billing.PointBundleCatalog
import kr.ai.palette.domain.common.UserId
import kr.ai.palette.domain.user.AccountType
import kr.ai.palette.infrastructure.payment.PaymentGateway
import kr.ai.palette.infrastructure.payment.PaymentGatewayResult
import kr.ai.palette.persistence.billing.UserTicketBalanceEntity
import kr.ai.palette.persistence.payment.PaymentTransactionEntity
import kr.ai.palette.persistence.payment.PaymentTransactionJpaRepository
import java.util.UUID

class BillingControllerConfirmCheckoutTest : DescribeSpec({

    val billingService = mockk<BillingService>()
    val paymentGateway = mockk<PaymentGateway>()
    val paymentTxRepo = mockk<PaymentTransactionJpaRepository>()
    val controller = BillingController(billingService, paymentGateway, paymentTxRepo)

    val userId = UUID.randomUUID()
    fun auth() = AuthUser(UserId(userId), "tester", AccountType.REGULAR, true)

    val bundle = PointBundleCatalog.BUNDLES.first { it.pointsCredited == 50 }

    beforeEach { clearMocks(billingService, paymentGateway, paymentTxRepo) }

    describe("confirmCheckout") {
        it("카탈로그에 없는 금액이면 INVALID_AMOUNT") {
            every { billingService.canUseHalfPriceBundle(any(), any()) } returns false

            val res = controller.confirmCheckout(
                auth(),
                CheckoutConfirmRequest(
                    pointsCredited = bundle.pointsCredited,
                    expectedAmount = 1, // 위변조
                    paymentKey = "pk",
                    orderId = "oid",
                ),
            )

            res.statusCode.value() shouldBe 400
            res.body?.get("error") shouldBe "INVALID_AMOUNT"
            verify(exactly = 0) { paymentGateway.confirm(any(), any(), any()) }
        }

        it("gateway Failure 면 402 PAYMENT_FAILED") {
            every { billingService.canUseHalfPriceBundle(any(), any()) } returns false
            every { paymentTxRepo.findByProviderAndProviderReceiptId("TOSS", "pk") } returns null
            every {
                paymentGateway.confirm("oid", "pk", bundle.priceWon)
            } returns PaymentGatewayResult.Failure("금액 불일치 (위변조 의심)")

            val res = controller.confirmCheckout(
                auth(),
                CheckoutConfirmRequest(
                    pointsCredited = bundle.pointsCredited,
                    expectedAmount = bundle.priceWon,
                    paymentKey = "pk",
                    orderId = "oid",
                ),
            )

            res.statusCode.value() shouldBe 402
            res.body?.get("error") shouldBe "PAYMENT_FAILED"
            verify(exactly = 0) { billingService.creditPaidPoints(any(), any(), any(), any()) }
        }

        it("Success 면 creditPaidPoints 1회 + OK") {
            val uid = userId.toString()
            every { billingService.canUseHalfPriceBundle(any(), any()) } returns false
            every { paymentTxRepo.findByProviderAndProviderReceiptId("TOSS", "pk") } returns null
            every {
                paymentGateway.confirm("oid", "pk", bundle.priceWon)
            } returns PaymentGatewayResult.Success("pk")
            every { paymentTxRepo.save(any()) } answers {
                firstArg<PaymentTransactionEntity>()
            }
            val credited = UserTicketBalanceEntity(userId = uid, paidPoints = bundle.pointsCredited)
            every {
                billingService.creditPaidPoints(uid, bundle.pointsCredited, "TOSS", "pk")
            } returns credited
            every { billingService.totalPoints(credited) } returns bundle.pointsCredited

            val res = controller.confirmCheckout(
                auth(),
                CheckoutConfirmRequest(
                    pointsCredited = bundle.pointsCredited,
                    expectedAmount = bundle.priceWon,
                    paymentKey = "pk",
                    orderId = "oid",
                ),
            )

            res.statusCode.value() shouldBe 200
            res.body?.get("status") shouldBe "OK"
            res.body?.get("credited") shouldBe bundle.pointsCredited
            verify(exactly = 1) {
                billingService.creditPaidPoints(uid, bundle.pointsCredited, "TOSS", "pk")
            }
        }

        it("이미 처리된 paymentKey 면 ALREADY_PROCESSED — 재적립 없음") {
            val uid = userId.toString()
            every { billingService.canUseHalfPriceBundle(any(), any()) } returns false
            every {
                paymentTxRepo.findByProviderAndProviderReceiptId("TOSS", "pk")
            } returns PaymentTransactionEntity(
                id = "pk",
                buyerUserId = uid,
                targetUserId = uid,
                amount = bundle.priceWon,
                paymentMethod = "TOSS",
                provider = "TOSS",
                providerReceiptId = "pk",
            )
            val b = UserTicketBalanceEntity(userId = uid, paidPoints = 50)
            every { billingService.getOrCreateBalance(uid) } returns b
            every { billingService.totalPoints(b) } returns 50

            val res = controller.confirmCheckout(
                auth(),
                CheckoutConfirmRequest(
                    pointsCredited = bundle.pointsCredited,
                    expectedAmount = bundle.priceWon,
                    paymentKey = "pk",
                    orderId = "oid",
                ),
            )

            res.statusCode.value() shouldBe 200
            res.body?.get("status") shouldBe "ALREADY_PROCESSED"
            verify(exactly = 0) { paymentGateway.confirm(any(), any(), any()) }
            verify(exactly = 0) { billingService.creditPaidPoints(any(), any(), any(), any()) }
        }
    }
})
