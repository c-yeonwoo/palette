package kr.ai.palette.presentation.admin

import kr.ai.palette.application.admin.MatchmakerFunnelMetrics
import kr.ai.palette.persistence.billing.AdminBillingGrantJpaRepository
import kr.ai.palette.persistence.billing.UserTicketBalanceJpaRepository
import kr.ai.palette.persistence.feed.CardOpenJpaRepository
import kr.ai.palette.persistence.matchmaker.WithdrawalRequestJpaRepository
import kr.ai.palette.persistence.matchmaking.MatchmakingRequestJpaRepository
import kr.ai.palette.persistence.payment.PaymentTransactionJpaRepository
import kr.ai.palette.persistence.profile.ProfileJpaRepository
import kr.ai.palette.persistence.safety.BlockJpaRepository
import kr.ai.palette.persistence.safety.ReportJpaRepository
import kr.ai.palette.persistence.user.UserJpaRepository
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 운영 메트릭 — admin 대시보드 KPI. ADR 0044 운영 인사이트.
 *
 * 집계 윈도우:
 *  · today: 오늘 자정(KST) ~ 현재
 *  · last7d: 최근 7일
 *  · total: 누적 (전체 row count — count(*) — 빠른 응답)
 *
 * 모든 admin API 는 SecurityConfig hasRole("ADMIN") 강제.
 */
@RestController
@RequestMapping("/api/v1/admin/metrics")
class AdminMetricsController(
    private val userJpaRepository: UserJpaRepository,
    private val matchmakingRequestJpaRepository: MatchmakingRequestJpaRepository,
    private val paymentTransactionJpaRepository: PaymentTransactionJpaRepository,
    private val reportJpaRepository: ReportJpaRepository,
    private val withdrawalRequestJpaRepository: WithdrawalRequestJpaRepository,
    private val adminBillingGrantJpaRepository: AdminBillingGrantJpaRepository,
    private val userTicketBalanceJpaRepository: UserTicketBalanceJpaRepository,
    private val blockJpaRepository: BlockJpaRepository,
    private val profileJpaRepository: ProfileJpaRepository,
    private val cardOpenJpaRepository: CardOpenJpaRepository,
) {

    @GetMapping
    fun overview(): ResponseEntity<Map<String, Any?>> {
        val now = Instant.now()
        val zone = ZoneId.of("Asia/Seoul")
        val todayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val weekStart = now.minusSeconds(7L * 86_400)

        // 전체 row 한 번 fetch 후 inline 카운트 — 베타 단계 단순함 우선.
        // 데이터 증가 시 native query (count where created_at > ?) 로 최적화 (TODO Phase 2).
        val users = userJpaRepository.findAll()
        val matches = matchmakingRequestJpaRepository.findAll()
        val payments = paymentTransactionJpaRepository.findAll()
        val reports = reportJpaRepository.findAll()
        val withdrawals = withdrawalRequestJpaRepository.findAll()
        val grants = adminBillingGrantJpaRepository.findAll()

        fun countByCreatedAt(items: List<Instant>, after: Instant): Int =
            items.count { it.isAfter(after) }

        // 사용자 생성 시점은 metadata.createdAt — UserEntity 의 metadata 필드 접근.
        val userCreatedAts: List<Instant> = users.mapNotNull { runCatching { it.createdAt }.getOrNull() }
        val matchCreatedAts: List<Instant> = matches.mapNotNull { runCatching { it.createdAt.atZone(zone).toInstant() }.getOrNull() }
        val matchCompletedCount = matches.count { it.status == "COMPLETED" }
        val matchCompletedToday = matches.count { it.status == "COMPLETED" && runCatching { it.updatedAt.atZone(zone).toInstant().isAfter(todayStart) }.getOrDefault(false) }
        val matchCompleted7d = matches.count { it.status == "COMPLETED" && runCatching { it.updatedAt.atZone(zone).toInstant().isAfter(weekStart) }.getOrDefault(false) }

        val paymentCreatedAts: List<Instant> = payments.map { it.createdAt }
        val paymentRevenueToday = payments.filter { it.createdAt.isAfter(todayStart) }.sumOf { it.amount }
        val paymentRevenue7d = payments.filter { it.createdAt.isAfter(weekStart) }.sumOf { it.amount }
        val paymentRevenueTotal = payments.sumOf { it.amount }

        val activeReports = reports.count { it.status == "PENDING" }
        val activeWithdrawals = withdrawals.count { it.status == "HOLD" }

        val grantsToday = grants.count { it.grantedAt.isAfter(todayStart) }
        val grantsTotal = grants.size

        // 트라이얼 사용 현황 — ADR 0045
        val balances = userTicketBalanceJpaRepository.findAll()
        val nowInst = Instant.now()
        val viewsTrialActive = balances.count { it.viewsTrialUntil != null && nowInst.isBefore(it.viewsTrialUntil) }
        val halfPriceUsed = balances.count { it.halfPricePackageUsed }
        val halfPriceUnused = balances.count {
            !it.halfPricePackageUsed && it.halfPricePackageUntil != null && nowInst.isBefore(it.halfPricePackageUntil)
        }
        val freeIntroRemaining = balances.sumOf { it.freeIntroRemaining }
        val palettePickTrialActive = balances.count { it.palettePickTrialUntil != null && nowInst.isBefore(it.palettePickTrialUntil) }

        // 차단 관계 카운트
        val totalBlocks = blockJpaRepository.findAll().size

        // ── 활성화 퍼널 (신규 이벤트 없이 기존 데이터 조립) ─────────────────────
        // 웨지 작동 관측: 가입 → 색 완성(AI 분석) → 팔레트픽 열람 → 소개 요청 → 성사.
        // 단계마다 누적 유니크 유저 수 + 직전 단계 대비 전환율. 성사=매칭 성사한 요청자 수.
        val signups = users.size
        val colorCompleted = profileJpaRepository.findAll().count { !it.colorType.isNullOrBlank() }
        val palettePickViewers = cardOpenJpaRepository.findAll().map { it.viewerId }.distinct().size
        val introRequesters = matches.map { it.requesterId }.distinct().size
        val matchedRequesters = matches.filter { it.status == "COMPLETED" }.map { it.requesterId }.distinct().size
        fun conv(n: Int, base: Int): Double = if (base == 0) 0.0 else (n.toDouble() / base * 1000).toInt() / 1000.0
        val funnel = listOf(
            mapOf("stage" to "signup", "label" to "가입", "count" to signups, "convFromPrev" to 1.0),
            mapOf("stage" to "colorComplete", "label" to "색 완성(AI 분석)", "count" to colorCompleted, "convFromPrev" to conv(colorCompleted, signups)),
            mapOf("stage" to "palettePickView", "label" to "팔레트픽 열람", "count" to palettePickViewers, "convFromPrev" to conv(palettePickViewers, colorCompleted)),
            mapOf("stage" to "introRequest", "label" to "소개 요청", "count" to introRequesters, "convFromPrev" to conv(introRequesters, palettePickViewers)),
            mapOf("stage" to "matched", "label" to "성사", "count" to matchedRequesters, "convFromPrev" to conv(matchedRequesters, introRequesters)),
        )

        // ── 주선자 측 퍼널 (요청 건수) ─────────────────────────────────────────
        // 요청자 activationFunnel 과 축이 다름. Palette Pick direct 제외.
        // "열람"은 이벤트가 없어 viewTracked=false.
        fun toInstant(ldt: java.time.LocalDateTime?): Instant? =
            ldt?.atZone(zone)?.toInstant()
        val matchmakerFunnel = MatchmakerFunnelMetrics.compute(
            matches.map {
                MatchmakerFunnelMetrics.RequestRow(
                    requesterId = it.requesterId,
                    matchmakerId = it.matchmakerId,
                    status = it.status,
                    matchmakerApproved = it.matchmakerApproved,
                    targetAccepted = it.targetAccepted,
                    createdAt = toInstant(it.createdAt),
                    updatedAt = toInstant(it.updatedAt),
                )
            },
            weekStart,
        )

        // H3 보조 — 적립 크레딧이 남아 있는지만 (소비율은 원장 없어 미측정)
        val usersWithBonus = balances.count { it.bonusPoints > 0 }
        val totalBonusPoints = balances.sumOf { it.bonusPoints }
        val usersWithPaid = balances.count { it.paidPoints > 0 }
        val totalPaidPoints = balances.sumOf { it.paidPoints }

        return ResponseEntity.ok(
            mapOf(
                "users" to mapOf(
                    "today" to countByCreatedAt(userCreatedAts, todayStart),
                    "last7d" to countByCreatedAt(userCreatedAts, weekStart),
                    "total" to users.size,
                ),
                "matchRequests" to mapOf(
                    "today" to countByCreatedAt(matchCreatedAts, todayStart),
                    "last7d" to countByCreatedAt(matchCreatedAts, weekStart),
                    "total" to matches.size,
                ),
                "matchSuccess" to mapOf(
                    "today" to matchCompletedToday,
                    "last7d" to matchCompleted7d,
                    "total" to matchCompletedCount,
                ),
                "payments" to mapOf(
                    "today" to countByCreatedAt(paymentCreatedAts, todayStart),
                    "last7d" to countByCreatedAt(paymentCreatedAts, weekStart),
                    "total" to payments.size,
                ),
                "revenue" to mapOf(
                    "today" to paymentRevenueToday,
                    "last7d" to paymentRevenue7d,
                    "total" to paymentRevenueTotal,
                ),
                "queues" to mapOf(
                    "pendingReports" to activeReports,
                    "holdWithdrawals" to activeWithdrawals,
                ),
                "adminGrants" to mapOf(
                    "today" to grantsToday,
                    "total" to grantsTotal,
                ),
                "trial" to mapOf(
                    "viewsTrialActive" to viewsTrialActive,
                    "halfPriceUsed" to halfPriceUsed,
                    "halfPriceUnused" to halfPriceUnused,
                    "freeIntroRemainingTotal" to freeIntroRemaining,
                    "palettePickTrialActive" to palettePickTrialActive,
                ),
                "blocks" to mapOf(
                    "total" to totalBlocks,
                ),
                "activationFunnel" to funnel,
                "matchmakerFunnel" to matchmakerFunnel.funnel.map {
                    mapOf(
                        "stage" to it.stage,
                        "label" to it.label,
                        "count" to it.count,
                        "convFromPrev" to it.convFromPrev,
                    )
                },
                "matchmakerQueue" to matchmakerFunnel.queue,
                "matchmakerKpis" to matchmakerFunnel.kpis + mapOf(
                    "viewTracked" to matchmakerFunnel.viewTracked,
                ),
                "creditSnapshot" to mapOf(
                    "usersWithBonus" to usersWithBonus,
                    "totalBonusPoints" to totalBonusPoints,
                    "usersWithPaid" to usersWithPaid,
                    "totalPaidPoints" to totalPaidPoints,
                    "note" to "소비·만료 이력은 원장 부재로 미측정. 잔액 스냅샷만.",
                ),
                "generatedAt" to now.toString(),
            )
        )
    }
}
