/**
 * 주선자 보상 모드 (Phase 게이트).
 *
 * ## as-is (항상 켜짐) — 폐쇄형 크레딧
 * 성사 시 `MATCH_SUCCESS_CREDIT_PAINTS`(30 물감) 보너스. 출금 불가·앱 내 재사용만.
 * BE: `MatchmakingService.MATCH_SUCCESS_CREDIT_POINTS`. UI에서도 금액을 숨기지 않는다.
 *
 * ## Phase 1 — 현금/커미션 UI 숨김 (`MATCHMAKER_CASH_ENABLED = false`)
 * 출금·커미션 % 분배·"수락하면 즉시 N 물감" 같은 **현금성 프레임**만 숨긴다.
 * 이유: 주선자 현금 정산은 법적·기술적으로 미준비. "돈 받는 주선자" 프레임 회귀 방지.
 *
 * ## Phase 2 (정산 시스템 구축 후)
 * 이 플래그를 true 로 바꾸면 커미션/출금 UI 경로가 되살아난다.
 * 금전 관련 타입·데이터(offeredPoints, pointsSpent, commission, totalPoints 등)는
 * **삭제하지 않고** 이 플래그로 감싸 보존한다.
 *
 * 켜기 전 체크리스트: PointLedger, 잔액 락, 원천징수, 출금 KYC, 약관 개정, 자기주선 차단.
 */
export const MATCHMAKER_CASH_ENABLED = false;
