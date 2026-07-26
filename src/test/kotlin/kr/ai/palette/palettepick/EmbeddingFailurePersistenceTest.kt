package kr.ai.palette.palettepick

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kr.ai.palette.palettepick.application.EmbeddingService
import kr.ai.palette.palettepick.persistence.ProfileEmbeddingEntity
import kr.ai.palette.palettepick.persistence.ProfileEmbeddingJpaRepository
import org.springframework.web.client.RestClient
import java.util.Optional
import java.util.UUID

/**
 * 임베딩 호출 실패 시 **저장하지 않는다**는 계약 검증.
 *
 * 실패 벡터를 새 hash 와 함께 저장하면 다음 호출에서 hash 가 일치해 "최신"으로 오판하고,
 * 사용자가 프로필을 수정할 때까지 영구히 재시도하지 않는다. 그 결과 상호 이상형 적합도와
 * 자기소개 유사도가 0으로 고정되는데 알럿도 폴백도 없어 조용히 추천 품질이 붕괴한다.
 *
 * 외부 OpenAI 호출 없음 — embed() 를 오버라이드해 성공/실패를 주입한다.
 */
class EmbeddingFailurePersistenceTest : DescribeSpec({

    val userId: UUID = UUID.randomUUID()

    /** embed() 결과를 고정하는 테스트용 서비스. null = 최종 실패. */
    fun newService(
        repo: ProfileEmbeddingJpaRepository,
        vectorFor: (purpose: String) -> FloatArray?,
    ): EmbeddingService = object : EmbeddingService(
        apiKey = "sk-not-stub",   // stub 분기를 타지 않게 — embed() 를 직접 오버라이드하므로 호출은 없다
        model = "text-embedding-3-small",
        restClientBuilder = RestClient.builder(),
        embeddingRepository = repo,
        usageLogRepository = mockk(relaxed = true),
    ) {
        override fun embed(userId: String, text: String, purpose: String): FloatArray? = vectorFor(purpose)
    }

    fun nonZeroVector(seed: Float) = FloatArray(ProfileEmbeddingEntity.DIMENSION) { seed }

    fun existingEntity() = ProfileEmbeddingEntity(
        userId = userId,
        introEmbedding = ProfileEmbeddingEntity.pack(nonZeroVector(0.5f)),
        idealEmbedding = ProfileEmbeddingEntity.pack(nonZeroVector(0.25f)),
        model = "text-embedding-3-small",
        introHash = "old-intro-hash",
        idealHash = "old-ideal-hash",
    )

    describe("EmbeddingService.refreshEmbedding — 실패 시 영속화 금지") {

        it("두 임베딩 모두 실패하면 저장하지 않는다") {
            val repo = mockk<ProfileEmbeddingJpaRepository>()
            every { repo.findById(userId) } returns Optional.empty()

            val service = newService(repo) { null }
            val result = service.refreshEmbedding(userId, "자기소개", "이상형")

            result shouldBe null
            verify(exactly = 0) { repo.save(any()) }
        }

        it("한쪽만 실패해도 저장하지 않는다 — 부분 저장은 hash 를 오염시킨다") {
            val repo = mockk<ProfileEmbeddingJpaRepository>()
            every { repo.findById(userId) } returns Optional.empty()

            val service = newService(repo) { purpose ->
                if (purpose.endsWith("_ideal")) null else nonZeroVector(0.1f)
            }
            val result = service.refreshEmbedding(userId, "자기소개", "이상형")

            result shouldBe null
            verify(exactly = 0) { repo.save(any()) }
        }

        it("실패 시 기존 임베딩을 지우지 않고 그대로 반환한다 (stale 유지 → 다음 호출에서 재시도)") {
            val existing = existingEntity()
            val repo = mockk<ProfileEmbeddingJpaRepository>()
            every { repo.findById(userId) } returns Optional.of(existing)

            val service = newService(repo) { null }
            val result = service.refreshEmbedding(userId, "새 자기소개", "새 이상형")

            result shouldBe existing
            // hash 가 갱신되지 않아야 다음 호출이 다시 stale 로 판정한다
            existing.introHash shouldBe "old-intro-hash"
            existing.idealHash shouldBe "old-ideal-hash"
            verify(exactly = 0) { repo.save(any()) }
        }

        it("성공하면 저장하고 hash 를 갱신한다") {
            val existing = existingEntity()
            val repo = mockk<ProfileEmbeddingJpaRepository>()
            every { repo.findById(userId) } returns Optional.of(existing)
            every { repo.save(any()) } answers { firstArg() }

            val service = newService(repo) { nonZeroVector(0.7f) }
            val result = service.refreshEmbedding(userId, "새 자기소개", "새 이상형")

            result shouldBe existing
            (existing.introHash == "old-intro-hash") shouldBe false
            (existing.idealHash == "old-ideal-hash") shouldBe false
            verify(exactly = 1) { repo.save(any()) }
        }

        it("두 텍스트가 모두 비면 호출 없이 null") {
            val repo = mockk<ProfileEmbeddingJpaRepository>()

            val service = newService(repo) { error("호출되면 안 된다") }
            service.refreshEmbedding(userId, "", "   ") shouldBe null

            verify(exactly = 0) { repo.save(any()) }
        }
    }
})
