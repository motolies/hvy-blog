-- =============================================
-- 2026-12-22 advisor v12 비교 실험 — 섀도 변형 2종·지수 시가 기준 채점의 컬럼 주석 (기존 운영 DB 전용, 재실행 안전)
-- 신규 설치는 db/advisor-schema.sql 로 충분하다. 기존 DB 에서 이 파일은 COMMENT 만 바꾼다(컬럼·제약·데이터 변경 없음)
--   (1) 판단 헤더·프롬프트 입력의 variant 주석에 LLM_AA·LLM_V12 를 더한다(variant 는 VARCHAR(20)·체크 제약 없음)
--   (2) 콜 채점의 subject_type·base_value 주석에 INDEX_OPEN 을 더한다(subject_type 은 VARCHAR(10), INDEX_OPEN 이 정확히 10자)
--   (3) 끝의 주석 블록은 과거 INDEX_OPEN 행 채우기(선택)와 롤백 절차다 — 이 파일을 적용해도 실행되지 않는다
-- 적용 순서: 이 SQL → 앱 배포 (주석뿐이라 순서가 바뀌어도 동작에는 영향 없음. 섀도는 advisor.shadow.v12-enabled 가 켜져야 돈다 — 기본 꺼짐)
-- 적용: psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261222_01_advisor_v12_shadow.sql
-- 확인: SELECT c.table_name, c.column_name, col_description(c.table_name::regclass, c.ordinal_position) FROM information_schema.columns c
--        WHERE (c.table_name, c.column_name) IN (('tb_advisor_advice', 'variant'), ('tb_advisor_prompt_input', 'variant'), ('tb_advisor_call_score', 'subject_type'),
--                                                ('tb_advisor_call_score', 'base_value'));
--       -- 4행, variant 2행에 LLM_AA·LLM_V12, subject_type·base_value 에 INDEX_OPEN
-- =============================================

-- (1) 변형 주석
COMMENT ON COLUMN tb_advisor_advice.variant            IS '변형: LIVE 발행본 | QUANT_TOPN 정량 top-N 섀도(LLM 없음) | QUANT_TOPN_BROAD 픽 유니버스 제한 없는 정량 섀도 | LLM_NOMEM 메모리 없는 LLM 섀도 | LLM_NONEWS 뉴스 없는 LLM 섀도 | LLM_TOOLS 도구를 쓰는 LLM 제외 판단 섀도(2026-12-21, 남긴 후보 = LONG 0.55 픽·뺀 후보 = diff_json.drop) | LLM_AA advice-v11 재실행 A/A 섀도(2026-12-22, AA − LIVE = 표본 잡음) | LLM_V12 advice-v12 프롬프트 섀도(2026-12-22, V12 − AA = 문구 효과)';
COMMENT ON COLUMN tb_advisor_prompt_input.variant        IS 'LIVE | LLM_NOMEM | LLM_NONEWS | LLM_TOOLS | LLM_AA | LLM_V12 (LLM_AA·LLM_V12 는 2026-12-22 부터, LIVE 와 같은 입력). 정량 섀도는 LLM 이 없어 행이 없다';

-- (2) 콜 채점 대상 주석
COMMENT ON COLUMN tb_advisor_call_score.subject_type IS 'INDEX (0001/1001 방향) | SECTOR (주도 섹터) | TREND (추세 지속 버킷, h=20) | TREND_INV (무효화 조기 신호, h=20) | INDEX_OPEN (0001/1001 방향의 진입일 시가 → 청산일 종가 기준 병행 채점, 2026-12-22. INDEX 는 기준일 종가 → 청산일 종가) | MORNING (아침 점검 예상 갭 판정 vs 진입일 시가 갭, h=1)';
COMMENT ON COLUMN tb_advisor_call_score.base_value   IS '기준일 종가 (close-to-close). INDEX_OPEN 은 진입일 시가';

-- (3-a) [선택] 과거 INDEX 행에서 INDEX_OPEN 행 채우기 — 아래 주석을 풀어 따로 실행한다
--   ★ 새 코드 배포 뒤에만 실행한다. 읽기 매퍼가 Enum.valueOf 라 이전 버전은 INDEX_OPEN 행을 읽는 순간 예외가 난다
--   ★ 실행 전에 지수 일봉 시가 분포를 본다 — 0 이하(no_open)는 MISSING 이 되고, 시가 = 종가(open_eq_close)가 많으면 시가가 실제 값이 아닐 수 있다:
--     SELECT index_code, COUNT(*) n, COUNT(*) FILTER (WHERE open_price <= 0) no_open, COUNT(*) FILTER (WHERE open_price = close_price) open_eq_close, MIN(trade_date), MAX(trade_date) FROM tb_stock_index_daily WHERE index_code IN ('0001', '1001') GROUP BY index_code;
--   이미 있는 INDEX_OPEN 행은 건드리지 않는다(ON CONFLICT DO NOTHING — 재실행 안전)
-- WITH cal AS (SELECT trade_date, ROW_NUMBER() OVER (ORDER BY trade_date) AS rn FROM vw_stock_market_calendar),
-- src AS (
--     SELECT c.advice_id, c.subject_code, c.horizon_days, c.stage, c.predicted, c.p_up, c.band,
--            ie.open_price::double precision                               AS base_value,
--            COALESCE(c.exit_value, ix.close_price::double precision)      AS exit_value
--     FROM tb_advisor_call_score c
--              JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
--              JOIN cal b ON b.trade_date = a.base_date
--              JOIN cal c1 ON c1.rn = b.rn + 1
--              JOIN cal ch ON ch.rn = b.rn + c.horizon_days
--              LEFT JOIN tb_stock_index_daily ie ON ie.index_code = c.subject_code AND ie.trade_date = c1.trade_date
--              LEFT JOIN tb_stock_index_daily ix ON ix.index_code = c.subject_code AND ix.trade_date = ch.trade_date
--     WHERE c.subject_type = 'INDEX'
-- ),
-- calc AS (
--     SELECT s.*, CASE WHEN s.base_value > 0 THEN s.exit_value / s.base_value - 1 END AS ret, COALESCE(s.band, 0.005) AS eff_band
--     FROM src s
-- ),
-- dir AS (
--     SELECT k.*, CASE WHEN k.ret IS NULL THEN NULL
--                      WHEN ABS(k.ret) <= k.eff_band THEN 'NEUTRAL'
--                      WHEN k.ret > 0 THEN 'UP' ELSE 'DOWN' END AS actual_dir
--     FROM calc k
-- )
-- INSERT INTO tb_advisor_call_score (advice_id, subject_type, subject_code, horizon_days, stage, status, predicted, p_up, base_value, exit_value,
--                                    actual_ret, bench_ret, band, actual_dir, hit, brier, event_date, scored_at)
-- SELECT d.advice_id, 'INDEX_OPEN', d.subject_code, d.horizon_days, d.stage,
--        CASE WHEN d.ret IS NULL THEN 'MISSING' ELSE 'SCORED' END,
--        d.predicted, d.p_up, d.base_value,
--        CASE WHEN d.ret IS NOT NULL THEN d.exit_value END,
--        d.ret, NULL,
--        CASE WHEN d.ret IS NULL THEN d.band ELSE d.eff_band END,
--        d.actual_dir,
--        d.predicted = d.actual_dir,
--        CASE WHEN d.ret IS NOT NULL THEN
--            POWER(CASE d.predicted WHEN 'UP' THEN COALESCE(d.p_up, 0.5) WHEN 'DOWN' THEN 1 - COALESCE(d.p_up, 0.5) ELSE 0.5 END
--                  - CASE WHEN d.ret > 0 THEN 1 ELSE 0 END, 2) END,
--        NULL, NOW()
-- FROM dir d
-- ON CONFLICT (advice_id, subject_type, subject_code, horizon_days) DO NOTHING;

-- (3-b) 롤백: INDEX_OPEN 을 모르는 이전 버전으로 되돌릴 때는 앱을 멈춘 뒤, 이전 버전을 띄우기 전에 실행한다(같은 Enum.valueOf 이유)
-- DELETE FROM tb_advisor_call_score WHERE subject_type = 'INDEX_OPEN';
--   v12 비교 섀도를 한 번이라도 켰다면 LLM_AA·LLM_V12 판단 행도 같은 문제가 있다 — 이전 버전의 채점(ScoreJob)이 모든 변형의 미채점 판단을 읽다가 예외로 멈춘다.
--   실험 기록(후보·픽·채점 CASCADE)이 사라지므로 필요하면 먼저 백업한다. 섀도만 멈추려면 롤백 없이 ADVISOR_SHADOW_V12_ENABLED=false 로 충분하다
-- DELETE FROM tb_advisor_advice WHERE variant IN ('LLM_AA', 'LLM_V12');
