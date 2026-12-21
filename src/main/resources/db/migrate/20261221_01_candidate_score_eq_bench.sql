-- =============================================
-- 2026-12-21 advisor 채점 동일가중 벤치마크 병기 (기존 운영 DB 전용, 재실행 안전)
-- 신규 설치는 db/advisor-schema.sql 로 충분하다. 기존 DB 에서 이 파일은 tb_advisor_candidate_score 맨 뒤에
--   bench_eq_ret  = 기준일 시점(PIT) KOSPI200 구성 종목의 같은 구간(진입일 수정 시가 → 청산일 수정 종가) 수익률 중앙값
--   excess_eq_ret = ret − bench_eq_ret (보고·비교 전용, 학습·IC 는 기존 excess_ret)
-- 두 컬럼을 NULL 허용으로 붙이고 주석을 단다. NULL 기본값 컬럼 추가는 메타데이터 변경이라 테이블 재작성이 없다.
-- 기존 채점 행은 NULL 로 남는다(새 코드의 채점부터 채운다).
-- 적용 순서: 이 SQL → 앱 배포 (새 ScoreWriter 가 두 컬럼에 쓰므로 앱이 먼저 뜨면 채점 저장이 실패한다. 옛 앱은 두 컬럼을 모르므로 먼저 적용해도 무해)
-- 적용: psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261221_01_candidate_score_eq_bench.sql
-- 확인: SELECT column_name, data_type, is_nullable FROM information_schema.columns
--        WHERE table_name = 'tb_advisor_candidate_score' AND column_name IN ('bench_eq_ret', 'excess_eq_ret');   -- 2행, double precision, YES
--
-- 파일 끝의 "선택: 과거 채점 행 채우기" 블록은 기본 적용 범위 밖이다. 전체가 /* */ 주석이라 위 psql -1 -f 로는 실행되지 않는다.
-- 과거 행이 필요할 때 그 블록의 SQL 만 꺼내(컬럼 추가 뒤) 따로 실행한다.
--   - bench_eq_ret 이 NULL 인 행만 채운다. 이미 값이 있는 행(새 코드가 채점한 행·앞선 채우기 결과)은 건드리지 않아 재실행해도 안전하다.
--   - 구성 이력(tb_stock_master_history) 시작 전 기준일은 시점 구성 종목을 알 수 없어 채울 수 없다(대상에서 제외, NULL 유지).
--   - 유효 구성 종목(진입일 시가 > 0·청산일 종가가 있는 종목)이 100 미만이면 NULL 로 둔다.
--     100 은 AdviceScoringService.EQ_BENCH_MIN_MEMBERS 와 같은 값이다 — 상수를 바꾸면 이 블록의 100 도 함께 바꾼다.
--   - 계산 규약(PIT 구성 종목·진입일 수정 시가 → 청산일 수정 종가·구간 현금배당 포함·중앙값)은 AdviceScoringService.CANDIDATE_SQL 의 eq CTE 와 같다.
--   - scored_at 은 바꾸지 않는다(채점 시각은 원래 채점 시각으로 남는다).
--   - 운영 데이터 규모의 소요 시간·잠금 영향은 측정하지 않았다. 판단(기준일 × 호라이즌)마다 구성 종목 가격을 조인하므로 한가한 시간에 실행한다.
-- =============================================

ALTER TABLE tb_advisor_candidate_score ADD COLUMN IF NOT EXISTS bench_eq_ret  DOUBLE PRECISION DEFAULT NULL;
ALTER TABLE tb_advisor_candidate_score ADD COLUMN IF NOT EXISTS excess_eq_ret DOUBLE PRECISION DEFAULT NULL;

COMMENT ON COLUMN tb_advisor_candidate_score.bench_eq_ret    IS '동일가중 벤치마크 수익률 = 기준일 시점(PIT) KOSPI200 구성 종목의 같은 구간(진입일 수정 시가 → 청산일 수정 종가) 수익률 중앙값 (2026-12-21~, 이전 행 NULL)';
COMMENT ON COLUMN tb_advisor_candidate_score.excess_eq_ret   IS 'ret − bench_eq_ret. 보고·비교 전용 — 학습·IC 는 excess_ret (2026-12-21~, 이전 행 NULL)';

-- =============================================
-- 선택: 과거 채점 행 채우기 (기본 적용 범위 밖 — 필요할 때 아래 /* */ 안의 SQL 만 꺼내 실행)
-- 조건·한계는 파일 머리말 참고. 실행 뒤 확인:
--   SELECT COUNT(*) FILTER (WHERE bench_eq_ret IS NOT NULL) AS filled, COUNT(*) AS total FROM tb_advisor_candidate_score;
-- =============================================
/*
WITH cal AS (SELECT trade_date, ROW_NUMBER() OVER (ORDER BY trade_date) AS rn FROM vw_stock_market_calendar),
tgt AS (
    SELECT DISTINCT s.advice_id, s.horizon_days, a.base_date
    FROM tb_advisor_candidate_score s
             JOIN tb_advisor_advice a ON a.advice_id = s.advice_id
    WHERE s.bench_eq_ret IS NULL
      AND a.base_date >= (SELECT MIN(valid_from) FROM tb_stock_master_history)
),
win AS (
    SELECT t.advice_id, t.horizon_days, t.base_date, c1.trade_date AS entry_date, ch.trade_date AS exit_date
    FROM tgt t
             JOIN cal b ON b.trade_date = t.base_date
             JOIN cal c1 ON c1.rn = b.rn + 1
             JOIN cal ch ON ch.rn = b.rn + t.horizon_days
),
bw AS (SELECT DISTINCT base_date, horizon_days, entry_date, exit_date FROM win),
eq AS (
    SELECT bw.base_date, bw.horizon_days,
           CASE WHEN COUNT(r.ret) >= 100 THEN PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY r.ret) END AS bench_eq_ret
    FROM bw
             LEFT JOIN LATERAL (
                 SELECT ex.adj_close / en.adj_open - 1
                        + CASE WHEN en.raw_close > 0 THEN COALESCE(mdiv.cash, 0)::double precision / en.raw_close::double precision ELSE 0 END AS ret
                 FROM tb_stock_master_history mh
                          JOIN vw_stock_daily_price_adj en ON en.ticker = mh.ticker AND en.trade_date = bw.entry_date AND en.adj_open > 0
                          JOIN vw_stock_daily_price_adj ex ON ex.ticker = mh.ticker AND ex.trade_date = bw.exit_date
                          LEFT JOIN LATERAL (SELECT SUM(ca.cash_amount) AS cash FROM tb_stock_corporate_action ca
                                             WHERE ca.ticker = mh.ticker AND ca.action_type = 'DIVIDEND'
                                               AND ca.effective_date > bw.entry_date AND ca.effective_date <= bw.exit_date) mdiv ON TRUE
                 WHERE mh.valid_from <= bw.base_date AND (mh.valid_to IS NULL OR mh.valid_to > bw.base_date) AND mh.is_kospi200
             ) r ON TRUE
    GROUP BY bw.base_date, bw.horizon_days
)
UPDATE tb_advisor_candidate_score s
SET bench_eq_ret  = eq.bench_eq_ret,
    excess_eq_ret = s.ret - eq.bench_eq_ret
FROM win w
         JOIN eq ON eq.base_date = w.base_date AND eq.horizon_days = w.horizon_days
WHERE s.advice_id = w.advice_id AND s.horizon_days = w.horizon_days
  AND s.bench_eq_ret IS NULL
  AND eq.bench_eq_ret IS NOT NULL
;
*/
