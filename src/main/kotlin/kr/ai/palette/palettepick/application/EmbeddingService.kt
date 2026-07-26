package kr.ai.palette.palettepick.application

import kr.ai.palette.palettepick.persistence.ProfileEmbeddingEntity
import kr.ai.palette.palettepick.persistence.ProfileEmbeddingJpaRepository
import kr.ai.palette.persistence.ai.LlmUsageLogEntity
import kr.ai.palette.persistence.ai.LlmUsageLogJpaRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * OpenAI text-embedding-3-small 호출 + 캐싱 (ADR 0047 §B.3a).
 *
 * 호출 단가: $0.020 / 1M tokens — 한 프로필 임베딩 ~200 토큰 = $0.000004 = **0.006원**.
 * 사실상 무료. 단 audit log 와 안전바는 동일 적용 (LlmUsageLog 재사용, purpose="profile_embedding").
 *
 * 스킵 조건: 입력 텍스트 SHA-256 hash 가 기존 저장된 hash 와 같으면 호출 X.
 */
@Service
open class EmbeddingService(
    @Value("\${openai.api-key}")
    private val apiKey: String,
    @Value("\${openai.embedding.model:text-embedding-3-small}")
    private val model: String,
    restClientBuilder: RestClient.Builder,
    private val embeddingRepository: ProfileEmbeddingJpaRepository,
    private val usageLogRepository: LlmUsageLogJpaRepository,
) {

    private val log = LoggerFactory.getLogger(EmbeddingService::class.java)

    private val restClient: RestClient = restClientBuilder
        .baseUrl("https://api.openai.com")
        .defaultHeader("Authorization", "Bearer $apiKey")
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(5))
            setReadTimeout(Duration.ofSeconds(15))
        })
        .build()

    private val isStubMode: Boolean
        get() = apiKey.isBlank() || apiKey.startsWith("dummy") || apiKey.contains("placeholder")

    /**
     * 사용자 프로필 임베딩 갱신 (intro + ideal 분리).
     *
     * 같은 텍스트면 스킵 (hash 비교) — 신규 호출 없음.
     * 둘 중 한 쪽만 변경됐어도 변경된 쪽만 재임베딩.
     *
     * @return 갱신/스킵된 entity (null = 두 텍스트 다 빈 입력으로 임베딩 무의미)
     */
    fun refreshEmbedding(
        userId: UUID,
        introText: String,
        idealText: String,
    ): ProfileEmbeddingEntity? {
        if (introText.isBlank() && idealText.isBlank()) return null

        val introHash = sha256(introText)
        val idealHash = sha256(idealText)

        val existing = embeddingRepository.findById(userId).orElse(null)
        if (existing != null
            && existing.introHash == introHash
            && existing.idealHash == idealHash
            && existing.model == model
        ) {
            log.debug("임베딩 스킵 user={} hash 동일", userId)
            return existing
        }

        val introVec = embed(userId.toString(), introText.ifBlank { "(빈 프로필)" }, purpose = "profile_embedding_intro")
        val idealVec = embed(userId.toString(), idealText.ifBlank { "(빈 이상형)" }, purpose = "profile_embedding_ideal")

        // 실패한 벡터를 새 hash 와 함께 저장하면, 다음 호출에서 hash 가 일치해 "최신"으로 오판한다.
        // 그러면 사용자가 프로필을 수정할 때까지 영구히 재시도하지 않고 상호 유사도 점수가 0으로 고정된다.
        // → 저장을 건너뛰어 stale 상태를 유지하고 다음 호출에서 다시 시도하게 한다.
        if (introVec == null || idealVec == null) {
            log.error(
                "임베딩 갱신 중단 — 실패 벡터를 저장하지 않음. user={} intro={} ideal={} 기존임베딩={}",
                userId,
                if (introVec == null) "실패" else "성공",
                if (idealVec == null) "실패" else "성공",
                if (existing != null) "유지" else "없음",
            )
            return existing
        }

        return if (existing != null) {
            existing.introEmbedding = ProfileEmbeddingEntity.pack(introVec)
            existing.idealEmbedding = ProfileEmbeddingEntity.pack(idealVec)
            existing.introHash = introHash
            existing.idealHash = idealHash
            existing.model = model
            existing.updatedAt = Instant.now()
            embeddingRepository.save(existing)
        } else {
            embeddingRepository.save(
                ProfileEmbeddingEntity(
                    userId = userId,
                    introEmbedding = ProfileEmbeddingEntity.pack(introVec),
                    idealEmbedding = ProfileEmbeddingEntity.pack(idealVec),
                    model = model,
                    introHash = introHash,
                    idealHash = idealHash,
                )
            )
        }
    }

    /**
     * 단일 텍스트 임베딩 호출 — 안전바: timeout/retry/audit.
     *
     * @return 임베딩 벡터. **null = 최종 실패** — 호출 측은 이 값을 저장해서는 안 된다.
     *   (stub 모드의 zero vector 는 의도된 값이므로 null 이 아니다.)
     */
    internal open fun embed(userId: String, text: String, purpose: String): FloatArray? {
        if (isStubMode) return FloatArray(ProfileEmbeddingEntity.DIMENSION) { 0f }

        val startMs = System.currentTimeMillis()
        var attempt = 0
        val maxAttempts = 2
        var lastError: Exception? = null

        while (attempt < maxAttempts) {
            attempt++
            try {
                val body = mapOf("model" to model, "input" to text)
                val response = restClient.post()
                    .uri("/v1/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(Map::class.java)
                    ?: throw IllegalStateException("No response from OpenAI embeddings")

                @Suppress("UNCHECKED_CAST")
                val data = response["data"] as List<Map<String, Any>>
                @Suppress("UNCHECKED_CAST")
                val vec = (data.first()["embedding"] as List<Number>).map { it.toFloat() }.toFloatArray()

                val usage = response["usage"] as? Map<String, Any>
                val tokens = (usage?.get("total_tokens") as? Number)?.toInt() ?: 0
                logUsage(userId, purpose, "OK", System.currentTimeMillis() - startMs, tokens, 0)
                return vec
            } catch (e: Exception) {
                lastError = e
                log.warn("임베딩 호출 실패 attempt={}/{} cause={}", attempt, maxAttempts, e.javaClass.simpleName)
            }
        }

        // 최종 실패 — audit 남기고 null 반환. zero vector 를 폴백으로 쓰지 않는다(호출 측 주석 참조).
        logUsage(
            userId, purpose, "FAILED", System.currentTimeMillis() - startMs, 0, 0,
            error = lastError?.let { "${it.javaClass.simpleName}: ${it.message?.take(150)}" },
        )
        log.error("임베딩 호출 최종 실패 user={} cause={}", userId, lastError?.message)
        return null
    }

    private fun sha256(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** text-embedding-3-small 단가 $0.020/1M. KRW 1,400. */
    private fun estimateCostWon(tokens: Int): Int {
        val usd = tokens * 0.020 / 1_000_000.0
        return (usd * 1_400).toInt().coerceAtLeast(0)
    }

    private fun logUsage(
        userId: String, purpose: String, outcome: String,
        latencyMs: Long, input: Int, output: Int, error: String? = null,
    ) {
        try {
            usageLogRepository.save(
                LlmUsageLogEntity(
                    userId = userId,
                    purpose = purpose,
                    model = model,
                    inputTokens = input,
                    outputTokens = output,
                    costWon = estimateCostWon(input + output),
                    outcome = outcome,
                    latencyMs = latencyMs,
                    error = error,
                )
            )
        } catch (e: Exception) {
            log.warn("EmbeddingService usage log 저장 실패 cause={}", e.message)
        }
    }
}
