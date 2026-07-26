package kr.ai.palette.infrastructure.payment

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class TossConfirmGuardTest : DescribeSpec({

    fun response(
        status: String = "DONE",
        totalAmount: Int = 5_000,
        paymentKey: String = "pay-key",
    ) = TossConfirmResponse(
        paymentKey = paymentKey,
        orderId = "order-1",
        status = status,
        totalAmount = totalAmount,
    )

    describe("TossConfirmGuard.evaluate") {
        it("DONE + 금액 일치 → Success") {
            val result = TossConfirmGuard.evaluate(response(), expectedAmount = 5_000, orderId = "order-1")
            result.shouldBeInstanceOf<PaymentGatewayResult.Success>()
            (result as PaymentGatewayResult.Success).transactionId shouldBe "pay-key"
        }

        it("status ≠ DONE → Failure") {
            val result = TossConfirmGuard.evaluate(
                response(status = "CANCELED"),
                expectedAmount = 5_000,
                orderId = "order-1",
            )
            result.shouldBeInstanceOf<PaymentGatewayResult.Failure>()
            (result as PaymentGatewayResult.Failure).reason shouldBe "결제 상태 비정상: CANCELED"
        }

        it("금액 불일치 → Failure (위변조)") {
            val result = TossConfirmGuard.evaluate(
                response(totalAmount = 1),
                expectedAmount = 5_000,
                orderId = "order-1",
            )
            result.shouldBeInstanceOf<PaymentGatewayResult.Failure>()
            (result as PaymentGatewayResult.Failure).reason shouldBe "금액 불일치 (위변조 의심)"
        }

        it("응답 null → Failure") {
            val result = TossConfirmGuard.evaluate(null, expectedAmount = 5_000, orderId = "order-1")
            result.shouldBeInstanceOf<PaymentGatewayResult.Failure>()
        }
    }
})
