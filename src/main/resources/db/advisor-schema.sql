-- =============================================
-- AI 시장 판단(advisor) 모듈 테이블 DDL
-- PostgreSQL
-- =============================================
-- 이 프로젝트에는 Flyway 가 없다. 배포 전에 psql 로 수기 적용하고 schema-postgres.sql 과 동기화한다(AdvisorSchemaSyncTest).
-- stock 모듈(tb_stock_*, 22개·다른 접두 0 을 StockDailyPriceWriterPgTest 가 강제)과 분리하기 위해 접두는 tb_advisor_ 이고
-- FK 는 advisor 안에서만 건다 — tb_stock_* 로 FK 를 걸면 수집 재적재·상폐 정리가 판단 이력을 끌고 죽는다. ticker 는 값 참조.
-- 시각 컬럼은 TIMESTAMPTZ(6), 거래일은 KST 영업일 기준 DATE, 가격은 NUMERIC, 파생 지표·수익률은 DOUBLE PRECISION.
-- 설계 원칙(2026-09-13): 픽 레코드 동결(특징·가중치 세트·모델·프롬프트 해시), 수익률은 채점 시 수정주가 뷰로 재계산,
-- 가중치는 전 유니버스 rank-IC 로 학습, 픽 채점은 LLM 부가가치(픽 − 후보군)만 측정.
-- =============================================


-- =============================================
-- 1. 실행 이력 (JPA 엔티티 AdvisorRun)
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_run
(
    run_id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_type          VARCHAR(30)    NOT NULL,
    trigger_type      VARCHAR(20)    NOT NULL,
    status            VARCHAR(20)    NOT NULL,
    base_date         DATE                    DEFAULT NULL,
    model             VARCHAR(80)             DEFAULT NULL,
    prompt_version    VARCHAR(40)             DEFAULT NULL,
    llm_calls         INTEGER        NOT NULL DEFAULT 0,
    prompt_tokens     INTEGER        NOT NULL DEFAULT 0,
    completion_tokens INTEGER        NOT NULL DEFAULT 0,
    reasoning_tokens  INTEGER        NOT NULL DEFAULT 0,
    cached_tokens     INTEGER        NOT NULL DEFAULT 0,
    cost_usd          NUMERIC(12,6)  NOT NULL DEFAULT 0,
    started_at        TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    finished_at       TIMESTAMPTZ(6)          DEFAULT NULL,
    duration_ms       BIGINT                  DEFAULT NULL,
    error_message     TEXT                    DEFAULT NULL,
    metadata_json     JSONB                   DEFAULT NULL,
    created_at        TIMESTAMPTZ(6) NOT NULL,
    created_by        VARCHAR(255)            DEFAULT NULL,
    updated_at        TIMESTAMPTZ(6) NOT NULL,
    updated_by        VARCHAR(255)            DEFAULT NULL
);

COMMENT ON TABLE  tb_advisor_run                   IS 'AI 시장 판단 잡 실행 이력';
COMMENT ON COLUMN tb_advisor_run.run_id            IS '실행 식별자';
COMMENT ON COLUMN tb_advisor_run.job_type          IS '잡 유형: ADVISE | SCORE | INTRADAY | MORNING_CHECK | MORNING_ADVISE | WEEKLY_REVIEW | IC_BACKFILL | ADVISE_ADHOC | ADVISE_H20 | ADVISE_H60 | ADVISE_H180 (AdvisorJobType)';
COMMENT ON COLUMN tb_advisor_run.trigger_type      IS '트리거 출처: SCHEDULER | API | CHAT (AdvisorTriggerType)';
COMMENT ON COLUMN tb_advisor_run.status            IS '상태: RUNNING | SUCCESS | PARTIAL | FAILED | SKIPPED | CANCELED(관리자 취소, 2026-09-13)';
COMMENT ON COLUMN tb_advisor_run.base_date         IS '판단 기준 거래일 (ADVISE·INTRADAY) 또는 채점 기준일';
COMMENT ON COLUMN tb_advisor_run.model             IS '판단에 쓴 모델 ID';
COMMENT ON COLUMN tb_advisor_run.prompt_version    IS '프롬프트 리소스 버전 (advice-v1 등)';
COMMENT ON COLUMN tb_advisor_run.llm_calls         IS 'LLM 호출 횟수 (LIVE + 섀도)';
COMMENT ON COLUMN tb_advisor_run.prompt_tokens     IS '입력 토큰 합계';
COMMENT ON COLUMN tb_advisor_run.completion_tokens IS '출력 토큰 합계 (추론 토큰 포함)';
COMMENT ON COLUMN tb_advisor_run.reasoning_tokens  IS '추론 토큰 합계 (추론 모델만)';
COMMENT ON COLUMN tb_advisor_run.cached_tokens     IS '캐시 적중 입력 토큰 합계';
COMMENT ON COLUMN tb_advisor_run.cost_usd          IS 'advisor.cost 단가로 계산한 비용 (단가 0 이면 0)';
COMMENT ON COLUMN tb_advisor_run.started_at        IS '실행 시작 시각';
COMMENT ON COLUMN tb_advisor_run.finished_at       IS '실행 종료 시각';
COMMENT ON COLUMN tb_advisor_run.duration_ms       IS '소요 시간 (ms)';
COMMENT ON COLUMN tb_advisor_run.error_message     IS '실패 시 오류 메시지';
COMMENT ON COLUMN tb_advisor_run.metadata_json     IS '단계 결과·가드 카운터·경고 등 부가 정보';
COMMENT ON COLUMN tb_advisor_run.created_at        IS '생성일시';
COMMENT ON COLUMN tb_advisor_run.created_by        IS '생성자';
COMMENT ON COLUMN tb_advisor_run.updated_at        IS '수정일시';
COMMENT ON COLUMN tb_advisor_run.updated_by        IS '수정자';

-- 같은 잡은 동시에 하나만 RUNNING (중복 실행 차단의 실제 장치. ShedLock 은 스케줄 경로만 막는다)
CREATE UNIQUE INDEX IF NOT EXISTS uk_advisor_run_running ON tb_advisor_run (job_type) WHERE status = 'RUNNING';
CREATE INDEX IF NOT EXISTS idx_advisor_run_started ON tb_advisor_run (started_at DESC);
CREATE INDEX IF NOT EXISTS idx_advisor_run_job_base ON tb_advisor_run (job_type, base_date DESC);


-- =============================================
-- 2. 시그널 가중치 세트 (이력 = 세트 행, 현재값 = 호라이즌마다 is_active 인 세트 1개)
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_weight_set
(
    weight_set_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    as_of         DATE           NOT NULL,
    window_days   INTEGER        NOT NULL DEFAULT 0,
    n_eff         DOUBLE PRECISION NOT NULL DEFAULT 0,
    source        VARCHAR(20)    NOT NULL,
    is_active     BOOLEAN        NOT NULL DEFAULT FALSE,
    reason        VARCHAR(500)            DEFAULT NULL,
    run_id        BIGINT                  DEFAULT NULL,
    created_at    TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    horizon_days  SMALLINT       NOT NULL DEFAULT 5
);

COMMENT ON TABLE  tb_advisor_weight_set               IS '정량 시그널 가중치 세트. 픽은 그날 쓴 세트 id 를 참조해 재현 가능';
COMMENT ON COLUMN tb_advisor_weight_set.weight_set_id IS '세트 식별자';
COMMENT ON COLUMN tb_advisor_weight_set.as_of         IS '산출 기준일 = IC 창의 마지막 기준일 d (d+h 영업일 수익률이 실현된 마지막 날). 생성 시각(created_at)보다 h 영업일 이상 이르다';
COMMENT ON COLUMN tb_advisor_weight_set.window_days   IS 'IC 집계 창(영업일). 시드는 0';
COMMENT ON COLUMN tb_advisor_weight_set.n_eff         IS '겹침 보정 유효 표본 수 = 창/호라이즌';
COMMENT ON COLUMN tb_advisor_weight_set.source        IS '출처: SEED 초기값 | BACKFILL 사전 추정 | WEEKLY 주간 갱신 | MANUAL 수동 활성';
COMMENT ON COLUMN tb_advisor_weight_set.is_active     IS '스크리닝이 현재 쓰는 세트 (호라이즌마다 하나만 TRUE)';
COMMENT ON COLUMN tb_advisor_weight_set.reason        IS '갱신 사유 요약';
COMMENT ON COLUMN tb_advisor_weight_set.run_id        IS '산출한 run';
COMMENT ON COLUMN tb_advisor_weight_set.created_at    IS '생성일시';
COMMENT ON COLUMN tb_advisor_weight_set.horizon_days  IS '학습 호라이즌(거래일): 5 DAILY | 20 H20 (advisor.horizons learn=true, M5 2026-09-25). 기존 행은 전부 5';

-- 활성 유니크(호라이즌마다 1개, uk_advisor_weight_set_active_horizon)는 파일 끝 M5 블록에서 만든다 — 기존 DB 는 horizon_days 컬럼이 ALTER 로 붙은 뒤여야 한다

CREATE TABLE IF NOT EXISTS tb_advisor_signal_weight
(
    weight_set_id BIGINT           NOT NULL REFERENCES tb_advisor_weight_set (weight_set_id) ON DELETE CASCADE,
    signal_code   VARCHAR(30)      NOT NULL,
    base_weight   DOUBLE PRECISION NOT NULL,
    multiplier    DOUBLE PRECISION NOT NULL DEFAULT 1,
    weight        DOUBLE PRECISION NOT NULL,
    enabled       BOOLEAN          NOT NULL DEFAULT TRUE,
    ic_mean       DOUBLE PRECISION          DEFAULT NULL,
    ic_se         DOUBLE PRECISION          DEFAULT NULL,
    t_stat        DOUBLE PRECISION          DEFAULT NULL,
    n_days        INTEGER                   DEFAULT NULL,
    flagged       BOOLEAN          NOT NULL DEFAULT FALSE,
    note          VARCHAR(300)              DEFAULT NULL,
    CONSTRAINT pk_advisor_signal_weight PRIMARY KEY (weight_set_id, signal_code)
);

COMMENT ON TABLE  tb_advisor_signal_weight               IS '세트 안 시그널별 가중치 (SignalCode)';
COMMENT ON COLUMN tb_advisor_signal_weight.weight_set_id IS '세트 식별자';
COMMENT ON COLUMN tb_advisor_signal_weight.signal_code   IS '시그널 코드 (SignalCode enum, code==상수명)';
COMMENT ON COLUMN tb_advisor_signal_weight.base_weight   IS '사전 가중치 (설계값, SignalCode.baseWeight 와 같다. 점수는 Σw 정규화라 합 1 불필요 — 2026-10-16 RS_INDEX 제외 뒤 활성 합 1.02)';
COMMENT ON COLUMN tb_advisor_signal_weight.multiplier    IS 'IC 축소 추정 배수 clip[ic.multiplier-min, 2.0]. 2026-10-16 이후 세트는 하한 0(음의 IC 는 가중치 0 까지, 부호 반전 없음), 이전 세트는 0.5. 비학습(VALUE_RANK)·IC 없음·비활성 행은 1.0';
COMMENT ON COLUMN tb_advisor_signal_weight.weight        IS '적용 가중치. 2026-10-16 이후 세트: IC 로 검증된 시그널은 base × multiplier 를 그들의 Σbase 로 재정규화, 비학습(VALUE_RANK)·IC 없음은 base 그대로, 표현식 없는 행(RS_INDEX)은 0·비활성. 이전 세트는 활성 전체 Σbase 재정규화';
COMMENT ON COLUMN tb_advisor_signal_weight.enabled       IS '스크리닝 포함 여부 (false 면 점수에서 제외)';
COMMENT ON COLUMN tb_advisor_signal_weight.ic_mean       IS '창 평균 rank-IC';
COMMENT ON COLUMN tb_advisor_signal_weight.ic_se         IS '표준오차 = std / √n_eff';
COMMENT ON COLUMN tb_advisor_signal_weight.t_stat        IS 'ic_mean / ic_se';
COMMENT ON COLUMN tb_advisor_signal_weight.n_days        IS 'IC 를 계산한 영업일 수';
COMMENT ON COLUMN tb_advisor_signal_weight.flagged       IS 'IC 음수(ĪC < 0 또는 t < −2) 등 검토 필요 표시. 부호는 뒤집지 않고 배수 하한까지만 내린다';
COMMENT ON COLUMN tb_advisor_signal_weight.note          IS '비고';


-- =============================================
-- 3. 추천 헤더 · 후보 · 픽
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_advice
(
    advice_id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id             BIGINT         NOT NULL REFERENCES tb_advisor_run (run_id),
    base_date          DATE           NOT NULL,
    advice_kind        VARCHAR(20)    NOT NULL DEFAULT 'DAILY',
    variant            VARCHAR(20)    NOT NULL DEFAULT 'LIVE',
    horizon_days       SMALLINT       NOT NULL DEFAULT 5,
    regime_code        VARCHAR(20)             DEFAULT NULL,
    kospi_dir          VARCHAR(10)             DEFAULT NULL,
    kosdaq_dir         VARCHAR(10)             DEFAULT NULL,
    p_up               DOUBLE PRECISION        DEFAULT NULL,
    regime_rationale   VARCHAR(1000)           DEFAULT NULL,
    leading_sectors    JSONB                   DEFAULT NULL,
    summary            VARCHAR(1000)           DEFAULT NULL,
    trend_kospi        VARCHAR(20)             DEFAULT NULL,
    trend_kosdaq       VARCHAR(20)             DEFAULT NULL,
    trend_json         JSONB                   DEFAULT NULL,
    outlook_json       JSONB                   DEFAULT NULL,
    data_as_of_json    JSONB                   DEFAULT NULL,
    entry_date         DATE                    DEFAULT NULL,
    exit_date          DATE                    DEFAULT NULL,
    news_ids           JSONB                   DEFAULT NULL,
    prompt_version     VARCHAR(40)             DEFAULT NULL,
    model              VARCHAR(80)             DEFAULT NULL,
    system_fingerprint VARCHAR(80)             DEFAULT NULL,
    weight_set_id      BIGINT                  DEFAULT NULL REFERENCES tb_advisor_weight_set (weight_set_id),
    active_lesson_ids  JSONB                   DEFAULT NULL,
    data_quality       VARCHAR(20)    NOT NULL DEFAULT 'OK',
    guard_json         JSONB                   DEFAULT NULL,
    memory_json        JSONB                   DEFAULT NULL,
    published_at       TIMESTAMPTZ(6)          DEFAULT NULL,
    created_at         TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    parent_advice_id   BIGINT                  DEFAULT NULL,
    diff_json          JSONB                   DEFAULT NULL,
    regime_json        JSONB                   DEFAULT NULL,
    CONSTRAINT uk_advisor_advice UNIQUE (base_date, advice_kind, variant)
);

COMMENT ON TABLE  tb_advisor_advice                    IS '일일 판단 헤더 (시장 국면·주도 섹터). 종목은 tb_advisor_pick';
COMMENT ON COLUMN tb_advisor_advice.advice_id          IS '판단 식별자';
COMMENT ON COLUMN tb_advisor_advice.run_id             IS '생성한 run';
COMMENT ON COLUMN tb_advisor_advice.base_date          IS '판단 기준 거래일 (특징은 이 날짜 이하만 사용)';
COMMENT ON COLUMN tb_advisor_advice.advice_kind        IS '판단 종류: DAILY 19:30 일일 | MORNING 07:40 아침 재판정(저녁과 같은 base_date·창) | H20 | H60 | H180 | ADHOC 채팅 수시 판단 (AdviceKind)';
COMMENT ON COLUMN tb_advisor_advice.variant            IS '변형: LIVE 발행본 | QUANT_TOPN 정량 top-N 섀도(LLM 없음) | QUANT_TOPN_BROAD 픽 유니버스 제한 없는 정량 섀도 | LLM_NOMEM 메모리 없는 LLM 섀도 | LLM_NONEWS 뉴스 없는 LLM 섀도 | LLM_TOOLS 도구를 쓰는 LLM 제외 판단 섀도(2026-12-21, 남긴 후보 = LONG 0.55 픽·뺀 후보 = diff_json.drop) | LLM_AA advice-v11 재실행 A/A 섀도(2026-12-22, AA − LIVE = 표본 잡음) | LLM_V12 advice-v12 프롬프트 섀도(2026-12-22, V12 − AA = 문구 효과)';
COMMENT ON COLUMN tb_advisor_advice.horizon_days       IS '결정 호라이즌(거래일): DAILY·MORNING·ADHOC 5, H20 20(M7), H60 60, H180 180 — ScoreJob 이 이 창으로 채점';
COMMENT ON COLUMN tb_advisor_advice.regime_code        IS '시장 국면: RISK_ON | NEUTRAL | RISK_OFF';
COMMENT ON COLUMN tb_advisor_advice.kospi_dir          IS 'KOSPI 5일 방향 예측: UP | NEUTRAL | DOWN';
COMMENT ON COLUMN tb_advisor_advice.kosdaq_dir         IS 'KOSDAQ 5일 방향 예측';
COMMENT ON COLUMN tb_advisor_advice.p_up               IS '국면 예측 신뢰도 (이산 0.55~0.9)';
COMMENT ON COLUMN tb_advisor_advice.regime_rationale   IS '국면 근거';
COMMENT ON COLUMN tb_advisor_advice.leading_sectors    IS '주도 섹터 [{code,name,reason}]';
COMMENT ON COLUMN tb_advisor_advice.summary            IS '총평 (300자)';
COMMENT ON COLUMN tb_advisor_advice.trend_kospi        IS 'KOSPI 규칙 기반 중기 추세: BULL | SIDEWAYS | BEAR (LLM 이 아니라 TrendSql 이 확정, advice-v2)';
COMMENT ON COLUMN tb_advisor_advice.trend_kosdaq       IS 'KOSDAQ 규칙 기반 중기 추세';
COMMENT ON COLUMN tb_advisor_advice.trend_json         IS '추세 상세 [{indexCode,code,score,components,since,days,ma20,ma60,ma120,breadth,base}]';
COMMENT ON COLUMN tb_advisor_advice.outlook_json       IS 'LLM 추세 지속 전망 [{indexCode,persist,confidence,invalidation}] — h=20 패스에서 TREND·TREND_INV 로 채점';
COMMENT ON COLUMN tb_advisor_advice.data_as_of_json    IS '입력 관측 기준일 {domestic,flow,flowProvisional,sector,global,globalAgeTradingDays,sectorIndex}. flowProvisional 은 2026-10-16 부터 계산값(flow 날짜보다 뒤 DAILY 가 시장 수급을 실패 없이 다시 받았으면 false), 그 전 행은 항상 true';
COMMENT ON COLUMN tb_advisor_advice.entry_date         IS '적용 진입일(예정) = 기준일 다음 영업일 시가. 실제는 채점 시 캘린더로 재확정';
COMMENT ON COLUMN tb_advisor_advice.exit_date          IS '적용 청산일(예정) = horizon 번째 영업일 종가';
COMMENT ON COLUMN tb_advisor_advice.news_ids           IS '프롬프트에 실린 헤드라인 id 목록 ["N1",…] (advice-v4). 비어 있으면 뉴스 없이 판단';
COMMENT ON COLUMN tb_advisor_advice.prompt_version     IS '프롬프트 버전';
COMMENT ON COLUMN tb_advisor_advice.model              IS '모델 ID';
COMMENT ON COLUMN tb_advisor_advice.system_fingerprint IS 'OpenAI system_fingerprint (재현성 추적)';
COMMENT ON COLUMN tb_advisor_advice.weight_set_id      IS '스크리닝에 쓴 가중치 세트';
COMMENT ON COLUMN tb_advisor_advice.active_lesson_ids  IS '프롬프트에 넣은 활성 교훈 id 목록';
COMMENT ON COLUMN tb_advisor_advice.data_quality       IS '입력 품질: OK | DEGRADED (DAILY 단계 결손일 — 학습에서 제외)';
COMMENT ON COLUMN tb_advisor_advice.guard_json         IS 'AdviceGuard 가 제거·보정한 내역';
COMMENT ON COLUMN tb_advisor_advice.memory_json        IS '프롬프트에 실린 메모리 요약 {recentOutcomes 행수, lessons [id], scoreboard bool} (note-v1, 2026-09-21). 하나도 실리지 않은 판단·LLM_NOMEM 섀도는 NULL — LIVE 의 MIN(base_date) WHERE NOT NULL 이 NOMEM 섀도 창 시작점';
COMMENT ON COLUMN tb_advisor_advice.published_at       IS 'Slack 발행 시각 (NULL = 미발행)';
COMMENT ON COLUMN tb_advisor_advice.created_at         IS '생성일시';
COMMENT ON COLUMN tb_advisor_advice.parent_advice_id   IS '아침 재판정(MORNING)이 다시 본 원 저녁 판단(DAILY LIVE) advice_id. 그 밖의 종류는 NULL (M4, 2026-09-25)';
COMMENT ON COLUMN tb_advisor_advice.diff_json          IS '아침 재판정의 저녁 대비 조치 {parentAdviceId, keep:[{ticker,reason}], add:[…], drop:[{ticker,reason,direction,conviction}], triggers:{gap,sector,caution,any,…}, usDate}. 트리거는 호출 여부가 아니라 사후 분석(트리거일/비트리거일)용. LLM_TOOLS 섀도(2026-12-21)는 drop:[{ticker,reason}] — 도구 판단이 뺀 후보(남긴 후보는 전부 픽)';
COMMENT ON COLUMN tb_advisor_advice.regime_json        IS '합성 국면 스냅샷 (M6, 2026-09-25): {indexCode, tradeDate, trend, trendScore, vol LOW|NORMAL|HIGH|UNKNOWN, volPct(σ20 의 기준일 이전 최대 5년 분포 백분위), sigma20, volHistoryDays, policy{version,longMax,convictionCap}, themes[{code,name,members,rs5,rs20,rs60,rsEq5,rsEq20,rsEq60,breadth,strength,basis,leaders}]} — basis EQ(2026-10-16~, advice-v11)면 strength 는 rsEq20/rsEq60(동일가중 벤치) 기준, basis·name·rsEq 가 없는 행은 KOSPI 대비 rs20/rs60 기준. policy.version 이 regime-policy-v1 인 행(2026-09-27 이전)은 policy.avoidMax 도 있다 — v2 는 매수 전용이라 없다. DAILY·ADHOC·H20 LIVE 와 LLM 섀도에 저장(H20 의 policy 는 advisor.h20 픽 상한으로 재계산), H60·H180 은 맥락 스냅샷(규칙 선택이라 policy NULL, M8), MORNING·QUANT 섀도·M6 이전 행은 NULL';

CREATE INDEX IF NOT EXISTS idx_advisor_advice_run ON tb_advisor_advice (run_id);

CREATE TABLE IF NOT EXISTS tb_advisor_candidate
(
    advice_id          BIGINT           NOT NULL REFERENCES tb_advisor_advice (advice_id) ON DELETE CASCADE,
    ticker             VARCHAR(10)      NOT NULL,
    quant_rank         SMALLINT         NOT NULL,
    quant_score        DOUBLE PRECISION NOT NULL,
    stock_name         VARCHAR(100)              DEFAULT NULL,
    market_type        VARCHAR(10)      NOT NULL,
    bench_index_code   VARCHAR(20)      NOT NULL,
    sector_code        VARCHAR(20)               DEFAULT NULL,
    sector_name        VARCHAR(100)              DEFAULT NULL,
    signal_json        JSONB            NOT NULL,
    feature_json       JSONB                     DEFAULT NULL,
    applied_lesson_ids JSONB                     DEFAULT NULL,
    ref_raw_close      NUMERIC(18,2)             DEFAULT NULL,
    ref_adj_close      DOUBLE PRECISION          DEFAULT NULL,
    CONSTRAINT pk_advisor_candidate PRIMARY KEY (advice_id, ticker)
);

COMMENT ON TABLE  tb_advisor_candidate                    IS '정량 스크리닝 후보(≤30) 동결 스냅샷. 픽 채점의 대조군이자 재현성의 근거';
COMMENT ON COLUMN tb_advisor_candidate.advice_id          IS '판단 식별자';
COMMENT ON COLUMN tb_advisor_candidate.ticker             IS '단축 종목코드';
COMMENT ON COLUMN tb_advisor_candidate.quant_rank         IS '종합 점수 순위 (1 = 최고)';
COMMENT ON COLUMN tb_advisor_candidate.quant_score        IS '종합 점수 [-1, 1]';
COMMENT ON COLUMN tb_advisor_candidate.stock_name         IS '종목명 (그 시점)';
COMMENT ON COLUMN tb_advisor_candidate.market_type        IS 'KOSPI | KOSDAQ';
COMMENT ON COLUMN tb_advisor_candidate.bench_index_code   IS '채점 벤치마크 지수: 0001 | 1001';
COMMENT ON COLUMN tb_advisor_candidate.sector_code        IS 'KRX 중분류 섹터 코드 (그 시점 매핑)';
COMMENT ON COLUMN tb_advisor_candidate.sector_name        IS '섹터명';
COMMENT ON COLUMN tb_advisor_candidate.signal_json        IS '시그널 스냅샷 {code:{pct,w,raw}} — 가중치가 바뀌어도 그날 값이 남는다';
COMMENT ON COLUMN tb_advisor_candidate.feature_json       IS 'LLM 에 준 특징 행 (ret_20d 등, 투자자 수급 잠정값 포함)';
COMMENT ON COLUMN tb_advisor_candidate.applied_lesson_ids IS '이 후보에 condition 이 참이었던 교훈 id 목록 (효과 상대 비교용)';
COMMENT ON COLUMN tb_advisor_candidate.ref_raw_close      IS '기준일 원주가 종가 (배당 수익률 분모)';
COMMENT ON COLUMN tb_advisor_candidate.ref_adj_close      IS '기준일 수정 종가 (참조용, 채점은 뷰 재조회)';

CREATE INDEX IF NOT EXISTS idx_advisor_candidate_ticker ON tb_advisor_candidate (ticker);

CREATE TABLE IF NOT EXISTS tb_advisor_pick
(
    advice_id  BIGINT           NOT NULL,
    ticker     VARCHAR(10)      NOT NULL,
    pick_rank  SMALLINT         NOT NULL,
    direction  VARCHAR(10)      NOT NULL,
    conviction DOUBLE PRECISION NOT NULL,
    thesis     VARCHAR(600)              DEFAULT NULL,
    risk_note  VARCHAR(600)              DEFAULT NULL,
    cited_json JSONB                     DEFAULT NULL,
    cited_news JSONB                     DEFAULT NULL,
    action        VARCHAR(10)            DEFAULT NULL,
    action_reason VARCHAR(300)           DEFAULT NULL,
    CONSTRAINT pk_advisor_pick PRIMARY KEY (advice_id, ticker),
    CONSTRAINT fk_advisor_pick_candidate FOREIGN KEY (advice_id, ticker)
        REFERENCES tb_advisor_candidate (advice_id, ticker) ON DELETE CASCADE
);

COMMENT ON TABLE  tb_advisor_pick            IS 'LLM(또는 섀도 규칙)이 후보 중 고른 종목. 반드시 후보 안에 있어야 한다(FK)';
COMMENT ON COLUMN tb_advisor_pick.advice_id  IS '판단 식별자';
COMMENT ON COLUMN tb_advisor_pick.ticker     IS '단축 종목코드';
COMMENT ON COLUMN tb_advisor_pick.pick_rank  IS '확신 내림차순 순위';
COMMENT ON COLUMN tb_advisor_pick.direction  IS 'LONG | AVOID. advice-v9·advice-h20-v2·morning-v2(2026-09-27, 매수 전용)부터 LLM 픽은 LONG 만 저장한다 — AVOID 는 그 전 행(과거 판단·전환기 아침 KEEP)에만 있다. 관망(0픽) 판단은 픽 행이 없다';
COMMENT ON COLUMN tb_advisor_pick.conviction IS '확신도 (이산 0.55~0.9)';
COMMENT ON COLUMN tb_advisor_pick.thesis     IS '근거 (200자 목표)';
COMMENT ON COLUMN tb_advisor_pick.risk_note  IS '리스크';
COMMENT ON COLUMN tb_advisor_pick.cited_json IS '근거로 인용한 특징 [{name,value}] — 입력값과 대조해 검증';
COMMENT ON COLUMN tb_advisor_pick.cited_news IS '근거로 인용한 헤드라인 id ["N3",…] — 프롬프트에 실린 id 만 (advice-v4)';
COMMENT ON COLUMN tb_advisor_pick.action     IS '아침 재판정(MORNING) 조치: KEEP | ADD (PickAction). DROP 은 픽에 없고 헤더 diff_json.drop 에만. 다른 종류는 NULL';
COMMENT ON COLUMN tb_advisor_pick.action_reason IS '조치 사유 (모델 원문, 가드가 보충한 KEEP 은 그 사유)';

CREATE INDEX IF NOT EXISTS idx_advisor_pick_ticker ON tb_advisor_pick (ticker);


-- =============================================
-- 4. 채점 (후보 전부 + 국면·섹터 콜)
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_candidate_score
(
    advice_id       BIGINT           NOT NULL,
    ticker          VARCHAR(10)      NOT NULL,
    horizon_days    SMALLINT         NOT NULL,
    stage           VARCHAR(20)      NOT NULL,
    status          VARCHAR(20)      NOT NULL,
    entry_date      DATE                      DEFAULT NULL,
    entry_price     DOUBLE PRECISION          DEFAULT NULL,
    exit_date       DATE                      DEFAULT NULL,
    exit_price      DOUBLE PRECISION          DEFAULT NULL,
    ret             DOUBLE PRECISION          DEFAULT NULL,
    dividend_ret    DOUBLE PRECISION NOT NULL DEFAULT 0,
    bench_ret       DOUBLE PRECISION          DEFAULT NULL,
    excess_ret      DOUBLE PRECISION          DEFAULT NULL,
    cost_adj_excess DOUBLE PRECISION          DEFAULT NULL,
    scored_at       TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    bench_eq_ret    DOUBLE PRECISION          DEFAULT NULL,
    excess_eq_ret   DOUBLE PRECISION          DEFAULT NULL,
    CONSTRAINT pk_advisor_candidate_score PRIMARY KEY (advice_id, ticker, horizon_days),
    CONSTRAINT fk_advisor_candidate_score FOREIGN KEY (advice_id, ticker)
        REFERENCES tb_advisor_candidate (advice_id, ticker) ON DELETE CASCADE
);

COMMENT ON TABLE  tb_advisor_candidate_score                 IS '후보 종목 채점. 픽 = tb_advisor_pick 조인, 후보군 평균 = 전체 평균. h=5 만 학습·KPI';
COMMENT ON COLUMN tb_advisor_candidate_score.advice_id       IS '판단 식별자';
COMMENT ON COLUMN tb_advisor_candidate_score.ticker          IS '단축 종목코드';
COMMENT ON COLUMN tb_advisor_candidate_score.horizon_days    IS '호라이즌: 5 결정 | 1·20 진단';
COMMENT ON COLUMN tb_advisor_candidate_score.stage           IS 'PROVISIONAL 잠정(T+h 직후) | CONFIRMED 확정(이후 첫 WEEKLY 뒤 수정주가 재계산)';
COMMENT ON COLUMN tb_advisor_candidate_score.status          IS 'SCORED | MISSING 진입가 없음 | SUSPENDED 청산일 거래정지(마지막 종가) | DELISTED 상폐(정리매매 종가)';
COMMENT ON COLUMN tb_advisor_candidate_score.entry_date      IS '진입일 = 기준일 다음 영업일';
COMMENT ON COLUMN tb_advisor_candidate_score.entry_price     IS '진입가 = 진입일 수정 시가';
COMMENT ON COLUMN tb_advisor_candidate_score.exit_date       IS '청산일 = 기준일 + h 영업일';
COMMENT ON COLUMN tb_advisor_candidate_score.exit_price      IS '청산가 = 청산일 수정 종가 (정지·상폐면 마지막 종가)';
COMMENT ON COLUMN tb_advisor_candidate_score.ret             IS '총수익률 = exit/entry − 1 + dividend_ret';
COMMENT ON COLUMN tb_advisor_candidate_score.dividend_ret    IS '구간 내 배당락 현금배당 / 진입일 원주가 (계수가 없는 DIVIDEND 보정)';
COMMENT ON COLUMN tb_advisor_candidate_score.bench_ret       IS '벤치마크(소속 시장 지수) 수익률 = 지수 종가(exit)/지수 시가(entry) − 1';
COMMENT ON COLUMN tb_advisor_candidate_score.excess_ret      IS 'ret − bench_ret (학습·KPI 는 이 값)';
COMMENT ON COLUMN tb_advisor_candidate_score.cost_adj_excess IS 'excess_ret − 왕복 비용(advisor.scoring.cost-bps). 보고 전용';
COMMENT ON COLUMN tb_advisor_candidate_score.scored_at       IS '채점 시각';
COMMENT ON COLUMN tb_advisor_candidate_score.bench_eq_ret    IS '동일가중 벤치마크 수익률 = 기준일 시점(PIT) KOSPI200 구성 종목의 같은 구간(진입일 수정 시가 → 청산일 수정 종가) 수익률 중앙값 (2026-12-21~, 이전 행 NULL)';
COMMENT ON COLUMN tb_advisor_candidate_score.excess_eq_ret   IS 'ret − bench_eq_ret. 보고·비교 전용 — 학습·IC 는 excess_ret (2026-12-21~, 이전 행 NULL)';

CREATE INDEX IF NOT EXISTS idx_advisor_candidate_score_stage ON tb_advisor_candidate_score (stage, exit_date);

CREATE TABLE IF NOT EXISTS tb_advisor_call_score
(
    advice_id    BIGINT           NOT NULL REFERENCES tb_advisor_advice (advice_id) ON DELETE CASCADE,
    subject_type VARCHAR(10)      NOT NULL,
    subject_code VARCHAR(20)      NOT NULL,
    horizon_days SMALLINT         NOT NULL,
    stage        VARCHAR(20)      NOT NULL,
    status       VARCHAR(20)      NOT NULL,
    predicted    VARCHAR(20)      NOT NULL,
    p_up         DOUBLE PRECISION          DEFAULT NULL,
    base_value   DOUBLE PRECISION          DEFAULT NULL,
    exit_value   DOUBLE PRECISION          DEFAULT NULL,
    actual_ret   DOUBLE PRECISION          DEFAULT NULL,
    bench_ret    DOUBLE PRECISION          DEFAULT NULL,
    band         DOUBLE PRECISION          DEFAULT NULL,
    actual_dir   VARCHAR(20)               DEFAULT NULL,
    hit          BOOLEAN                   DEFAULT NULL,
    brier        DOUBLE PRECISION          DEFAULT NULL,
    event_date   DATE                      DEFAULT NULL,
    scored_at    TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_advisor_call_score PRIMARY KEY (advice_id, subject_type, subject_code, horizon_days)
);

COMMENT ON TABLE  tb_advisor_call_score              IS '국면(지수 방향)·주도 섹터·추세 지속·무효화 콜 채점';
COMMENT ON COLUMN tb_advisor_call_score.advice_id    IS '판단 식별자';
COMMENT ON COLUMN tb_advisor_call_score.subject_type IS 'INDEX (0001/1001 방향) | SECTOR (주도 섹터) | TREND (추세 지속 버킷, h=20) | TREND_INV (무효화 조기 신호, h=20) | INDEX_OPEN (0001/1001 방향의 진입일 시가 → 청산일 종가 기준 병행 채점, 2026-12-22. INDEX 는 기준일 종가 → 청산일 종가) | MORNING (아침 점검 예상 갭 판정 vs 진입일 시가 갭, h=1)';
COMMENT ON COLUMN tb_advisor_call_score.subject_code IS '지수 코드 또는 섹터 코드';
COMMENT ON COLUMN tb_advisor_call_score.horizon_days IS '호라이즌 (INDEX·SECTOR 5 + 진단 1·20, TREND·TREND_INV 20)';
COMMENT ON COLUMN tb_advisor_call_score.stage        IS 'PROVISIONAL | CONFIRMED';
COMMENT ON COLUMN tb_advisor_call_score.status       IS 'SCORED | MISSING';
COMMENT ON COLUMN tb_advisor_call_score.predicted    IS 'INDEX: UP|NEUTRAL|DOWN, SECTOR: LEAD, TREND: WITHIN_5D|ABOUT_20D|BEYOND_20D, TREND_INV: BELOW_MA20|BELOW_MA60|ABOVE_MA20|ABOVE_MA60';
COMMENT ON COLUMN tb_advisor_call_score.p_up         IS 'INDEX 예측 신뢰도';
COMMENT ON COLUMN tb_advisor_call_score.base_value   IS '기준일 종가 (close-to-close). INDEX_OPEN 은 진입일 시가';
COMMENT ON COLUMN tb_advisor_call_score.exit_value   IS '청산일 종가';
COMMENT ON COLUMN tb_advisor_call_score.actual_ret   IS '실현 수익률 (지수 또는 섹터 지수)';
COMMENT ON COLUMN tb_advisor_call_score.bench_ret    IS 'SECTOR: 같은 구간 시장 지수 수익률 (INDEX 는 NULL)';
COMMENT ON COLUMN tb_advisor_call_score.band         IS 'INDEX: NEUTRAL 판정 밴드 = band-sigma × σ_5d';
COMMENT ON COLUMN tb_advisor_call_score.actual_dir   IS 'INDEX: |ret| < band 면 NEUTRAL, 아니면 부호. TREND: 실현 버킷';
COMMENT ON COLUMN tb_advisor_call_score.hit          IS 'INDEX·TREND: predicted == actual_dir, SECTOR: actual_ret − bench_ret > 0, TREND_INV: 전환·발동 일치(둘 다 없음 또는 ±허용일 안)';
COMMENT ON COLUMN tb_advisor_call_score.brier        IS 'INDEX: (p_up − 1[ret>0])² 부호 기준 | TREND: (p_up − 1[hit])² 적중 기준 — KPI 에서 섞지 않는다';
COMMENT ON COLUMN tb_advisor_call_score.event_date   IS 'TREND: 라벨 전환일 | TREND_INV: 무효화 조건 최초 충족일 (없으면 NULL)';
COMMENT ON COLUMN tb_advisor_call_score.scored_at    IS '채점 시각';


-- =============================================
-- 5. 시그널 일별 rank-IC (전 유니버스, 가중치 학습의 원천)
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_signal_ic_daily
(
    signal_code  VARCHAR(30)      NOT NULL,
    trade_date   DATE             NOT NULL,
    horizon_days SMALLINT         NOT NULL DEFAULT 5,
    rank_ic      DOUBLE PRECISION NOT NULL,
    n            INTEGER          NOT NULL,
    computed_at  TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_advisor_signal_ic_daily PRIMARY KEY (signal_code, trade_date, horizon_days)
);

COMMENT ON TABLE  tb_advisor_signal_ic_daily              IS '시그널별 일별 rank-IC = corr(rank(시그널 d), rank(초과수익 d→d+h)), 유니버스 전체. 호라이즌마다 별도 행(PK 에 horizon_days, M5)';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.signal_code  IS '시그널 코드';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.trade_date   IS '시그널 기준일 d (d+h 가 확보된 뒤 계산)';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.horizon_days IS '호라이즌 h (advisor.horizons 키: 5·20 학습, 60·180 모니터링). d+h 영업일 종가가 확보된 d 만 계산';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.rank_ic      IS 'Spearman 상관 (순위 Pearson)';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.n            IS '표본 종목 수';
COMMENT ON COLUMN tb_advisor_signal_ic_daily.computed_at  IS '계산 시각';

CREATE INDEX IF NOT EXISTS idx_advisor_signal_ic_date ON tb_advisor_signal_ic_daily (trade_date);


-- =============================================
-- 6. 교훈 (프롬프트 메모리)
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_lesson
(
    lesson_id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    status                  VARCHAR(20)    NOT NULL,
    scope                   VARCHAR(20)    NOT NULL,
    condition_json          JSONB          NOT NULL,
    observation             VARCHAR(300)   NOT NULL,
    evidence_json           JSONB          NOT NULL,
    rule                    VARCHAR(300)   NOT NULL,
    lesson_text             VARCHAR(600)   NOT NULL,
    applied_count           INTEGER        NOT NULL DEFAULT 0,
    post_n_applied          INTEGER                 DEFAULT NULL,
    post_excess_applied     DOUBLE PRECISION        DEFAULT NULL,
    post_n_not_applied      INTEGER                 DEFAULT NULL,
    post_excess_not_applied DOUBLE PRECISION        DEFAULT NULL,
    activated_at            TIMESTAMPTZ(6)          DEFAULT NULL,
    retired_at              TIMESTAMPTZ(6)          DEFAULT NULL,
    retired_reason          VARCHAR(300)            DEFAULT NULL,
    model                   VARCHAR(80)             DEFAULT NULL,
    run_id                  BIGINT                  DEFAULT NULL,
    created_at              TIMESTAMPTZ(6) NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE  tb_advisor_lesson                         IS '주간 검토가 만든 교훈. 기계 판정 condition + 통계 evidence 가 없으면 저장 거부, 티커 금지, 활성 ≤8';
COMMENT ON COLUMN tb_advisor_lesson.lesson_id               IS '교훈 식별자';
COMMENT ON COLUMN tb_advisor_lesson.status                  IS 'CANDIDATE | ACTIVE | RETIRED';
COMMENT ON COLUMN tb_advisor_lesson.scope                   IS 'SIGNAL | REGIME | SECTOR | CALIBRATION';
COMMENT ON COLUMN tb_advisor_lesson.condition_json          IS '적용 조건 술어 {regime, signal, op, threshold, sector} — 후보마다 기계 평가';
COMMENT ON COLUMN tb_advisor_lesson.observation             IS '관찰 (≤80자 목표)';
COMMENT ON COLUMN tb_advisor_lesson.evidence_json           IS '근거 통계 {n, from, to, excess, t}';
COMMENT ON COLUMN tb_advisor_lesson.rule                    IS '규칙 (신뢰도 조정만 허용, ≤80자 목표)';
COMMENT ON COLUMN tb_advisor_lesson.lesson_text             IS '프롬프트에 넣는 렌더링 텍스트 (≤200자 목표)';
COMMENT ON COLUMN tb_advisor_lesson.applied_count           IS 'condition 이 참이었던 후보 누적 수';
COMMENT ON COLUMN tb_advisor_lesson.post_n_applied          IS '활성 후 적용 픽 수';
COMMENT ON COLUMN tb_advisor_lesson.post_excess_applied     IS '활성 후 적용 픽 평균 초과수익';
COMMENT ON COLUMN tb_advisor_lesson.post_n_not_applied      IS '활성 후 비적용 픽 수';
COMMENT ON COLUMN tb_advisor_lesson.post_excess_not_applied IS '활성 후 비적용 픽 평균 초과수익';
COMMENT ON COLUMN tb_advisor_lesson.activated_at            IS '활성화 시각';
COMMENT ON COLUMN tb_advisor_lesson.retired_at              IS '폐기 시각';
COMMENT ON COLUMN tb_advisor_lesson.retired_reason          IS '폐기 사유';
COMMENT ON COLUMN tb_advisor_lesson.model                   IS '생성 모델';
COMMENT ON COLUMN tb_advisor_lesson.run_id                  IS '생성 run';
COMMENT ON COLUMN tb_advisor_lesson.created_at              IS '생성일시';

CREATE INDEX IF NOT EXISTS idx_advisor_lesson_status ON tb_advisor_lesson (status, created_at DESC);


-- =============================================
-- 7. 장중 점검 · 프롬프트 입력 스냅샷
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_intraday_check
(
    check_id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    advice_id       BIGINT           NOT NULL REFERENCES tb_advisor_advice (advice_id) ON DELETE CASCADE,
    run_id          BIGINT                    DEFAULT NULL,
    checked_at      TIMESTAMPTZ(6)   NOT NULL,
    index_json      JSONB                     DEFAULT NULL,
    pick_json       JSONB                     DEFAULT NULL,
    agreement_ratio DOUBLE PRECISION          DEFAULT NULL,
    verdict         VARCHAR(20)      NOT NULL,
    comment         VARCHAR(600)              DEFAULT NULL,
    created_at      TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_advisor_intraday UNIQUE (advice_id, checked_at)
);

COMMENT ON TABLE  tb_advisor_intraday_check                 IS '장중 점검 — 보고 전용 + 픽 노트(tb_advisor_pick_note)의 원천. 특징·IC·채점·교훈 SQL 은 참조 금지(12:00 정보 소급 금지)';
COMMENT ON COLUMN tb_advisor_intraday_check.check_id        IS '점검 식별자';
COMMENT ON COLUMN tb_advisor_intraday_check.advice_id       IS '점검 대상 판단 (전 영업일 LIVE)';
COMMENT ON COLUMN tb_advisor_intraday_check.run_id          IS '점검 run';
COMMENT ON COLUMN tb_advisor_intraday_check.checked_at      IS '점검 시각';
COMMENT ON COLUMN tb_advisor_intraday_check.index_json      IS '지수 현재가 {"0001":{"price","changeRate","open","predicted","agree"}, ...}. agree 는 지수 방향 예측 적중(UP 양·DOWN 음·NEUTRAL |등락| < 0.3%)';
COMMENT ON COLUMN tb_advisor_intraday_check.pick_json       IS '픽 [{"ticker","direction","price","changeRate","agree","agreeBasis","open","sinceOpen","excess","z","class"}|{"ticker","direction","error"}]. agreeBasis(OPEN|PREV_CLOSE, 2026-10-16~)는 agree 를 정한 지수 대비 초과 기준 — 키가 없는 옛 행의 agree 는 전일 대비 절대 등락';
COMMENT ON COLUMN tb_advisor_intraday_check.agreement_ratio IS '지수 대비 앞선 픽 비율(2026-10-16~): LONG 은 excess > 0, AVOID 는 ≤ 0 — excess 는 시가 기준(OPEN), 없으면 전일 종가 기준(PREV_CLOSE), 지수와 비교 불가한 픽은 분모 제외. 그 전 행은 전일 대비 상승 픽 비율';
COMMENT ON COLUMN tb_advisor_intraday_check.verdict         IS 'ON_TRACK(agreement_ratio ≥ 0.6) | MIXED | OFF_TRACK(< 0.3). 지수 방향 적중은 index_json.*.agree';
COMMENT ON COLUMN tb_advisor_intraday_check.comment         IS '규칙 기반 요약 — 픽의 지수 대비 판정 + 지수 방향 예측 적중 + 지수보다 약한 픽(2026-10-16~)';
COMMENT ON COLUMN tb_advisor_intraday_check.created_at      IS '생성일시';

CREATE TABLE IF NOT EXISTS tb_advisor_morning_check
(
    check_id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    advice_id    BIGINT           NOT NULL REFERENCES tb_advisor_advice (advice_id) ON DELETE CASCADE,
    run_id       BIGINT                    DEFAULT NULL,
    base_date    DATE             NOT NULL,
    us_date      DATE             NOT NULL,
    gap_kospi    DOUBLE PRECISION          DEFAULT NULL,
    gap_kosdaq   DOUBLE PRECISION          DEFAULT NULL,
    verdict      VARCHAR(20)      NOT NULL,
    detail_json  JSONB                     DEFAULT NULL,
    published_at TIMESTAMPTZ(6)            DEFAULT NULL,
    created_at   TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_advisor_morning_check UNIQUE (advice_id)
);

COMMENT ON TABLE  tb_advisor_morning_check              IS '아침 해외 반영 점검 (07:30, 규칙 기반, LLM 미사용, advice-v3). 원 판단(tb_advisor_advice)은 수정하지 않는다';
COMMENT ON COLUMN tb_advisor_morning_check.check_id     IS '점검 식별자';
COMMENT ON COLUMN tb_advisor_morning_check.advice_id    IS '점검 대상 판단 (직전 영업일 LIVE)';
COMMENT ON COLUMN tb_advisor_morning_check.run_id       IS '점검 run';
COMMENT ON COLUMN tb_advisor_morning_check.base_date    IS '판단 기준일';
COMMENT ON COLUMN tb_advisor_morning_check.us_date      IS '반영한 미국 세션의 현지 거래일 (KST 새벽 마감, 정상이면 base_date 와 같다)';
COMMENT ON COLUMN tb_advisor_morning_check.gap_kospi    IS 'KOSPI 예상 갭 = β(주 심볼) × 미국 1일 수익률';
COMMENT ON COLUMN tb_advisor_morning_check.gap_kosdaq   IS 'KOSDAQ 예상 갭';
COMMENT ON COLUMN tb_advisor_morning_check.verdict      IS 'REINFORCE 강화 | HOLD 유지 | CAUTION 주의 (지수별 판정 중 가장 심각한 것)';
COMMENT ON COLUMN tb_advisor_morning_check.detail_json  IS '{us:{sym:{date,r1}}, index:{code:{beta,symbol,gapEst,threshold,sigma,sigmaBasis,predicted,verdict}}}. sigmaBasis GAP(2026-10-16 부터, 밤사이 갭 σ) | CLOSE(종가 σ_1d). 키가 없는 과거 행은 CLOSE';
COMMENT ON COLUMN tb_advisor_morning_check.published_at IS 'Slack 발행 시각';
COMMENT ON COLUMN tb_advisor_morning_check.created_at   IS '생성일시';

CREATE TABLE IF NOT EXISTS tb_advisor_prompt_input
(
    run_id         BIGINT         NOT NULL REFERENCES tb_advisor_run (run_id) ON DELETE CASCADE,
    variant        VARCHAR(20)    NOT NULL DEFAULT 'LIVE',
    prompt_version VARCHAR(40)    NOT NULL,
    system_sha256  VARCHAR(64)    NOT NULL,
    user_payload   JSONB          NOT NULL,
    options_json   JSONB                   DEFAULT NULL,
    raw_output     JSONB                   DEFAULT NULL,
    created_at     TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_advisor_prompt_input PRIMARY KEY (run_id, variant)
);

COMMENT ON TABLE  tb_advisor_prompt_input                IS 'LLM 입력·출력 원문 스냅샷 (재현성). 보존 advisor.retention-days';
COMMENT ON COLUMN tb_advisor_prompt_input.run_id         IS 'run';
COMMENT ON COLUMN tb_advisor_prompt_input.variant        IS 'LIVE | LLM_NOMEM | LLM_NONEWS | LLM_TOOLS | LLM_AA | LLM_V12 (LLM_AA·LLM_V12 는 2026-12-22 부터, LIVE 와 같은 입력). 정량 섀도는 LLM 이 없어 행이 없다';
COMMENT ON COLUMN tb_advisor_prompt_input.prompt_version IS '프롬프트 버전';
COMMENT ON COLUMN tb_advisor_prompt_input.system_sha256  IS '시스템 프롬프트 SHA-256';
COMMENT ON COLUMN tb_advisor_prompt_input.user_payload   IS '사용자 메시지 JSON 원문';
COMMENT ON COLUMN tb_advisor_prompt_input.options_json   IS '모델·출력 상한·응답 스키마';
COMMENT ON COLUMN tb_advisor_prompt_input.raw_output     IS '가드 이전 원본 응답';
COMMENT ON COLUMN tb_advisor_prompt_input.created_at     IS '생성일시';

-- =============================================
-- 8. Slack 채팅 봇 감사 (chat-v1, 2026-09-13) — #hvy-advisor 질문 1건 = 1행. 예산 집계·비용 진단·사후 검토용
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_chat
(
    chat_id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id          VARCHAR(64)    NOT NULL,
    channel_id        VARCHAR(32)    NOT NULL,
    thread_ts         VARCHAR(32)    NOT NULL,
    message_ts        VARCHAR(32)    NOT NULL,
    slack_user_id     VARCHAR(32)    NOT NULL,
    question          TEXT           NOT NULL,
    answer            TEXT                    DEFAULT NULL,
    status            VARCHAR(20)    NOT NULL,
    model             VARCHAR(80)             DEFAULT NULL,
    prompt_version    VARCHAR(40)             DEFAULT NULL,
    history_messages  INTEGER        NOT NULL DEFAULT 0,
    tool_calls        INTEGER        NOT NULL DEFAULT 0,
    tool_calls_json   JSONB                   DEFAULT NULL,
    prompt_tokens     INTEGER        NOT NULL DEFAULT 0,
    completion_tokens INTEGER        NOT NULL DEFAULT 0,
    reasoning_tokens  INTEGER        NOT NULL DEFAULT 0,
    cached_tokens     INTEGER        NOT NULL DEFAULT 0,
    cost_usd          NUMERIC(12, 6) NOT NULL DEFAULT 0,
    data_as_of        DATE                    DEFAULT NULL,
    duration_ms       BIGINT                  DEFAULT NULL,
    error_message     TEXT                    DEFAULT NULL,
    created_at        TIMESTAMPTZ(6) NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ(6) NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE  tb_advisor_chat                   IS 'Slack #hvy-advisor 채팅 봇 감사 — 질문 1건 = 1행 (chat-v1, 2026-09-13). 일일 토큰 예산·비용 진단·사후 검토에 쓴다';
COMMENT ON COLUMN tb_advisor_chat.chat_id           IS '식별자';
COMMENT ON COLUMN tb_advisor_chat.event_id          IS 'Slack event_id — 유니크. Redis 중복 제거(10분)가 비어도 재전송을 막는 2차 방어선';
COMMENT ON COLUMN tb_advisor_chat.channel_id        IS 'Slack 채널 ID (C…)';
COMMENT ON COLUMN tb_advisor_chat.thread_ts         IS '답글을 단 스레드 ts (댓글이면 원 스레드, 새 글이면 그 글의 ts)';
COMMENT ON COLUMN tb_advisor_chat.message_ts        IS '질문 메시지 ts';
COMMENT ON COLUMN tb_advisor_chat.slack_user_id     IS '질문한 Slack 사용자 ID (U…)';
COMMENT ON COLUMN tb_advisor_chat.question          IS '질문 원문';
COMMENT ON COLUMN tb_advisor_chat.answer            IS '답변 본문 (mrkdwn 변환 전 모델 출력)';
COMMENT ON COLUMN tb_advisor_chat.status            IS 'RUNNING → SUCCESS | FAILED | SKIPPED(예산·쿨다운 거부) — AdvisorStatus 재사용';
COMMENT ON COLUMN tb_advisor_chat.model             IS '응답 모델 ID';
COMMENT ON COLUMN tb_advisor_chat.prompt_version    IS '시스템 프롬프트 버전 (chat-v1 …)';
COMMENT ON COLUMN tb_advisor_chat.history_messages  IS '프롬프트에 넣은 스레드 이전 메시지 수 (입력 토큰 진단: 히스토리 vs 도구 결과)';
COMMENT ON COLUMN tb_advisor_chat.tool_calls        IS '도구 호출 횟수';
COMMENT ON COLUMN tb_advisor_chat.tool_calls_json   IS '호출한 도구 이름 목록 (순서대로) ["dataFreshness","resolveStock",…]';
COMMENT ON COLUMN tb_advisor_chat.prompt_tokens     IS '입력 토큰 (도구 루프 누적)';
COMMENT ON COLUMN tb_advisor_chat.completion_tokens IS '출력 토큰 (추론 토큰 포함, 누적)';
COMMENT ON COLUMN tb_advisor_chat.reasoning_tokens  IS '추론 토큰';
COMMENT ON COLUMN tb_advisor_chat.cached_tokens     IS '프롬프트 캐시 적중 입력 토큰';
COMMENT ON COLUMN tb_advisor_chat.cost_usd          IS 'advisor.cost 단가로 계산한 비용 (0 이면 미계산)';
COMMENT ON COLUMN tb_advisor_chat.data_as_of        IS '답변이 참조한 데이터 기준일 (도구 반환 asOf 중 가장 이른 값)';
COMMENT ON COLUMN tb_advisor_chat.duration_ms       IS '수신부터 답글까지 소요(ms)';
COMMENT ON COLUMN tb_advisor_chat.error_message     IS '실패 사유';
COMMENT ON COLUMN tb_advisor_chat.created_at        IS '생성일시';
COMMENT ON COLUMN tb_advisor_chat.updated_at        IS '수정일시';

CREATE UNIQUE INDEX IF NOT EXISTS uk_advisor_chat_event ON tb_advisor_chat (event_id);
CREATE INDEX IF NOT EXISTS idx_advisor_chat_created ON tb_advisor_chat (created_at DESC);
CREATE INDEX IF NOT EXISTS idx_advisor_chat_user ON tb_advisor_chat (slack_user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_advisor_chat_thread ON tb_advisor_chat (channel_id, thread_ts, created_at);


-- =============================================
-- 9. 12:00 픽 노트 — 오답노트 (note-v1, 2026-09-21). INTRADAY 가 픽별 편차를 정량·분류하고 보조 모델 회고를 붙여 append-only 로 남긴다.
--    12:00 관측값은 이 테이블에만 산다 — 픽·후보·채점·IC·교훈 SQL 은 참조하지 않는다(룩어헤드 경계). T+5 채점(ScoreJob)이 OPEN → CONFIRMED|REFUTED 로 확정한다.
--    다음 판단 프롬프트에는 확정 노트의 결정론 빈도표(recentOutcomes)만 들어가고 deviation·why·hypothesis 문장은 어떤 경로로도 들어가지 않는다.
-- =============================================
CREATE TABLE IF NOT EXISTS tb_advisor_pick_note
(
    note_id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    advice_id        BIGINT           NOT NULL REFERENCES tb_advisor_advice (advice_id) ON DELETE CASCADE,
    check_id         BIGINT           NOT NULL REFERENCES tb_advisor_intraday_check (check_id) ON DELETE CASCADE,
    ticker           VARCHAR(10)      NOT NULL,
    base_date        DATE             NOT NULL,
    noted_at         TIMESTAMPTZ(6)   NOT NULL,
    direction        VARCHAR(10)      NOT NULL,
    conviction       DOUBLE PRECISION NOT NULL,
    open_price       NUMERIC(18,2)             DEFAULT NULL,
    current_price    NUMERIC(18,2)             DEFAULT NULL,
    change_rate      DOUBLE PRECISION          DEFAULT NULL,
    gap_rate         DOUBLE PRECISION          DEFAULT NULL,
    since_open_rate  DOUBLE PRECISION          DEFAULT NULL,
    bench_rate       DOUBLE PRECISION          DEFAULT NULL,
    excess_rate      DOUBLE PRECISION          DEFAULT NULL,
    z_score          DOUBLE PRECISION          DEFAULT NULL,
    note_class       VARCHAR(20)      NOT NULL,
    deviation        VARCHAR(300)              DEFAULT NULL,
    why              VARCHAR(600)              DEFAULT NULL,
    hypothesis       VARCHAR(300)              DEFAULT NULL,
    tags_json        JSONB                     DEFAULT NULL,
    status           VARCHAR(20)      NOT NULL DEFAULT 'OPEN',
    final_excess     DOUBLE PRECISION          DEFAULT NULL,
    finalized_at     TIMESTAMPTZ(6)            DEFAULT NULL,
    model            VARCHAR(80)               DEFAULT NULL,
    run_id           BIGINT                    DEFAULT NULL,
    created_at       TIMESTAMPTZ(6)   NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_advisor_pick_note UNIQUE (check_id, ticker)
);

COMMENT ON TABLE  tb_advisor_pick_note                 IS '12:00 픽 노트(오답노트, note-v1). 점검 1회 = 픽마다 1행, append-only. 12:00 값은 여기만 — 픽·채점·IC·교훈 SQL 참조 금지';
COMMENT ON COLUMN tb_advisor_pick_note.note_id         IS '노트 식별자';
COMMENT ON COLUMN tb_advisor_pick_note.advice_id       IS '점검 대상 판단 (직전 영업일 LIVE)';
COMMENT ON COLUMN tb_advisor_pick_note.check_id        IS '원천 장중 점검 (tb_advisor_intraday_check)';
COMMENT ON COLUMN tb_advisor_pick_note.ticker          IS '단축 종목코드 (픽)';
COMMENT ON COLUMN tb_advisor_pick_note.base_date       IS '판단 기준일 (점검일 = 다음 영업일 = 픽 진입일)';
COMMENT ON COLUMN tb_advisor_pick_note.noted_at        IS '관측 시각 (KST 11:30~12:30 밖이면 tags_json.offHours=true — 장외 점검은 현재가=종가라 반나절 해석이 깨진다)';
COMMENT ON COLUMN tb_advisor_pick_note.direction       IS 'LONG | AVOID (픽 그대로)';
COMMENT ON COLUMN tb_advisor_pick_note.conviction      IS '판단 시 확신도 (픽 그대로)';
COMMENT ON COLUMN tb_advisor_pick_note.open_price      IS '당일 시가 (KIS stck_oprc, 진입가 근사)';
COMMENT ON COLUMN tb_advisor_pick_note.current_price   IS '관측 시각 현재가 (KIS stck_prpr)';
COMMENT ON COLUMN tb_advisor_pick_note.change_rate     IS '전일 대비율 % (KIS prdy_ctrt 그대로, 예: 1.2)';
COMMENT ON COLUMN tb_advisor_pick_note.gap_rate        IS '시가/기준가(stck_sdpr, 권리락 반영) − 1 (소수, 기록 전용 — MORNING 축)';
COMMENT ON COLUMN tb_advisor_pick_note.since_open_rate IS '현재가/시가 − 1 (소수) — 진입가 대비 1차 지표';
COMMENT ON COLUMN tb_advisor_pick_note.bench_rate      IS '소속 지수(bench_index_code) 전일 대비율 % (KIS bstp_nmix_prdy_ctrt)';
COMMENT ON COLUMN tb_advisor_pick_note.excess_rate     IS '지수 대비 초과 (소수). tags_json.excessBasis 가 OPEN 이면 sinceOpen − 지수 sinceOpen, PREV_CLOSE 면 (change_rate − bench_rate)/100 폴백';
COMMENT ON COLUMN tb_advisor_pick_note.z_score         IS 'excess_rate / 반나절 σ. OPEN: vol20d × √(3/6.5), PREV_CLOSE: vol20d (후보 feature_json.vol20d, 없으면 NULL → FLAT)';
COMMENT ON COLUMN tb_advisor_pick_note.note_class      IS 'FLAT | ON_TRACK | MARKET_DRAG | IDIOSYNCRATIC | OVERSHOOT (PickNoteClass, 결정론 — AVOID 는 부호 반전)';
COMMENT ON COLUMN tb_advisor_pick_note.deviation       IS '회고: 얼마나·어떻게 (≤120자 목표, FLAT·LLM 실패는 NULL)';
COMMENT ON COLUMN tb_advisor_pick_note.why             IS '회고: thesis 의 어떤 가정이 흔들렸는지·risk 첫 신호 발동 여부 (≤200자 목표, 입력 숫자만 인용)';
COMMENT ON COLUMN tb_advisor_pick_note.hypothesis      IS '회고: 종목·날짜 없는 일반화 가설 (≤120자 목표). 티커·종목명·날짜 언급은 가드가 NULL 로 바꾼다. 프롬프트 미주입';
COMMENT ON COLUMN tb_advisor_pick_note.tags_json       IS '{signals:[SignalCode], sector, regime, excessBasis:OPEN|PREV_CLOSE, offHours:bool, benchCode, benchSinceOpen, secCons:1|0|null(후보 secRs5/20/60 → AdvicePromptBuilder.secCons)}';
COMMENT ON COLUMN tb_advisor_pick_note.status          IS 'OPEN 미확정 | CONFIRMED 12:00 초과 부호 == T+5 초과 부호 | REFUTED 불일치 (PickNoteStatus, T+5 잠정 채점 저장 직후 1회 확정)';
COMMENT ON COLUMN tb_advisor_pick_note.final_excess    IS 'T+5 채점 excess_ret (tb_advisor_candidate_score, 소수) — 반나절 신호가 T+5 를 맞혔는지의 정직한 기록';
COMMENT ON COLUMN tb_advisor_pick_note.finalized_at    IS '확정 시각 (recentOutcomes 는 finalized_at ≤ 기준일 20:00 KST 만 — bitemporal)';
COMMENT ON COLUMN tb_advisor_pick_note.model           IS '회고 모델 ID (assist). 회고가 없으면 NULL';
COMMENT ON COLUMN tb_advisor_pick_note.run_id          IS '점검 run';
COMMENT ON COLUMN tb_advisor_pick_note.created_at      IS '생성일시';

CREATE INDEX IF NOT EXISTS idx_advisor_pick_note_final ON tb_advisor_pick_note (finalized_at, base_date);
CREATE INDEX IF NOT EXISTS idx_advisor_pick_note_advice ON tb_advisor_pick_note (advice_id, ticker, noted_at);

-- =============================================
-- 10. 판단 LLM 도구 호출 기록 (LLM_TOOLS 섀도, 2026-12-21). 호출 1건 = 1행, 인자·응답 전문 — KIS 성공 응답은 다른 곳에 남지 않으므로 재현의 유일한 근거다.
--     run 이 지워지면 함께 지운다(tb_advisor_prompt_input 과 같은 FK). created_at 인덱스는 보존 기간 정리용.
-- =============================================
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

-- =============================================
-- 마이그레이션 (advice-v2, 2026-09-13). 신규 설치는 위 CREATE 본문에 이미 포함돼 있고, 기존 설치는 아래가 컬럼을 보탠다. 재실행 안전.
-- CREATE TABLE IF NOT EXISTS 는 있는 테이블에 컬럼을 넣지 않으므로 본문과 이 블록을 함께 고친다. varchar 확대는 메타데이터 변경이라 재작성 없음.
-- =============================================
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS trend_kospi     VARCHAR(20) DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS trend_kosdaq    VARCHAR(20) DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS trend_json      JSONB       DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS outlook_json    JSONB       DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS data_as_of_json JSONB       DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS entry_date      DATE        DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS exit_date       DATE        DEFAULT NULL;
ALTER TABLE tb_advisor_call_score ALTER COLUMN predicted  TYPE VARCHAR(20);
ALTER TABLE tb_advisor_call_score ALTER COLUMN actual_dir TYPE VARCHAR(20);
ALTER TABLE tb_advisor_call_score ADD COLUMN IF NOT EXISTS event_date DATE DEFAULT NULL;
-- advice-v4 (뉴스): 인용 헤드라인
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS news_ids   JSONB DEFAULT NULL;
ALTER TABLE tb_advisor_pick   ADD COLUMN IF NOT EXISTS cited_news JSONB DEFAULT NULL;
-- note-v1 (12:00 오답노트, 2026-09-21): 프롬프트에 실린 메모리 요약. tb_advisor_pick_note 는 위 CREATE TABLE IF NOT EXISTS 가 새로 만든다
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS memory_json JSONB DEFAULT NULL;
-- M4 아침 재판정(morning-v1, 2026-09-25): 원 저녁 판단 참조·조치 메타, 픽 조치. 기존 DB 는 db/migrate/20260925_01_advisor_morning.sql 이 주석까지 갱신한다
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS parent_advice_id BIGINT       DEFAULT NULL;
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS diff_json        JSONB        DEFAULT NULL;
ALTER TABLE tb_advisor_pick   ADD COLUMN IF NOT EXISTS action           VARCHAR(10)  DEFAULT NULL;
ALTER TABLE tb_advisor_pick   ADD COLUMN IF NOT EXISTS action_reason    VARCHAR(300) DEFAULT NULL;
-- M5 멀티 호라이즌(2026-09-25): IC 는 호라이즌마다 별도 행, 활성 가중치 세트는 호라이즌마다 1개. 기존 행은 전부 h=5 라 안전하다.
-- 기존 DB 는 db/migrate/20260925_02_advisor_multi_horizon.sql 이 주석까지 갱신한다. PK 교체는 재실행 때마다 PK 인덱스를 다시 만든다(수만 행, 1초 미만)
ALTER TABLE tb_advisor_weight_set ADD COLUMN IF NOT EXISTS horizon_days SMALLINT NOT NULL DEFAULT 5;
DROP INDEX IF EXISTS uk_advisor_weight_set_active;
CREATE UNIQUE INDEX IF NOT EXISTS uk_advisor_weight_set_active_horizon ON tb_advisor_weight_set (horizon_days) WHERE is_active;
ALTER TABLE tb_advisor_signal_ic_daily ADD COLUMN IF NOT EXISTS horizon_days SMALLINT NOT NULL DEFAULT 5;
ALTER TABLE tb_advisor_signal_ic_daily DROP CONSTRAINT IF EXISTS pk_advisor_signal_ic_daily;
ALTER TABLE tb_advisor_signal_ic_daily ADD CONSTRAINT pk_advisor_signal_ic_daily PRIMARY KEY (signal_code, trade_date, horizon_days);
-- M6 합성 국면·정책 표(regime-policy-v1, 2026-09-25): 판단 헤더 맨 뒤에 국면 스냅샷. 기존 DB 는 db/migrate/20260925_03_advisor_regime_policy.sql 이 주석까지 갱신한다
ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS regime_json JSONB DEFAULT NULL;
-- 판단 품질 개선(2026-12-21): 채점 동일가중 벤치마크 병기. 기존 DB 는 db/migrate/20261221_01_candidate_score_eq_bench.sql 이 주석까지 갱신한다.
-- 도구 호출 기록 tb_advisor_tool_call 은 위 CREATE TABLE IF NOT EXISTS 가 새로 만든다(주석·변형 설명은 db/migrate/20261221_02_advisor_tool_call.sql)
ALTER TABLE tb_advisor_candidate_score ADD COLUMN IF NOT EXISTS bench_eq_ret  DOUBLE PRECISION DEFAULT NULL;
ALTER TABLE tb_advisor_candidate_score ADD COLUMN IF NOT EXISTS excess_eq_ret DOUBLE PRECISION DEFAULT NULL;
