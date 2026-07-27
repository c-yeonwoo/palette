-- 소개 요청 생성 시 실제 차감 물감. 거절·만료 환불 기준으로 사용.
ALTER TABLE matchmaking_requests
    ADD COLUMN points_charged INT NOT NULL DEFAULT 0;
