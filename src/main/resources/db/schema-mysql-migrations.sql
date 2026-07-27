-- ============================================================================
-- Schema Migrations — prod 누적 변경분 idempotent SQL
-- ============================================================================
-- schema-mysql.sql (초기 부트스트랩) 위에 적재되는 누락 테이블·컬럼 보충.
-- 모두 CREATE TABLE IF NOT EXISTS / 컬럼은 PROCEDURE 패턴으로 idempotent.
--
-- 실행 순서: schema-mysql.sql 다음에 자동 적재 (application-prod.properties 의
-- schema-locations 에 함께 등록). continue-on-error=true 이므로 일부 실패해도
-- 부팅은 진행되지만, 가능한 한 안전 가드 적용.
--
-- 적용 시점: 모든 누락 테이블이 새로 만들어진다. 기존 데이터에 영향 없음.
-- ============================================================================

-- ── 1. 출금 요청 (ADR 0022) ──────────────────────────────────────
CREATE TABLE IF NOT EXISTS withdrawal_requests (
    id BINARY(16) NOT NULL,
    matchmaker_user_id BINARY(16) NOT NULL,
    amount INT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'HOLD',
    requested_at DATETIME(6) NOT NULL,
    available_at DATETIME(6) NOT NULL,
    processed_at DATETIME(6),
    note TEXT,
    PRIMARY KEY (id),
    INDEX idx_wd_matchmaker (matchmaker_user_id, requested_at),
    INDEX idx_wd_status_available (status, available_at)
) ENGINE=InnoDB;

-- ── 2. 단일 잔액 (ADR 0042/0044/0045) ──────────────────────────────
CREATE TABLE IF NOT EXISTS user_ticket_balances (
    user_id VARCHAR(255) NOT NULL,
    paid_points INT NOT NULL DEFAULT 0,
    bonus_points INT NOT NULL DEFAULT 0,
    bonus_expires_at DATETIME(6),
    views_trial_until DATETIME(6),
    views_used_today INT NOT NULL DEFAULT 0,
    views_today_reset_date DATE,
    half_price_package_until DATETIME(6),
    half_price_package_used BOOLEAN NOT NULL DEFAULT FALSE,
    free_intro_remaining INT NOT NULL DEFAULT 0,
    free_intro_expires_at DATETIME(6),
    palette_pick_trial_until DATETIME(6),
    palette_pick_first_used BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB;

-- ── 3. 유저 신고 (ADR 0023) ──────────────────────────────────────
CREATE TABLE IF NOT EXISTS user_reports (
    id BINARY(16) NOT NULL,
    reporter_user_id BINARY(16) NOT NULL,
    reported_user_id BINARY(16) NOT NULL,
    reason VARCHAR(32) NOT NULL,
    detail TEXT,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_rep_reporter (reporter_user_id),
    INDEX idx_rep_reported (reported_user_id),
    INDEX idx_rep_status (status, created_at)
) ENGINE=InnoDB;

-- ── 4. 유저간 차단 (ADR 0023) ─────────────────────────────────────
CREATE TABLE IF NOT EXISTS user_blocks (
    id BINARY(16) NOT NULL,
    blocker_user_id BINARY(16) NOT NULL,
    blocked_user_id BINARY(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_block_pair (blocker_user_id, blocked_user_id),
    INDEX idx_block_blocked (blocked_user_id)
) ENGINE=InnoDB;

-- ── 5. 팁 거래 (ADR 0044 — 90/10 분배) ─────────────────────────────
CREATE TABLE IF NOT EXISTS tip_transactions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    from_user_id VARCHAR(255) NOT NULL,
    to_user_id VARCHAR(255) NOT NULL,
    amount_points INT NOT NULL,
    matchmaker_credited INT NOT NULL DEFAULT 0,
    platform_fee INT NOT NULL DEFAULT 0,
    reason VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_tip_from (from_user_id, created_at),
    INDEX idx_tip_to (to_user_id, created_at)
) ENGINE=InnoDB;

-- ── 6. 운영자 수동 충전 (감사 로그) ────────────────────────────────
CREATE TABLE IF NOT EXISTS admin_billing_grants (
    id BINARY(16) NOT NULL,
    recipient_user_id VARCHAR(255) NOT NULL,
    granter_admin_user_id VARCHAR(255) NOT NULL,
    amount_points INT NOT NULL,
    grant_type VARCHAR(16) NOT NULL,
    valid_days INT,
    reason VARCHAR(200) NOT NULL,
    granted_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_grant_recipient (recipient_user_id, granted_at),
    INDEX idx_grant_admin (granter_admin_user_id, granted_at)
) ENGINE=InnoDB;

-- ── 7. AI 추천 구독 패스 (ADR 0025/0044) ──────────────────────────
CREATE TABLE IF NOT EXISTS ai_pass_subscriptions (
    id BINARY(16) NOT NULL,
    user_id BINARY(16) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ai_pass_user (user_id),
    INDEX idx_ai_pass_expires (expires_at)
) ENGINE=InnoDB;

-- ── 8. LLM audit log (ADR 0047 §A) ────────────────────────────────
CREATE TABLE IF NOT EXISTS llm_usage_logs (
    id BINARY(16) NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    purpose VARCHAR(32) NOT NULL,
    model VARCHAR(32) NOT NULL,
    input_tokens INT NOT NULL DEFAULT 0,
    output_tokens INT NOT NULL DEFAULT 0,
    cost_won INT NOT NULL DEFAULT 0,
    outcome VARCHAR(16) NOT NULL,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    error VARCHAR(200),
    input_hash VARCHAR(64),
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_llm_usage_user (user_id),
    INDEX idx_llm_usage_created (created_at),
    INDEX idx_llm_usage_outcome (outcome)
) ENGINE=InnoDB;

-- ── 9. LLM 프로필 생성 캐시 (ADR 0047 §A) ────────────────────────
CREATE TABLE IF NOT EXISTS profile_generation_cache (
    input_hash VARCHAR(64) NOT NULL,
    response_json TEXT NOT NULL,
    model VARCHAR(32) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    hit_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (input_hash)
) ENGINE=InnoDB;

-- ── 10. 팔레트픽 벡터 임베딩 (ADR 0047 §B.1) ──────────────────────
CREATE TABLE IF NOT EXISTS profile_embeddings (
    user_id BINARY(16) NOT NULL,
    intro_embedding LONGBLOB NOT NULL,
    ideal_embedding LONGBLOB NOT NULL,
    model VARCHAR(32) NOT NULL,
    intro_hash VARCHAR(64) NOT NULL,
    ideal_hash VARCHAR(64) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB;

-- ── 11. 팔레트픽 LLM 매칭 분석 캐시 (ADR 0047 §B.3) ───────────────
CREATE TABLE IF NOT EXISTS palettepick_compatibility_analyses (
    id BINARY(16) NOT NULL,
    viewer_user_id BINARY(16) NOT NULL,
    candidate_user_id BINARY(16) NOT NULL,
    inputs_hash VARCHAR(64) NOT NULL,
    score_deterministic INT NOT NULL DEFAULT 0,
    summary_json TEXT NOT NULL,
    model_version VARCHAR(32) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY idx_compat_pair (viewer_user_id, candidate_user_id),
    INDEX idx_compat_viewer (viewer_user_id),
    INDEX idx_compat_updated (updated_at)
) ENGINE=InnoDB;

-- ── 12. 주선자 누지 (ADR 0020) ────────────────────────────────────
CREATE TABLE IF NOT EXISTS matchmaker_nudges (
    id BINARY(16) NOT NULL,
    matchmaker_user_id BINARY(16) NOT NULL,
    from_user_id BINARY(16) NOT NULL,
    to_user_id BINARY(16) NOT NULL,
    message TEXT,
    points_spent INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    proposed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_nudge_matchmaker (matchmaker_user_id, proposed_at)
) ENGINE=InnoDB;

-- ── 13. 만남 후 사적 피드백 (ADR 0050) ────────────────────────────
CREATE TABLE IF NOT EXISTS post_match_feedbacks (
    id BINARY(16) NOT NULL,
    request_id BINARY(16) NOT NULL,
    matchmaker_user_id BINARY(16) NOT NULL,
    author_user_id BINARY(16) NOT NULL,
    counterpart_user_id BINARY(16) NOT NULL,
    met_status VARCHAR(16) NOT NULL,
    sentiment VARCHAR(16) NOT NULL,
    message TEXT,
    want_to_meet_again BIT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY idx_pmf_request_author (request_id, author_user_id),
    INDEX idx_pmf_matchmaker (matchmaker_user_id, created_at),
    INDEX idx_pmf_counterpart (counterpart_user_id)
) ENGINE=InnoDB;

-- ── 14. 만남 피드백 설문 (ADR 0051) — '다시 만나고 싶나요?' → 종결 판단 ──────
CREATE TABLE IF NOT EXISTS meeting_feedbacks (
    id BINARY(16) NOT NULL,
    request_id BINARY(16) NOT NULL,
    user_id VARCHAR(36) NOT NULL,
    intent VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY idx_meetfb_request_user (request_id, user_id),
    INDEX idx_meetfb_request (request_id)
) ENGINE=InnoDB;

-- ============================================================================
-- 컬럼 추가 — MySQL ALTER COLUMN 은 IF NOT EXISTS 미지원.
-- 이미 존재 시 ALTER 가 실패하지만 spring.sql.init.continue-on-error=true 라
-- 부팅은 계속 진행. 첫 적용 후 두 번째 부팅부터는 ALTER 가 에러 로그를 1줄씩 남김.
-- (운영 안정성 > 로그 깔끔함 트레이드오프 — 베타 단계)
-- ============================================================================

-- users — ADR 0006 (role) · ADR 0008 (status) — 초기 schema-mysql.sql 후 추가된 컬럼.
-- prod 는 CREATE TABLE IF NOT EXISTS 로 인해 기존 users 테이블 재정의되지 않아 한 번도 ALTER 안 됨.
-- → admin seed 시 SELECT role 폭발 (#34 deploy 후 발견).
ALTER TABLE users ADD COLUMN role ENUM('USER','ADMIN') NOT NULL DEFAULT 'USER';
ALTER TABLE users ADD COLUMN status ENUM('ACTIVE','SUSPENDED','DORMANT') NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE users ADD COLUMN status_reason VARCHAR(500);
ALTER TABLE users ADD COLUMN status_updated_at DATETIME(6);
ALTER TABLE users ADD COLUMN status_updated_by BINARY(16);

-- daily_recommendations — ADR 0011 (운영자 override) + ADR 0047 §B.4 (variant)
-- override_reason 은 schema-mysql.sql 에 있으나 overridden_by/at 는 초기 버전 prod 에 누락 가능.
ALTER TABLE daily_recommendations ADD COLUMN overridden_by BINARY(16);
ALTER TABLE daily_recommendations ADD COLUMN overridden_at DATETIME(6);
ALTER TABLE daily_recommendations ADD COLUMN variant VARCHAR(32);

-- payment_transactions 추가 컬럼 (provider / provider_receipt_id / status / refunded_at)
ALTER TABLE payment_transactions ADD COLUMN provider VARCHAR(16) NOT NULL DEFAULT 'MOCK';
ALTER TABLE payment_transactions ADD COLUMN provider_receipt_id VARCHAR(200);
ALTER TABLE payment_transactions ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'APPROVED';
ALTER TABLE payment_transactions ADD COLUMN refunded_at DATETIME(6);

-- profiles — ADR 0026/0035/0037 (color 분석 영속화) + DA-001 (이상형 범위) + DA-002 (position)
-- prod profiles 테이블이 초기 schema-mysql.sql 후 ALTER 안 됨 → 사진 추가/프로필 조회 시
-- SELECT color_ideal_type_insight 폭발 (#38 deploy 후 발견).
ALTER TABLE profiles ADD COLUMN color_reasoning TEXT;
ALTER TABLE profiles ADD COLUMN color_personality_summary TEXT;
ALTER TABLE profiles ADD COLUMN color_ideal_type_insight TEXT;
ALTER TABLE profiles ADD COLUMN color_strengths TEXT;
ALTER TABLE profiles ADD COLUMN details_visible_to_friends BIT;
ALTER TABLE profiles ADD COLUMN ideal_age_min INT;
ALTER TABLE profiles ADD COLUMN ideal_age_max INT;
ALTER TABLE profiles ADD COLUMN ideal_height_min INT;
ALTER TABLE profiles ADD COLUMN ideal_height_max INT;
ALTER TABLE profiles ADD COLUMN position VARCHAR(80);
-- 콜드스타트 공개 발견 풀 노출 opt-in (ADR 0072) — 기본 TRUE(초기 풀 유동성).
ALTER TABLE profiles ADD COLUMN public_discoverable BIT DEFAULT b'1';

-- profile_photos / profile_videos — s3_key (S3 스토리지 키). 엔티티는 NOT NULL 이나
-- 기존 row 보호 위해 DB 레벨은 nullable 로 추가 (신규 insert 는 항상 값 제공).
ALTER TABLE profile_photos ADD COLUMN s3_key VARCHAR(500);
ALTER TABLE profile_videos ADD COLUMN s3_key VARCHAR(500);

-- matchmaking_requests — ADR 0012 운영자 매칭 풀 (강제 변경 + 메모)
ALTER TABLE matchmaking_requests ADD COLUMN admin_note TEXT;
ALTER TABLE matchmaking_requests ADD COLUMN admin_last_updated_at DATETIME(6);
ALTER TABLE matchmaking_requests ADD COLUMN admin_last_updated_by BINARY(16);

-- matchmaking_requests — 차감 물감 기록 (거절·만료 환불). 기존 row 는 0.
ALTER TABLE matchmaking_requests
    ADD COLUMN points_charged INT NOT NULL DEFAULT 0;

-- ── 15. 운영자 승인 게이팅 (ADR 0054) ──────────────────────────────────────
-- users.status enum 에 PENDING_APPROVAL / REJECTED 추가. MODIFY 는 idempotent.
-- 기존 row 는 ACTIVE 유지 (= 자동 승인). 신규 가입자만 프로필 완성 시 PENDING_APPROVAL.
ALTER TABLE users
    MODIFY status enum ('ACTIVE','PENDING_APPROVAL','REJECTED','SUSPENDED','DORMANT')
    NOT NULL DEFAULT 'ACTIVE';

-- ── 16. AI 인터뷰 질문 어드민 관리 (ADR 0055) ──────────────────────────────
-- 기존 하드코딩 질문을 DB 로 이관. 최초 부팅 시 InterviewQuestionSeeder 가 기본 9개 시드.
CREATE TABLE IF NOT EXISTS interview_questions (
    id            BINARY(16)   NOT NULL,
    question_key  VARCHAR(50)  NOT NULL,
    display_order INT          NOT NULL,
    category      VARCHAR(50)  NOT NULL,
    question      VARCHAR(500) NOT NULL,
    hint          VARCHAR(500),
    input_type    VARCHAR(20)  NOT NULL,
    chips         TEXT,
    active        BIT(1)       NOT NULL DEFAULT b'1',
    created_at    DATETIME(6)  NOT NULL,
    updated_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_iq_question_key (question_key),
    KEY idx_iq_order (display_order)
) ENGINE=InnoDB;

-- ── 17. 온보딩 칩 옵션 어드민 관리 (ADR 0057) ──────────────────────────────
-- 취향/서술형 칩(체형·관심사·성격·데이트·가치·종교·외모상·딜브레이커·흡연/음주)을 코드 테이블로.
-- 부팅 시 FieldOptionSeeder 가 현행 enum/칩 값으로 시드. soft-delete(active=false) 로 하위호환.
CREATE TABLE IF NOT EXISTS field_options (
    id            BINARY(16)   NOT NULL,
    set_key       VARCHAR(40)  NOT NULL,
    code          VARCHAR(80)  NOT NULL,
    label         VARCHAR(80)  NOT NULL,
    display_order INT          NOT NULL,
    gender        VARCHAR(10),
    active        BIT(1)       NOT NULL DEFAULT b'1',
    created_at    DATETIME(6)  NOT NULL,
    updated_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_fo_set_order (set_key, display_order)
) ENGINE=InnoDB;

-- 단일 칩 컬럼을 enum 제약 없는 varchar(40)로 (어드민 신규 코드 길이 여유). MODIFY 는 idempotent.
ALTER TABLE profiles MODIFY body_type VARCHAR(40);
ALTER TABLE profiles MODIFY smoking   VARCHAR(40);
ALTER TABLE profiles MODIFY drinking  VARCHAR(40);
ALTER TABLE profiles MODIFY religion  VARCHAR(40);

-- ── 18. 온보딩 필드 메타 어드민 관리 (ADR 0058, schema-driven onboarding) ─────
-- 회원가입 프로필 화면의 필드/섹션/순서/라벨/힌트/위젯/필수 여부를 코드 테이블로.
-- 부팅 시 OnboardingFieldSeeder 가 현행 3개 화면 필드로 시드. 칩 선택지는 field_options(17) 참조.
CREATE TABLE IF NOT EXISTS onboarding_fields (
    id             BINARY(16)   NOT NULL,
    field_key      VARCHAR(50)  NOT NULL,
    section        VARCHAR(30)  NOT NULL,
    section_order  INT          NOT NULL,
    field_order    INT          NOT NULL,
    label          VARCHAR(200) NOT NULL,
    hint           VARCHAR(500),
    input_type     VARCHAR(30)  NOT NULL,
    option_set_key VARCHAR(40),
    required       BIT(1)       NOT NULL DEFAULT b'0',
    config         TEXT,
    active         BIT(1)       NOT NULL DEFAULT b'1',
    created_at     DATETIME(6)  NOT NULL,
    updated_at     DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_of_field_key (field_key),
    KEY idx_of_order (section_order, field_order)
) ENGINE=InnoDB;

-- ── 19. AI 인터뷰 중복 문항 비활성화 (온보딩 UX) ──────────────────────────────
-- job(직업)은 basicInfo, date/loveValue/attractedTo 는 idealType 칩과 의미 중복 →
-- 자유서술 직후 같은 걸 칩으로 또 고르던 피로 제거. 색 분석 신호는 idealType 데이터로 보존.
-- 답변 데이터는 보존하고 질문만 숨김(active=0). idempotent.
UPDATE interview_questions SET active = b'0'
WHERE question_key IN ('job', 'date', 'loveValue', 'attractedTo');

-- ── 20. AI 인터뷰 질문 이모지 제거 (온보딩 톤 정리) ──────────────────────────
-- 이미 시드된 prod 질문 텍스트의 끝 이모지 제거. idempotent (이모지 없으면 동일 텍스트로 no-op).
UPDATE interview_questions SET question = '주말엔 주로 뭐 하시나요?'              WHERE question_key = 'weekend';
UPDATE interview_questions SET question = '친구들이 당신을 어떻게 표현하나요?'    WHERE question_key = 'personality';
UPDATE interview_questions SET question = '요즘 빠져있는 게 있나요?'              WHERE question_key = 'passion';
UPDATE interview_questions SET question = '어떤 순간에 가장 행복하세요?'          WHERE question_key = 'happiness';
UPDATE interview_questions SET question = '나의 인생 좌우명이나 요즘 마음에 두는 말은?' WHERE question_key = 'motto';

-- ── 21. 사진별 반려 (ADR 0060) ──────────────────────────────────────────────
-- 운영자가 프로필 반려 시 특정 사진을 콕 집어 재촬영 요청. 기존 row 는 false(미반려).
-- 재제출 시 초기화. NOT NULL DEFAULT 0 — 기존 사진 보호.
ALTER TABLE profile_photos ADD COLUMN rejected BIT(1) NOT NULL DEFAULT b'0';

-- ── 22. 중요 가치 옵션 리프레이밍 (온보딩 콘텐츠 리프레시) ────────────────────
-- 스펙(외모·학력·집안·직업·경제력) 중심 → 라이프스타일·가치 핏 중심. 브랜드 정합성.
-- 기존 코드는 soft-delete(active=0) 로 과거 프로필 라벨 해석 보존. 신규 코드는 한글(code=label).
-- field_options 에 (set_key,code) UNIQUE 없음 → INSERT ... WHERE NOT EXISTS 로 idempotent.
UPDATE field_options SET active = b'0'
WHERE set_key = 'importantValue'
  AND code IN ('PERSONALITY','APPEARANCE','EDUCATION','CAREER','FAMILY','JOB','WEALTH','VALUES');

INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '가치관', '가치관', 0, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='가치관');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '성격·성향', '성격·성향', 1, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='성격·성향');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '라이프스타일 핏', '라이프스타일 핏', 2, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='라이프스타일 핏');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '대화 코드', '대화 코드', 3, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='대화 코드');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '유머 코드', '유머 코드', 4, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='유머 코드');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '정서적 안정', '정서적 안정', 5, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='정서적 안정');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '취향·관심사', '취향·관심사', 6, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='취향·관심사');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'importantValue', '가족관', '가족관', 7, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='importantValue' AND code='가족관');

-- ── 23. AI 인터뷰 'weekend' 자유서술 → 칩 (첫 화면 타이핑 피로 완화) ──────────
-- 인터뷰 1번 문항을 탭형 칩으로. chips 는 '\n' join (시더와 동일). idempotent.
UPDATE interview_questions
SET input_type = 'chips',
    hint = '해당하는 걸 골라주세요 (여러 개 선택 가능)',
    chips = '운동\n카페\n맛집\n여행\n넷플릭스\n전시·공연\n게임\n자기계발\n친구 만남\n드라이브'
WHERE question_key = 'weekend';

-- ── 24. 성격 어휘 통일 (자기소개 칩 ↔ 이상형 옵션 동일 세트, 매칭 정합성) ──────
-- 인터뷰 personality 칩 + field_options personality 를 통합 12종으로.
UPDATE interview_questions
SET chips = '다정한\n유머있는\n차분한\n열정적인\n지적인\n섬세한\n긍정적인\n솔직한\n활발한\n신중한\n배려심많은\n자유로운'
WHERE question_key = 'personality';

UPDATE field_options SET active = b'0'
WHERE set_key = 'personality' AND code IN ('적극적인','독립적인');

INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'personality', '열정적인', '열정적인', 10, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='personality' AND code='열정적인');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'personality', '긍정적인', '긍정적인', 11, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='personality' AND code='긍정적인');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'personality', '신중한', '신중한', 12, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='personality' AND code='신중한');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'personality', '자유로운', '자유로운', 13, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='personality' AND code='자유로운');

-- ── 25. 내 색 심층 리포트 잠금 해제 플래그 (ADR 0069) ──────────────
-- 물감/광고로 1회 해제 시 영구 공개. continue-on-error=true 라 재적재 시 중복 컬럼 에러는 무시됨.
ALTER TABLE user_ticket_balances ADD COLUMN report_unlocked BIT(1) NOT NULL DEFAULT b'0';

-- ── 26. 프리미엄 팔레트 분석 리포트 캐시 (ADR 0070) ──────────────
-- 유저당 1행. 같은 프로필이면 LLM 재호출 없이 보관본 반환, 프로필 변경 시 input_hash 로 갱신.
CREATE TABLE IF NOT EXISTS color_report_cache (
    user_id      VARCHAR(64)  NOT NULL,
    input_hash   VARCHAR(64)  NOT NULL,
    report_json  TEXT         NOT NULL,
    model        VARCHAR(32)  NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    updated_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB;

-- ── 27. 데이트 선호 세분화 + 이상형 외모상 확장 (온보딩 콘텐츠 리프레시) ────────────
-- datePreference: 추상 4분류(액티브/실내/문화/자연)는 변별력 없음 → 구체 종류 다중선택으로.
--   기존 코드는 soft-delete(active=0)로 과거 프로필 라벨 해석 보존. (set_key,code) UNIQUE 없음 → INSERT ... WHERE NOT EXISTS 멱등.
UPDATE field_options SET active = b'0'
WHERE set_key = 'datePreference' AND code IN ('ACTIVE','INDOOR','CULTURE','NATURE');

INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'FOOD', '맛집 투어', 0, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='FOOD');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'CAFE', '카페·디저트', 1, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='CAFE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'ACTIVITY', '액티비티·운동', 2, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='ACTIVITY');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'TRAVEL', '여행·드라이브', 3, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='TRAVEL');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'EXHIBITION', '전시·공연', 4, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='EXHIBITION');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'MOVIE', '영화·넷플릭스', 5, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='MOVIE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'HOME', '집 데이트', 6, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='HOME');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'WALK', '산책·피크닉', 7, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='WALK');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'DRINK', '술 한잔', 8, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='DRINK');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'datePreference', 'FESTIVAL', '페스티벌·팝업', 9, NULL, b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='datePreference' AND code='FESTIVAL');

-- appearanceStyle: 동물상 + 분위기상 확장. (set_key,code,gender) 로 멱등 — 같은 code 가 성별별로 별도 행.
-- 혼동되던 '상견례입구컷상'(부정적) → '상견례 프리패스상'(긍정) 으로 라벨 정정.
UPDATE field_options SET label = '상견례 프리패스상'
WHERE set_key = 'appearanceStyle' AND code = 'MOTHER_IN_LAW_APPROVED';

INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'BEAR', '곰상', 10, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='BEAR' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'HAMSTER', '햄스터상', 11, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='HAMSTER' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'DINOSAUR', '공룡상', 12, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='DINOSAUR' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'INNOCENT', '청순상', 13, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='INNOCENT' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'CHIC', '시크상', 14, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='CHIC' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'BAGEL', '베이글상', 15, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='BAGEL' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'DOLL', '인형상', 16, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='DOLL' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'HARMLESS', '무해상', 17, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='HARMLESS' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'FRESH', '청량상', 18, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='FRESH' AND gender='FEMALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'ANNOUNCER', '아나운서상', 19, 'FEMALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='ANNOUNCER' AND gender='FEMALE');

INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'WOLF', '늑대상', 10, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='WOLF' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'BEAR', '곰상', 11, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='BEAR' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'HAMSTER', '햄스터상', 12, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='HAMSTER' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'WARM', '훈남상', 13, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='WARM' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'DANDY', '댄디상', 14, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='DANDY' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'BEAST', '짐승상', 15, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='BEAST' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'ANNOUNCER', '아나운서상', 16, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='ANNOUNCER' AND gender='MALE');
INSERT INTO field_options (id, set_key, code, label, display_order, gender, active, created_at, updated_at)
SELECT UNHEX(REPLACE(UUID(),'-','')), 'appearanceStyle', 'MOTHER_IN_LAW_APPROVED', '상견례 프리패스상', 17, 'MALE', b'1', NOW(6), NOW(6)
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM field_options WHERE set_key='appearanceStyle' AND code='MOTHER_IN_LAW_APPROVED' AND gender='MALE');

-- ── 28. 팔레트픽 후보 출처 태깅 (CS-010, ADR 0072) ──────────────────────────
-- 추천이 지인망(ACQUAINTANCE)에서 왔는지 공개 발견 풀(PUBLIC)에서 왔는지 기록 →
-- 어드민 메트릭에서 콜드스타트 공개 풀이 실제로 신규 유저를 태우고 있는지 관측.
-- DailyRecommendationEntity.source(AUTO/ADMIN_*)와는 다른 축(결정 주체 vs 후보 티어). 재적재 시 중복 컬럼 에러는 continue-on-error 로 무시.
ALTER TABLE daily_recommendations ADD COLUMN candidate_source VARCHAR(16);

-- ── 29. 팔레트픽 야간 배치 실행 기록 (ADR 0047 §B.3 운영 관측) ────────────────
-- 배치가 매일 돌지만 결과가 로그로만 남아 어드민에서 볼 수 없던 문제 → 실행 요약 영속화.
-- AdminPalettePickBatchScreen 이 본 테이블을 조회 (활성유저·처리·호출·실패·소요·에러샘플).
-- 재적재 시 기존 테이블 에러는 continue-on-error 로 무시.
CREATE TABLE IF NOT EXISTS palette_pick_batch_runs (
    id BINARY(16) NOT NULL,
    run_date VARCHAR(10) NOT NULL,
    trigger_type VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    active_users INTEGER NOT NULL,
    viewers_processed INTEGER NOT NULL,
    llm_calls INTEGER NOT NULL,
    failures INTEGER NOT NULL,
    hit_call_cap BIT NOT NULL,
    error_sample VARCHAR(500),
    PRIMARY KEY (id),
    INDEX idx_ppbatch_started (started_at),
    INDEX idx_ppbatch_run_date (run_date)
) ENGINE=InnoDB;

-- ── 30. 근무지(선택) 컬럼 추가 — 고향(hometown) 대체 ──────────────────────────
-- 거주지역(sido/sigungu) 유지 + 근무지(work_sido/work_sigungu) 추가. 고향 필드는
-- 코드에서 미사용 처리(orphan). 재적재 시 기존 컬럼 에러는 continue-on-error 로 무시.
ALTER TABLE profiles ADD COLUMN work_sido VARCHAR(50);
ALTER TABLE profiles ADD COLUMN work_sigungu VARCHAR(50);

-- ── 31. 인앱 채팅 메시지 (ADR 0066) ─────────────────────────────────────────
CREATE TABLE IF NOT EXISTS chat_messages (
    id BINARY(16) NOT NULL,
    request_id BINARY(16) NOT NULL,
    sender_id VARCHAR(36) NOT NULL,
    body TEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    read_at DATETIME(6),
    PRIMARY KEY (id),
    INDEX idx_chat_msg_request (request_id, created_at),
    INDEX idx_chat_msg_request_sender (request_id, sender_id)
) ENGINE=InnoDB;

-- ── 32. 친구 보증 칩/한마디 (L0 원탭 · L1 preset · L2 optional message) ──────
-- 재적재 시 기존 컬럼 에러는 continue-on-error 로 무시.
ALTER TABLE vouches ADD COLUMN preset_key VARCHAR(32);
ALTER TABLE vouches ADD COLUMN message VARCHAR(50);

-- ── 33. 일일 질문 답변 (홈 ‘오늘’ 리텐션) ───────────────────────────────────
CREATE TABLE IF NOT EXISTS daily_answers (
    id BINARY(16) NOT NULL,
    user_id VARCHAR(36) NOT NULL,
    answer_date DATE NOT NULL,
    question_id VARCHAR(64) NOT NULL,
    answer_text VARCHAR(120) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_daily_answer_user_date (user_id, answer_date),
    INDEX idx_daily_answer_user (user_id)
) ENGINE=InnoDB;

-- ── 34. 연결 제안(Nudge) 당사자 응답 ────────────────────────────────────────
-- 제안이 저장만 되고 수신자에게 도달하지 않던 문제 수정. 양쪽 응답을 각각 기록해
-- 둘 다 수락하면 BOTH_ACCEPTED 로 전이한다. 재적재 시 기존 컬럼 에러는 continue-on-error 로 무시.
ALTER TABLE matchmaker_nudges ADD COLUMN from_accepted BIT(1);
ALTER TABLE matchmaker_nudges ADD COLUMN to_accepted BIT(1);
