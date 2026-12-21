-- =============================================
-- 2026-12-21 advisor 도구 섀도(LLM_TOOLS) 기록 테이블 (기존 운영 DB 전용, 재실행 안전)
-- 신규 설치는 db/advisor-schema.sql 로 충분하다. 기존 DB 에서 이 파일은
--   (1) tb_advisor_tool_call 을 만든다 — 판단 LLM 의 도구 호출 인자·응답 전문(재현용). run 이 지워지면 함께 지운다(tb_advisor_prompt_input 과 같은 FK)
--   (2) 판단 헤더의 variant·diff_json 주석에 LLM_TOOLS 를 더한다(variant 는 VARCHAR(20) 라 컬럼 변경 없음)
-- 적용 순서: 이 SQL → 앱 배포 (도구 섀도는 advisor.shadow.tools.enabled 가 켜져야 돈다 — 기본 꺼짐)
-- 적용: psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261221_02_advisor_tool_call.sql
-- 확인: SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'pk_advisor_tool_call';   -- PRIMARY KEY (run_id, variant, seq)
--       SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_advisor_tool_call_created';            -- 1행, (created_at)
--       SELECT COUNT(*) FROM tb_advisor_tool_call;                                                     -- 0 (도구 섀도를 켜기 전)
-- =============================================

-- (1) 도구 호출 기록
CREATE TABLE IF NOT EXISTS tb_advisor_tool_call
(
    run_id      BIGINT         NOT NULL REFERENCES tb_advisor_run (run_id) ON DELETE CASCADE,
    variant     VARCHAR(20)    NOT NULL,
    seq         INTEGER        NOT NULL,
    tool_name   VARCHAR(60)    NOT NULL,
    args_json   JSONB                   DEFAULT NULL,
    result_json JSONB                   DEFAULT NULL,
    error_code  VARCHAR(40)             DEFAULT NULL,
    latency_ms  INTEGER                 DEFAULT NULL,
    created_at  TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_advisor_tool_call PRIMARY KEY (run_id, variant, seq)
);

COMMENT ON TABLE  tb_advisor_tool_call             IS '판단 LLM 의 도구 호출 인자·응답 전문 (재현용, LLM_TOOLS 섀도 2026-12-21). 호출 1건 = 1행';
COMMENT ON COLUMN tb_advisor_tool_call.run_id      IS '도구를 부른 run';
COMMENT ON COLUMN tb_advisor_tool_call.variant     IS '판단 변형 (AdviceVariant, 현재 LLM_TOOLS)';
COMMENT ON COLUMN tb_advisor_tool_call.seq         IS '같은 run·변형 안의 호출 순번 (1부터)';
COMMENT ON COLUMN tb_advisor_tool_call.tool_name   IS '도구 이름 (advisor.shadow.tools.names: marketStats | corporateEvents | investOpinions | loanTransactions)';
COMMENT ON COLUMN tb_advisor_tool_call.args_json   IS '모델이 보낸 도구 인자 원문';
COMMENT ON COLUMN tb_advisor_tool_call.result_json IS '도구가 모델에 돌려준 응답 전문. 실패하면 NULL 이고 사유는 error_code';
COMMENT ON COLUMN tb_advisor_tool_call.error_code  IS '실패 코드 (호출 한도·마감 초과·KIS 오류 등). 성공이면 NULL';
COMMENT ON COLUMN tb_advisor_tool_call.latency_ms  IS '도구 실행 소요 (ms)';
COMMENT ON COLUMN tb_advisor_tool_call.created_at  IS '생성일시';

CREATE INDEX IF NOT EXISTS idx_advisor_tool_call_created ON tb_advisor_tool_call (created_at);

-- (2) 판단 헤더 주석
COMMENT ON COLUMN tb_advisor_advice.variant            IS '변형: LIVE 발행본 | QUANT_TOPN 정량 top-N 섀도(LLM 없음) | QUANT_TOPN_BROAD 픽 유니버스 제한 없는 정량 섀도 | LLM_NOMEM 메모리 없는 LLM 섀도 | LLM_NONEWS 뉴스 없는 LLM 섀도 | LLM_TOOLS 도구를 쓰는 LLM 제외 판단 섀도(2026-12-21, 남긴 후보 = LONG 0.55 픽·뺀 후보 = diff_json.drop)';
COMMENT ON COLUMN tb_advisor_advice.diff_json          IS '아침 재판정의 저녁 대비 조치 {parentAdviceId, keep:[{ticker,reason}], add:[…], drop:[{ticker,reason,direction,conviction}], triggers:{gap,sector,caution,any,…}, usDate}. 트리거는 호출 여부가 아니라 사후 분석(트리거일/비트리거일)용. LLM_TOOLS 섀도(2026-12-21)는 drop:[{ticker,reason}] — 도구 판단이 뺀 후보(남긴 후보는 전부 픽)';
