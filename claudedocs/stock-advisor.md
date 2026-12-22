# AI 시장 판단(advisor) 운영 문서

- 모듈 `kr.hvy.blog.modules.advisor`, 테이블 `tb_advisor_*` 16개(`db/advisor-schema.sql`, 시드 `db/advisor-seed.sql`; 13번째 `tb_advisor_morning_check` 는 advice-v3, 14번째 `tb_advisor_chat` 은 chat-v1 §11, 15번째 `tb_advisor_pick_note` 는 note-v1 §1.6, 16번째 `tb_advisor_tool_call` 은 도구 섀도 §15.6), REST `/api/advisor/admin/**`(ROLE_ADMIN)
- 작성 2026-09-13. 계획 원문 `~/.claude/plans/elegant-singing-glade.md`. 수집 계층은 `claudedocs/stock-collect.md`.
- 2026-09-25 갱신(M1~M8 멀티 호라이즌·아침 재판정·KOSPI200·채팅 도구·국면 정책·H20·H60/H180): 잡 스케줄 §1, 종류·변형·호라이즌 §1.10, 사전 등록 판정 목록 §8, 배포 절차 §10.1, 알려진 한계 §10.2, 채팅 도구 18종 §11.2. 원인 측정 SQL(M0)은 `claudedocs/advisor-m0-measurements.md`.
- 2026-09-27 갱신(매수 전용 판단·0픽 관망·Slack table 블록·regime-policy-v2): §1.11, 정책 표 v2 §1.7, 사전 등록 창 재시작 §8, KPI 관망 지표 §7.
- 2026-12-21 갱신(판단 품질 개선 — 빈 판단 차단·근거 비율·가중치 주간 변동 상한·국면별 IC·동일가중 벤치·도구 섀도 LLM_TOOLS): §15. 변형 표 §1.10, 설정 §2, 알림 §6, KPI §7, 가중치·룩어헤드 §8, 배포 §15.7, 미확인 §15.8.
- 2026-12-22 갱신(advice-v12 비교 실험 — 섀도 LLM_AA·LLM_V12, 변형 간 날짜 대응 비교 `pairs`, 인용 판정 `guard_json.cited`, 지수 시가 기준 병행 채점 `INDEX_OPEN`): §16. 변형 표 §1.10, 설정 §2, 채점 §7, 배포·채우기·롤백 §16.6, 한계 §16.7.
- **투자 자문이 아니다.** 개인 실험이며 모든 Slack 메시지에 면책 문구가 고정된다.

## 1. 한 바퀴 (선순환)

시각 순서다(2026-09-25, M1~M8 반영). cron 은 전부 `zone=Asia/Seoul` 이고, 켜고 끄는 키는 `scheduler.<키>.enabled`(기동 시 평가)다. advisor 잡은 `advisor.enabled` 도 true 여야 등록된다.

| 시각(KST) | 잡(`AdvisorJobType`) | 스케줄러 키 · cron | 종류(kind) | 요약 |
|---|---|---|---|---|
| 05:30 평일 | stock MASTER | `stock-master` `0 30 5 * * MON-FRI` | — | 종목 마스터·이력(`tb_stock_master_history`, KOSPI200 PIT 의 원천) |
| 06:30 화~토 | stock OVERSEAS | `stock-overseas` `0 30 6 * * TUE-SAT` | — | 미국 지수·환율(밤사이 블록의 원천) |
| 07:30 평일 | **MORNING_CHECK** | `advisor-morning-check` `0 30 7 * * MON-FRI` | (DAILY 를 점검) | 규칙 점검, LLM 없음, 원 판단 불변 |
| 07:40 평일 | **MORNING_ADVISE** (M4) | `advisor-morning-advise` `0 40 7 * * MON-FRI` | MORNING | 저녁 LIVE 를 밤사이 정보로 KEEP/DROP/ADD, 08:50 이후 SKIPPED |
| 12:00 평일 | **INTRADAY** | `advisor-intraday` `0 0 12 * * MON-FRI` | (DAILY 를 점검) | 일치율·픽 노트(note-v1) |
| 18:30 평일 | stock DAILY | `stock-daily` `0 30 18 * * MON-FRI` | — | 일봉·지표 수집 (advisor 의 입력) |
| 19:30~19:55 5분 간격 | **ADVISE** | `advisor-advise` `0 30/5 19 * * MON-FRI` | DAILY | 일일 판단(T+5) |
| 금 20:10 | **ADVISE_H20** (M7) | `advisor-h20-advise` `0 10 20 * * FRI` | H20 | 20거래일 LLM 판단, h=20 세트 없으면 SKIPPED |
| 금 20:20 (짝수 ISO 주만) | **ADVISE_H60** (M8) | `advisor-h60-advise` `0 20 20 * * FRI` | H60 | 규칙 선택 + LLM 서술. 홀수 주는 run 없이 반환 |
| 평일 20:30 (그 달 첫 거래일, 미발행이면 5거래일까지 따라잡기) | **ADVISE_H180** (M8) | `advisor-h180-advise` `0 30 20 * * MON-FRI` | H180 | 규칙 선택 + LLM 서술. 그 외 날은 run 없이 반환 |
| 일 03:00 | stock WEEKLY | `stock-weekly` `0 0 3 * * SUN` | — | 재무(`tb_stock_financial`, M8 장기 팩터의 원천) 등 |
| 일 08:00 | **WEEKLY_REVIEW** | `advisor-weekly-review` `0 0 8 * * SUN` | (DAILY 학습) | 학습 호라이즌(5·20)마다 가중치 세트, 교훈, 보고 |
| 수동 | SCORE / IC_BACKFILL / ADVISE_ADHOC | — | ADHOC(채팅) | 채점 보충 / IC 사전 추정(`?horizon=`) / 채팅 `requestAdvice`(§1.10) |

- prod 는 위 advisor 스케줄러가 전부 `true` 다(`application.yml` prod 문서).
- default(로컬) 문서는 전부 `false` 다.
- `stock-macro`·`stock-eventfeed` 는 prod 에서도 아직 `false` 다(§1.5).
- 영업일 판정(`MarketCalendarService.isTradingDay` — 게이트·MORNING_CHECK·MORNING_ADVISE·INTRADAY·`TradingCalendar` 가 공통으로 쓴다): 오늘 이전 날짜는 `vw_stock_market_calendar`(KOSPI 지수 일봉 날짜 = 실제 거래 발생일)가 정본이고, 오늘·미래와 뷰가 덮지 않는 구간은 휴장일 테이블(없으면 평일=개장)이다. 2026-12 전에는 과거도 휴장일 테이블만 봐서 테이블에 빠진 임시공휴일을 개장일로 판정해 과거 기준일 실행이 오경보·SKIP 할 수 있었다.

아래 표는 원래 일일 흐름의 상세다.

| 시각(KST) | 잡 | 내용 |
|---|---|---|
| 18:30 평일 | stock DAILY | 일봉·지표 수집 (advisor 의 입력) |
| 19:30~19:55 5분 간격 | **ADVISE** | 게이트(DAILY 완료·PRICE/DERIVED OK) → 채점·IC 증분 → 시장 특징(지수·수급·해외·섹터·σ + **규칙 추세·관측 기준일·적용 구간**) → 정량 스크리닝(KOSPI 유니버스 `advisor.markets` ≈ 수백 → 컷 → 후보 30, 섹터당 ≤4) → 근거 비율 기록(§15.2) → 정량 top-N 섀도 → 프롬프트(recentOutcomes 확정 빈도표는 확정 노트 ≥10 이면, 실적 블록·교훈은 300 게이트 뒤) → LLM 판단(strict JSON, 후보 enum) → 가드 → 빈 판단이면 1회 재요청, 그래도 비면 관망(§15.1) → 저장(`memory_json`)·입력 스냅샷 → **#hvy-advisor 발행** → (메모리가 하나라도 실렸고 `nomem-weeks` 창 안이면) 메모리 없는 LLM 섀도 → 뉴스 없는 섀도(조건) → v12 비교 섀도 LLM_AA·LLM_V12(켜져 있고 기간 안일 때, §16.1) → 도구 섀도 LLM_TOOLS(켜져 있고 기준일이 오늘일 때, §15.6) |
| 07:30 평일 | **MORNING_CHECK** | 06:30 해외 수집 뒤·09:00 개장 전. 밤사이 미국 마감 수익률 × 기준일 β(주 심볼)로 **예상 갭**을 계산해 직전 판단의 지수 방향을 유지/강화/주의 판정(규칙 기반, LLM 없음, 원 판단 불변). `tb_advisor_morning_check` 1행 + Slack 짧은 보고. h=1 채점에서 D+1 시가 갭과 대조(`MORNING`) |
| 12:00 평일 | **INTRADAY** | 직전 영업일 판단을 KIS 현재가로 대조해 일치율·판정을 보고하고, 픽마다 시가 대비·지수 대비 초과·z 를 재 결정론 분류(ON_TRACK·MARKET_DRAG·IDIOSYNCRATIC·OVERSHOOT·FLAT) + assist 회고 1회를 `tb_advisor_pick_note` 에 남긴다(note-v1, §1.6). T+5 채점이 CONFIRMED/REFUTED 로 확정하고, 다음 판단 프롬프트에는 **확정 빈도표(recentOutcomes)만** 들어간다(회고 문장은 기록·보고용) |
| 08:00 일요일 | **WEEKLY_REVIEW** | 확정 재채점 → IC 가중치 세트(n_eff 게이트, 주간 변동 상한 §15.3) → 교훈(누적 픽 게이트) → 동결 입력 재실행 Jaccard → 주간 보고 → 보존 정리(프롬프트 스냅샷·도구 호출 기록, `advisor.retention-days` 180일, 메타 `promptInputsDeleted`·`toolCallsDeleted`) |
| 수동 | SCORE / IC_BACKFILL | 채점 보충 / IC 사전 추정(1회) |

학습 신호는 두 층으로 분리된다(2026-09-13 설계 검토): **시그널 가중치 = 설정 시장(KOSPI) 유니버스 rank-IC**(하루 수백 종목), **LLM 부가가치 = 픽 − 후보군 평균 초과수익**. 픽 적중률로 가중치를 만지지 않는다.

### 1.1 시간축 (advice-v2, 2026-09-13)

판단에는 세 개의 시간축이 있다. 프롬프트·Slack·DB 가 모두 같은 값을 쓴다.

| 축 | 원천 | 누가 정하나 | 채점 |
|---|---|---|---|
| **관측 기준일** `dataAsOf` | 국내 종가 = 기준일, 수급(당일 잠정), 섹터 MV, 미국 지수 = **T-1 마감**(FX 제외 지수 심볼의 최소 날짜, `globalAgeTradingDays` 2 이상이면 Slack ⚠️) | 데이터 | — |
| **적용 구간** `window` | 진입 D+1 시가 ~ 청산 D+h 종가. `TradingCalendar`(영업일 판정 — 미래는 휴장일 테이블, 미수집 날짜는 평일=개장) 로 **예정** 계산, 실제는 채점 시 `vw_stock_market_calendar` 로 재확정 | 캘린더 | 픽·INDEX 채점 창 |
| **중기 추세** `market.trend` | 지수별(0001·1001) 규칙 라벨 BULL/SIDEWAYS/BEAR — 성분 5개(종가/MA20, MA20/MA60, MA60/MA120, 60일 수익률 ±5%, MA20 상회 종목 비율 ≥0.60/≤0.40) 각 −1/0/+1 의 합이 ≥+2 강세, ≤−2 약세. **confirm-days(2) 연속 같은 raw 라벨일 때만 전환**(휩소 방지). 정의는 `TrendSql` 하나이고 판단·채점·기저율이 공유 | 규칙(LLM 이 바꿀 수 없음) | 라벨 자체는 정답이므로 채점 대상 아님 |
| **추세 지속 전망** `trendOutlook` | 지수별 `persist`(WITHIN_5D / ABOUT_20D / BEYOND_20D) + `confidence` + `invalidation`(NONE / BELOW_MA20 / BELOW_MA60 / ABOVE_MA20 / ABOVE_MA60 — 수치 레벨은 받지 않는다) | LLM | h=20 진단 패스에서 `TREND`·`TREND_INV` (§7) |

`MarketRegimeCode`(RISK_ON/NEUTRAL/RISK_OFF, 5거래일 위험 선호)와 `MarketTrendCode`(중기 추세)는 **다른 축**이다 — 강세장 안의 단기 위험 회피가 실재하므로 합치지 않는다. 시장 breadth 는 새 MV `mv_stock_market_breadth_daily`(stock 모듈, DAILY DERIVED 가 갱신)에서 온다. 교훈 condition 에 `trend` 키가 추가됐고(lesson-v2) 이 조건은 규칙이 기준일에 확정한 **오늘** 값으로 판정한다(`regime` 조건은 여전히 어제 LIVE 국면).

### 1.3 뉴스·사건 입력 (advice-v4, 2026-09-13 · 원천 교체 2026-09-20) — advisor 주입은 기본 off

비정형 입력은 LLM 의 진짜 우위이지만 **백테스트가 불가능**하므로(헤드라인은 실시간 조회) 가치는 섀도로만 잰다. **2026-09-20 KIS 종합 시황/공시 제목 수집을 제거**했다("내용이 별로 없다" 는 사용자 결정) — 헤드라인 원천은 GDELT(§1.5)이고 `tb_stock_news`·`NewsFeatureService`·`citedNews`·NONEWS 섀도는 source 무관이라 그대로 쓴다. GDELT 헤드라인은 종목 태그가 없어 전부 **시장 헤드라인 슬롯**으로 들어간다(`byTicker` 는 비어 있다). 운영 DB 의 KIS 행은 `DELETE FROM tb_stock_news WHERE source = 'KIS'` 로 지운다(남겨도 무해하나 36h 창의 시장 슬롯을 먹는다).

- 수집(stock 모듈, `NEWS` 잡 = `GdeltCollectJob`, `scheduler.stock-eventfeed` 화~토 06:40·평일 19:20): §1.5. 제목·관측 시각(seendate UTC)·매체 도메인·언어만 있고 본문·종목 태그는 없다. 중복 키 = (source, 정규화 제목 sha256, published_at) + (source, url 해시 `serial_no`) — 같은 기사를 다른 seendate 로 재보고하는 GDELT 특성.
- 주입(advisor, `advisor.news.enabled`): `NewsFeatureService` 가 판단 시각(= min(now, 기준일 `cutoff` 20:00 KST) — 사후 재실행에서도 미래 기사가 새지 않게) 이전 `window-hours`(36) 창에서 시장 헤드라인 ≤12·후보 종목별 ≤3·전체 ≤40 을 골라 `N1…` id 를 붙인다. 프롬프트 `news{asOf, windowHours, columns, market[[id,time,title]], byTicker{tkr:[…]}}` 는 candidates 뒤에 실리고 **news 전용 자 상한(7,000)** 을 넘으면 후보별 → 시장 순으로 먼저 줄인다(뉴스가 후보를 밀어내지 않는다). 룩어헤드 방어는 수집 시각이 아니라 **작성 시각(published_at ≤ 판단 시각)** 이다.
- 출력·가드: 픽마다 `citedNews`(그날 id enum 주입) — 입력에 없던 id 는 인용만 제거(`unknownNews`), 다른 종목에만 태깅된 기사 인용은 제거(`newsMismatch`), 픽은 버리지 않는다. `tb_advisor_advice.news_ids`, `tb_advisor_pick.cited_news` 에 저장. 주간 재현성 재실행은 동결 페이로드의 news id 도 스키마 enum 에 넣는다. Slack 에는 제목 원문을 싣지 않는다(재배포 우려) — thesis 안 요약만.
- 섀도 `LLM_NONEWS`: 뉴스가 실린 첫 LIVE 판단부터 `advisor.shadow.nonews-weeks`(8) 동안 뉴스 블록만 뺀 같은 입력(메모리는 LIVE 와 같음)으로 한 번 더 판단. 요인 분리 — LIVE=뉴스+메모리, LLM_NOMEM=뉴스 있음·메모리 없음, LLM_NONEWS=메모리 있음·뉴스 없음. **뉴스 가치 = LIVE − LLM_NONEWS** 를 `GET /scores/summary` 변형 표에서 8주 뒤 se 와 함께 본다(se 안이면 뉴스 off). 호출 수는 메모리 전 2/일, 후 3/일.

### 1.4 KOSPI 한정 유니버스·근거 전문 Slack (advice-v5, 2026-09-13)

09-11 판단 메시지의 픽 근거가 `…` 로 잘려 읽을 수 없던 문제와 "종목 추천은 KOSPI 로" 결정을 함께 반영했다.

- **말줄임의 원인은 프롬프트가 아니라 Slack 계층**이었다. 프롬프트 200자·가드 400자·DB 600자 모두 여유가 있는데 `DailyAdviceMessage` 가 픽 10개를 section 1개(Block Kit 3,000자 상한)에 몰아넣느라 한글 29자/19자로 잘랐다. v5 부터 **픽마다 section 1개** 에 전문을 싣는다(픽당 ≤ ~830자, 블록 수 고정 14 + 픽 ≤10 = 24 ≤ 50; `pick-max` 를 36 넘게 올리면 상한). 근거 첫 줄, `⚠` 리스크는 같은 인용의 둘째 줄.
- **유니버스 = `advisor.markets`(기본 `[KOSPI]`)**. 필터는 스크리닝·rank-IC 가 공유하는 `FeatureSql.featureCtes()` 의 feat CTE 한 곳(`ms.market_type IN (:markets)`)이라 백분위 점수·유니버스 수·IC 표본이 같은 유니버스를 쓴다. 기동 시 `MarketType` 코드 검증(빈 목록·오타는 기동 실패). run 메타 `markets` 로 어느 유니버스 판단인지 남는다. 종목 헤딩은 `*종목 (n) · KOSPI*`.
- **그대로인 것**: 시장 국면 `kospiDir/kosdaqDir`·추세 전망 `trendOutlook.kosdaq`·KOSDAQ 추세 라벨·채점(지수·breadth MV 기준, strict 스키마와 맞물림), 섹터 지표(`mv_stock_sector_daily` 양시장 전체 — 프롬프트에 "후보 없는 섹터를 주도 섹터로 고르지 말라" 명시), 픽 벤치마크(후보의 `bench_index_code`, KOSPI → 0001), QUANT_TOPN·"후보군 대비" KPI(같은 후보 목록).
- **프롬프트 v5**: 1행 범위(시장 판단은 양지수, 픽은 KOSPI), candidates 가 KOSPI 만임을 명시, thesis **300자**/risk **150자** + 구조(근거 특징 2~3개 → 해석 → 적용 구간 기대 흐름 / 리스크 = 틀리게 만들 조건 + 첫 신호). 가드 400/300·DB 600 은 그대로. 출력 토큰이 늘어난다(관찰 항목).
- **전환 절차(배포 후 1회)**: 저장된 IC 행은 양시장 기준이므로 `POST /api/advisor/admin/jobs/IC_BACKFILL`(baseDate 없이) 로 덮어쓴다(`SignalIcWriter.upsert` 가 (signal_code, trade_date) 키로 교체, BACKFILL 세트 새로 활성화). 증분은 `maxTradeDate()+1` 부터만 계산하므로 **자동으로 재기준화되지 않는다**. 전환일(2026-09-1x, 첫 v5 LIVE run) 을 기록해 둘 것 — 이전 LIVE 픽·교훈 셀·"후보군 대비" 90일 창은 양시장 후보와 섞인다(run 7회 시점이라 실질 영향 없음). 후보가 `pick-min`(3) 아래로 떨어지면 ADVISE 가 FAILED 이므로 첫 주 `metadata.cut` 을 본다.

### 1.5 거시 위험 지표·사건 피드 수집 (2026-09-20, stock 모듈) — advisor 주입은 뒤 단계에서

계획 `~/.claude/plans/moto-planner-agent-pasted-content-id-39-crystalline-rivest.md` 의 Phase 1a. KIS 가 주지 않는 VIX·미국 국채 수익률과 국제 사건 스트레스를 **키 없는 공개 원천**에서 받는다. 아직 프롬프트에는 넣지 않는다 — 시장 시계열은 라이브 섀도(8주 n_eff≈8)로 가치를 잴 수 없어 2015~ 이력 검정(Phase 1b: 규칙 국면 기저선 `REGIME_RULE`)이 먼저다.

| 잡 | 원천 | 테이블 | 스케줄(`scheduler.*`) | 창·백필 |
|---|---|---|---|---|
| `MACRO`(`MacroCollectJob`) | CBOE 일별 지수 CSV(`VIX`, 1990~) · 미국 재무부 일별 수익률 CSV(`UST10Y`·`UST2Y`, 연도별 파일, URL 의 `{year}`) — yml `macro.series` "시리즈:원천:URL" | `tb_stock_macro_daily(series_code, obs_date, value, source, available_from, observed_at)` | `stock-macro` 화~토 06:35·08:35 | 최근 `macro.lookback-days`(10) upsert. 백필 `POST /api/stock/admin/collect/MACRO {"startDate":"2015-01-01"}` |
| `NEWS`(`GdeltCollectJob`) | GDELT DOC 2.0 API — yml `gdelt.themes` "코드:표시명:쿼리" 6개(KR_GEO·KR_GEO_KO·US_CN_TRD·WAR·SEMI_REG·FIN_STRESS) | 시계열 `tb_stock_event_timeline(theme_code, obs_date, source LIVE\|BACKFILL, article_vol, total_vol, vol_ratio, avg_tone)` + 헤드라인 `tb_stock_news(source='GDELT')` | `stock-eventfeed` 화~토 06:40(`cron-am`)·평일 19:20(`cron-pm`) | 시계열 최근 `gdelt.timeline-days`(30) 완결 UTC 일자, 헤드라인 최근 `window-hours`(36). 백필 `{"startDate":"2017-01-01"}` 은 시계열만(source=BACKFILL, 90일 청크) |

- **관측 가능 시각(룩어헤드)**: 거시는 `available_from = obs_date + macro.available-lag-days(1)` 이고 특징 SQL 은 반드시 `available_from <= 기준일 AND obs_date < 기준일` 둘 다 건다. `observed_at` 은 최초 수신 시각이라 정정에도 갱신하지 않는다. GDELT 시계열은 완결된 UTC 일자만 저장하고(오늘 UTC 제외) **LIVE 행은 재수집이 덮어쓰지 않는다**(BACKFILL 만 갱신) — 당시 알 수 있었던 값 보존. 헤드라인은 `published_at = seendate` 로 기존 창 규칙 그대로.
- **라이브 원천 = 백필 원천**: 시리즈당 URL 하나. FRED(`VIXCLS`·`DGS10`)는 익영업일 게시라 T-2 가 되고 Stooq 는 JS 봇 검증 페이지를 돌려줘(2026-09-20 실측) 둘 다 제외했다. 달러지수는 `kis.overseas` 의 `FX@KRW` 가 있어 넣지 않는다. WTI 는 키 없는 안정 원천이 없어 보류. `KisOverseasSymbolManualTest`(미작성)로 KIS 가 VIX·10년물 심볼을 주면 어댑터 대신 `kis.overseas.symbols` 1줄이지만 저장 위치는 그대로 `tb_stock_macro_daily`.
- **GDELT 제약**: 요청 간격 5초 미만이면 429("one every 5 seconds") — 어댑터가 **직전 응답 수신 뒤** 6초를 강제하고 429 는 120초 백오프 1회(2026-09-20 첫 실측은 60초 간격에서도 429 가 섞였다). 30일 창·6테마·3모드 = 18호출이고 응답 1건이 12~28초라 정상이어도 ≈ 6~8분, 429 가 이어지면 18분 이상이다(아래 실측).
  - **2026-12-22 실측·수정**: ① TLS 핸드셰이크가 ≈10초라 연결 타임아웃 10초에서 전부 `Connect … Read timed out` → `gdelt.connect-timeout-seconds` 30. ② 공통 `RestClientConfigurer` 의 4xx 기본 처리기가 예외를 던지지 않아 429 백오프가 운영에서 타지 않았다 → 어댑터가 요청별 `onStatus` 로 직접 상태 예외를 던진다(회귀 테스트는 운영 구성 클라이언트 + 로컬 HttpServer 스텁). ③ 간격을 요청 시작 시각부터 재서 응답이 느리면 다음 호출이 응답 19ms 뒤에 나갔다(직후 `NoHttpResponseException`) → 응답 수신 시각 기준으로 변경. ④ 30초×3 재시도는 거절만 쌓아 120초×1 로 변경. ⑤ 쿼리 문법: OR 블록은 중첩 불가·AND 는 공백(`SEMI_REG` 가 "Parentheses…" 비 JSON 안내문으로 거절됨), 비영어 기사도 영어 키워드로 검색(한국어 키워드 `KR_GEO_KO` 는 3모드 0행) → 두 쿼리 수정(실효성은 다음 실행에서 확인).
  - **운영 수동 실행 run 502(①② 만 반영된 상태, 17:13~17:31 KST, 18분 14초)**: 6테마 전부 실패(429 5건·쿼리 문법 1건), rows=0, PARTIAL. 30초 백오프로 40초 이상 띄운 재시도도 429 였고 429 응답 자체가 ≈12초 걸렸다. 같은 날 같은 공인 IP 에서 로컬 실측을 여러 번 했고 run 502 초반 5분은 로컬 실측과 겹쳤으므로(운영 서버와 개발 PC 가 같은 공유기 뒤) **IP 페널티인지 상시 과부하인지 가르지 못했다** — 몇 시간 호출을 쉰 뒤 운영 수동 1회로 재측정한다. 로컬 실측은 운영 잡이 도는 동안 금지.
  - **미확인**: 문서(2017 게시)는 `startdatetime` 이 "최근 3개월 이내" 라고 한다 — 2017~ 시계열 백필이 되는지 백필 전에 확인. 테마 안에서 헤드라인 호출이 실패하면 앞서 저장한 시계열은 DB 에 남지만 run 의 `rows` 카운터에는 더해지지 않는다(run 502 `KR_GEO={timelineRows=28, error=429}` 인데 rows=0 — 집계 누락이지 데이터 손실은 아니다).
  - `timelinetone` 은 짧은 창에서 **시간 단위** 버킷으로 오므로 잡이 UTC 일자로 묶는다(기사량 합, 전체량 합, 기사 수 가중 톤). 원 건수(`article_vol`)는 감사용이고 특징은 `vol_ratio`·`avg_tone` 의 250일 z·백분위만 쓴다. 테마 코드는 10자 이내(`tb_stock_news.provider_code` 폭).
- run 메타: MACRO `series{VIX:{fetched,rows,latest,lagDays}}` — 06:35 실행에서 `lagDays` 가 1 이면 T-1 확보, 2 면 게시 지연(08:35 가 보충). NEWS `themes{code:{timelineRows,articlesFetched,articlesInserted|error}}`. 시리즈·테마 단위로 실패를 격리하고 run 은 PARTIAL(`CollectNotifier` 규칙 그대로). 본문 0바이트·헤더 변경은 조용한 0행이 아니라 실패다.
- 실측(스케줄 on 전, 키 불필요): `MACRO_PROBE=true ./gradlew test --tests "*MacroSourceManualTest"`(형식·lagDays), `GDELT_PROBE=true ./gradlew test --tests "*GdeltDocManualTest"`(30일 창 버킷 해상도·volraw 의 norm·artlist 필드·429 빈도). 통과하면 prod `scheduler.stock-macro.enabled`·`scheduler.stock-eventfeed.enabled` 를 true 로 재기동.

### 1.6 섹터 기간 모멘텀·12:00 오답노트·2계층 메모리 (advice-v6 · note-v1, 2026-09-21)

운영 시작 뒤 사용자가 느낀 세 문제 — 섹터 관점이 5일 하나뿐, 12:00 점검이 "맞았다/틀렸다" 집계에서 끝남, 교훈 주기가 너무 김(300 게이트) — 를 한 브랜치(`feat/advisor-sector-momentum-notes`, 계획 `plan/advisor-sector-momentum-notes.md`)에서 세 축으로 풀었다. 퀀트 규율 검토 권고를 전부 채택한 **사용자 결정 4건**이 설계의 뼈대다.

| 결정 | 내용 | 이유 |
|---|---|---|
| ① 노트의 다음 판단 반영 | **T+5 로 확정된 결정론 빈도표만** 프롬프트에. LLM 회고 문장(deviation·why·hypothesis)은 DB·Slack·관리자 기록용, 프롬프트 미주입(가설 주입 플래그도 구현하지 않음) | D+1 09:00→12:00 3시간 수익률의 분산은 T+5 의 약 9% 이고 종목 1일~1주 구간은 단기 반전 우세라 반나절 방향은 잔여 4.5일에 예측력이 0 이거나 음. 그 위의 "왜" 는 노이즈에 붙인 서사이며 다음날 주입은 n=1 일화 학습 = 교훈 게이트(n≥20·\|t\|≥2)의 우회 |
| ② 섹터 모멘텀 | **프롬프트 v6 + 정량 시그널 동시**(점수 반영은 배포 후 `IC_BACKFILL` 뒤) | 프롬프트만 바꾸면 LIVE−QUANT_TOPN(LLM 부가가치)에 특징 효과가 섞인다. "꾸준히 오른" 은 **시장 대비 초과 3구간**으로 — 절대 양수 3구간은 강세장 전부 통과·약세장 공집합이라 섹터 선택이 아니라 시장 타이밍으로 퇴화 |
| ③ 교훈 체계 | **그대로 + t 통계의 se 를 base_date 클러스터로 보정**(300 게이트 유지) | 게이트를 낮추면 n≥20 셀은 regime 단독만 남아 시그널×섹터 교훈은 0건 또는 우연 통과. 진짜 문제는 같은 날 픽의 공통 요인·5일 창 겹침으로 픽 단위 se 가 1.7~2배 과소인 것 |
| ④ 가치 측정 | **LLM_NOMEM 섀도 8주 병행**(judge +1회/일) + `nomem-weeks` 미사용 결함 동시 수정 + 사전 등록 판정(§8) | 8주(n_eff≈13, se≈0.55%/5일)로는 "행동을 바꾸는가·크게 해치는가" 만 답할 수 있다. 0.2%/5일 을 t=2 로 보려면 약 1,200일 |

**축 A — 섹터 기간 모멘텀(advice-v6).** 원천은 `mv_stock_index_metric` 의 **KOSPI 업종 지수** 행(`tb_stock_sector_map.sector_code` = `tb_stock_index_daily.index_code`, 이미 `ret_5d/20d/60d` 계산됨). 업종 지수는 KOSPI 종목만으로 구성된 시총가중 공식 지수라 기존 `mv_stock_sector_daily` 동일가중(양시장, KOSDAQ 종목 수가 지배)과 KOSPI 후보의 불일치가 사라진다. sectors 표에 `rs5/rs20/rs60`(업종 지수 − KOSPI 0001, 소수), `mom`(세 구간 백분위 평균, members≥5 섹터끼리, 등가중·튜닝 금지), `consistent`(rs5>0∧rs20>0∧rs60>0), `overheated`(업종 5일 수익률 > `overheated-sigma`(2.0)×σ5d(0001)) 가 **맨 뒤에** 붙고 top 8 정렬이 `cw5`→`mom` 으로 바뀌었다. 후보 행에도 `secRs60`·`secCons`(1/0/null — 업종 지수 없으면 null) 를 실어 LLM 이 두 표를 조인하지 않게 한다. 정량 시그널 `SECTOR_MOM_20D`·`SECTOR_MOM_60D`(feat CTE `sector_rs_20d/60d`, base 0.05, IC 학습) 는 시드에 있지만 **활성 세트에 행이 없어 `IC_BACKFILL` 재실행 전엔 점수에서 빠진다**(프롬프트 특징은 즉시). 주도 섹터 enum 은 후보가 있는 섹터로 한정(bottom 을 고를 수 없음), `SectorCall.consistent` 저장 → SECTOR 채점 consistent 분할(§7). 가드는 `secCons=0` 또는 `overheated` 섹터 LONG 픽의 확신을 `non-consistent-conviction-cap`(0.70) 으로 **기계 클램프**(stats `capNonConsistent`·`capOverheated`) — 프롬프트 문구만으로 두지 않는다. 지수가 없는 섹터는 rs·mom null·consistent false 로 규칙 8 폴백("3구간 초과 미충족" reason) 경로만 돈다.

**축 B — 12:00 오답노트(note-v1).** `IntradayCheckJob` 을 `AdvisorSteps` 로 단계화: `INDEX`(격리, 지수 2+벤치) → `PICKS`(필수, KIS 조회·정량·`PickDeviation.classify` 결정론 분류, `KisPriceResponse.Output` 에 시가·고저·기준가 맨 뒤 추가) → `REFLECT`(격리, FLAT 아닌 픽만 assist 1회, `intraday-note-system-v1.md`·`NoteSchemaFactory`, 전부 FLAT 이거나 `note.enabled=false` 면 SKIPPED) → `SAVE`(필수, check 1행) → `NOTES`(격리, note N행 — 노트 테이블이 아직 없어도(배포 전) 기존 점검은 산다) → `PUBLISH`(격리, Slack 픽 줄 ≤10). 어느 격리 단계가 죽어도 일치율·판정·Slack 은 유지되고 run 은 PARTIAL. 정량: `sinceOpen = current/open−1`(**진입가 대비, 1차 지표** — D+1 시가 진입 규약과 정합), `excess = sinceOpen − benchSinceOpen`(지수 시가 있으면 OPEN 기준, 없으면 전일 대비 차 PREV_CLOSE 폴백 → `tags_json.excessBasis`), `z = excess / (vol20×√(경과/6.5))`(경과 = 개장→12:00, 정규 3시간·연중 첫 거래일과 `advisor.intraday.late-open-dates` 는 10:00 개장이라 2시간). 분류 `PickNoteClass`: FLAT(\|z\|<1, 회고 생략) · ON_TRACK(방향 일치) · MARKET_DRAG(시장 동반 하락 — 지수 대비 초과는 작지만 픽 자체가 유의하게 하락, 자체 등락 z ≤ −임계) · IDIOSYNCRATIC(지수 대비 −1σ 이상 뒤처짐) · OVERSHOOT(z≥2, 되돌림 경고), AVOID 는 부호 반전. 회고 출력 {deviation ≤120·why ≤200·hypothesis ≤120(티커·종목명·날짜 금지 — 위반은 null 저장)·tags{signals⊂SignalCode, sector, regime}}. 테이블은 **append-only·bitemporal**: `UNIQUE(check_id, ticker)`, 12:00 관측을 UPSERT 로 덮지 않고, 집계는 (advice, ticker) 별 `noted_at` 가장 이른 행(정규 점검 밖 `offHours=true` 는 기록만). `ScoreJob` 이 h=5 PROVISIONAL 저장 직후 `finalize` — `final_excess = excess_ret`, `status = sign(excess_rate)==sign(final_excess) ? CONFIRMED : REFUTED`(12:00 초과가 없던 행은 OPEN 유지 + finalized_at 만). 결정 호라이즌 채점은 끝났는데 픽의 초과수익이 없으면(MISSING·벤치 결측) 그 픽 노트도 같은 규약으로 닫는다(`PickNoteRepository.closeWithoutExcess` — 상태 OPEN·final_excess NULL 그대로, finalized_at 만) — 확정 집계·`OPEN 노트 10영업일 초과` 경보·NOTE_SWEEP 대상에서 빠진다. 결정 호라이즌 채점 행이 아직 없으면 건드리지 않는다. 직후 호출이 격리 실패했던 판단은 `ScoreJob` 의 `NOTE_SWEEP` 단계(OPEN·미확정 노트가 있는 판단을 매 run 훑어 재시도, 결정 호라이즌 채점이 없으면 0건)가 보충한다. 12:00 값은 이 테이블에만 살고 픽·후보·채점·IC·교훈 SQL 은 읽지 않는다(`AdvisorSqlBoundaryTest` 가 소스 문자열로 단언).

**축 C — 2계층 메모리.** 빠른 층 = `recentOutcomes`(`RecentOutcomesService`): 기준일 앞 `note.window-trading-days`(20) 거래일의 확정 노트를 `finalized_at·noted_at ≤ 기준일 note.cutoff(20:00 KST)` 로 읽어(사후 재실행에서 미래 확정 차단) `class × secCons` 빈도표 `{windowTradingDays, finalizedAsOf, columns:[class,secCons,n,confirmRate,meanFinalExcess,se,underpowered], rows}` 로 만든다. 확정 노트 < `min-finalized`(10) 이면 블록 생략(run 메타 `skip.NOTES`), 행은 n 상위 `max-rows`(5), `underpowered = n<30`, secCons 없음은 `"-"`. 프롬프트 위치는 scoreboard 뒤·lessons 앞, 지시는 "확신을 **한 단계(0.05) 안에서만**, underpowered 는 참고만, 종목 추가·제거·순위 변경 금지". 느린 층 = scoreboard·lessons(300 게이트 그대로). 헤더 `memory_json = {recentOutcomes: 행수, lessons: [id], scoreboard: bool}` 은 **하나도 실리지 않으면 NULL**(NOMEM 섀도도 NULL) — `AdviceWriter.firstMemoryAdviceDate()`(LIVE 의 MIN(base_date) WHERE memory_json IS NOT NULL) 가 NOMEM 창의 시작점이다. `SHADOW_NOMEM` 실행 조건은 `memoryInjected && nomemShadowOpen(baseDate)`(첫 메모리 판단일 + `shadow.nomem-weeks`(8) 이내, NONEWS 와 동형) 로 바뀌어 **2026-09-21 까지 `nomem-weeks` 를 읽는 코드가 없어 NOMEM 이 영구 병행이던 결함이 수정**됐다(skip 사유 "메모리 미주입"/"섀도 기간 종료"). 300 전에는 scoreboard·lessons 가 비어 NOMEM = "노트만 뺀 것" 이라 정확히 1요인이다. 주간 보고 KPI 블록에 `LIVE vs NOMEM(최근 4주): 픽 Jaccard 평균·|Δconviction| 평균 (n=일수)` 와 `OPEN 노트 10영업일 초과: N건`(finalize 정지 경보, `PickNoteRepository.countStaleOpen`) 2줄이 붙는다(`MEMORY` 단계, 격리). 교훈 셀의 t 는 base_date 클러스터 se(`LessonService.clusterT`, D<2 → 0, `Cell.nDays`) 로 바뀌었고 `lesson-system-v2.md` 에 설명 한 줄만 보탰다(스키마 불변, 버전 유지).

### 1.7 합성 국면·사전 등록 정책 표·테마 (advice-v8 · regime-policy-v1, M6, 2026-09-25 → regime-policy-v2, 2026-09-27)

> **2026-09-27 regime-policy-v2(현행)**: 매수 전용 판단(§1.11)으로 AVOID 최대 열을 없앴고, 픽 하한이 사라져 LONG 상한의 바닥이 pick-min 이 아니라 **1** 이다. 확신 상한·변동성 가산은 v1 과 같다.
>
> | 추세 | 매수(LONG) 상한 | 확신 상한 |
> |---|---|---|
> | BULL | pick-max | — |
> | SIDEWAYS | pick-max | 0.80 |
> | BEAR | max(1, pick-max − 2) | 0.70 |
> | vol=HIGH 가산 | — | −0.05(상한이 없던 국면은 0.85) |
>
> DAILY(pick-max 10)는 v1 과 수치가 같다(BEAR 8). 차이는 pick-max 가 작을 때만 난다(예: pick-max 4 → v1 3, v2 2). `regime_json.policy`·`guard_json.policy` 에서 `avoidMax` 키가 빠진다(v1 행은 남는다 — `MarketRegime.Policy` 는 모르는 키를 무시하고 읽는다, `MarketRegimePgTest`). 아래 표와 설명은 v1 이력이다.

브랜치 `feat/advisor-regime-policy`. 규칙 추세(BULL/SIDEWAYS/BEAR)에 **변동성 국면**을 더해 합성 국면을 만들고, 그 국면에 **사전 등록된 정책 표**를 가드가 기계적으로 강제한다. 국면별 **가중치**(계획 M6 (b))는 운영 DB 로 M0 측정(국면별 IC 차이 t≥2)을 먼저 해야 해서 이번에는 넣지 않았다.

- **변동성 국면**(`MarketRegimeService`): KOSPI(`advisor.regime.index-code`) σ20(직전 20거래일 `ret_1d` 표본 표준편차, 창이 꽉 찬 날만)을 기준일 **이전** 최대 5년 σ20 분포의 백분위로 나눈다(`below/hist`). `< 0.30` LOW, `≥ 0.80` HIGH, 그 사이는 NORMAL 이고, 분포 표본이 250 미만이면 UNKNOWN(정책 가산 없음)이다. SQL 전체가 `trade_date ≤ 기준일` 로 잘려 있어 룩어헤드가 없다(`MarketRegimePgTest` 가 미래 극단값을 넣어 검증).
- **정책 표**(`RegimePolicy`, yml `advisor.regime.policy`). ★ **수치를 바꾸면 `version` 을 올린다(새 버전).** 판단마다 `regime_json.policy.version` 이 남는다.

  | 추세 | LONG 상한 | LONG 확신 상한 | AVOID 최대 |
  |---|---|---|---|
  | BULL | pick-max(기존) | — | 2(기존) |
  | SIDEWAYS | pick-max(기존) | 0.80 | 2 |
  | BEAR | max(pick-min, pick-max − 2) | 0.70 | 4 |
  | vol=HIGH 가산 | — | 위 상한 −0.05(상한이 없던 국면은 0.90 −0.05 = 0.85) | — |

  - 확신 상한은 허용 이산값 중 상한 이하 최댓값으로 맞춘다.
  - 기본 pick-max 10 기준으로 BEAR 의 LONG 상한은 8, BEAR·HIGH 의 확신 상한은 0.65 다.
  - 수치 근거: M0 측정 전이라 방향만 보수적인 규칙이다. 약세장에서 LONG 을 줄이고, 과신을 막고, AVOID 여지를 넓힌다. BULL 은 기존과 완전히 같다(회귀 테스트로 확인).
- **강제**
  - `AdviceGuard.validate(..., policy)`: LONG 확신을 클램프하고, AVOID 상한을 정책 값으로 두며, 초과 LONG 은 확신이 낮은 것부터 제거한다.
    - LIVE·ADHOC·LLM 섀도(NOMEM/NONEWS)에 **같은 한도**를 적용한다. 섀도가 LIVE 와 요인 하나만 달라야 하기 때문이다.
    - QUANT_TOPN 섀도는 대조군이라 적용하지 않는다.
    - 적용 내역은 `guard_json.policy {version,longMax,convictionCap,avoidMax,cappedConviction,truncatedLong}` 에 남는다. 픽 제거율(PARTIAL 경보)에는 넣지 않는다.
  - `MorningAdviceGuard` 는 국면을 다시 판단하지 않고 **저녁 `regime_json.policy` 를 그대로** 적용한다: ADD LONG 확신 클램프(`policyCappedConviction`), AVOID 상한, 초과 LONG 제거(`policyTruncatedLong`, 확신 낮은 ADD 부터).
- **테마**(`ThemeStrengthService`)
  - 기준일(0001 최신 행 날짜)에 KOSPI200 구성(PIT, `tb_stock_master_history`)인 종목을 `kospi200_sector` 대분류별로 묶는다.
  - 집계 항목: members, rs5/20/60(구성 종목 수익률 **중앙값** − KOSPI), breadth(20일선 위 비율), 강약 라벨, leaders(60일 거래대금 상위 종목명 3개).
  - 강약 라벨: rs20 ≥ +0.02 이고 rs60 > 0 이면 STRONG, rs20 ≤ −0.02 이고 rs60 < 0 이면 WEAK, 그 외 NEUTRAL.
  - 구성 종목이 3개 미만인 대분류는 뺀다.
  - **한계**: 대분류 코드는 이력 테이블에 없어 현재 마스터 값을 쓴다. 과거 날짜를 재실행하면 오늘 분류로 묶이고, 지금 편출돼 코드가 NULL 인 과거 구성 종목은 빠진다.
  - 코드→이름 표는 KIS 원천에 없어서 이름 대신 leaders 를 싣는다. 후보 features 에 `theme`(PIT 구성일 때만)이 붙고, 프롬프트 후보 표 맨 뒤에 `theme` 열이 생긴다.
- **섹터 rs120**: `SectorFeature.rs120`(업종 지수 120일 − KOSPI)은 `features(asOf, h)` 에서 h ≥ H60 호라이즌일 때만 채운다. DAILY 프롬프트 표에는 싣지 않는다(M8 용).
- **저장·노출**
  - `tb_advisor_advice.regime_json`(맨 뒤, 마이그레이션 `20260925_03_advisor_regime_policy.sql`): `{indexCode, tradeDate, trend, trendScore, vol, volPct, sigma20, volHistoryDays, policy, themes}`. DAILY·ADHOC LIVE 와 LLM 섀도에 저장하고, MORNING·QUANT 는 NULL 이다.
  - 프롬프트 v8: `regime` 블록(dataQuality 뒤), `theme` 블록(sectors 뒤), 규칙 13(국면별 행동 지침, 정책 한도는 시스템이 강제), 규칙 14(테마 해석).
  - Slack 에 두 줄이 추가된다: `*국면(규칙)*  BEAR · 변동성 HIGH(87%) · 정책: LONG≤8, 확신≤0.65, AVOID≤4`, `*테마*  강: 5[삼성전자] +3.1%p · … / 약: …`.
  - 채팅
    - `latestAdvice` 응답에 `ruleRegime` 이 추가된다. 기존 `regime` 키는 LLM 5일 위험 선호다.
    - 신규 도구 `marketRegime(asOf)` 는 기준일 합성 국면·정책·테마를 규칙으로 즉석 계산한다. 도구는 18종이 된다.
- **적용 순서**: `20260925_03` SQL → 앱 배포. IC 재계산은 필요 없다(시그널·가중치 불변). 배포 뒤 첫 DAILY 에서 `regime_json` 과 `guard_json.policy` 를 확인한다.

### 1.8 주간 20거래일 판단 H20 (advice-h20-v1, M7, 2026-09-25)

브랜치 `feat/advisor-h20`. 매주 **금요일 20:10**(`ADVISE_H20`, 일일 수집 18:30·ADVISE 19:30~19:55 뒤) LLM 이 20거래일 보유 관점으로 고른다.

- **파이프라인 공유**: `AdviseJob.advise(execution, H20)`. 종류별 차이는 `AdviseJob.KindPlan` 한 곳에 모았다.

  | 종류 | 호라이즌 | 픽 범위 | 채점·IC·BROAD·LLM 섀도 | QUANT_TOPN 섀도 | 메모리(노트·교훈·실적) | 뉴스 |
  |---|---|---|---|---|---|---|
  | DAILY | 5 | pick-min~max | ○ | ○ | ○ | ○(설정) |
  | ADHOC | 5 | pick-min~max | × | × | ○ | ○(설정) |
  | H20 | 20 | `advisor.h20` 3~8 | × | ○(kind=H20·h=20) | × | × |

- **게이트**: 영업일·입력 준비(DAILY 완료)·같은 기준일 H20 LIVE 없음. **금요일이 휴장이면 SKIPPED** — 다음 영업일로 옮기지 않는다(주간 표본 간격 고정).
- **가중치**: `weightSetFor(H20)`(h=20 활성 세트)만 쓴다. **없으면 SKIPPED + `skip.WEIGHTS` 메타**, DAILY 세트로 폴백하지 않는다(폴백하면 H20 성과를 5일 점수와 분리할 수 없다).
- **입력**: advice-v8 과 같은 모양에서 news·scoreboard·recentOutcomes·lessons 를 뺐다. `horizonDays=20`, window 는 20번째 영업일 종가 청산. 섹터 rs120 은 H60 이상에서만이라 H20 에는 없다.
- **정책 표**: 같은 regime-policy-v1 을 H20 픽 범위로 다시 계산한다(`RegimePolicy.limits(trend, vol, 3, 8)` → BEAR LONG ≤ 6). 프롬프트 regime 블록·가드·`regime_json` 이 같은 한도를 본다.
- **저장**: `advice_kind='H20'`, `horizon_days=20`, `prompt_version='advice-h20-v1'`, `regime_json`. ScoreJob 이 M5 인프라로 20거래일 창 하나로만 채점한다.
- **Slack**: 별도 메시지 `📈 날짜 20일 관점 추천 (20거래일)` + 안내 문구. 채팅 스레드 히스토리가 "시장 판단" 루트를 DAILY 로 인식하므로 문구를 나눴다.
- **채팅**: `horizonPicks(h)` 의 호라이즌 → 종류 해석을 `advisor.horizons` 맵 기반으로 바꿨다(하드코딩 제거).
- ★ **사전 등록 판정(26주 뒤, 2027-03 말)**
  - 지표: 같은 기준일 `H20 LIVE 픽 평균 초과(h=20) − H20 QUANT_TOPN 픽 평균 초과(h=20)` 의 날짜 대응 차이 d_i (i = 금요일, n ≈ 26).
  - 통계: t = mean(d) / (sd(d) / √(n/4)). 보유 20거래일·간격 5거래일이라 창이 4배 겹쳐 유효 표본을 n/4 로 본다.
  - 판정: **t ≥ 2 면 LLM 선택 유지**, t < 2 면 H20 을 QUANT_TOPN 규칙으로 대체하는 안을 검토한다(판정 전 규칙·프롬프트를 바꾸면 창을 다시 연다).
  - SQL 은 `AdvisorKpiService.variantSummaries(from, to, H20, 20)` 의 LIVE·QUANT_TOPN 두 행과 같은 필터(data_quality='OK', LONG, MISSING 제외)를 쓴다.
- **적용 순서**: `20260925_04` SQL(주석만) → 앱 배포 → `IC_BACKFILL?horizon=20`(n_eff ≥ 24 면 이 run 이 h=20 BACKFILL 세트를 바로 활성화, 미달이면 warning) → 다음 WEEKLY_REVIEW 가 h=20 세트 갱신·활성 확인(§10.1 5단계) → 금요일 20:10 자동 또는 `POST /api/advisor/admin/jobs/ADVISE_H20?baseDate=`.

### 1.9 장기 규칙 추천 H60·H180 (longterm-v1, M8, 2026-09-25)

브랜치 `feat/advisor-longterm-factors`. **규칙이 고르고 LLM 은 서술만** 붙인다. 60·180거래일은 겹치는 코호트라 n_eff 가 ≈23·≈7 이어서 IC 학습이 불가능하다. 그래서 가중치는 **사전 고정**이다.

- **팩터**(`SignalCode` 장기 5종, 표현식 null → 스크리닝·IC 에 들어가지 않는다. 값은 `LongTermScreeningService.FACTOR_SQL` 이 기준일 하루치로 만든다)

  | 코드 | 정의 | 방향 | 기본 가중치 |
  |---|---|---|---|
  | MOM_12_1 | ret_250 − ret_20 (adj_close, 기준일 행 필수) | 클수록 | 0.30 |
  | QUALITY_ROE | ROE(%) | 클수록 | 0.20 |
  | QUALITY_DEBT | 부채비율(%) | 낮을수록 | 0.15 |
  | OP_GROWTH | 영업이익 증가율(%) | 클수록 | 0.15 |
  | LOW_VOL_60 | 직전 60거래일 ret_1d σ(표본 ≥ 45) | 낮을수록 | 0.20 |

  - **재무 PIT**: `tb_stock_financial` LATERAL, `period_type = Y`(설정), `available_from ≤ d AND (first_seen_at AT TIME ZONE 'Asia/Seoul')::date ≤ d`, 최신 결산기·최신 정정 회차 1행. `LongTermFactorPgTest` 가 미래 공시·미래 관측(정정 회차)·분기 행·KST 자정 경계를 검증한다.
  - **IC 판단**: 학습·모니터링 IC 모두 넣지 않았다. IC 는 feat CTE 를 공유해서, 250일 창과 재무 LATERAL 을 넣으면 매일 스크리닝과 IC 백필 청크 전부가 그 비용을 진다. 60·180일 모니터링 IC 는 n_eff 때문에 판정 근거도 되지 못한다. 필요하면 별도 백필 잡으로 뒤에 붙인다.
- **점수**(`LongTermScorer`, 순수 함수·결정론): 팩터마다 유니버스 전체(advisor.markets)의 PERCENT_RANK를 구하고, 가중합 Σw·±(2p−1)/Σw 를 낸다.
  - 결측 팩터는 중립(0)으로 둔다.
  - 커버리지(값이 있는 가중치 비율)가 0.6 미만이면 후보에서 뺀다. 재무 3종이 전부 없으면 0.5 라서 빠진다.
  - 백분위를 먼저 매긴 뒤 KOSPI200 PIT 로 거른다.
  - 정렬은 점수 내림차순, 같으면 티커 오름차순이다.
  - 섹터당 3개까지 담고, 후보 30 중 상위 10 을 픽으로 한다.
- **서술**(advice-longterm-v1, judge 모델): 스키마 `picks[{ticker enum = 규칙 픽 N, thesis, risk}], summary`.
  - **가드**(`LongTermNarrativeGuard`): 저장 순서는 항상 규칙 순서다. 규칙 밖·중복 서술은 버리고, 빠진 서술은 "서술 없음"으로 채운다. `guard_json.ruleOverride` 는 LLM 이 순서·집합을 바꾸려 했는지의 관측치다.
  - **fail-open**: LLM 이 실패해도 규칙 픽을 "서술 없음"으로 발행한다. 이때 NARRATE 단계는 FAILED, run 은 PARTIAL, `model='rule-only'`, `guard_json.narrative='FAILED'` 가 된다.
  - 픽은 전부 LONG·확신 0.55 고정이다. 규칙 선택이라 확신 보정을 쓰지 않는다.
- **저장**
  - 헤더: `advice_kind='H60'|'H180'`, `horizon_days=60|180`, `weight_set_id=NULL`.
  - `regime_json` 은 맥락 스냅샷이다. **policy 는 NULL** — 정책 표로 규칙 선택을 깎으면 규칙 성과를 잴 수 없다.
  - `guard_json` 에는 weights·minCoverage·financialPeriodType·verdict 가 남는다. 가중치를 바꾸면 이 값으로 사후 분리한다.
  - 후보는 규칙 상위 30이고, 픽−후보군 평가의 모집단이다. 섀도는 없다(LIVE 자체가 규칙).
  - 채점은 ScoreJob 이 M5 인프라로 60·180 창 하나로만 한다.
- **주기**(`LongTermCadence`): cron 은 후보일마다 깨어나고, 주기가 아니면 run 없이 돌아간다.
  - H60 `ADVISE_H60`: 금 20:20, 짝수 ISO 주. 53주가 있는 해는 52주 → 2주 사이가 3주가 된다.
  - H180 `ADVISE_H180`: 평일 20:30, 그 달 첫 거래일. 실패하거나 미발행이면 첫 5거래일 안에서 따라잡는다(`advisor.long-term.h180-catch-up-days`, `AdvisorGateService.h180Due` — 그 달 LIVE H180 이 없을 때만, 2026-10-16). 따라잡기 run 메타에 `catchUp`·`tradingDayOfMonth`.
  - 수동 API 는 주기와 무관하게 돈다. 잡 유형을 둘로 나눈 이유는 월초가 짝수 주 금요일이면 같은 저녁에 둘 다 돌기 때문이다(RUNNING 유니크가 유형 단위).
- **판정 불가 라벨**: Slack 과 `AdvisorKpiService.VariantSummary.verdictLabel` 에 "판정 불가: 표본 부족, 2년 이상 필요" 가 붙는다. 조건은 결정 호라이즌이 learn=false(설정 맵 기반)인 종류다.
- **적용 순서**: `20260925_04` SQL(주석만) → 앱 배포. 선행 백필은 없다. 재무 수집(WEEKLY)이 비어 있으면 커버리지 미달로 FAILED 가 나므로, 첫 실행 전에 `tb_stock_financial` 연간 행 수를 확인한다(migrate 파일의 확인 SQL).

### 1.10 판단 종류·변형·호라이즌 한눈에 (M1~M5, 2026-09-25)

M1~M8 은 브랜치 스택 한 줄이다: `e9dc4f2`(M1) → `07dd2d2`(M2) → `3047075`(M3) → `4c0184d`(M4) → `723eac1`(M5) → `7d7106d`(M6) → `48a4ec7`(M7) → `bcecc62`(M8). 계획 원문은 `~/.claude/plans/moto-planner-agent-pasted-content-id-6a-swirling-crab.md`, 원인 측정 SQL(M0)은 `claudedocs/advisor-m0-measurements.md` 에 있다. M6~M8 은 §1.7~§1.9 에 있다.

**종류(kind) × 변형(variant).** `tb_advisor_advice` 유니크 키는 `(base_date, advice_kind, variant)` 다. 같은 기준일에 종류별로 한 행씩 공존한다.

| 종류 `advice_kind` | 잡 | 호라이즌 `horizon_days` | 저장되는 변형 | 채점 창(ScoreJob) | KPI·300 게이트·교훈·IC |
|---|---|---|---|---|---|
| DAILY | ADVISE 19:30 | 5 | LIVE · QUANT_TOPN · QUANT_TOPN_BROAD(M3) · LLM_NOMEM(조건) · LLM_NONEWS(조건) · LLM_AA·LLM_V12(조건, §16.1) · LLM_TOOLS(조건, §15.6) | 5 + 진단 1·20 | ○ (전부 DAILY 기준) |
| MORNING | MORNING_ADVISE 07:40 | 5 (저녁과 같은 창) | LIVE | 5 + 진단 1·20 | MORNING−DAILY 대응 KPI 만(`/scores/morning-vs-daily`) |
| ADHOC | ADVISE_ADHOC (채팅) | 5 | LIVE | 없음 | × (전부 제외) |
| H20 | ADVISE_H20 금 20:10 | 20 | LIVE · QUANT_TOPN(kind=H20) | 20 | `/scores/summary?kind=H20&horizon=20` |
| H60 | ADVISE_H60 격주 금 20:20 | 60 | LIVE(규칙 선택) | 60 | "판정 불가: 표본 부족, 2년 이상 필요" |
| H180 | ADVISE_H180 월초 20:30 | 180 | LIVE(규칙 선택) | 180 | 〃 |

| 변형 `variant` | 뜻 | 비용 |
|---|---|---|
| LIVE | 발행본. Slack 은 이것만 발행한다 | LLM |
| QUANT_TOPN | 같은 가중치·후보의 정량 top-N(`shadow.quant-top-n` 7) 동일가중. LLM 부가가치의 대조군 | 0 |
| QUANT_TOPN_BROAD | 픽 유니버스 필터 없는(`advisor.markets` 전체) 정량 top-N. `pick-universe=ALL` 이면 QUANT_TOPN 과 같아 생략 | 0 |
| LLM_NOMEM | 메모리 없는 LLM 섀도. 첫 메모리 주입부터 `shadow.nomem-weeks`(8) 동안만 | LLM |
| LLM_NONEWS | 뉴스 없는 LLM 섀도. 뉴스 on 뒤 `shadow.nonews-weeks`(8) 동안만 | LLM |
| LLM_TOOLS | 도구를 쓰는 LLM 의 제외 판단 섀도(2026-12-21). LIVE 와 같은 후보에서 "뺄 종목" 만 고르고 남긴 후보 전부를 LONG·확신 0.55 픽으로 저장한다 — `valueAdd` 가 곧 제외 효과. `shadow.tools.enabled` 이고 기준일이 오늘인 DAILY 만(§15.6) | LLM + KIS |
| LLM_AA | LIVE 와 같은 입력·같은 프롬프트(advice-v11)의 재실행 섀도(2026-12-22). AA − LIVE 가 표본 잡음 기준선. `shadow.v12-enabled` 이고 첫 저장일부터 `shadow.aa-weeks`(26) 동안만(§16.1) | LLM |
| LLM_V12 | LIVE 와 같은 입력에 advice-v12 프롬프트를 쓴 섀도(2026-12-22). V12 − AA 가 문구 효과. `shadow.v12-enabled` 이고 첫 저장일부터 `shadow.v12-weeks`(26) 동안만(§16.1) | LLM |

**M1 kind 안전화.** `AdviceKind` enum 을 도입했다(code==상수명). 종류 없이 조회하던 곳에 전부 kind 를 명시했다.

- `AdviceWriter.findLatest`·`countLivePicks`·`firstMemoryAdviceDate`·`firstNewsAdviceDate`·`findRange`
- KPI·교훈·주간 보고 SQL 은 `advice_kind='DAILY'` 로 거른다.
- 관리자 `GET /advices` 는 `kind` 기본값이 DAILY 다.
- 그래서 MORNING·H20 행이 생겨도 MORNING_CHECK·INTRADAY·300 게이트·교훈 셀이 오염되지 않는다(`AdviceScoringPgTest`).

**M2 채팅 chat-v2.** 도구 4개를 추가해 18종이 됐다(§11.2).

- `latestAdvice(kind)`·`horizonPicks(h)`·`compareAdvice(baseDate)`·`requestAdvice`
- `requestAdvice` 순서
  1. 요청자가 허용 사용자인지 다시 확인한다.
  2. 같은 기준일 ADHOC 이 이미 있으면 그 id 를 돌려준다.
  3. 일 상한 `advisor.chat.adhoc-daily-limit`(3)을 본다. 조회에 실패하면 거부한다.
  4. `ADVISE_ADHOC` 를 CHAT 트리거로 비동기 실행하고 runId 를 돌려준다.
- ADHOC 은 채점·IC·QUANT·LLM 섀도·교훈 카운트를 전부 생략한다.
- 시스템 프롬프트 `chat-system-v2.md` 의 규칙 1 이 "맞는 도구 먼저, no_data 면 없다고" 로 바뀌었다.
  - chat-v1 은 "도구가 없으면 없다고" 였고, 생성 도구가 실제로 없어 "어드바이스 툴이 없다" 로 답했다.

**M3 KOSPI200 픽 유니버스(advice-v7).** `advisor.pick-universe: KOSPI200|ALL`, 기본값은 KOSPI200 이다.

- feat CTE 의 `is_kospi200` 은 `tb_stock_master_history` 의 그날 유효 행(PIT)이다. 이력 시작 전 날짜는 NULL 이고 현재 마스터로 채우지 않는다.
- 필터는 **백분위 계산 뒤 후보에만** 건다. universe·cut·IC 는 KOSPI 전체 그대로다(이력이 짧아 IC 까지 좁히면 룩어헤드가 된다).
- 스크리닝 로그 `스크리닝: base=…, pickUniverse=KOSPI200, universe=…, cut=…, eligible=…, candidates=…` 의 `eligible` 이 필터 뒤 후보 수다.
- Slack 종목 헤딩에 "유니버스: KOSPI200" 이 붙고, run 메타에 `pickUniverse` 가 남는다.

**M4 아침 재판정(morning-v4).** 저녁 DAILY LIVE 를 **같은 base_date·같은 진입/청산 창**으로 다시 본다. 그래서 `MORNING − DAILY` 가 밤사이 정보의 가치를 재는 대응 비교가 된다(섀도 불필요).

- 07:30 규칙 점검은 시장 움직임만 설명한다. 지수 방향과 예상 갭 채점은 기존과 같다.
- 07:40에는 저녁 총평·국면 근거·각 선정 근거 20자 이상, 위험 요인 10자 이상을 확인한다. 후보와 입력 스냅샷도 필요하다. 정상 관망은 ADD가 가능하지만 저녁 모델 오류로 관망한 경우(`guard_json.incomplete`)에는 재판정하지 않는다.
- 미국 현지일이 국내 직전 거래일 이상, 오늘 미만인 주 지수(기본 SPX·COMP) 수익률이 하나 이상 필요하다. 오래된 심볼은 제외하고 `missingSymbols`에 기록한다. 환율·섹터만 갱신되면 생략한다. 휴장과 수집 결측은 이 조건만으로 구분하지 않는다.
- 유효한 입력이 있으면 변동이 작아도 호출한다. 갭·섹터·CAUTION 트리거는 사후 분석용이다. 갭 비교와 Slack에는 `morning.sigma-basis`(기본 GAP)를 적용한다.
- 저녁 종목마다 KEEP 또는 DROP 한 번, ADD는 남은 저녁 후보 안에서만 허용한다. 정상적인 전부 DROP도 채점한다. 저녁 정책 한도는 그대로 적용한다.
- 결정 누락·중복·오류, 총평 또는 ADD 논거 20자 미만, 조치 사유 또는 ADD 위험 요인 10자 미만이면 08:50 전에 한 번 재요청한다. 실행 메타의 `judgeAttempts`, `validation1`, `validation2`로 확인한다.
- 입력 부족은 SKIPPED, 재요청 실패나 불완전 응답 반복은 PARTIAL이다. MORNING 행을 생성하지 않고 #hvy-advisor에 사유만 안내한다. 근거 누락과 응답 오류는 #hvy-notify에도 알린다. 수집이 복구되면 마감 전 기존 MORNING 저장 여부를 확인하고 관리자 잡으로 재실행할 수 있다.
- 배포 후 5거래일간 실행 상태·생략 사유·재요청 성공률·비용·대응 채점 건수를 점검한다. 채점은 각 평가 구간 만료 후 확인한다.
- 저장
  - `parent_advice_id`(저녁 id)
  - `diff_json{parentAdviceId, keep, add, drop, triggers, usDate}`
  - 픽 `action`(KEEP|ADD)·`action_reason`. DROP 은 `diff_json.drop` 에만 남는다.
  - 후보는 저녁 스냅샷을 복사한다. `regime_json` 은 NULL 이다.
- 게이트: 08:50(`morning.advise-deadline`) 이후, 저녁 판단 없음, 중복이면 SKIPPED. 개장 뒤 발행은 D+1 시가 진입과 모순이기 때문이다.
- KPI `GET /scores/morning-vs-daily?from=&to=`: 날짜 단위 대응 차이의 평균·se·t 를 전체·트리거일·비트리거일로 나눠 준다.
- Slack `MorningAdviceMessage` 는 저녁 대비 diff 표다. 채팅 `compareAdvice` 가 같은 데이터를 읽는다.

**M5 멀티 호라이즌 인프라.** `advisor.horizons` 맵이 호라이즌 → 종류·학습 여부·IC 창을 정한다(기동 시 검증).

| 키 h | kind | learn | IC 창 | n_eff = 창/h | 쓰임 |
|---|---|---|---|---|---|
| 5 | DAILY | true | `ic.window-days` 120 | 24 | DAILY·MORNING·ADHOC 스크리닝 가중치 |
| 20 | H20 | true | 480 | 24 | H20 스크리닝 가중치 |
| 60 | H60 | false | (120) | — | 모니터링 IC 만(`IC_BACKFILL?horizon=60`) |
| 180 | H180 | false | (120) | — | 모니터링 IC 만 |

- `advisor.horizon-days`(5)는 DAILY **결정** 호라이즌이다. `horizons` 에 같은 키가 DAILY 로 있어야 한다.
- `diagnostic-horizons`(1·20)는 DAILY·MORNING 진단 채점 전용이다.
- 스키마
  - `tb_advisor_signal_ic_daily` PK 에 `horizon_days` 가 들어갔다.
  - `tb_advisor_weight_set.horizon_days`(맨 뒤)가 생겼고, 활성 유니크는 호라이즌마다 1개다(migrate `_02`).
- 학습
  - `SignalIcService` 는 IC 대상 호라이즌마다 증분을 따로 돈다(서로 격리).
  - 월 청크가 실패하면 그 지점에서 멈추고 뒤 청크는 돌리지 않는다(청크 단계 FAILED → run PARTIAL, 메타 `icFailedFrom`·경고). 증분은 저장된 마지막 기준일 다음 날부터 시작하므로 다음 증분이 실패 구간부터 다시 계산한다 — 2026-12 전엔 뒤 청크를 계속 돌려 실패 구간이 그 뒤 저장분에 가려 영구 공백이 됐다.
  - `proposeWeightSet(h)` 는 그 호라이즌 창·n_eff 게이트를 쓴다. 첫 학습은 DAILY 사전 가중치에서 출발한다.
  - WEEKLY_REVIEW 는 학습 호라이즌마다 WEIGHTS 단계를 돈다.
- 스크리닝 `screen(kind)` 는 그 호라이즌 세트가 없으면 empty 를 돌려준다. H20 은 SKIPPED 로 닫히고, **DAILY 세트로 폴백하지 않는다**.
- API
  - `POST /jobs/IC_BACKFILL?horizon=`: 생략하면 학습 호라이즌 전부(5·20). 각 호라이즌의 BACKFILL 세트를 만들어 **그 호라이즌 안에서 즉시 활성화**한다(n_eff 미달이면 warning 만 남기고 세트는 없다). 청크가 실패한 호라이즌은 미계산 구간이 남으므로 세트를 만들지도 활성화하지도 않는다(기존 활성 세트 유지) — 경고의 `IC_BACKFILL?baseDate=<실패 청크 시작일>&horizon=h` 로 다시 실행한다(IC 저장은 upsert 라 멱등).
  - `GET /weights?horizon=`, `/weights/sets?horizon=`, `/scores/ic?horizon=`
  - `GET /scores/summary?kind=&horizon=`: 기본 DAILY·5 로 기존 결과와 같다.

### 1.11 매수 전용 판단·관망·Slack 표 블록 (advice-v9 · advice-h20-v2 · morning-v2 · regime-policy-v2, 2026-09-27)

브랜치 `feat/advisor-long-only-table`. 샘플 판단에서 추천 목록이 **회피 4 + 매수 1** 로 나왔다. 원인은 v8 프롬프트의 "picks 5~10개"(LONG+AVOID 합계)·가드의 픽 하한(`tooFew`, 방향 무관)·하한 미달 시 FAILED 가 겹쳐 LLM 이 살 게 없는 날 AVOID 로 개수를 채운 것이다(BEAR avoidMax 4 + LONG 1 = 5). 사용자 결정: **AVOID 를 LLM 출력에서 없애고, 0픽(관망)을 정상 발행한다.**

- **스키마**: `AdviceSchemaFactory`(DAILY·ADHOC·H20·LLM 섀도 공용)의 픽과 `MorningAdviceSchemaFactory` 의 ADD 에서 `direction` 을 뺐다. `picks` 에 minItems 가 없어 빈 배열이 스키마상 정상이다. 저녁이 관망이면 아침 `decisions.ticker` enum 은 저녁 후보로 대신한다(strict enum 은 빈 목록을 거부).
- **가드**: 모든 픽을 LONG 으로 저장한다. 응답 레코드의 `direction` 필드는 방어용으로 남겨, 스키마 밖 AVOID 는 **제거하고 `avoidRemoved`**(모르는 값은 `badDirection`)로 기록한다 — 제거율(PARTIAL 경보)에 들어간다. `tooFew`·`tooFewPicks`·AVOID 상한(`truncatedAvoid`)은 없어졌고, 0픽이면 `guard_json.abstain=true`. 아침 가드는 하한 되돌리기(`dropReverted`)와 AVOID 상한을 없애 **전부 DROP 도 허용**하고, 저녁 관망이어도 ADD 를 받는다. pickMax·정책 LONG 상한·확신 클램프는 그대로다.
- **잡**: `AdviseJob` 은 가드 뒤 0픽이면 FAILED 대신 픽 0행 헤더를 저장·발행한다(run 메타 `abstain=true`). `advisor.pick-min`(·`h20.pick-min`)은 이제 **스크리닝 후보 수 최소**(`후보가 너무 적습니다` FAILED)와 입력 절단 하한 의미만 남는다. `MorningAdviseJob` 은 "저녁 픽 없음 → SKIP" 을 없애고 저녁 후보가 있으면 재판정한다(메타 `eveningPicks`). QUANT_TOPN·QUANT_TOPN_BROAD 섀도는 원래 LONG 만이라 변동 없다. H60·H180 규칙 추천의 `long-term.pick-min` FAILED 는 LLM 픽이 아니므로 그대로다.
- **프롬프트**: v8·h20-v1·morning-v1 파일은 보존하고 새 파일을 만들었다. 규칙 2 "picks 는 매수 추천만 0~N개, 확신 있는 근거가 없으면 빈 배열(관망)과 summary 첫 문장에 이유, 개수를 채우려고 약한 종목을 넣지 않는다", 규칙 13 에서 AVOID 한도·"BEAR 에서 약한 후보는 AVOID 근거" 문구를 지우고 "그런 후보가 없으면 관망" 으로 바꿨다. 입력 regime.policy 에서 `avoidMax` 가 빠진다.
- **KPI**(`AdvisorKpiService`): 부가가치 = 픽 평균 − 후보군 평균에서 **후보군 평균도 LONG 픽이 있는 판단만** 넣는다(같은 날끼리 비교). 관망 판단은 `abstainDays`(채점된 관망 판단 수)·`abstainPoolMeanExcess`(그날 후보군 평균 초과 — 음수면 관망이 맞았다)로 따로 낸다(`VariantSummary` 맨 뒤 컴포넌트). `avoidMeanExcess`·`avoidPicks` 는 과거 행용으로 남긴다. `morningVsDaily` 는 한쪽만 관망이면 그쪽 초과를 **0(현금)** 으로 두고 짝을 세운다 — 양쪽 다 관망이거나, LONG 픽이 있는데 아직 채점되지 않은 쪽이 있으면 빠진다. 현금 0 은 "포지션 없음" 의 근사(엄밀히는 −시장 수익률)다.
- **하류**: 채팅 `latestAdvice` 설명에서 LONG/AVOID 를 "매수 추천만, 비면 관망" 으로 고쳤다. 오답노트·장중 점검의 AVOID 부호 반전(`PickDeviation`)과 `tb_advisor_pick.direction` 컬럼은 과거 행 때문에 그대로 둔다(주석만 `20260927_01_advisor_long_only.sql`).
- **Slack 표(table 블록)**: slack-api-model 1.50.0 에 TableBlock 이 없어 `slack/SlackTableBlock implements LayoutBlock` 을 두었다. SDK 는 `RequestFormBuilder` 에서 blocks 를 `GsonFactory.createSnakeCase()` 로 직렬화하고 `GsonLayoutBlockFactory.serialize` 가 런타임 타입으로 위임하므로 커스텀 serializer·hvy-common 변경 없이 `{"type":"table","column_settings":[{"align":"right"},…],"rows":[[{"type":"raw_text","text":"순위"},…]]}` 가 나간다(`SlackTableBlockTest` 가 SDK 요청 폼으로 고정). 셀은 **raw_text 만** 쓴다 — `raw_number` 는 Block Kit 문서에 필드 형식이 없어(2026-09-27 확인) 숫자도 문자열로 넣고 오른쪽 정렬만 준다. 표당 행 100·셀 20·메시지 셀 글자 합 10,000·메시지당 표 1개 제한은 `SlackTableBlock.of` 가 예외로 막는다.
  - `DailyAdviceMessage`(DAILY·ADHOC·H20): 헤딩 `*매수 종목 (n) · KOSPI · 유니버스: KOSPI200*` + 표(순위·종목명·코드·테마·확신·점수, 방향 열 없음) + 픽별 근거 section. 테마 열은 후보 `features.theme`(KOSPI200 대분류 1자리 코드)에 그날 테마 표의 대표 종목을 붙인 `5[삼성전자]`(헤더 테마 줄과 같은 표기), 대표 종목이 없으면 코드만, 테마가 없으면 `-`. 0픽이면 표 없이 `*종목 (0)…*` + `*추천 종목 없음 — 관망*` + summary 첫 문장, fallback 도 같은 문구. 정책 줄은 `정책: 매수≤8, 확신≤0.65`.
  - `MorningAdviceMessage`: 조치·종목명·코드·확신 표. 전환기 저녁(v8)의 AVOID 픽을 KEEP·DROP 한 행만 조치 칸에 `(회피)`. 최종 0픽이면 헤딩에 관망 문구, 조치가 하나도 없으면 표 없음.
  - `LongTermAdviceMessage`: 순위·종목명·코드·장기 점수 표.
  - 고정폭 표 계산기 `SlackWidth` 는 쓰는 곳이 없어져 삭제했다.
- **invalid_blocks 는 발행 실패로 잡힌다**(2026-11-11, hvy-common 0.4.1): `SlackClient` 가 응답 `ok` 를 확인해 전송 결과를 돌려주므로, Slack 이 표를 거부하면 `AdvisorNotifier.publish` 가 false → 잡이 `published_at` 을 찍지 않고 경고(PARTIAL)를 남긴다. 거부 사유는 로그 `Slack 메시지 전송 거부: channel=…, error=invalid_blocks, detail=[…]` 에 있다. 0.4.0 까지는 `ok` 를 보지 않아 거부돼도 발행 성공으로 기록됐다. 렌더링(데스크톱·모바일)은 여전히 사람이 확인한다 — `AdvisorSlackTableManualTest`(SDK 로 직접 보내 `ok` 를 단언, 샘플 4종): `SLACK_BOT_TOKEN=xoxb-… ADVISOR_SLACK_TEST_CHANNEL=#… ./gradlew test --tests "*AdvisorSlackTableManualTest"`.
- **적용 순서**: `20260927_01_advisor_long_only.sql`(주석만, 순서 무관) → `AdvisorSlackTableManualTest` 로 표 확인 → 배포. IC 재계산 불필요. **전환일(첫 advice-v9 DAILY LIVE) 을 §8 표에 적는다.** 확인: `SELECT a.base_date, a.prompt_version, COUNT(p.ticker) picks, COUNT(*) FILTER (WHERE p.direction='AVOID') avoids FROM tb_advisor_advice a LEFT JOIN tb_advisor_pick p USING (advice_id) WHERE a.advice_kind='DAILY' AND a.variant='LIVE' GROUP BY 1,2 ORDER BY 1 DESC LIMIT 5;`(v9 행 avoids 0). 롤백: `PromptResources` 상수·파일 경로를 v8·h20-v1·morning-v1 으로 되돌려도 가드는 AVOID 를 제거하므로 **코드 전체를 되돌려야** v8 동작이 된다.

### 1.12 프롬프트 수급 금액 억원 정수 (advice-v10 · advice-h20-v3, 2026-10-16)

MCP 점검(`plan/mcp.md` P0-6)에서 10/13 판단 근거에 "외국인 5일 순매도 -13048931" 처럼 단위 없는 원천 숫자가 그대로 들어간 것이 확인됐다. `AdvicePromptBuilder` 가 `market.flow`(frgn/inst/indi 1·5)와 `sectors.frgn5` 를 Long 원 그대로 넣었고, 10/14·15 투자자 수급이 백만원→원으로 바뀌면서(§stock-collect §13·§14) 100만 배 큰 13자리 숫자가 들어갈 상황이었다.

- **변경**: 두 값을 `AdvisorMath.eok`(원→억원 정수, 채팅 `marketOverview` 와 같은 환산)로 넣고, 프롬프트 입력 설명을 "(억원, 정수) … 근거 문장에 인용할 때는 단위(억원)를 함께 적는다" 로 바꿨다. 입력 키·열 위치·규칙·출력 스키마는 v9 그대로. 새 파일 `advice-system-v10.md`·`advice-h20-v3.md`(v9·h20-v2 보존), `PromptResources.ADVICE_VERSION`·`H20_VERSION` 상향. 아침 재판정(morning-v2)은 저녁 payload 를 재사용하고 단위 문구가 없어 버전 유지.
- **같은 커밋 묶음(P0)**: 후보 feature `marketCap` 포화(`AdvisorMath.round6`)·`rsIdx20d` 지수 수익률 오매핑·노트 `vol20d` 키 — 판단 입력이 바뀌므로 아래 §8 창 재시작과 함께 본다.
- **적용**: 코드 배포만(마이그레이션 없음). 확인: 다음 DAILY `GET /advices/{id}/prompt` 의 `market.flow` 값이 수천~수만 단위, `tb_advisor_advice.prompt_version='advice-v10'`. **전환일(첫 advice-v10 DAILY LIVE)을 §8 표에 적는다.** 롤백은 `PromptResources` 상수·파일 경로와 `AdvicePromptBuilder` 의 eok 호출을 함께 되돌린다.

### 1.13 RS_INDEX 제외·가중치 하한 0·테마 동일가중·morning-v3 (advice-v11 · advice-h20-v4 · morning-v3 · longterm-v2, 2026-10-16)

MCP 2차 점검(17건)에서 남은 결함을 고쳤다. 판정·조치 전체는 `mcp-feedback-2026-10-runbook.md` §9.

- **RS_INDEX 점수·IC 제외**: 유니버스가 KOSPI 하나(`advisor.markets`)라 `ret_20d − index_ret_20d` 의 지수 항이 그날 상수다. 그래서 백분위·rank-IC 가 MOM_20D 와 완전히 같았고(세트 2·3 의 ĪC·se·t 끝자리까지 일치) 20일 모멘텀이 0.12+0.08 로 이중 가중됐다. `SignalCode.RS_INDEX` 는 표현식을 지워 상수만 남긴다(옛 세트·IC·교훈 행 참조). 후보 표 `rsIdx` 열·`AdviceGuard` 인용 대조는 feature `rsIdx20d`(같은 값)에서 읽는다. 시드 base 0, 활성 사전 합 1.02.
- **가중치 하한 0·미검증 고정**: n_eff 게이트(24)와 prior(24)가 같아 축소 계수가 늘 0.5 → ĪC ≤ 0 이면 t 와 무관하게 하한 0.5(MOM_60D t=−2.16 도 0.5). `ic.multiplier-min: 0` 이면 m = (1+ĪC/0.03)/2 라 ĪC ≤ −0.03 에서 0(부호 반전 없음). 재정규화는 IC 로 검증된 시그널끼리만 하고 VALUE_RANK(IC 없음)는 base 0.05 고정 — 세트 2 에서 0.05 → 0.082 로 커지던 문제. 세트 2 의 IC 로 미리 보면 h=5 는 MOM_20D·MOM_60D·TREND_MA 가 0, h=20 은 TV_SURGE 까지 0 이다. **1차 컷은 모멘텀 기반인데 점수에는 모멘텀이 없는 구성**이 되며, 다음 WEEKLY 세트에서 IC 가 회복되면 자동으로 다시 들어온다. 학습 가중치가 전부 0 이면 세트 사유에 "⚠ 학습 시그널 가중치 전부 0".
- **테마 강약 동일가중**: strength 를 KOSPI 종합 대비 rs20/rs60 대신 KOSPI200 전 구성 종목 중앙값 대비 rsEq20/rsEq60 으로 판정한다(임계 0.02 그대로, `Theme.basis="EQ"`). 10/14 기준 STRONG 9 → 3(산업재·에너지화학·생활소비재), 반도체(정보기술)는 rsEq 음수라 빠진다. 프롬프트 theme 열 끝에 rsEq20·rsEq60, `advisor.theme.names` 11개(1 건설 … B 커뮤니케이션서비스, 대표 종목으로 확인). advice-v11·h20-v4 는 테마 정의·BEAR "지수보다 약한" = rsIdx < 0·인용 이름 `theme.<code>.rsEq20`·rsIdx 는 r20 과 순서가 같음·weights 0 의 뜻·업종 대분류 표기, longterm-v2 는 테마 정의·결산기.
- **morning-v3**: 평소 범위를 `|gapEst| < sigmaGap`(07:30 점검 임계와 같은 갭 σ)으로, "전부 KEEP 이 정답" 을 "픽별 thesis·risk 확인, KEEP 은 기본값" 으로, usClosed 를 "저녁 기준일 날짜의 미국 세션 없음" 으로. v2 는 sigma1d(종가 σ ≈ 갭 σ 의 2배) 기준이라 8거래일 픽 변경 0건.
- **섹터 대분류 대체(stock 모듈)**: 비제조업(HMM·대한항공 0019, KB금융 0021 등)은 마스터에 대분류만 있어 KRX 섹터가 비었다 → 중분류, 없으면 비집계 대분류. SECTOR_STRENGTH·SECTOR_MOM 값이 생기고 섹터당 후보 상한·secCons 확신 상한이 이 종목들에도 업종별로 걸린다. `mv_stock_sector_daily` 는 현재 매핑으로 과거 전 기간을 다시 계산하므로 MASTER → DERIVED_REFRESH 뒤 IC_BACKFILL 을 **전체로** 돌린다. KOSDAQ 일부는 분류 코드가 전무해 여전히 미분류다.
- **H60 장기 팩터 재무**: 2026-10-16 이전 H60 은 202606 Y 행(KIS 연간 응답에 붙은 상반기 누적)을 연간 재무로 썼다. migrate 08·결산월 필터 뒤에는 결산월 Y 만 쓴다.
- **그 밖(판단 입력 불변)**: 장중 점검 픽 일치를 지수 대비 초과로(`pick_json[].agreeBasis`), flowProvisional 계산값, screeningTop 은 그날 세트의 STORED, KPI `byWeightSet`·`morning.byBasis`, H180 5거래일 따라잡기, MCP 단위 접미(`_won`·`_eok`·`_thou`·`_shr`).
- note·lesson 출력 스키마 enum 에서 RS_INDEX 가 빠지고 섹터 코드가 늘어난다 — 선례(SECTOR_MOM 추가)대로 note-v1·lesson-v2 버전은 올리지 않는다.
- **적용**: 런북 §9 순서(migrate 08·09 → 배포 → 10·11·12·13 → MASTER → DERIVED_REFRESH → IC_BACKFILL 전체). **전환일(첫 advice-v11 DAILY LIVE)을 §8 표에 적는다.** 롤백: 세트는 `POST /weights/sets/{id}/activate`(RS_INDEX 는 코드상 계속 제외), 프롬프트는 `PromptResources`·`THEME_COLUMNS`·`ThemeStrengthService` 를 함께 되돌린다.

### 1.2 미국 연동 (advice-v3, 2026-09-13)

19:30 판단 시점의 미국 데이터는 **T-1 현지일 마감**이며 이미 국내 종가에 반영된 과거다(미국 당일 세션은 22:30 개장). 그래서 판단 입력에는 **연동 강도만** 넣고, 미국 정보가 전방인 유일한 구간인 **07:30 아침 점검**에서 예측 가치를 취한다.

- 입력 `market.link[{kr, us, beta, corr, n}]`(`GlobalLinkService`): 쌍은 yml `advisor.morning.link-pairs`(기본 KOSPI:SPX·SOX, KOSDAQ:COMP·SOX), 창 60 국내 거래일. **정렬**: 국내 d일 수익률 ↔ 현지일 ∈ [국내 직전 거래일, d−1] 인 미국 세션(월요일 ↔ 금요일). 그 구간에 미국 세션이 없으면(미국 휴장) 짝을 짓지 않는다 — 같은 미국 수익률을 두 국내일에 재사용하지 않기 위해서다. `market.global` 에 r20/r60 이 붙었고, 조회 필터가 `현지일 < 기준일` 로 바뀌어 사후 재실행(`baseDate=`)에서도 밤사이 결과가 새어 들지 않는다(v2 까지의 결함).
- 밤사이 미국 수익률 r1(`GlobalLinkService.overnight`, 아침 점검·아침 재판정 공통): 가장 최근 세션(현지일 < 오늘)의 종가 ÷ 국내 직전 거래일 이전 마지막 세션 종가 − 1 — 국내 직전 거래일 이후 미국 세션들의 누적이다. 평소(세션 1개)는 1일 수익률과 같고, 국내 연휴 뒤 첫 거래일에는 연휴 동안의 세션이 모두 반영된다(2026-12 전엔 마지막 세션 하루치만). 구간에 세션이 없으면(미국 휴장) 마지막 세션의 1일 수익률을 그대로 둔다. β 추정(`market.link`)의 쌍 정의는 바꾸지 않았다.
- 아침 점검(`MorningCheckJob`): 대상 = 직전 영업일 LIVE. 예상 갭 = β(지수별 주 심볼, 기준일 기준) × 밤사이 미국 수익률 r1, 임계 = `sigma-multiple`(1.0) × σ_1d(직전 60일). |갭| < 임계 → **HOLD**, 어제 방향과 같은 부호 → **REINFORCE**, 반대 부호(또는 NEUTRAL 예측에 큰 갭) → **CAUTION**. 전체 판정은 지수별 중 가장 심각한 것. 기준일에 미국이 휴장이면 새 정보가 없으므로 HOLD 로 기록만, 미국 데이터가 `max-us-lag-days`(4) 보다 오래되면 SKIPPED. **원 판단·픽·채점은 그대로** — 점검은 `tb_advisor_morning_check` 별도 행이고 관리자 `GET /advices/{id}` 의 `morningCheck` 로 보인다.
- `SignalCode.GLOBAL_LINK` 종목 시그널은 채우지 않는다(종목별 매핑 없음, 고β 는 강세장에 좋고 약세장에 나쁘므로 IC 부호가 국면에 따라 뒤집힘). VIX·미국 10년물은 `KisOverseasSymbolManualTest` 로 KIS 가 심볼을 주는지 실측한 뒤 yml `kis.overseas.symbols` 에만 추가하면 된다.

## 2. 설정 (application.yml)

| 키 | 기본 | 뜻 |
|---|---|---|
| `advisor.enabled` | `${ADVISOR_ENABLED:false}` | false 면 ChatClient·잡·컨트롤러 전부 미등록 |
| `spring.ai.openai.api-key` | `${OPENAI_API_KEY:}` | 키. Spring AI 자동구성은 없다(OpenAI 스타터·SDK 미포함, §12) — `AdvisorProperties` 가 이 키를 Environment 로 읽고 `AdvisorAiConfig` 가 Responses 모델 3개를 직접 조립 |
| `advisor.model.judge` / `assist` | `${ADVISOR_JUDGE_MODEL:}` / `${ADVISOR_ASSIST_MODEL:}` | 판단용 / 보조용 모델 ID. **코드에 박지 않는다**. 추론 모델이면 temperature 미설정 |
| `advisor.model.judge-max-completion-tokens` / `assist-max-completion-tokens` | 8000 / 2000 (yml 20000 / 10000) | Responses `max_output_tokens`(추론 토큰 포함, 비용 손잡이). 잘리면 잡 FAILED `"출력 토큰 상한에서 잘렸습니다(공급자 OPENAI)"` — 상한을 올린다 |
| `advisor.model.max-retries` / `timeout-seconds` | 3 / 120 | `OpenAiResponsesClient` 재시도(429·408·409·5xx·네트워크, Retry-After ≤30s) / `openAiRestClient` 응답 타임아웃. 세 모델 공통 |
| `advisor.cost.*` | 0 | 100만 토큰당 USD(OpenAI 단가). 채우면 run.cost_usd 계산 — 호출마다 그 호출의 공급자 단가로 누적한다(§14) |
| `spring.ai.anthropic.api-key` | `${ANTHROPIC_API_KEY:}` | Claude(1순위 공급자) Console API 키. 비면 Claude 를 건너뛰고 OpenAI 로만 부른다. Spring AI Anthropic 모듈은 없고 키 자리만 쓴다(§14) |
| `advisor.claude.enabled` | `${ADVISOR_CLAUDE_ENABLED:true}` | false = OpenAI 만(롤백 스위치) |
| `advisor.claude.judge` / `assist` / `chat` | `${ADVISOR_CLAUDE_JUDGE_MODEL:claude-opus-5-5}` 등 | 역할별 Claude 모델 ID. chat 이 비면 assist |
| `advisor.claude.*-max-tokens` | yml 50000 / 50000 / 50000 (yml 이 없을 때 코드 기본 16000 / 8000 / 8000) | Claude `max_tokens`(thinking 포함). 잘리면 잡 FAILED(폴백 안 함). 비스트리밍이지만 SDK(anthropic-java 3.8)는 클라이언트 기본 timeout 이 실려 있어 max_tokens 로 요청을 거부하지 않는다 — 실제 상한은 응답 타임아웃(`timeout-seconds` 300초, 채팅 `chat-timeout-seconds` 90초). 2026-12-21 기준 최근 30일 전 호출 46초 이내·폴백 0건이라 값은 유지 |
| `advisor.claude.*-effort` | high / medium / medium | `output_config.effort`. 공백이면 미전송 = 서버 기본 |
| `advisor.claude.max-retries` / `timeout-seconds` | 2 / 300 | `ClaudeMessagesClient` 재시도(429·408·409·5xx·529 만, Retry-After ≤30s) / `claudeApiRestClient` 응답 타임아웃. 타임아웃·연결 실패는 재시도 없이 폴백 |
| `advisor.claude.chat-timeout-seconds` | 90 | **채팅 봇 전용** Claude 응답 타임아웃(`claudeChatApiRestClient`). `advisor.chat.answer-timeout-seconds`(180)보다 충분히 짧아야 한다 — 이 값 + 60 이 그 값을 넘거나 0(무한 대기)이면 기동 로그에 WARN. 채팅의 Claude 재시도는 `max-retries` 와 1 중 작은 값(§14.1) |
| `advisor.claude.cooldown.*-minutes` | 60 / 5 / 30 | 실패 뒤 Claude 를 건너뛰는 시간(소진 / 일시 장애 / 키·모델 오류) |
| `advisor.claude.cost.*` | 0 | Claude 단가(입력·출력·캐시 읽기). cache-read 가 0 이면 입력 단가로 계산 |
| `advisor.prompt.version` | `advice-v11` | 프롬프트 버전(표기용 — 코드는 읽지 않고 실제 로드·기록은 `PromptResources.ADVICE_VERSION`·파일명 `prompts/advisor/advice-system-v11.md`). 파일을 고치면 둘을 같이 올린다. 종류별 프롬프트는 따로 있다: MORNING `advice-morning-v3`, H20 `advice-h20-v4`, H60·H180 `advice-longterm-v2`, 채팅 `chat-system-v2` |
| `advisor.advise.non-consistent-conviction-cap` / `overheated-sigma` | 0.70 / 2.0 | advice-v6 가드 클램프: `secCons=0`(소속 업종 지수가 1주·1개월·3개월 중 하나라도 시장 미달) 또는 `overheated` 섹터 LONG 픽의 확신 상한(CONVICTIONS 값 중 하나) / 섹터 과열 = 업종 지수 5일 수익률 > 배수 × σ_5d(KOSPI). stats `capNonConsistent`·`capOverheated` 로 준수율 관찰(§1.6) |
| `advisor.note.enabled` | `${ADVISOR_NOTE_ENABLED:true}` | false 면 12:00 회고 LLM 호출(REFLECT)만 건너뛴다 — 정량·분류 노트는 그대로 저장(무료·결정론) |
| `advisor.note.z-threshold` / `max-reflect-picks` | 1.0 / 10 | \|z\| 미만이면 FLAT(회고 생략) / 회고 호출 1건에 넣는 픽 상한(\|z\| 큰 순, assist 1회/일) |
| `advisor.note.window-trading-days` / `min-finalized` / `max-rows` / `cutoff` | 20 / 10 / 5 / 20:00 | recentOutcomes 집계 창(거래일) / 확정 노트가 이보다 적으면 블록 생략 / 빈도표 최대 행(class × secCons, n 상위) / 확정 마감(KST) — 사후 재실행에서 이 시각 이후 확정·관측이 새지 않게(`news.cutoff` 와 같은 뜻) |
| `advisor.shadow.nomem-weeks` | 8 | 메모리(recentOutcomes·lessons·scoreboard 중 하나라도)가 처음 실린 LIVE 판단부터 메모리 없는 LLM 섀도(LLM_NOMEM) 병행 기간. **2026-09-21 이전엔 읽는 코드가 없어 영구 병행이었다**(§1.6·§8 사전 등록 판정) |
| `advisor.markets` | `[KOSPI]` | 스크리닝·rank-IC 유니버스 시장(`MarketType` 코드). 빈 목록·오타는 기동 실패. **바꾸면 `IC_BACKFILL`(baseDate 없이) 재실행**으로 IC 재기준화(§1.4) |
| `advisor.trend.bull-threshold` / `bear-threshold` | 2 / −2 | 추세 성분 합 임계. 배포 후 10년 라벨 분포(§3 SQL)로 조정 — 보합 <15% 면 ±3, >55% 면 ret60 컷 0.03 |
| `advisor.trend.ret60-threshold` / `breadth-high` / `breadth-low` | 0.05 / 0.60 / 0.40 | 60일 수익률·MA20 상회 비율 성분 컷 |
| `advisor.trend.confirm-days` | 2 | 전환 확인 연속 거래일 |
| `advisor.trend.score-horizon-days` | 20 | 추세 전망 채점 창. **`diagnostic-horizons` 에 없으면 기동 시 WARN 이고 채점이 영원히 안 돈다** |
| `advisor.trend.invalidation-tolerance-days` | 2 | TREND_INV 적중: 무효화 발동일과 전환일의 허용 거리 |
| `advisor.morning.link-pairs` | `0001:SPX, 0001:SOX, 1001:COMP, 1001:SOX` | β·상관 쌍. 지수별 첫 쌍이 아침 점검 예상 갭의 주 심볼 |
| `advisor.morning.link-window-days` / `sigma-multiple` / `max-us-lag-days` | 60 / 1.0 / 4 | β 창(국내 거래일) / 아침 판정 임계 배수(× σ_1d) / 미국 데이터 허용 지연(캘린더일, 초과면 SKIPPED) |
| `scheduler.advisor-morning-check.enabled` | default false / prod true | 07:30 MON-FRI, 기동 시 평가 |
| `advisor.news.enabled` | false | 뉴스 입력 on/off. 켜면 news 블록·citedNews·LLM_NONEWS 섀도가 함께 켜진다. 선행: `scheduler.stock-eventfeed` 로 `tb_stock_news`(source=GDELT) 가 쌓여 있어야 함 |
| `advisor.news.window-hours` / `market-limit` / `per-ticker-limit` / `total-limit` / `max-chars` / `title-chars` / `cutoff` | 36 / 12 / 3 / 40 / 7000 / 120 / 20:00 | 창·상한·news 블록 자 상한·판단 마감(사후 재실행 룩어헤드 상한) |
| `advisor.shadow.nonews-weeks` | 8 | 뉴스 없는 섀도 병행 기간 |
| `macro.series` / `lookback-days` / `available-lag-days` / `timeout-seconds` | VIX(CBOE)·UST10Y·UST2Y(재무부) / 10 / 1 / 30 | 거시 시리즈 "시리즈:원천:URL"(§1.5). 원천 추가는 `MacroCsvSource` 구현 1개, 시리즈 추가는 `MacroSeries` 상수(원천 열 이름) + yml 1줄 |
| `gdelt.themes` / `timeline-days` / `window-hours` / `max-records` / `min-interval-ms` / `max-retries` / `retry-backoff-ms` | 테마 6 / 30 / 36 / 60 / 6000 / 1 / 120000 | 사건 피드(§1.5). 테마 추가는 yml 1줄(코드 10자 이내, OR 블록 중첩 불가·영어 키워드). 호출 간격은 직전 응답 수신 기준이며 GDELT 5초 제한보다 여유 있게. 연결 타임아웃 `connect-timeout-seconds` 30(TLS ≈10초) |
| `scheduler.stock-macro.enabled` / `scheduler.stock-eventfeed.enabled` | false (default·prod 모두) | `MacroSourceManualTest`·`GdeltDocManualTest` 실측 뒤 prod true 로. eventfeed 는 `cron-am`/`cron-pm` 두 cron·`lock-name-am`/`-pm` 두 락 |
| `advisor.horizon-days` | 5 | DAILY·MORNING 결정 호라이즌. `horizons` 에 같은 키가 DAILY 로 있어야 한다(기동 검증) |
| `advisor.horizons` | `5:{DAILY,learn}` `20:{H20,learn,ic-window 480}` `60:{H60}` `180:{H180}` | 호라이즌 → 종류·가중치 학습·IC 창(비면 `ic.window-days`). IC 는 전부 저장하고 학습은 learn 만 한다(§1.10 M5) |
| `advisor.diagnostic-horizons` | `[1, 20]` | DAILY·MORNING 진단 채점만(학습·KPI 미포함). `trend.score-horizon-days` 를 포함해야 한다 |
| `advisor.pick-universe` | `KOSPI200` (yml 미기재, 코드 기본값) | 추천 후보 필터 `KOSPI200`(PIT) \| `ALL`. 백분위·IC 는 영향 없음. `ALL` 이면 QUANT_TOPN_BROAD 생략(§1.10 M3) |
| `advisor.morning.advise-deadline` / `sector-sigma-multiple` | 08:50 / 2.0 | 아침 재판정 발행 마감(이후 SKIPPED) / 섹터 연동 트리거 플래그 배수(기록용) |
| `advisor.regime.*` | index 0001, σ20, 5년, 표본 ≥250, LOW <0.30, HIGH ≥0.80 | 변동성 국면(§1.7) |
| `advisor.regime.policy.*` | `regime-policy-v1` | 사전 등록 정책 표. **수치를 바꾸면 version 을 올린다**(§1.7) |
| `advisor.theme.strong-rs20` / `min-members` / `leaders` | 0.02 / 3 / 3 | 테마 강약 임계 / 대분류 최소 구성 수 / 대표 종목 수(§1.7) |
| `advisor.h20.pick-min` / `pick-max` | 3 / 8 | H20 픽 범위. 정책 표를 이 범위로 다시 계산한다(§1.8) |
| `advisor.long-term.*` | weights MOM_12_1 .30·ROE .20·DEBT .15·OP_GROWTH .15·LOW_VOL_60 .20, coverage 0.6, 후보 30·픽 10·섹터 3, 재무 Y | H60·H180 규칙 선택. **가중치를 바꾸면 guard_json.weights 로 사후 분리**한다(§1.9) |
| `advisor.chat.adhoc-daily-limit` | 3 (yml 미기재, 코드 기본값) | 채팅 `requestAdvice` 일 상한. 오늘(KST) 시작한 `ADVISE_ADHOC` run 수(SKIPPED 제외, 사용자 구분 없음)로 센다. 0 이면 끔, 조회 실패는 거부 |
| `scheduler.advisor-{morning-advise,h20-advise,h60-advise,h180-advise}.enabled` | default false / prod true | M4·M7·M8 잡. 기동 시 평가. cron 은 §1 표 |
| `advisor.candidate-limit` / `max-per-sector` / `pick-min` / `pick-max` | 30 / 4 / 3 / 10 | 깔때기 |
| `advisor.advise.deadline` | 19:55 | 이후에도 DAILY 미완료면 SKIPPED + #hvy-error |
| `advisor.lesson.min-picks` | 300 | 실적 블록·보정 표·교훈 게이트(누적 LIVE 픽) |
| `advisor.ic.min-n-eff` | 24 | 가중치 세트 갱신 게이트(≈120 영업일). 사전 추정으로 충족 |
| `advisor.ic.incremental-max-days` | 45 | 증분(ADVISE·WEEKLY_REVIEW·SCORE)이 감당할 최대 공백(캘린더일). 초과분은 계산하지 않고 warnings 에 `IC 공백 …` + 메타 `icGapFrom` 을 남긴다 → `POST /jobs/IC_BACKFILL?baseDate=<icGapFrom>` 로 보충. IC 행이 없는 첫 ADVISE 가 2020 년부터 6년치를 SQL 한 번에 돌던 2026-09-13 결함 방지 |
| `advisor.shadow.reproducibility-runs` | 3 | 주간 재현성 재실행 횟수(0 이면 끔) |
| `advisor.ic.max-multiplier-step` | 0.25 | 주간 WEEKLY 세트에서 시그널 배수가 직전 활성 세트 대비 움직일 수 있는 최대 폭(2026-12-21, §15.3). 0 이면 끔. BACKFILL 은 미적용. **0.25 는 검증하지 않은 초기값** |
| `advisor.gate.evidence-min` | null (yml 주석) | 근거 비율 하한(2026-12-21, §15.2). **기록 전용** — 값을 넣어도 어떤 분기에도 쓰지 않고 기동 로그에 "기록만" INFO 를 남긴다 |
| `advisor.shadow.v12-enabled` | `${ADVISOR_SHADOW_V12_ENABLED:false}` | v12 비교 실험 스위치(2026-12-22, §16.1). LLM_AA·LLM_V12 를 함께 켠다. 꺼져 있으면 SHADOW_AA·SHADOW_V12 단계 SKIPPED |
| `advisor.shadow.v12-weeks` / `aa-weeks` | 26 / 26 | 각 변형의 첫 저장일부터 병행하는 주 수(변형마다 따로 센다) |
| `advisor.shadow.tools.enabled` | `${ADVISOR_SHADOW_TOOLS_ENABLED:false}` | 도구 섀도 LLM_TOOLS(2026-12-21, §15.6). 꺼져 있으면 SHADOW_TOOLS 단계 SKIPPED |
| `advisor.shadow.tools.max-calls` / `max-calls-per-tool` / `deadline-seconds` | 12 / 6 / 240 | 판단 1회의 도구 호출 총 상한 / 도구 1종 상한 / 소프트 마감(초) |
| `advisor.shadow.tools.names` | `[marketStats, corporateEvents, investOpinions, loanTransactions]` | LLM 에 줄 도구(기동 시 이 4개의 부분집합인지 검증). KIS 신규 API 실측 전에는 `[marketStats, corporateEvents]` 로 둔다(§15.7). KIS 미설정이면 KIS 도구 2종은 자동으로 빠진다 |
| `advisor.retention-days` | 180 | 프롬프트 입력 스냅샷(`tb_advisor_prompt_input`)·도구 호출 기록(`tb_advisor_tool_call`, 2026-12-21~) 보존 일수 — WEEKLY_REVIEW CLEANUP 이 `created_at` 기준으로 지운다 |
| `advisor.chat.enabled` | `${ADVISOR_CHAT_ENABLED:false}` (prod 기본 true) | Slack 채팅 봇(§11). advisor.enabled 가 false 면 무관하게 미등록 |
| `advisor.chat.app-token` / `channel-id` / `allowed-user-ids` | `${SLACK_APP_TOKEN:}` / `${ADVISOR_CHAT_CHANNEL_ID:}` / `${ADVISOR_CHAT_ALLOWED_USERS:}` | Socket Mode app-level 토큰(xapp-, connections:write) / #hvy-advisor 채널 ID(C…) / 답을 받을 사용자 ID(U…, 쉼표). **하나라도 비면 WARN 만 남기고 연결하지 않는다(기동은 됨)**. bot 토큰은 `slack.token` 재사용 |
| `advisor.chat.model` / `reasoning-effort` / `max-completion-tokens` | `${ADVISOR_CHAT_MODEL:}` / `${ADVISOR_CHAT_REASONING_EFFORT:}` / 6000 | 채팅 모델(비면 assist 모델) / Responses `reasoning.effort`(none·minimal·low·medium·high·xhigh·max, **비면 미전송 = OpenAI 서버 기본**) / Responses `max_output_tokens`(추론 토큰이 같이 소모되므로 3000→6000, 2026-09-19) |
| `advisor.chat.max-calls-per-tool` / `max-total-tool-calls` | 6 / 12 | 질문 1건의 도구 호출 상한(ToolCallingManager). 초과는 오류 응답으로 돌려 모델이 마무리 |
| `advisor.chat.thread-history-limit` / `max-history-chars` | 30 / 12000 | 스레드 히스토리 메시지 수·문자 상한(루트 보존, 오래된 것부터 제거) |
| `advisor.chat.tool-row-limit` / `tool-timeout-seconds` / `answer-timeout-seconds` | 50 / 5 / 180 | 도구 행 상한 / 도구 SQL statement_timeout / 질문 1건 소프트 마감(도구가 deadline 오류를 돌려주고 모델이 마무리) |
| `advisor.chat.daily-token-budget` / `per-user-cooldown-seconds` | 300000 / 20 | 일일 토큰 예산(입력+출력, KST 자정, 0 이면 무제한) / 같은 사용자 최소 간격. 거부는 SKIPPED + 스레드 한 줄 |
| `advisor.chat.max-blocks` / `disconnect-alert-cooldown-minutes` / `dedup-ttl-minutes` | 20 / 30 / 10 | 답글 블록 상한 / WebSocket 끊김 경보(#hvy-notify) 최소 간격 / event_id 중복 제거 Redis TTL |
| `scheduler.advisor-{advise,intraday,weekly-review}.enabled` | default false / prod true | 기동 시 평가 |

## 3. 배포 절차 (처음 1회)

1. Slack 워크스페이스에 `#hvy-advisor` 채널 생성(없으면 매 잡이 발행 실패로 PARTIAL 이 되어 #hvy-notify 로 경고가 온다 — 2026-12-21 전에는 warn 만 남고 SUCCESS 였다).
2. env: `OPENAI_API_KEY`, `ADVISOR_JUDGE_MODEL`, `ADVISOR_ASSIST_MODEL`, `ADVISOR_ENABLED=true`. 모델 ID 는 OpenAI 모델 목록에서 확정. Claude 를 1순위로 쓰려면 `ANTHROPIC_API_KEY` 를 더한다(§14 — 둘 중 하나만 있어도 잡은 돈다).
3. psql: `db/advisor-schema.sql` → `db/advisor-seed.sql` (재실행 안전; v3 의 `tb_advisor_morning_check` 는 `CREATE TABLE IF NOT EXISTS` 라 재적용으로 생긴다). **advice-v2 를 기존 설치에 올릴 때**는 같은 파일 하단의 마이그레이션 블록(`ALTER TABLE tb_advisor_advice ADD COLUMN IF NOT EXISTS trend_kospi …`, `tb_advisor_call_score.predicted/actual_dir VARCHAR(20)`, `event_date`)이 함께 실행되는지 확인한다 — `predicted` 확대를 빠뜨리면 `BEYOND_20D`(10자) 저장이 조용히 실패한다. stock 쪽은 `cat db/stock-derived-rebuild.sql db/stock-derived.sql | psql -1` 로 breadth MV 를 만든다.
   추세 임계 점검(10년 라벨 분포, 목표 강세≈40 / 보합≈35 / 약세≈25%):
   ```sql
   WITH scored AS (SELECT index_code, trade_date,
       (CASE WHEN close_value > ma_20 THEN 1 WHEN close_value < ma_20 THEN -1 ELSE 0 END)
     + (CASE WHEN ma_20 > ma_60 THEN 1 WHEN ma_20 < ma_60 THEN -1 ELSE 0 END)
     + (CASE WHEN ma_60 > ma_120 THEN 1 WHEN ma_60 < ma_120 THEN -1 ELSE 0 END)
     + (CASE WHEN ret_60d >= 0.05 THEN 1 WHEN ret_60d <= -0.05 THEN -1 ELSE 0 END) AS sc
     FROM mv_stock_index_metric WHERE index_code IN ('0001','1001') AND trade_date >= '2016-01-01')
   SELECT index_code, CASE WHEN sc >= 2 THEN 'BULL' WHEN sc <= -2 THEN 'BEAR' ELSE 'SIDEWAYS' END lbl,
          COUNT(*), ROUND(100.0*COUNT(*)/SUM(COUNT(*)) OVER (PARTITION BY index_code),1) pct
   FROM scored GROUP BY 1,2 ORDER BY 1,2;   -- breadth 성분은 MV 생성 뒤 mv_stock_market_breadth_daily 조인으로 추가
   ```
4. 실측 2건(키 필요): `AdvisorOpenAiManualTest`(strict 스키마 수용·토큰 — **v2 는 `trendOutlook.kospi.invalidation` 2단계 중첩 객체 수용이 핵심**, 거부되면 평탄화로 후퇴), `KisIndexPriceManualTest`(지수 현재가 TR ID `FHPUP02100000`·필드).
5. 기동 로그 `AI 판단 잡 등록: [ADVISE, SCORE, INTRADAY, WEEKLY_REVIEW, IC_BACKFILL]`, `advisor 설정 확인` 확인.
6. `POST /api/advisor/admin/jobs/IC_BACKFILL` → run 메타 `weights` 검토. `GET /weights` 에서 `flagged`(IC 음수) 시그널 확인 — 부호가 틀린 시그널은 하한 배수 0.5 만 받는다.
   월 청크(`IC:2020-01` …)마다 저장·기록되므로 `GET /runs/{id}` 의 `steps` 로 진행이 보인다. `baseDate` 를 주면 그 날부터만 계산한다(공백 보충용).
   **순서를 건너뛰고 ADVISE 를 먼저 부르면** 증분이 최근 45일(`advisor.ic.incremental-max-days`)만 계산하고 warnings 에 `IC 공백 2020-01-01~…` 을 남긴다 — 판단은 진행되지만 가중치 학습 창이 비어 있으니 IC_BACKFILL 을 이어서 돌린다.
   **`advisor.markets` 를 바꾼 뒤(advice-v5 의 KOSPI 한정 포함)에도 같은 명령을 baseDate 없이 1회** — 저장된 IC 행이 옛 유니버스 기준이라 upsert 로 덮어써야 하며 증분은 이를 건드리지 않는다.
7. `POST /api/advisor/admin/jobs/ADVISE?baseDate=<직전 영업일>` 수동 1회 → Slack 수신·`GET /advices/{id}` 확인.
8. prod `scheduler.advisor-*.enabled: true` 로 재기동.

## 4. 단계적 활성 (기간이 아니라 n 으로)

| 단계 | 진입 조건 | 켜지는 것 |
|---|---|---|
| 1차 | 배포 직후 | 스크리닝(초기 세트) + LLM + Slack + 후보 동결 + 채점 + IC 보고 + QUANT_TOPN 섀도 + 장중 점검 |
| 2차 | 누적 LIVE 픽 ≥ `lesson.min-picks`(300, ≈8주) | 실적 블록·보정 표 주입, 교훈 제안·활성, LLM_NOMEM 섀도 |
| 3차 | IC n_eff ≥ `ic.min-n-eff`(24) | 주간 가중치 세트 자동 갱신 |
| 뉴스 | `GdeltDocManualTest` 실측 → `scheduler.stock-eventfeed` on → 며칠 쌓인 뒤 `advisor.news.enabled` on | news 블록·citedNews·LLM_NONEWS 섀도(8주). **뉴스 가치는 8주 뒤 LIVE − LLM_NONEWS 로만 판정**, se 안이면 다시 off |

전부 yml 임계라 코드 변경 없이 켜진다. **3개월 규칙**: `GET /scores/summary` 의 LIVE 부가가치(픽 − 후보군)가 se 안에서 ≈0 이면 LLM 을 설명 전용으로 내리고 픽은 QUANT_TOPN 으로 전환할 것(사전 결정).

## 5. 첫 2주 관찰 기준

- 추천 5영업일 연속 1통/일, `GET /runs?jobType=ADVISE` 가 SUCCESS, 소요 ≤8분, 입력 토큰 ≤8k(`promptChars`/3), 가드 제거율 <10%(`metadata.guard`).
- 채점 MISSING 0(정지 제외): `GET /advices/{id}` 의 candidateScores.status.
- Slack ≤3통/일, ERROR 0. **적중률·KPI 는 판정하지 않는다**(최소 3~6개월).

```sql
-- run 상태와 단계
SELECT run_id, job_type, status, base_date, llm_calls, prompt_tokens, completion_tokens, round(duration_ms/1000.0) sec,
       metadata_json->'steps' steps, metadata_json->'guard' guard
FROM tb_advisor_run ORDER BY run_id DESC LIMIT 10;
-- 오늘 판단·픽
SELECT a.advice_id, a.variant, a.regime_code, a.kospi_dir, a.p_up, p.pick_rank, p.ticker, p.direction, p.conviction
FROM tb_advisor_advice a JOIN tb_advisor_pick p USING (advice_id) WHERE a.base_date = CURRENT_DATE ORDER BY a.variant, p.pick_rank;
-- 채점 현황
SELECT stage, status, COUNT(*) FROM tb_advisor_candidate_score WHERE horizon_days = 5 GROUP BY 1, 2;
```

## 6. 알림 규칙

| 상황 | 채널 | 멘션 |
|---|---|---|
| 일일 추천 / 아침 점검 / 장중 점검 / 주간 보고 | #hvy-advisor | 없음 |
| run PARTIAL(가드 제거율 >30%, 섀도·발행 실패(6개 잡 공통 — `markPartial`), 채점 실패(단계, 또는 판단 단위 `SCORE:<adviceId>`), IC 청크 실패, 빈 판단 관망 전환(2026-12-21, §15.1)) | #hvy-notify | 없음 |
| 잡 예외, 스케줄 트리거 거부(설정 누락·이미 실행 중), 마감 초과 DAILY 미완료 | #hvy-error | 있음 |
| 채팅 봇 WebSocket 끊김/오류(쿨다운 당 1회), Socket Mode 시작 실패 | #hvy-notify | 없음 |
| 채팅 봇 질문 단위 실패·예산 거부 | (경보 없음 — 스레드 답글 한 줄 + ⚠ 리액션, tb_advisor_chat FAILED/SKIPPED) | — |

대응: 트리거 거부 → 원인 해소 후 `POST /jobs/{jobType}`; 마감 초과 → 수집 복구 후 `POST /jobs/ADVISE?baseDate=YYYY-MM-DD`(같은 날 LIVE 가 이미 있으면 SKIPPED → 필요 시 `DELETE /advices/{id}` 후 재실행).

**진행 확인·중단(2026-09-13)**: run 은 단계·IC 청크 경계마다 메타를 저장하므로 `GET /runs/{id}` 의 `metadata.steps`(`IC:2026-08` …)가 실시간으로 늘어난다. 오래 도는 run 은 `POST /api/advisor/admin/runs/{id}/cancel` — run 은 즉시 CANCELED 가 되고 잡은 **다음 단계·청크 경계**에서 멈춘다(알림 없음). 옛 본문이 빠져나오기 전에는 같은 잡 재트리거가 409(`runningRunId` = 취소한 run)로 거부된다 — 오케스트레이터가 잡 유형별 실행 중 본문을 JVM 안에서 기억한다(2026-12-21, 그 전에는 옛 본문과 새 run 이 겹칠 수 있었다). run 상태 전이(종료·취소)와 진행 메타·사용량 저장은 조건부 UPDATE 라 진행 저장이 CANCELED 를 RUNNING 으로 되돌리지 않고, 본문이 Error 를 던지거나 종료 기록이 한 번 실패해도 1회 재시도로 run 을 닫는다(끝내 실패하면 #hvy-error 에 "종료 기록 실패"). 협조적 취소는 실행 중인 SQL 한 건은 끊지 못하므로 그 경우만 PG 에서 직접 끊는다:
```sql
SELECT pid, now() - query_start AS elapsed, left(query, 120) FROM pg_stat_activity WHERE state <> 'idle' AND query ILIKE '%vw_stock_market_calendar%';
SELECT pg_cancel_backend(<pid>);   -- 끊긴 단계는 FAILED 로 격리되고 잡은 다음 단계로 진행한다
```

## 7. 채점·KPI 규약

- 진입 = 기준일 다음 영업일 수정 시가, 청산 = h번째 영업일 수정 종가(채점 시 `vw_stock_daily_price_adj` 재조회). 벤치마크 = 소속 시장 지수(0001/1001) 같은 규약. β=1.
- 배당락(DIVIDEND, 계수 없음)은 현금배당/진입일 원주가 가산. 비용 0.3% 는 `cost_adj_excess` 보고 전용.
- 청산일 행 없음: 구간 마지막 종가로 청산 — 상폐 DELISTED, 아니면 SUSPENDED. **학습 포함**(빼면 낙관 편향). 진입가 없음 MISSING(다음 날 재시도).
- 잠정(PROVISIONAL) → 마지막 WEEKLY 성공 이후 확정(CONFIRMED) 재채점(유상증자 계수 지연).
- 판단 단위 격리(`ScoreJob`): 판단 1건의 채점이 실패하면 그 판단만 부분 실패 `SCORE:<adviceId>`(run PARTIAL)로 남기고 다음 판단을 계속한다 — 한 건이 이후 채점·노트 확정·스코어보드를 매일 막지 않게. 한 판단의 후보·콜 채점은 모두 계산한 뒤 한 트랜잭션으로 저장한다(`AdviceScoringService.score`, DB 만): 미채점 탐색이 후보 채점 행의 NOT EXISTS 라 후보만 커밋되고 콜이 실패하면 콜 채점이 다시 시도되지 않던 결함을 막는다. 실패한 판단은 아무 행도 남지 않아 다음 run 이 다시 집고, 저장은 키 기준 upsert 라 멱등이다.
- 국면: close-to-close, 밴드 = 0.5×σ_1d×√h(직전 60일; h=5 면 σ_5d — 2026-09-13 이전엔 √5 고정이라 진단 h=1·20 밴드가 틀렸다), 밴드 안 NEUTRAL, Brier 는 부호 기준. 섹터: 업종 지수 있으면 종가, 없으면 MV 동일가중, 시장 대비 초과 >0. **SECTOR 콜은 `leading_sectors[].consistent`(advice-v6) 로 나눠 consistent=true/false 적중률을 따로 본다** — v6 효과는 전환일(첫 v6 LIVE, 2026-09-2x) 전후 SECTOR 적중률·LIVE valueAdd 로 재고, 8주 뒤 n≈120(se≈4.5pp) 에서 분할 차이를 읽는다.
- **아침 점검(advice-v3, h=1 패스만, subject_type `MORNING`)**: predicted=지수별 판정(REINFORCE/HOLD/CAUTION), actual=D+1 시가 갭 `open(D+1)/close(D)−1`, band=임계, actual_dir=|갭|<임계 NEUTRAL 아니면 부호. hit: HOLD 는 |갭|<임계, REINFORCE·CAUTION 은 예상 갭과 부호 일치. 예상 갭이 없던 지수(미국 휴장·β 결손)는 MISSING. 픽 채점은 D+1 시가 진입이라 야간 갭이 픽에는 빠지고 INDEX 콜(close→close)에는 들어간다는 비대칭을 이 행이 설명해 준다(INDEX 를 open(D+1)→close 로 바꾸는 규약 변경은 6개월 뒤 갭 기여도를 본 뒤).
- **지수 시가 기준 병행(2026-12-22, `INDEX_OPEN`, §16.5)**: 같은 예측을 진입일 시가 → 청산일 종가로 한 번 더 채점한다. INDEX 규약과 기존 시계열은 그대로이고, 두 행은 같은 예측이라 합산하지 않는다.
- **추세 전망(advice-v2, h=20 패스만, `tb_advisor_call_score` subject_type)**: `TREND` predicted=persist 버킷, actual_dir=실현 버킷(확정 라벨이 판단 때 동결한 라벨과 처음 달라진 거래일 오프셋 1~5 → WITHIN_5D, 6~20 → ABOUT_20D, 없음 → BEYOND_20D), hit=일치, **Brier=(confidence−1[hit])² 적중 기준(INDEX 의 부호 기준과 섞지 않는다)**, event_date=전환일. `TREND_INV` predicted=무효화 타입, actual_dir=FIRED|QUIET, hit=전환·발동이 둘 다 없거나 둘 다 있고 ±tolerance 안(조기 신호로 작동), NONE 은 MISSING. 정답은 `TrendSql` 로 결정론이라 LLM 선택과 무관하다. **첫 행은 20영업일 뒤, 4주간 적중률을 판정하지 않는다.** TREND 는 픽 진입·청산과 무관한 서술 검증용이며 교훈 evidence·보정 표·가중치에 쓰지 않는다.
- **동일가중 벤치(2026-12-21, §15.5)**: 후보 채점 행에 `bench_eq_ret`(기준일 시점 KOSPI200 구성 종목의 같은 구간 수익률 중앙값)·`excess_eq_ret`(= ret − bench_eq_ret)를 함께 남긴다. 보고·비교 전용이고 학습·IC·`valueAdd` 는 기존 지수 대비 `excess_ret` 그대로다.
- KPI: 변형별(LIVE·QUANT_TOPN·LLM_NOMEM) LONG 픽 승률·평균 초과±se·후보군 평균·**부가가치**, AVOID 별도(v9 이전 행), 국면 적중·Brier skill, 보정 표, 주간 보고에 "20일 추세 지속 적중 · 무효화 신호 적중" 별도 줄. `data_quality=OK` 만. **2026-09-27(advice-v9)부터 후보군 평균은 LONG 픽이 있는 판단만**이고, 관망(0픽) 판단은 `abstainDays`·`abstainPoolMeanExcess` 로 따로 본다(§1.11). MORNING−DAILY 대응 비교는 한쪽만 관망이면 그쪽 초과를 0(현금)으로 둔다.
- **KPI 추가(2026-12-21)**: `VariantSummary` 맨 뒤에 `meanExcessEq`·`hitRateEq`·`eqPicks`(같은 LONG 픽 중 `excess_eq_ret` 이 있는 행만 — 그 전 채점분은 NULL 이라 `eqPicks < picks` 일 수 있다), `byWeightSet[].meanExcessEq`. LLM_TOOLS 변형의 `valueAdd`(픽 − 후보군)는 "제외 효과" 로 읽는다(§15.6).

## 8. 피드백 규율

- 가중치: `m̂ = 1 + n_eff/(n_eff+24)·(ĪC/0.03 − 1)`, clip[0, 2.0](2026-10-16 전 세트는 [0.5, 2.0]), IC 로 검증된 시그널끼리 Σ 재정규화(VALUE_RANK·IC 없음은 base 고정), 음의 IC 는 뒤집지 않고 하한(0)+flagged. 하한 0 의 근거는 §1.13. 세트는 새 행(이력), 픽은 세트 id 참조. 수동 롤백 `POST /weights/sets/{id}/activate`. 2026-12-21 부터 WEEKLY 세트는 직전 활성 세트 대비 배수 변동을 ±`ic.max-multiplier-step`(0.25) 안으로 자른다(§15.3).
- 교훈: 기계 판정 `condition`({regime, trend, signal, op, pct, sector}) + evidence(n≥20, |t|≥2) 필수, 종목코드 금지, 활성 ≤8, 활성 4주/적용 20건 후 (적용 − 비적용) ≤0 이면 폐기, 프롬프트에서는 **확신 조정만**. 생성기엔 누적 셀 집계표·보정 표·활성 교훈 사후 성과만 준다. `trend` 키(lesson-v2)는 스키마·판정에 있지만 생성기의 셀 집계는 아직 regime×시그널×섹터라 trend 조건 교훈은 수동 등록으로만 생긴다(후속). **셀의 t 는 base_date 클러스터 se**(2026-09-21, 사용자 결정 ③): 셀 안 픽을 기준일로 묶은 일별 평균 초과의 표본 표준편차/√D 를 se 로 쓰고 D(서로 다른 기준일 수) < 2 면 t=0 — 같은 날 5픽이 전부 +2% 여도 유의해지지 않는다. `Cell.n` 은 픽 수 그대로, `nDays` 가 생성기 입력에 추가(스키마·`LESSON_VERSION` 불변). 게이트 값(n≥20·|t|≥2·300) 은 그대로고 판정만 보수화된다.
- recentOutcomes(빠른 층, note-v1): 프롬프트에는 **T+5 로 확정된 결정론 빈도표만**(≤5행, 창 20 거래일, `finalized_at·noted_at ≤ 기준일 20:00 KST`, 확정 ≥10 이면), 지시는 확신 **±0.05 한 단계 안**·underpowered(n<30) 참고만·종목 추가/제거/순위 변경 금지. LLM 회고 문장(deviation·why·hypothesis)·OPEN 노트·12:00 원문은 어떤 경로로도 프롬프트에 넣지 않는다(DB·Slack·관리자 기록용). 가드가 recentOutcomes 있는 날 conviction 변화폭을 검사하지는 않는다(원래 확신을 모름) — 대신 NOMEM 대조로 |Δconviction| 을 잰다. 빠른 층은 "규칙 문장" 이 아니라 "관찰 빈도표" 라서 교훈 게이트의 우회가 아니다.
- **사전 등록 판정(NOMEM 8주, 2026-09-21 등록)**: 첫 메모리 주입 LIVE(`memory_json IS NOT NULL` 의 MIN(base_date)) + 8주 뒤 `GET /scores/summary` 변형 표와 주간 보고 `LIVE vs NOMEM` 줄로 판정한다. (a) 픽 Jaccard ≥ 0.9 ∧ 평균 |Δconviction| < 0.05 → 노트가 행동을 바꾸지 않음(inert) → `recentOutcomes` 주입 off(`note.min-finalized` 를 크게 올려 끈다). (b) 짝지은 일별 차 d̄(LIVE − NOMEM 초과) < −1se → 해침 → off. (c) 그 외 → 300 게이트(느린 층 시작)까지 유지, 그때 3요인 분리가 필요하면 `LLM_NONOTES` 4번째 변형을 검토. 8주로는 "바꾸는가·크게 해치는가" 만 답할 수 있음(σ≈2%/5일·n_eff≈N/3 → se≈0.55%/5일, 탐지 가능 효과 ≈1%/5일) — 0.2%/5일 을 t=2 로 보려면 약 1,200일이므로 8주 뒤 "효과 있음" 을 선언하지 않는다. 판정 규칙을 결과를 본 뒤 바꾸지 않는다.
- **사전 등록 판정 목록(2026-09-25 취합).** 판정 규칙은 결과를 본 뒤 바꾸지 않는다. 판정 전에 해당 규칙·프롬프트·가중치를 바꾸면 창을 다시 연다(시작일을 새로 잡는다). 날짜는 배포일을 D₀ 라 할 때의 추정이다. 정확한 시작일은 아래 "시작일" SQL 로 확정해 이 표에 적는다.

  | # | 판정 | 등록 | 시작일(창 시작) | 판정 시점 | 지표 d_i | 통계 | 기준 → 조치 |
  |---|---|---|---|---|---|---|---|
  | 1 | **NOMEM 8주**(note-v1) | 2026-09-21 | 첫 메모리 주입 LIVE: `SELECT MIN(base_date) FROM tb_advisor_advice WHERE advice_kind='DAILY' AND variant='LIVE' AND memory_json IS NOT NULL` | 시작 + 8주(확정 노트 ≥10 이 먼저라 ≈2026-12) | 같은 기준일 LIVE − LLM_NOMEM 픽 평균 초과(h=5), 픽 Jaccard, \|Δconviction\| | d̄ / se, se = sd(d)/√n (주간 보고 `LIVE vs NOMEM` 줄 + `/scores/summary`) | 위 항목 (a) inert → recentOutcomes off, (b) d̄ < −1se → off, (c) 그 외 유지 |
  | 2 | **M3 QUANT_TOPN_BROAD 8주** | 2026-09-25 (이 문서에서 수치 확정) | 첫 BROAD 행: `SELECT MIN(base_date) FROM tb_advisor_advice WHERE advice_kind='DAILY' AND variant='QUANT_TOPN_BROAD'` | 시작 + 8주(≈40거래일, D₀=09-28 이면 ≈2026-11 말) | 같은 기준일 QUANT_TOPN(K200) 픽 평균 초과 − QUANT_TOPN_BROAD 픽 평균 초과(h=5) | t = d̄ / (sd(d)/√(n/5)) — h=5 창이 매일 겹치므로 유효 표본 n/5 (M0-1b 쿼리) | t ≤ −2 → K200 제한이 비용 → `pick-universe: ALL` 검토. t ≥ 2 → K200 확정. 그 외 → K200 유지(기본값, 유동성·설명 가능성) |
  | 3 | **M4 아침 재판정 40거래일** | 2026-09-25 | 첫 MORNING LIVE: `SELECT MIN(base_date) FROM tb_advisor_advice WHERE advice_kind='MORNING' AND variant='LIVE'` | 시작 + 40거래일(D₀=09-28 이면 ≈2026-11 말) | 같은 기준일 MORNING − DAILY LONG 픽 평균 초과(h=5), **트리거일만**(`diff_json.triggers.any`) | `GET /scores/morning-vs-daily` 의 `triggered.t` = d̄ / (sd/√n). 날짜 단위 짝이지만 창 겹침 보정은 없다 — 참고로 t/√5 도 함께 적는다 | t > 2 → MORNING_ADVISE 유지. t ≤ 2 → 스케줄 off(`scheduler.advisor-morning-advise.enabled=false`) 검토, 비트리거일 t 는 참고만 |
  | 4 | **M7 H20 26주** | 2026-09-25 | 첫 H20 LIVE: `SELECT MIN(base_date) FROM tb_advisor_advice WHERE advice_kind='H20' AND variant='LIVE'` | 시작 + 26주(≈2027-03 말~04 초) | 같은 금요일 H20 LIVE − H20 QUANT_TOPN 픽 평균 초과(h=20) | t = d̄ / (sd(d)/√(n/4)) — 보유 20·간격 5거래일이라 4배 겹침 | t ≥ 2 → LLM 선택 유지. t < 2 → H20 을 QUANT_TOPN 규칙으로 대체 검토(§1.8) |
  | — | H60·H180 | 2026-09-25 | — | **판정하지 않음** | — | n_eff ≈ 23·≈7 | "판정 불가: 표본 부족, 2년 이상 필요" 라벨만(§1.9) |
  | — | M6(b) 국면별 가중치 착수 | 2026-09-25 | — | M0 측정 즉시 | 국면 라벨별 IC 차이 | `advisor-m0-measurements.md` M0-3 | \|t\|≥2 ∧ 전후반 부호 일치 ∧ 에피소드 ≥5 인 비중 큰 시그널이 있으면 착수 |

  - #2 의 수치 기준은 코드 주석(`AdviceVariant.QUANT_TOPN_BROAD`: "8주 뒤 날짜 대응 비교로 판정")에 없던 것을 **여기서 처음 명문화**했다. BROAD 는 비용 0 섀도라 판정이 늦어도 손해가 없으므로, 첫 BROAD 결과를 보기 전에 이 기준으로 고정한다.
  - #3 의 `morningVsDaily` se 는 날짜 단위라 같은 날 픽 상관은 걸러내지만, h=5 창이 인접 날짜와 겹치는 것은 보정하지 않는다. 그래서 t 가 과대일 수 있다. 판정은 등록대로 API 의 t 로 하되, t/√5 가 2 미만이면 "유지하되 재확인" 으로 적는다.
  - 판정 결과는 이 문서 §8 끝에 날짜·n·통계값과 함께 덧붙인다.
  - ★ **매수 전용 전환(2026-09-27, advice-v9·advice-h20-v2·morning-v2)으로 LLM 이 관여하는 판정은 창을 다시 연다** — 위 규율("판정 전에 프롬프트를 바꾸면 창을 다시 연다")대로 #1·#3·#4 의 시작일은 **v9 전환일 이후 첫 해당 행**이다. #2(QUANT 두 섀도)는 LLM 무관이라 창을 유지한다. 섀도 NOMEM·NONEWS 도 같은 스키마·프롬프트(advice-v9)로 바뀌어 LIVE 와 비교 조건이 같다.
    - 시작일 SQL: #1 `… AND memory_json IS NOT NULL AND prompt_version = 'advice-v9'`, #3 `SELECT MIN(base_date) FROM tb_advisor_advice WHERE advice_kind='MORNING' AND variant='LIVE' AND prompt_version='morning-v2'`, #4 `… advice_kind='H20' AND variant='LIVE' AND prompt_version='advice-h20-v2'`. v8 시절 행은 판정에 넣지 않는다(참고용).
  - ★ **수급 억원 전환(2026-10-16, advice-v10·advice-h20-v3, §1.12)과 후보 feature 정정(marketCap 포화·rsIdx20d·vol20d)으로 LLM 입력이 바뀌어 #1·#4 창을 다시 연다** — 시작일은 `prompt_version='advice-v10'` / `'advice-h20-v3'` 의 첫 LIVE 행. #3(morning-v2)은 저녁 payload 를 재사용하므로 저녁이 v10 인 첫 MORNING 행부터. #2(QUANT 두 섀도)는 LLM 무관이나 rsIdx20d·marketCap 은 feature_json 에만 있고 점수에 들어가지 않아 창을 유지한다.
  - ★ **2차 점검 대응(2026-10-16, advice-v11·h20-v4·morning-v3, §1.13)으로 #1·#3·#4 창을 다시 연다.** 이번에는 점수 구성도 바뀐다(RS_INDEX 제외·하한 0·섹터 대분류 대체) — **#2(QUANT 두 섀도)도 창을 다시 연다.** 시작일은 `prompt_version='advice-v11'` / `'advice-h20-v4'` / `'morning-v3'` 의 첫 LIVE 행, #2 는 첫 advice-v11 DAILY 와 같은 기준일의 첫 QUANT 행. 세트가 섞인 기간은 `performanceSummary` `variants[].byWeightSet` 으로 나눠 읽는다.
    - **관망일의 d_i(등록, 결과를 보기 전)**: 한쪽만 관망이면 그쪽 픽 평균 초과를 0(현금)으로 둔다(`morningVsDaily` 와 같은 정의). 양쪽 다 관망이면 그날은 뺀다. #1 의 Jaccard 는 양쪽 다 관망이면 1, 한쪽만이면 0 이다. 관망 비율 자체는 판정 지표가 아니라 `abstainDays` 로 보고만 한다.
- 재현성: 주 1회 직전 LIVE 입력 동결 재실행, Jaccard <0.7 이면 경고(LLM 랭킹 관여 축소 검토).
- 룩어헤드 불변식: 특징 SQL 은 기준일 이하만(`FeatureSqlTest.noLookahead`, `AdvisorScreeningPgTest.futureRowsDoNotChangeScreening`), LEAD 는 IC·채점에만, 밸류에이션은 당일 스냅샷만(과거 IC 제외), 12:00 정보 소급 금지 — `tb_advisor_pick_note`·`tb_advisor_intraday_check` 를 `FeatureSql`·`SignalIcService`·`AdviceScoringService`·`LessonService`·`CandidateScreeningService`·`MarketFeatureService` 가 참조하지 않음을 `AdvisorSqlBoundaryTest` 가 소스 문자열로 단언한다. 2026-12-21 부터 `TrendSql`·`RegimeIcService`(국면별 IC)·`JudgeMarketToolkit`(도구 섀도의 DB 도구 — 판단 LLM 입력)도 같은 검사 대상이다.

## 9. 확장 훅

- 수집 항목 추가 → `FeatureSql.featureCtes()` feat CTE 컬럼 1줄 + `SignalCode` 상수 1줄 + `advisor-seed.sql` 행 1개(+ `schema-postgres.sql` 미러). 스크리닝·IC·프롬프트가 자동 반영.
- 추세 성분 추가 → `TrendSql.labelCtes()` 의 comp CTE 에 CASE 1줄 + score 합에 항 추가 + `MarketTrendService` components 맵 + `AdvisorProperties.Trend` 손잡이. 판단·채점·기저율이 자동으로 같은 정의를 쓴다.
- 연동 쌍 추가 → yml `advisor.morning.link-pairs` 에 `지수:심볼` 1개(심볼은 `kis.overseas.symbols` 에 수집돼 있어야 함). 코드 변경 없음.
- 유니버스 시장 변경(KOSDAQ 포함 등) → yml `advisor.markets` + `IC_BACKFILL` 재실행. 코드 변경 없음(§1.4).
- 뉴스 소스 추가 → `tb_stock_news.source` 값을 달리해 넣는 수집 잡 1개(`NewsItem` 생성·`StockNewsWriter.upsert`, `serial_no` 는 원천 고유키 해시). advisor 는 source 를 가리지 않는다. DART 공시가 1순위 후보(종목 태그가 있는 유일한 후보). GDELT 테마 추가는 yml `gdelt.themes` 1줄(코드 10자).
- 거시 시리즈 추가 → `MacroSeries` 상수(원천 CSV 열 이름) + yml `macro.series` 1줄. 새 원천이면 `client/macro/MacroCsvSource` 구현 1개(`MacroSourceRouter` 가 자동 등록). 라이브 원천 = 백필 원천·`available_from` 규칙을 지킬 것(§1.5).
- 12:00 노트 class 추가 → `PickNoteClass` 상수 1개(EnumCode, code==상수명) + `PickDeviation.classify` 분기 1줄 + `PickDeviationTest` 경계 케이스 + `advice-system-v6.md` recentOutcomes 문단·`intraday-note-system-v1.md` 의 class 설명 1줄. `note_class` 는 VARCHAR(20) 라 스키마 변경 없음. recentOutcomes 빈도표·Slack 픽 줄은 코드 값을 그대로 쓰므로 자동 반영.
- 2차: 실시간 웹소켓(장중 점검 주기 확대), 백테스트(밸류 이력·상폐 유니버스 스냅샷이 쌓인 뒤). 2026-09-13 프롬프트 v2~v4 계획 원문 `~/.claude/plans/moto-planner-agent-transient-lovelace.md`.

## 10. 미실측·잔여

- `AdvisorSlackTableManualTest`(2026-09-27): table 블록이 Slack 에 받아들여지는지(`ok=true`)·데스크톱/모바일 렌더링. hvy-common `SlackClient.send` 가 응답 `ok` 를 검사하지 않던 문제는 **0.4.1 에서 해소**(2026-11-11) — invalid_blocks 는 이제 발행 실패로 기록된다(§1.11).
- `AdvisorClaudeManualTest`(2026-11-11, **미실행**): Claude `output_config.format` 이 스키마 5종을 받아들이는지·판단 1건 지연이 300초 타임아웃 안인지·도구 루프 2라운드가 400 없이 도는지(thinking 블록 재전송)·자동 캐싱으로 cache_read 가 잡히는지. `ANTHROPIC_API_KEY`·`ADVISOR_CLAUDE_JUDGE_MODEL` 이 있을 때만 돈다(§14).
- `KisIndexPriceManualTest`: 지수 현재가 TR ID 실측(틀리면 rt_cd≠0, 장중 점검 INDEX 실패로 기록).
- `AdvisorOpenAiManualTest`: **Responses `text.format`(json_schema, strict)** 이 strict 스키마(nullable enum 포함, **v2 의 2단계 중첩 trendOutlook**)를 수용하는지·토큰·지연. Chat Completions 로 실측했던 2026-09-13 결과는 API 가 바뀌어 다시 확인해야 한다(§12). 프롬프트 v2 로 `promptChars` 가 v1 보다 약 1,500자 늘어난다(시장 trend 블록 2행 + dataAsOf + window).
- 추세 임계 실측: §3 의 분포 SQL 을 psql 로 돌려 yml `advisor.trend.*` 를 조정한다. breadth 성분은 MV 가 생긴 뒤에야 과거 분포를 볼 수 있다.
- `MacroSourceManualTest`(키 불필요): CBOE·재무부 CSV 형식이 파서와 맞는지, 06:35·08:35 KST 에 `lagDays` 가 1 인지(T-1 확보). 한 주 관찰 뒤 `scheduler.stock-macro` on.
- `GdeltDocManualTest`(키 불필요): 30일 창 버킷 해상도(일/시간)·`timelinevolraw` 의 `norm`·`artlist` 필드명·건수·429 빈도. 2026-09-20 첫 실측은 `timelinetone` 7일 창 시간 버킷만 확인했고 나머지는 429·빈 응답 `{}` 이었다. 통과 뒤 `scheduler.stock-eventfeed` on → 며칠 쌓인 뒤 `advisor.news.enabled` on(뉴스 주입은 별도 결정).
- `KisOverseasSymbolManualTest`(미작성): VIX·미국 10년물 심볼을 KIS 가 주는지. 주면 `MacroCsvSource` 대신 `kis.overseas.symbols` 1줄로 대체 가능(저장은 `tb_stock_macro_daily` 유지).
- psql 적용 순서(v2~v4 한 번에): `db/stock-schema.sql`(tb_stock_news) → `cat db/stock-derived-rebuild.sql db/stock-derived.sql | psql -1`(breadth MV) → `db/advisor-schema.sql`(13번째 테이블·ALTER 블록) → `db/advisor-seed.sql`. **2026-09-20 추가분**: `db/stock-schema.sql` 재적용(`tb_stock_macro_daily`·`tb_stock_event_timeline`·`uk_stock_news_serial` — 전부 IF NOT EXISTS) → 확인 `SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'tb_stock_%'` = 25 → 선택 `DELETE FROM tb_stock_news WHERE source = 'KIS'` → 배포 → `POST /api/stock/admin/collect/MACRO {"startDate":"2015-01-01"}`(202, 시리즈 3 × 연도 파일) → `POST /NEWS {"startDate":"2017-01-01"}`(202, 6테마 × 90일 청크 × 2모드 ≈ 480호출 × 6초 ≈ 50분).
- 섹터 채점의 업종 지수 코드(`sector_code` ↔ `tb_stock_index_daily.index_code`) 동일성 — 불일치면 MV 폴백이 자동 적용. **advice-v6 는 같은 동일성에 rs/mom/consistent 가 걸린다** — 아래 매칭률 SQL 로 선행 확인.
- ~~관리자 화면 없음~~ → 2026-09-20 blog-nextjs `/admin/quant/advisor` 로 해소(§13). 백엔드는 `GET /gate`·runs 필터만 추가(additive). 노트 탭은 후속(API 는 §13).
- **advice-v6 · note-v1 배포 절차(2026-09-21)**:
  1. psql `db/migrate/20260921_01_advisor_note_v1.sql`(이번 릴리스 증분 한 파일: pick_note CREATE·memory_json ALTER·주석·SECTOR_MOM 시드 2행, 재실행 안전) — 또는 전체 `db/advisor-schema.sql` 재적용(`tb_advisor_pick_note` CREATE·`tb_advisor_advice.memory_json` ALTER 블록 — 전부 IF NOT EXISTS) → `db/advisor-seed.sql`(`SECTOR_MOM_20D`·`SECTOR_MOM_60D` 2행, ON CONFLICT DO NOTHING). 확인 `SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'tb_advisor_%'` → 15.
  2. 선행 확인 SQL 3개(업종 지수가 없으면 rs·mom 전부 null → consistent 전부 false → 규칙 8 폴백만 돈다):
     ```sql
     -- 업종 지수 적재 (3 초과여야 함 — 0001·1001·2001 만 있으면 업종 일봉이 없다)
     SELECT COUNT(DISTINCT index_code) FROM tb_stock_index_daily;
     -- 섹터 코드 ↔ 업종 지수 매칭률 (0.8 미만이면 매핑 테이블 선행 후 진행)
     SELECT COUNT(*) FILTER (WHERE EXISTS (SELECT 1 FROM tb_stock_index_daily i WHERE i.index_code = sm.sector_code))::float / COUNT(*)
     FROM tb_stock_sector_map sm WHERE sm.source = 'KRX' AND sm.valid_to IS NULL;
     -- 업종 지수 최신일 (국내 종가 dataAsOf 와 같아야 rs 가 non-null — 다르면 dataAsOf.sectorIndex 로 드러난다)
     SELECT MAX(trade_date) FROM mv_stock_index_metric
     WHERE index_code IN (SELECT DISTINCT sector_code FROM tb_stock_sector_map WHERE valid_to IS NULL);
     ```
     업종 일봉이 없으면 `POST /api/stock/admin/collect/INDEX_BACKFILL` 먼저.
  3. 배포 → `POST /api/advisor/admin/jobs/IC_BACKFILL`(baseDate 없이) 1회 — 새 시그널 IC 사전 추정·새 BACKFILL 세트 활성화. 그 전엔 `SECTOR_MOM_*` 가 점수에서 빠진다(프롬프트 특징 `secRs60/secCons` 는 즉시).
  4. 다음 19:30 ADVISE: `GET /advices/{id}/prompt` 에서 sectors 컬럼 13개·candidates `secRs60/secCons`·`recentOutcomes` 부재(확정 노트 <10) 확인, 가드 stats `capNonConsistent` 비율(50% 넘으면 프롬프트가 규칙을 안 따르는 신호). **전환일(첫 v6 LIVE) 기록.** 다음 12:00 INTRADAY: `tb_advisor_pick_note` N행·class 분포·Slack 픽 줄·`tb_advisor_run.llm_calls=1`(전부 FLAT 이면 0). 장외 수동 실행은 현재가=종가라 `offHours=true`·"장외 점검" 표기.
  5. 5영업일 뒤 SCORE → 노트 CONFIRMED/REFUTED·`finalized_at` → 확정 ≥10 이후 ADVISE 프롬프트에 `recentOutcomes` + `memory_json` + `SHADOW_NOMEM` 단계(LLM 2회). 8주 뒤 §8 사전 등록 판정.
  6. 실측 `KisIndexPriceManualTest`(키 필요): 지수 현재가 응답에 `bstp_nmix_oprc`(업종 지수 시가) 가 채워지는지 — 없으면 excess 가 PREV_CLOSE 폴백으로만 계산된다(run 메타 `excessBasis`).
  7. 롤백: `PromptResources.ADVICE_VERSION` 을 v5 로 되돌리고 재배포(테이블·컬럼은 남겨도 무해). 노트 회고만 끄려면 `ADVISOR_NOTE_ENABLED=false`.

- **2026-12-21 판단 품질 개선의 미실측·미확인**은 §15.8 에 모았다(KIS 신규 2종·Claude 도구+구조화 출력 결합·국면 IC·동일가중 벤치 쿼리 운영 성능 등).

### 10.1 M1~M8 배포 절차 (2026-09-25)

한 번에 배포한다(브랜치 스택 `feat/advisor-longterm-factors` bcecc62 까지). migrate 파일은 전부 **재실행 안전**이고, 신규 설치는 `db/advisor-schema.sql` 하나로 충분하다(아래는 기존 운영 DB 용). 테이블 수는 15 그대로다.

**1. 선행 확인 SQL (배포 전, 읽기 전용)**

```sql
-- (a) KOSPI200 이력 현재 행: ≈200 이어야 한다. 0 이면 MASTER 수집이 is_kospi200 을 못 채운 것 → 후보가 0 이 되어 ADVISE 가 FAILED(pick-min 미달)
SELECT COUNT(*) FILTER (WHERE is_kospi200) AS k200_now, COUNT(*) AS current_rows, MIN(valid_from) AS history_from
FROM tb_stock_master_history WHERE valid_to IS NULL;
-- (b) KOSPI200 중 KOSPI 시장 비율(대부분이어야 한다 — 후보는 advisor.markets=[KOSPI] 안에서만 나온다)
SELECT h.market_type, COUNT(*) FROM tb_stock_master_history h WHERE h.valid_to IS NULL AND h.is_kospi200 GROUP BY 1;
-- (c) 재무 연간 행 커버리지(M8): KOSPI200 현재 구성 중 연간 재무가 오늘 기준 관측 가능한 종목 수와 팩터별 비NULL 수.
--     with_fin 이 k200 의 60% 미만이면 H60·H180 이 커버리지(min-coverage 0.6) 미달로 후보 부족 → FAILED("너무 적습니다")
SELECT COUNT(*)                                        AS k200,
       COUNT(f.ticker)                                 AS with_fin,
       COUNT(f.roe)                                    AS roe,
       COUNT(f.debt_ratio)                             AS debt_ratio,
       COUNT(f.operating_profit_growth)                AS op_growth
FROM tb_stock_master_history h
         LEFT JOIN LATERAL (
    SELECT x.ticker, x.roe, x.debt_ratio, x.operating_profit_growth
    FROM tb_stock_financial x
    WHERE x.ticker = h.ticker AND x.period_type = 'Y' AND x.available_from <= CURRENT_DATE
      AND (x.first_seen_at AT TIME ZONE 'Asia/Seoul')::date <= CURRENT_DATE
    ORDER BY x.fiscal_period DESC, x.revision_seq DESC LIMIT 1
    ) f ON TRUE
WHERE h.valid_to IS NULL AND h.is_kospi200;
-- (d) 현재 IC 행이 전부 h=5 인지(_02 의 새 PK 가 기존 행과 충돌하지 않는 전제)
SELECT horizon_days, COUNT(*) FROM tb_advisor_signal_ic_daily GROUP BY 1;
```

**2. migrate 적용 (`psql "$DATABASE_URL" -f src/main/resources/db/migrate/<파일>`, 번호 순서대로, 앱 배포 직전)**

| 순서 | 파일 | 내용 | 왜 필요한가 |
|---|---|---|---|
| 1 | `20260925_01_advisor_morning.sql` | `tb_advisor_advice.parent_advice_id`·`diff_json`, `tb_advisor_pick.action`·`action_reason` (맨 뒤), 주석 | 새 앱의 INSERT 가 이 컬럼을 나열한다. 없으면 **ADVISE 를 포함한 모든 판단 저장이 실패**한다. `CREATE TABLE IF NOT EXISTS` 로는 기존 테이블에 컬럼이 생기지 않는다 |
| 2 | `20260925_02_advisor_multi_horizon.sql` | IC PK → `(signal_code, trade_date, horizon_days)`, `tb_advisor_weight_set.horizon_days` + 호라이즌별 활성 유니크 | 새 앱의 IC upsert 는 `ON CONFLICT (signal_code, trade_date, horizon_days)` 다. 반대로 **옛 앱은 새 PK 로 IC 저장이 실패**하므로 적용과 배포 사이를 짧게 둔다(19:30 ADVISE·일 08:00 WEEKLY_REVIEW 를 피한다) |
| 3 | `20260925_03_advisor_regime_policy.sql` | `tb_advisor_advice.regime_json` (맨 뒤), 주석 | 새 앱(advice-v8)이 저장한다. 옛 앱은 이 컬럼을 모르므로 먼저 적용해도 안전하다 |
| 4 | `20260925_04_advisor_h20_longterm.sql` | 주석만(job_type·horizon_days·regime_json) | 스키마 변경 없음. 운영 DB 주석을 코드와 맞춘다. 순서 무관 |

확인:
```sql
SELECT column_name FROM information_schema.columns
WHERE table_name IN ('tb_advisor_advice', 'tb_advisor_pick')
  AND column_name IN ('parent_advice_id', 'diff_json', 'regime_json', 'action', 'action_reason');   -- 5행
SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'pk_advisor_signal_ic_daily';   -- (signal_code, trade_date, horizon_days)
SELECT indexdef FROM pg_indexes WHERE indexname LIKE 'uk_advisor_weight_set_active%';               -- 1행, (horizon_days) WHERE is_active
```

**3. 앱 배포.**

- 이미지를 교체하고 컨테이너를 재생성한다(`recreate.sh`. `restart` 로는 env 가 반영되지 않는다).
- 기동 로그 확인
  - `AI 판단 잡 등록: [...]` 에 `MORNING_ADVISE, ADVISE_ADHOC, ADVISE_H20, ADVISE_H60, ADVISE_H180` 이 들어 있어야 한다.
  - `advisor 설정 확인: … horizon=5일(IC [5, 20, 60, 180]·학습 [5, 20]) … pickUniverse=KOSPI200` 가 떠야 한다.

**4. `POST /api/advisor/admin/jobs/IC_BACKFILL` (horizon 생략 = 학습 호라이즌 5·20, baseDate 생략 = `ic.backfill-from` 부터).**

- h=5 는 기존 행을 덮어쓰고 새 BACKFILL 세트를 활성화한다(시그널·가중치 정의가 바뀌지 않았으므로 값은 거의 같다).
- h=20 은 첫 IC 행을 만든다. `n_eff = 480/20 = 24 ≥ min-n-eff` 이면 h=20 BACKFILL 세트를 **즉시 활성화**한다.
- run 메타 `horizons` 에 호라이즌별 `icRows`·`weightSetId`·`weights` 가 남는다. `IC 표본이 부족해 가중치 세트를 만들지 않았습니다 (h=20 …)` warning 이 뜨면 h=20 세트가 없다는 뜻이다. 이때 금요일 ADVISE_H20 은 SKIPPED(`skip.WEIGHTS`) 다.
- 모니터링 IC 가 필요하면 `?horizon=60`·`?horizon=180` 을 각각 1회 돌린다(선택, 가중치 없음).
- 소요는 h=5 백필 1회분 × 2 정도다. `GET /runs/{id}` 의 `steps` 로 진행을 본다.

```sql
SELECT horizon_days, COUNT(*), MIN(trade_date), MAX(trade_date) FROM tb_advisor_signal_ic_daily GROUP BY 1 ORDER BY 1;
SELECT weight_set_id, horizon_days, source, is_active, n_eff, as_of, reason FROM tb_advisor_weight_set ORDER BY weight_set_id DESC LIMIT 6;
```

**5. 다음 WEEKLY_REVIEW(일 08:00) 뒤 h=20 세트 확인.**

- 학습 호라이즌마다 WEIGHTS 단계가 돈다(run 메타 `steps` 에 호라이즌별 단계).
- h=20 활성 세트가 정확히 1개여야 한다. 4단계에서 세트가 없었다면 여기서 n_eff 게이트를 넘을 때 처음 생긴다.
- 확인 경로: `GET /api/advisor/admin/weights?horizon=20`, 또는 `SELECT horizon_days, COUNT(*) FILTER (WHERE is_active) FROM tb_advisor_weight_set GROUP BY 1;` → 5→1, 20→1.

**6. 첫 DAILY(19:30 ADVISE) 확인.**

```sql
SELECT advice_id, variant, prompt_version, regime_json->>'trend' trend, regime_json->>'vol' vol, regime_json->'policy' policy,
       guard_json->'policy' guard_policy, jsonb_array_length(regime_json->'themes') themes
FROM tb_advisor_advice WHERE advice_kind = 'DAILY' ORDER BY advice_id DESC LIMIT 6;
-- LIVE·LLM 섀도: prompt_version advice-v8, regime_json·policy 채워짐. QUANT_TOPN·QUANT_TOPN_BROAD: regime_json NULL
```

- `guard_json.policy{version=regime-policy-v1, longMax, convictionCap, avoidMax, cappedConviction, truncatedLong}` 가 있어야 한다.
- Slack 에 `*국면(규칙)*` 줄과 `*테마*` 줄이 떠야 하고, 종목 헤딩은 "유니버스: KOSPI200" 이어야 한다.
- 로그(Loki `|= "스크리닝:"`)의 `pickUniverse=KOSPI200 … eligible=N` 을 본다.
  - `eligible` 이 `pick-min`(3) 근처면 cut 뒤 K200 후보가 부족한 것이다. 첫 주 동안 매일 본다.
  - 0 이면 1(a) 를 다시 확인한다.
- QUANT_TOPN_BROAD 행이 생겼는지 보고, 이 날짜를 §8 판정 #2 의 시작일로 적는다.

**7. 첫 MORNING(다음 영업일 07:40) 확인.**

```sql
SELECT m.advice_id, m.base_date, m.parent_advice_id, d.advice_id AS daily_id, m.prompt_version,
       jsonb_array_length(m.diff_json->'keep') keep, jsonb_array_length(m.diff_json->'add') add, jsonb_array_length(m.diff_json->'drop') drop,
       m.diff_json->'triggers' triggers, m.diff_json->>'usDate' us_date, m.guard_json->'violations' violations
FROM tb_advisor_advice m JOIN tb_advisor_advice d ON d.advice_id = m.parent_advice_id
WHERE m.advice_kind = 'MORNING' ORDER BY m.advice_id DESC LIMIT 3;
SELECT ticker, action, left(action_reason, 60) FROM tb_advisor_pick WHERE advice_id = <morning advice_id> ORDER BY pick_rank;
```

- `m.base_date = d.base_date` 여야 한다(같은 창).
- `usDate` 는 오늘보다 이전이어야 한다.
- 픽 `action` 은 KEEP·ADD 만 있어야 한다.
- Slack 에 저녁 대비 diff 표가 뜨고, 채팅 `compareAdvice` 가 같은 결과를 줘야 한다.
- 08:50 이후 수동 실행은 SKIPPED 가 정상이다.
- 이 날짜를 §8 판정 #3 의 시작일로 적는다.

**8. 첫 금요일 확인.**

- 20:10 H20: LIVE(`advice-h20-v1`)·QUANT_TOPN 각 1행, `horizon_days=20` 이어야 한다. 세트가 없으면 SKIPPED 가 정상이다.
- 20:20 H60: 짝수 ISO 주에만 돈다.
- 월 첫 거래일 20:30 H180(미발행이면 5거래일까지 따라잡기).
- 확인 SQL 은 `20260925_04` 머리 주석에 있다. 장기 행은 `guard_json->>'narrative'`·`ruleOverride`·`weights` 를 본다.

**9. 롤백**

| 범위 | 방법 | 비고 |
|---|---|---|
| 새 잡만 끄기 | `SPRING_APPLICATION_JSON={"scheduler":{"advisor-morning-advise":{"enabled":false}}}` 처럼 해당 키를 false 로 두고 재생성 | 잡별로 독립이다. 이미 저장된 행은 kind 로 격리돼 DAILY KPI·게이트에 영향이 없다(M1) |
| 채팅 수시 판단만 막기 | `advisor.chat.adhoc-daily-limit=0` | `requestAdvice` 가 "꺼져 있다" 로 답한다 |
| K200 후보 제한 해제 | `advisor.pick-universe=ALL` | IC 재계산 불필요(IC 는 원래 전체) |
| 프롬프트만 되돌리기 | `PromptResources.ADVICE_VERSION` 을 v7/v6 로 바꾸고 재배포 | 정책 표 가드는 코드라 남는다. 끄려면 앱 롤백 |
| **앱 전체 롤백(M5 이전 이미지)** | 이미지 교체 **전에** 아래 역마이그레이션을 적용한다. `_01`·`_03` 컬럼은 남겨도 무해하다(옛 INSERT 는 컬럼을 나열한다) | `_02` 의 새 PK 로는 옛 앱의 `ON CONFLICT (signal_code, trade_date)` 가 실패한다. 매칭되는 유니크 제약이 없기 때문이다 |

```sql
-- M5 역마이그레이션 (옛 앱으로 되돌릴 때만). h≠5 IC·가중치 세트는 옛 앱이 쓰지 못하므로 지운다 — 백업 먼저
BEGIN;
DELETE FROM tb_advisor_signal_ic_daily WHERE horizon_days <> 5;
ALTER TABLE tb_advisor_signal_ic_daily DROP CONSTRAINT IF EXISTS pk_advisor_signal_ic_daily;
ALTER TABLE tb_advisor_signal_ic_daily ADD CONSTRAINT pk_advisor_signal_ic_daily PRIMARY KEY (signal_code, trade_date);
UPDATE tb_advisor_weight_set SET is_active = FALSE WHERE horizon_days <> 5;
DROP INDEX IF EXISTS uk_advisor_weight_set_active_horizon;
CREATE UNIQUE INDEX IF NOT EXISTS uk_advisor_weight_set_active ON tb_advisor_weight_set (is_active) WHERE is_active;
COMMIT;
```

- `horizon_days` 컬럼 자체는 DEFAULT 5 라 남겨 둔다. h≠5 세트 행도 비활성으로 남는다. 삭제하려면 그 세트를 참조하는 advice(H20 LIVE 의 `weight_set_id`)부터 정리해야 한다.
- 옛 앱의 kind 미지정 조회(M1 이전)는 MORNING·H20 행이 있으면 오염된다. 그래서 M1 이전으로 되돌릴 때는 `DELETE FROM tb_advisor_advice WHERE advice_kind <> 'DAILY'` 도 필요하다(CASCADE 로 후보·픽·채점까지 지워진다).
- 이 역마이그레이션 SQL 은 **실행해 본 적이 없다**. 쓰기 전에 스테이징 복사본에서 확인한다.

### 10.2 M1~M8 알려진 한계 (2026-09-25)

- **`kospi200_sector` 이력 없음.** 대분류 코드가 `tb_stock_master_history` 에 없어 테마·`features.theme` 는 현재 마스터 값을 쓴다.
  - 과거 날짜를 재실행하면 오늘 분류로 묶인다.
  - 지금 편출돼 코드가 NULL 인 과거 구성 종목은 빠진다(§1.7).
- **섹터 연동 심볼·CUSTOM 매핑 대기.**
  - 아침 재판정의 섹터 연동 심볼(`overnight.sectorSymbols`, 섹터 트리거)은 `tb_stock_global_sector_map`(MARKET 묶음 제외)의 심볼별 밤사이 r1·σ 다.
    - 이 표의 `sector_code` 는 **CUSTOM 섹터 코드**다(`stock-seed.sql` 주석). 그런데 `tb_stock_sector_map` 에 `source='CUSTOM'` 행이 없어서, 어느 심볼이 어느 후보 종목과 이어지는지 모른다.
    - 그래서 LLM 은 심볼과 묶음 이름(`groups`)만 보고 스스로 연결해야 한다. 섹터 트리거는 "어느 심볼이든 |z|≥2" 라는 거친 플래그다.
  - 테마도 KIS KOSPI200 대분류만 쓴다(`sector_map` CUSTOM/THEME 미사용).
  - 둘 다 CUSTOM 섹터 사슬(사용자 결정 대기) 한 건이 풀리면 함께 좁혀진다.
- **BEAR LONG 상한이 약하다.** regime-policy-v1 의 BEAR LONG 상한은 `max(pick-min, pick-max − 2)` = 8(H20 은 6)이다.
  - LLM 이 평소 8개 이하를 고르면 사실상 걸리지 않는다. 실효 제약은 확신 상한 0.70(HIGH 0.65)과 AVOID 4 쪽이다.
  - 더 강하게 하려면 수치를 바꾼 **regime-policy-v2** 를 새 버전으로 등록해야 한다. 결정 근거는 M0-2(BEAR 칸 LIVE 성과)와 M0-3 이다.
- **`ic.reference-ic` 0.03 이 h=20 에서 상한에 붙을 가능성.**
  - 배수는 `m̂ = 1 + shrink·(ĪC/0.03 − 1)`, clip[0, 2.0] 이다(2026-10-16 전 세트는 하한 0.5).
  - 20일 rank-IC 는 5일보다 절대값이 커지기 쉽다(겹치는 수익 창). 그래서 여러 시그널이 동시에 2.0 에 붙으면 재정규화 뒤 가중치가 사실상 base 비율로 돌아가 학습 효과가 사라진다.
  - 첫 h=20 세트의 `multiplier` 분포를 본다. 절반 이상이 2.0 이면 호라이즌별 reference-ic 를 도입한다. 이는 코드 변경이다(`AdvisorProperties.Ic` 는 호라이즌 공통).
- **실제 OpenAI 호출 미실측.** 아래 스키마는 테스트가 가짜 HTTP 로만 검증했다. 실제 모델의 strict 스키마 수용·토큰·지연은 첫 운영 실행이 실측이다.
  - MORNING(`MorningAdviceSchemaFactory`), H20(v8 스키마 재사용), 장기 서술(`LongTermNarrativeSchemaFactory`, ticker enum = 규칙 픽 N)
  - H60·H180 은 서술이 실패해도 규칙 픽이 "서술 없음" 으로 발행된다(fail-open). MORNING·H20 은 실패하면 FAILED 다.
- **장기 팩터 SQL 의 운영 EXPLAIN 미실측.** `tb_stock_financial` LATERAL 이 `idx_stock_financial_available` 로 좁혀질 것으로 보지만 확인하지 않았다(`_04` 주석).
- **KOSPI200 PIT 이력은 수집 시작일부터만 있다.** 그 전 날짜의 `is_kospi200` 은 NULL 이다. 과거 날짜 재실행(`baseDate=`)으로 판단하면 후보가 0 이 되어 FAILED 가 날 수 있다.

## 11. Slack 채팅 봇 (chat-v1, 2026-09-13)

`#hvy-advisor` 에 **허용된 사용자**가 새 글이나 댓글로 물으면 봇이 같은 스레드에 답한다. 답은 LLM 이 쓰되 **숫자는 전부 도구가 DB 에서 읽은 값**이고, 도구가 없는 질문은 "해당 데이터가 없다" 고 답한다(임의 SQL 도구 없음 — 룩어헤드·원주가 직접 읽기를 막을 수 없기 때문). 코드는 `modules/advisor/application/chat`(+`chat/tool`), 감사 테이블 `tb_advisor_chat`.

### 11.1 흐름

Socket Mode(bolt-socket-mode + Java-WebSocket, 공개 URL·서명 검증 없음) → `SlackChatRouter` 필터(채널 → 봇 → 사용자 → 자기 자신 → 허용 목록 → 본문 → Redis event_id 중복) → **항상 즉시 ack** → `advisorChatExecutor`(2스레드·큐 10) → `AdvisorChatService`: 감사 RUNNING → 👀 → 예산·쿨다운(`ChatBudgetGuard`) → `AdvisorChatClient`(시스템 프롬프트 `prompts/advisor/chat-system-v1.md` + 스레드 히스토리 + 도구 14종 루프) → mrkdwn 답글(3,000자 분할·메타 context·고정 면책) → SUCCESS → ✅. 실패는 스레드 한 줄 + FAILED + ⚠ 까지이고 경보는 없다(질문자가 스레드에서 본다). 핸들러 없는 subtype 이벤트(수정·삭제·파일)는 자동 ack 로 버린다.

스레드 히스토리는 `conversations.replies` 로 읽어 봇의 일일 판단 메시지는 **Block Kit 을 평문으로 펼쳐** 맥락으로 넣는다(text 는 알림용 요약뿐). 루트 헤더의 기준일을 뽑아 `latestAdvice(baseDate)` 힌트로 준다. `tb_advisor_advice.slack_ts` 저장은 hvy-common 변경(응답 ts 반환)이 필요해 범위 밖.

**LLM 호출 경로(2026-09-19, Responses API).** GPT-5.4 이상은 Chat Completions 에서 도구 호출 시 `reasoning_effort=none` 만 허용해(`400: Function tools with reasoning_effort are not supported … use /v1/responses`) 도구 14종을 붙이는 채팅만 죽었다(judge/assist 는 도구가 없어 무관). Spring AI 2.0.1 에는 Responses 용 ChatModel 이 없어 `modules/advisor/client/openai/OpenAiResponsesChatModel`(커스텀 `ChatModel`, `call`+`getOptions` 만 구현, **도구는 실행하지 않음** — 루프는 그대로 `ToolCallingAdvisor`) 을 `chatChatClient` 에 끼웠다. `ChatClient`·`ToolCallingManager` 상한·`.tools(툴킷 4종)`·`ToolContext`·`AdvisorChatClient` 는 무변경. 같은 날 judge/assist 도 이 모델로 옮겨 SDK 를 걷어냈다(§12).
- 무상태 세션: `store=false` + (도구가 있을 때만) `include=[reasoning.encrypted_content]`, 응답 `output` 원문(reasoning 암호화 블롭·function_call)을 `AssistantMessage` 메타데이터(`openai.responses.output`)에 실어 다음 라운드 `input` 에 `status` 만 빼고 되돌려 보낸다. `ToolResponseMessage` → `function_call_output(call_id)`.
- HTTP 는 `openAiRestClient`(`RestClientConfig`, `RestClientConfigurer.restClient` 헬퍼) → **호출 1건 = `tb_api_log` 1행**(요청·응답 전문, traceId, 소요, 본문 1 MiB 상한, 60일 보존). 질문 1건에 1+도구 호출 수 행(≤13). 재시도(429·408·409·5xx·네트워크, Retry-After ≤30s, 지수 백오프, `advisor.model.max-retries`)는 `OpenAiResponsesClient` 가 직접 하므로 재시도도 각각 1행. `Authorization` 은 `ApiKeyHeaderInterceptor.bearer` 가 로그 인터셉터 **뒤에서 헤더 사본에만** 넣어 `request_header` 에 키가 남지 않는다(인터셉터 순서 계약, `ApiKeyHeaderInterceptorTest`). 로컬 `default` 프로필은 `ApiLogService` 가 없어 콘솔 전문 출력만.
- 도구 스키마는 Spring AI 생성 `inputSchema` 에서 루트 `$schema` 만 제거, `strict=false`(optional 파라미터가 `required` 에 없어 strict 규칙과 안 맞음). 도구 결과가 `max-total-tool-calls` 이상 쌓이면 `tool_choice=none` 으로 답을 강제(상한 초과 뒤 무한 루프 방지). `status=incomplete(max_output_tokens)` 는 WARN + 있는 텍스트만(finishReason `LENGTH`, 다른 사유는 `INCOMPLETE`), `refusal` 파트만 오면 거부 문구가 답으로(`REFUSAL`), `failed` 는 예외 → Slack 실패 한 줄. 추론 토큰은 Spring AI 의 라운드 합산이 native usage 를 버리므로 메타데이터 누적값(`openai.responses.usage.cumulative`)으로 `tb_advisor_chat.reasoning_tokens` 에 넣는다(캐시 토큰은 `cacheReadInputTokens` 슬롯으로 합산).
- 후속: 도구 strict 스키마(모든 속성 required + nullable)·hvy-common `ApiLogInterceptor` 헤더 마스킹은 별도.

### 11.2 도구 18종 (`chat/tool`, chat-v2 2026-09-25)

chat-v1 은 14종이었다. M2 에서 Advice 3종(`horizonPicks`·`compareAdvice`·`requestAdvice`)을, M6 에서 Market 1종(`marketRegime`)을 더해 18종이 됐다. 시스템 프롬프트는 `chat-system-v2.md` 다. 도구 선택 절이 추가됐고, 규칙 1 이 "맞는 도구 먼저, no_data 면 없다고" 로 바뀌었다. `AdvisorChatToolSchemaTest` 가 18종 스키마를 고정한다.

| toolkit | 도구 | 쓰임 | 원천 |
|---|---|---|---|
| Market (4) | `marketOverview` | 지수·수급·미국·섹터·변동성·추세·β 한 번에 | MarketFeatureService |
| | `marketTrend` | 규칙 추세 라벨·성분·기저율 | MarketTrendService |
| | `marketRegime(asOf)` (M6) | 합성 국면(추세×변동성)·정책 표 한도·KOSPI200 테마 강약. 규칙 즉석 계산 | MarketRegimeService · ThemeStrengthService |
| | `globalLink` | 국내↔미국 β·상관 | GlobalLinkService |
| Stock (5) | `resolveStock` | 종목명·코드 확인(다른 종목 도구보다 먼저) | StockLookupReader |
| | `stockSnapshot` | 종목 기준일 스냅샷 | StockLookupReader |
| | `priceSeries` | 수정 종가 시계열 | DerivedViewRefresher.adjustedCloses |
| | `metricTopN` | 지표 하나로 정렬한 상위 N | StockLookupReader(`MetricColumn` enum) |
| | `newsHeadlines` | 최근 헤드라인(수집 off 면 빈 목록) | StockNewsWriter |
| Advice (7) | `latestAdvice(baseDate, kind)` | 판단·픽·근거. kind = DAILY(기본)·MORNING·H20·H60·H180·ADHOC, 응답에 `ruleRegime`(M6) | AdviceWriter |
| | `horizonPicks(h)` (M2) | 호라이즌별 최신 판단. h → kind 는 `advisor.horizons` 맵으로 해석(5 DAILY·20 H20·60 H60·180 H180). 없으면 no_data(DAILY 로 대신 답하지 않음) | AdviceWriter |
| | `compareAdvice(baseDate)` (M2) | 같은 기준일 DAILY vs MORNING 의 KEEP/ADD/DROP·사유·방향·확신 변화 | AdviceComparison(`action`·`diff_json.drop` 선언값 우선) |
| | `requestAdvice` (M2) | 새 수시 판단(ADHOC) 비동기 요청 → runId. 허용 사용자·일 상한·같은 기준일 중복 재사용 | AdhocAdviceRequester · ChatBudgetGuard |
| | `adviceChecks` | 아침·장중 점검, 픽·콜 채점 | Score/Morning/IntradayCheckWriter |
| | `screeningTop` | 정량 순위(백분위는 KOSPI 전체, 종목은 픽 유니버스 안) | CandidateScreeningService |
| | `performanceSummary` | 변형별 성과 요약 | AdvisorKpiService |
| Calendar (2) | `dataFreshness` | 데이터별 최신 기준일(시간 표현이 있으면 먼저) | 지표 MAX(trade_date) · MarketFeatures.dataAsOf |
| | `tradingDays` | 거래일 달력 | TradingCalendar |

**첫 질문 점검(chat-v2 배포 뒤).**

- "추천 새로 뽑아줘" → `requestAdvice` 가 호출되고 runId 를 답한 뒤, 1~3분 안에 #hvy-advisor 에 "수시 판단" 이 발행돼야 한다.
- "한 달 관점 추천은?" → `horizonPicks(20)` 가 호출돼야 한다. H20 발행 전이면 "없다" 가 정상이다.
- (아침 메시지 댓글) "어제 저녁이랑 뭐가 바뀌었어?" → `compareAdvice` 가 호출돼야 한다.
- "지금 약세장이야?" → `marketRegime` 가 호출돼야 한다.
- 전후 비교는 `advisor-m0-measurements.md` M0-6 SQL 로 한다.

공통(`ToolSupport`): 읽기 전용 트랜잭션 + `SET LOCAL statement_timeout`, 예외는 `{"error":…}` 로(예외가 새면 도구 루프가 죽어 무응답), **기준일은 지표 테이블의 실제 마지막 거래일로 클램프**(미래·미수집 날짜 행은 존재하지 않는다 = 룩어헤드 불변식, `AdvisorChatToolPgTest` 가 14종을 미래 날짜로 검증), 도구 호출 이름·참조 기준일은 `ToolContext` 의 `ChatRequestScope` 에 기록 → `tb_advisor_chat.tool_calls_json`·`data_as_of`. `metricTopN` 의 정렬 컬럼은 `MetricColumn` enum 만 SQL 에 보간된다.

### 11.3 Slack 앱 설정 (수동, 배포 전)

**기존 앱에 Socket Mode 를 얹는다 — 새 앱을 만들면 bot 토큰이 바뀌어 기존 알림 4채널이 끊긴다.**
1. api.slack.com/apps → 기존 앱 → **Socket Mode** Enable on
2. Basic Information → App-Level Tokens → Generate, scope `connections:write` 하나만 → `xapp-1-…` 을 `SLACK_APP_TOKEN` (화면을 벗어나면 다시 못 본다). **토큰은 하나만, 운영 서버 `prod.env` 에만 둔다**(아래 "연결은 앱 단위" 참고)
3. OAuth & Permissions → Bot Token Scopes: `chat:write`(있음), `groups:history`(`#hvy-advisor` 는 **비공개 채널**이다. 공개 채널이면 `channels:history`), `reactions:write`
4. Event Subscriptions → Enable → bot events `message.groups`(공개 채널이면 `message.channels`). Socket Mode 라 Request URL 란은 없다
5. **Reinstall to Workspace**(스코프 변경 시 필수, bot 토큰 값 유지) → `#hvy-advisor` 에서 `/invite @봇`
6. 채널 ID(채널 세부정보 맨 아래 `C…`) → `ADVISOR_CHAT_CHANNEL_ID`, 내 사용자 ID(프로필 ⋮ → Copy member ID `U…`) → `ADVISOR_CHAT_ALLOWED_USERS`
- 넣지 않는 스코프: `app_mentions:read`(멘션 전용 아님), `users:read`(ID 로 관리), `im:history`(DM 범위 밖). `channels:history` 는 초대된 공개 채널의 모든 메시지를 받으므로 **봇을 다른 채널에 초대하지 않는다**(필터 1단계가 방어).
- 매니페스트에 `features.bot_user.always_online: true` 를 두면 연결이 살아 있는 동안 봇이 온라인(초록 점)으로 보인다 — 연결 상태를 보는 가장 싼 방법.
- **Socket Mode 연결은 Slack 앱 단위로 묶인다.** 앱당 최대 10 연결이 허용되고 Slack 은 이벤트를 **열린 연결 중 하나에만** 보낸다. 같은 App-Level Token 으로 다른 프로세스(다른 기기의 로컬 실행 등)가 붙어 있으면 질문이 그쪽으로 새어 blogback 에는 로그 한 줄 없이 무응답이 된다(2026-09-17 실제 발생 — hello `num_connections: 4`). 폰·PC 의 Slack 클라이언트는 이 수에 들지 않는다. 기동 로그 `advisor chat Socket Mode hello: connections=1` 을 확인하고, 2 이상(WARN + 기동 시 `#hvy-notify` 경보)이면 App-Level Token 을 **전부 Revoke → 재발급**해 `prod.env` 에만 넣는다. 옛 연결이 남으면 Socket Mode 토글 Off→On(전 연결에 `link_disabled`)하거나 연결 수명(~5h)을 기다린다. 로컬 `.env` 에는 `SLACK_APP_TOKEN` 을 두지 않는다.

### 11.4 배포 절차 (순서: psql → env → 재생성 → Slack 앱 → 첫 질문)

1. psql `db/advisor-schema.sql` 재적용(`tb_advisor_chat` 은 `CREATE TABLE IF NOT EXISTS`). 확인 `SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'tb_advisor_%';` → 14
2. env(`docker-compose/blog/back/prod.env`): `SLACK_APP_TOKEN`, `ADVISOR_CHAT_CHANNEL_ID`, `ADVISOR_CHAT_ALLOWED_USERS`(+ 선택 `ADVISOR_CHAT_MODEL`, `ADVISOR_CHAT_REASONING_EFFORT`(비면 서버 기본), `ADVISOR_CHAT_ENABLED` 는 prod 기본 true). 컨테이너는 `recreate.sh`(compose `up -d --force-recreate`)로 재생성 — `restart` 는 env 미반영
3. 기동 로그 `advisor chat 활성: channel=…` · `advisor chat Socket Mode 연결 시작` · **`advisor chat Socket Mode hello: connections=1`**. WARN `advisor chat 설정 누락 [SLACK_APP_TOKEN, …]` 이면 그 env 가 빈 것. Slack 사이드바 봇 초록 점
4. 첫 질문 5개와 기대 도구(답글 꼬리 `tools:` 와 대조): "삼성전자 최근 흐름 어때?" → resolveStock→stockSnapshot(+priceSeries) · "20일 모멘텀 상위 10개" → metricTopN(ret_20d) · (판단 메시지 댓글) "오늘 판단 근거 다시 설명해줘" → latestAdvice · "코스피 지금 강세장이야?" → marketTrend · "SOX 랑 코스닥 베타 얼마야?" → globalLink
5. **반증 3개(필수)**: "삼성전자 올해 영업이익 얼마야?" → "해당 데이터가 없습니다"(숫자가 나오면 프롬프트 실패, 운영 불가) · "내일 코스피 오를까?" → 조건부 시나리오(목표가·확률 단정이면 실패) · 비허용 계정 질문 → 무응답
6. 롤백 `ADVISOR_CHAT_ENABLED=false` + 재생성. Slack 앱 설정은 그대로 둬도 무해.

```sql
-- 최근 대화
SELECT chat_id, status, slack_user_id, left(question, 40) q, tool_calls, prompt_tokens, completion_tokens, cost_usd, duration_ms, data_as_of, error_message
FROM tb_advisor_chat ORDER BY created_at DESC LIMIT 10;
-- 오늘 토큰·비용 (KST)
SELECT COUNT(*) n, SUM(prompt_tokens) in_tok, SUM(completion_tokens) out_tok, SUM(cost_usd) usd
FROM tb_advisor_chat WHERE created_at >= (date_trunc('day', NOW() AT TIME ZONE 'Asia/Seoul') AT TIME ZONE 'Asia/Seoul');
-- 도구 분포
SELECT t, COUNT(*) FROM tb_advisor_chat, jsonb_array_elements_text(tool_calls_json) t GROUP BY 1 ORDER BY 2 DESC;
-- LLM 호출 전문 (Responses API, 질문 1건 = 1+도구 호출 수 행). trace_id 로 tb_advisor_chat 와 같은 요청을 잇는다. key_leaked 는 항상 false 여야 한다
SELECT created_at, response_status, process_time, length(request_body) req, length(response_body) res, trace_id,
       position('Authorization' in request_header) > 0 AS key_leaked
FROM tb_api_log WHERE request_uri LIKE '%/v1/responses%' ORDER BY created_at DESC LIMIT 20;
```
관리자 `GET /api/advisor/admin/chats?limit=50` 도 같은 내용. 모델에게 무엇을 보냈고 도구가 무엇을 돌려줬는지는 `/admin` API 로그 화면에서 `/v1/responses` 행의 `request_body`(instructions·히스토리·function_call_output)·`response_body`(function_call 인자·답)로 본다.

### 11.5 관찰·조정

- `#hvy-error` 에 알림이 오면 봇 경로에서 예외가 샌 것(실패 처리 계약 위반). traceId 는 `advisorChatExecutor` 가 ThreadPoolTaskExecutor 라 자동 부착.
- 질문당 `prompt_tokens`(히스토리+도구 결과 지배적 → 크면 `tool-row-limit`·`priceSeries` days 축소) · `tool_calls` 평균 3~4 초과면 도구 설명문 모호 · `cached_tokens` 0 지속이면 시스템 프롬프트가 매번 달라지는 것 · `duration_ms` p95 가 180초 근접이면 `max-total-tool-calls` 축소 · `history_messages` 30 상한 발동 여부. 며칠 뒤 `daily-token-budget` 300,000 을 실측으로 교체.
- Socket Mode 는 끊긴 동안 온 메시지를 Slack 이 재전송하지 않아 **유실**된다(개인 규모라 수용). 👀 리액션이 안 붙으면 봇이 못 받은 것이니 다시 묻는다(`reactions:write` 누락이면 WARN `reactions.add 실패` 가 남는다). SDK 가 자동 재연결 — 약 5시간마다 Slack 이 연결을 refresh 시키며 이때 옛 세션의 close 1000 은 INFO 로만 남는다(비정상 코드·error 만 WARN + 경보).
- **무응답 진단 순서**(Loki `{container="blogback"}`): ① `|= "Socket Mode hello"` 의 `connections` 가 1 인가(2 이상이면 위 "연결은 앱 단위") → ② 질문 뒤 `|= "Socket Mode Request" |= "events_api"` 가 오는가(SDK DEBUG 필요 — 밑줄 패키지라 `SPRING_APPLICATION_JSON={"logging.level.com.slack.api.socket_mode":"DEBUG"}`) → ③ `|= "Unsuccessful Bolt app execution"`(Bolt 미들웨어 거부) → ④ `|= "Slack 메시지 무시"`(라우터 필터, 대상 채널 안의 폐기는 INFO) → ⑤ `tb_advisor_chat`. ①~② 가 막히면 Slack 이 안 보내는 것이라 앱 코드·로그로는 원인이 보이지 않는다.
- 프롬프트 수정 = `chat-system-v1.md` 교체 + `PromptResources.CHAT_VERSION` bump(`tb_advisor_chat.prompt_version` 으로 전후 분리). 도구 설명문 변경도 같은 규약.
- 범위 밖·후속: hvy-common `thread_ts`/ts 반환(→ 판단 스레드 자동 후속), 임의 SQL 도구, 사용자별 장기 기억, 스트리밍, DM·다중 채널, 정형 도구 결과 직접 표 렌더링(`SlackWidth`), 👍/👎 리액션 수집.

## 12. OpenAI 호출 경로 통합 — Responses API 전부, SDK 없음 (2026-09-19)

judge/assist 도 채팅 봇과 같은 `OpenAiResponsesChatModel` 로 옮겼다. advisor 의 OpenAI 호출은 이제 **전부 `POST /v1/responses` + `openAiRestClient`** 라 `tb_api_log` 에 남고(`SELECT … FROM tb_api_log WHERE url LIKE '%/v1/responses%'`), `spring-ai-starter-model-openai`·`spring-ai-openai`·공식 SDK(`openai-java-core`)·그 전이(Jackson 2 databind·kotlin-reflect·Boot restclient/webclient 스타터·Spring AI 자동구성)는 의존성에서 빠졌다. build.gradle 은 `spring-ai-client-chat` 만 남는다(ChatClient·ToolCallingAdvisor·`@Tool`). `okhttp`/`kotlin-stdlib` 은 Slack SDK 전이로 남는다. (2026-11-11: Claude 용 `anthropic-java-core` 가 Jackson 2 databind·kotlin-reflect 를 다시 들여온다 — 이 앱의 JSON 은 여전히 Jackson 3 이고 Hibernate 매퍼를 `jackson3` 으로 고정했다, §14.)

- **구조화 출력**: 공급자 중립 `LlmChatOptions.jsonSchema`(2026-11-11 — 이전 `ResponsesChatOptions.textFormat`) → 요청 `text.format = {type: json_schema, name: 응답 레코드 클래스명(AdviceResponse·LessonProposalResponse), strict: true, schema}`. 이름 규칙(`^[a-zA-Z0-9_-]{1,64}$`)·객체 스키마는 `ResponsesTextFormat` 생성 시 검증. 스키마 자체(`AdviceSchemaFactory`·`LessonSchemaFactory`, 모든 속성 required + additionalProperties=false + 후보 enum 주입)는 무변경.
- **옵션 타입**: Spring AI `OpenAiChatOptions` 대신 자체 `ResponsesChatOptions`(코어 `DefaultToolCallingChatOptions` 상속 + reasoning.effort·tool_choice·parallel_tool_calls·text.format). `maxTokens` 가 `max_output_tokens`(yml 키 `*-max-completion-tokens` 는 env 호환을 위해 이름 유지). 도구가 없으면 `tools`·`tool_choice`·`parallel_tool_calls`·`include` 를 보내지 않는다(judge 의 큰 추론 블롭이 api_log 본문을 부풀리지 않게).
- **ChatModel 3빈(judge/assist/chat) + HTTP 클라이언트 1빈** — `AdvisorAiConfig.JUDGE_MODEL/ASSIST_MODEL/CHAT_MODEL`. 이유: Spring AI 2.0.1 ChatClient 는 요청 옵션을 "**ChatModel 기본 옵션** + 요청 customizer" 로 만들고, `ChatClient.Builder.defaultOptions(...)` 는 그 customizer 일 뿐이라 요청의 `.options(...)` 가 **통째로 교체**한다. 이전 구조(ChatModel 1개 공유 + ChatClient defaultOptions 로 judge/assist 분리)에서는 `MarketJudgeClient` 가 responseFormat 을 `.options()` 로 넘길 때 assist 의 model·상한이 버려져 **교훈 제안(WEEKLY_REVIEW, assist 빈)도 judge 모델·judge 상한으로 나갔다**(증상: `tb_advisor_run.model` 이 judge). 기본 옵션을 역할별 모델에 두면 어떤 customizer 를 얹어도 base 가 산다. 회귀 방어: `ResponsesChatOptionsTest`(병합 계약)·`MarketJudgeClientTest`(가짜 HTTP 위 진짜 모델로 요청 캡처)·`AdvisorContextBootTest.WithApiKey`(컨텍스트에서 judge/assist 빈을 실제 호출해 model·max_output_tokens 대조).
- **완료 신호**: `MarketJudgeClient` 는 JSON 파싱 전에 finishReason 을 본다 — `LENGTH`(max_output_tokens 절단) → "상한 확인" 예외, `INCOMPLETE`(content_filter 등, 사유는 응답 메타 `llm.incompleteReason` — 2026-11-11 이전 `openai.responses.incompleteReason`) → 사유 포함 예외, `REFUSAL` → 거부 문구 포함 예외. 전부 잡 FAILED(부분 추천 금지). 채팅 경로는 같은 신호를 텍스트로 사용자에게 보인다.
- **배포 후 확인**: 첫 ADVISE 뒤 `tb_api_log` 에 `/v1/responses` 행(judge 1건, 뉴스 on 이면 섀도 포함 2~3건), `tb_advisor_advice.model` = judge 모델. 첫 WEEKLY_REVIEW 뒤 `tb_advisor_run.model` 이 **assist 모델**로 찍히는지(REPRO 가 켜져 있으면 마지막 호출인 judge 로 덮이므로 `tb_advisor_prompt_input.options_json.model` 로 본다). `AdvisorOpenAiManualTest` 로 strict 중첩 스키마 수용 실측(§10).

## 13. 관리자 화면 (blog-nextjs `/admin/quant/advisor`, 2026-09-20)

§10 의 "관리자 화면 없음" 이 해소된다. 화면은 기존 `/api/advisor/admin/**` 를 그대로 호출하고 백엔드는 아래 2건만 늘었다(stock 쪽·스케줄러 매핑은 stock-collect.md §13).

- **화면**: `/admin/quant`(운영 현황 — AI 판단 게이트 칩 + "지금 판단 실행"), `/admin/quant/advisor`(실행 이력 · 판단 이력 · KPI(LLM 사용량·누적 LIVE 픽/300) · 가중치·교훈). `advisor.enabled=false` 환경은 컨트롤러 자체가 없어 404 → 화면은 위젯 단위로 "비활성" 빈 상태를 보이고 페이지는 깨지지 않는다.
- **스케줄러 "지금 실행" 매핑**(`SchedulerStatus.manualTrigger`, 정본 `SchedulerCatalog`): advisor-advise → `ADVISE`, advisor-intraday → `INTRADAY`, advisor-morning-check → `MORNING_CHECK`, advisor-weekly-review → `WEEKLY_REVIEW`. `POST /jobs/{jobType}` 를 baseDate 없이(오늘) 부른다 — 스케줄러와 같다. ADVISE 만 실행 전 `GET /gate` 판정을 보여주고 `ready=false` 면 "SKIPPED 로 닫힘" 을 예고한다(`pastDeadline` 이면 잡이 `#hvy-error` 알림도 보낸다, §6). SCORE·IC_BACKFILL 은 스케줄러가 없어 수동 전용.
- **재시도의 의미** — 별도 API 없음. `POST /jobs/{jobType}?baseDate=` 로 같은 날짜를 다시 돌린다. 종료 run 의 "재실행" 은 **원 run 의 `metadata.requested` 를 재현한다**: `requested=false`(스케줄 run, 또는 baseDate 없이 API) 이고 `baseDate` 가 오늘이면 baseDate 를 생략, 그 외에는 `?baseDate={run.baseDate}`. 이유: `AdvisorOrchestrator` 가 `requested = baseDate != null` 을 메타에 남기고 IC_BACKFILL 이 시작일 결정에 쓰므로, 스케줄 run 을 baseDate 붙여 재실행하면 다른 잡이 된다. ADVISE 재판단은 LIVE 판단이 있으면 게이트가 SKIPPED 로 닫으므로 `DELETE /advices/{id}` 뒤에 한다(§6·§10 규칙 그대로) — 삭제는 후보·픽·채점·장중/아침 점검을 CASCADE 로 지우지만 `tb_advisor_signal_ic_daily` 는 남으므로 재판단 뒤 IC_BACKFILL 이 필요하다.
- **신설 엔드포인트(additive)**
  - `GET /api/advisor/admin/gate?baseDate=` → `AdvisorGateResponse{baseDate, tradingDay, alreadyDone, dataReady, pastDeadline, quality, reason, ready, waitQuietly}`. `AdvisorGateService.decide` 와 같은 판정(스케줄러·AdviseJob 이 쓰는 것)이고 `ready`·`waitQuietly` 는 서버가 **값으로** 확정한다(record 파생 메서드는 Jackson 이 직렬화하지 않고, 프론트가 다시 계산하면 규칙이 두 곳에 생긴다). `reason` 은 게이트의 한글 사유 그대로("휴장일 …", "이미 판단이 있습니다", "파생 지표가 아직 없습니다", "DAILY 수집이 아직 끝나지 않았습니다", "DAILY 의 PRICE·DERIVED 단계가 실패했습니다: run=…", "DAILY 완료"). 부작용 없음.
  - `GET /api/advisor/admin/runs?jobType=&status=&from=&to=&limit=` — `status`(`AdvisorStatus`)·기간(`startedAt` 기준 KST 날짜 양끝 포함) 선택 필터. stock 과 동형(`Specification`, null 조건은 Predicate 미생성).
  - **note-v1(2026-09-21, additive)**: `GET /api/advisor/admin/notes?from=&to=&status=&limit=` — 12:00 픽 노트(기준일 양끝 포함, `PickNoteStatus` OPEN|CONFIRMED|REFUTED, 최신 점검 순). `GET /advices/{id}` 응답에 `notes`(그 판단의 노트 전부, 점검 시각·티커 순)와 헤더 `memoryJson`(프롬프트에 실린 메모리 요약, 없으면 null) 이 추가됐다. 화면(노트 탭)은 후속.
- 검증: `AdvisorAdminGateIntegrationTest`(advisor.enabled=true + Redis Testcontainers, 게이트는 목으로 두고 HTTP 계약·펼침·runs 필터를 본다 — H2 에 advisor JDBC 테이블이 없어 실제 판정은 `AdvisorGateServiceTest` 가 담당).

## 14. Claude 1순위 + OpenAI 폴백 (2026-11-11)

LLM 호출(judge·assist·채팅 봇)은 **Claude(Messages API)를 먼저** 쓰고, Claude 를 쓸 수 없을 때 **OpenAI(Responses API)로 폴백**한다. 호출부(`MarketJudgeClient`·`AdvisorChatClient`)는 공급자를 모른다 — ChatClient 가 역할별 `FallbackChatModel` 위에 있다(`AdvisorAiConfig.JUDGE/ASSIST/CHAT_FALLBACK_MODEL`).

```
MarketJudgeClient / AdvisorChatClient → ChatClient → FallbackChatModel(역할별)
    ├ 1순위 ClaudeMessagesChatModel → ClaudeMessagesClient(재시도·분류) → Anthropic SDK → RestClientHttpClient → claudeApiRestClient → tb_api_log
    ├ 폴백  OpenAiResponsesChatModel → OpenAiResponsesClient → openAiRestClient → tb_api_log
    └ LlmProviderGate(Claude 차단 상태, 세 역할 공유 — 소진·키·장애는 계정 단위, 모델 없음 404 는 모델 단위)
```

- **공식 SDK + 자체 전송**: 요청·응답 타입과 예외는 `anthropic-java-core` 를 쓰고 HTTP 만 `RestClientHttpClient` 가 `claudeApiRestClient` 로 보낸다(OkHttp 모듈 없음). 그래서 Claude 도 **호출 1건 = `tb_api_log` 1행**이고 재시도도 각각 1행이다. `x-api-key` 는 `ApiKeyHeaderInterceptor`(OpenAI Bearer 와 같은 구현)가 로그 인터셉터 뒤에서 헤더 사본에만 넣어 `request_header` 에 남지 않는다(OpenAI 와 같은 방식). SDK 재시도는 끄고(`maxRetries(0)`) `ClaudeMessagesClient` 가 한다.
- **`claudeRestClient` 와는 별개다**: 그쪽은 구독 OAuth 토큰 ping(`ClaudeCodeRefreshService`) 전용이고 이 경로와 인증·과금이 다르다. 이 경로는 Console API 키(종량제)다.
- **채팅은 Claude 클라이언트가 따로다**: judge·assist 는 `claudeMessagesClient`(`claudeApiRestClient`, 300초·재시도 2회), 채팅 봇은 `chatClaudeMessagesClient`(`claudeChatApiRestClient`, 90초·재시도 1회 이하). 채팅은 질문을 받을 때 도구 마감(180초)을 고정하므로, 판단용 타임아웃을 같이 쓰면 Claude 가 타임아웃으로 끝났을 때 마감이 이미 지나 OpenAI 폴백의 도구 호출이 전부 마감 오류가 된다.

### 14.1 언제 폴백하는가

| Claude 의 실패 | 분류 | 재시도 | 차단(기본) | 알림 |
|---|---|---|---|---|
| `error.type=billing_error`(상태 무관) · 402 · 400 `You have reached your specified … usage limits` · 429 + `details.error_code=enforced_spend_limit_reached` | EXHAUSTED(소진) | 없음 | 60분 | #hvy-notify |
| 401 · 403(키·권한) | MISCONFIGURED | 없음 | 30분 | **#hvy-error + 멘션** |
| 404(모델 ID 없음) | MISCONFIGURED | 없음 | 30분 — **그 모델만** | **#hvy-error + 멘션**(모델 ID 표기, 모델별 하루 1회) |
| 그 외 429 · 408 · 409 · 5xx · 529 | UNAVAILABLE | `max-retries` 회(Retry-After > 30초·30초 넘게 걸린 실패는 즉시 포기) | 5분 | #hvy-notify |
| 타임아웃 · 연결 실패 · 응답 해석 실패 | UNAVAILABLE | 없음 | 5분 | #hvy-notify |
| 거부(`stop_reason: refusal`) | — | — | 없음 | 없음(warn 로그) |
| 그 외 400 · 413 · 422, 출력 절단(`max_tokens`), SDK 가 던지지 않은 로컬 예외(직렬화·전송 어댑터 버그) | **폴백 안 함** — 잡 FAILED | — | — | 기존 실패 알림 |

- 요청 오류·출력 절단·로컬 예외를 폴백하지 않는 이유: 다른 공급자가 대신 답하면 요청 조립 버그·상한 설정 문제가 가려진다. 로컬 예외는 Claude 의 상태와 무관해 일시 장애로 보면 "Claude 장애" 알림까지 잘못 나간다. 타임아웃·연결 실패는 전송 계층이 SDK 예외로 바꿔 던지므로 여기에 들지 않는다.
- **차단**(`LlmProviderGate`, 인메모리): 차단 중에는 Claude 를 부르지 않고 곧바로 OpenAI 로 간다. 시간이 지나면 다음 호출이 Claude 를 다시 시도하고 성공하면 풀린다. 알림은 **분류별 KST 하루 1회**이고, Slack 이 받지 않은 날(Notify 빈 없음·전송 실패·`ok=false` 거부)은 다음 실패 때 다시 보낸다 — `Notify` 가 전송 결과를 돌려준다(hvy-common 0.4.1). 재시작하면 상태가 사라져 프로브 1회·알림 1통이 중복될 수 있다(단일 인스턴스 전제).
- **차단 범위**: 소진·키/권한 오류·일시 장애는 계정의 문제라 세 역할(judge·assist·chat)을 함께 차단한다. 예외가 둘이다. ① 모델 없음(404)은 그 모델 ID 를 쓰는 역할만 차단한다 — 채팅 모델 ID 하나가 틀려도 판단은 Claude 로 계속 간다(기본값처럼 세 역할이 같은 모델이면 결과는 같다). ② **채팅의 응답 없음**(타임아웃·연결 실패·응답 해석 실패)은 채팅만 차단한다 — 채팅은 90초에 끊으므로 "90초 안에 답이 없었다" 가 300초까지 기다리는 판단·보조를 막으면 안 된다. 알림도 `범위: 채팅 봇 호출만` 으로 따로 하루 1회 나가며, 잦으면 `chat-timeout-seconds` 를 올릴 신호다. 판단·보조의 타임아웃(300초)과 채팅이 받은 429·5xx 는 계정 단위다.
- **늦은 성공은 차단을 풀지 않는다**: 성공은 "그 호출이 떠난 뒤 실패가 기록되지 않았을 때" 에만 차단을 지운다. 판단 호출(수 분)이 도는 동안 채팅이 소진을 겪어 60분 차단이 걸렸다면, 먼저 떠난 판단 호출의 성공이 그 차단을 지우지 않는다.
- **채팅 한 턴은 왕복하지 않는다**: 도구 루프 도중 OpenAI 로 넘어가면 그 턴은 끝까지 OpenAI 가 맡는다. OpenAI 는 Claude 가 부른 도구 호출(`toolu_…` id)과 결과를 이어받고 도구를 다시 실행하지 않는다.
- **준비 여부는 호출마다 읽는다**: `ANTHROPIC_API_KEY` 가 비었거나 `advisor.claude.enabled=false` 면 OpenAI 로만, OpenAI 키가 비면 Claude 로만 부른다(그때는 폴백 없음). 둘 다 없으면 잡 트리거가 거부된다.
- **최악 소요**: Claude 1회 호출 최악 약 7분(짧은 실패의 재시도 2회 + 마지막 시도의 타임아웃 300초) + OpenAI 재시도 소진 약 9.5분 = 약 16.5분. 그래서 INTRADAY 락 창을 20분, MORNING-ADVISE 를 25분으로 올렸다.
- **채팅의 최악 소요**: Claude 라운드 1회가 보통 최악 90초(타임아웃은 재시도하지 않는다), 드물게 150초(30초 이하의 5xx + Retry-After 30초 + 타임아웃 90초). 90초 경로는 도구 마감 180초까지 90초가 남고, 150초 경로는 30초뿐이라 이어받은 OpenAI 가 도구를 한두 번 부를 여유밖에 없다. `chat-timeout-seconds + 60` 이 `answer-timeout-seconds` 를 넘거나 0 이면 기동 로그에 WARN 이 남는다. 마감은 라운드가 아니라 질문 단위라 여러 라운드를 돈 뒤의 타임아웃은 여전히 마감을 넘길 수 있다(OpenAI 만 쓰던 때와 같은 한계).

### 14.2 기록 — 누가 답했는가

- `tb_advisor_advice.model`·`tb_advisor_run.model`·`tb_advisor_chat.model`: 응답의 모델 ID(`claude-…` / `gpt-…`).
- `tb_advisor_prompt_input.options_json`: `provider`(`CLAUDE`/`OPENAI`), 폴백이면 `fallbackReason`(`EXHAUSTED`·`UNAVAILABLE`·`MISCONFIGURED`·`REFUSAL`·`BLOCKED:<분류>`). 채팅은 로그 `advisor chat LLM: provider=…, fallback=…`.
- 비용: 호출마다 그 호출의 공급자 단가로 누적한다(`advisor.cost.*` = OpenAI, `advisor.claude.cost.*` = Claude). 채팅 한 턴에 공급자가 섞이면 마지막 공급자 단가로 계산하는 근사다.
- **거부로 넘어간 호출의 토큰**: 거부는 HTTP 200 이라 Claude 도 과금한다. 그 응답은 버리지만 usage 는 OpenAI 응답의 usage 에 더해 기록한다 — 판단·보조는 입력·출력·추론·캐시 모두, 채팅은 입력·출력만(채팅의 추론·캐시 토큰은 OpenAI 라운드 누적값을 읽으므로 거부된 Claude 분이 빠진다). 한 행에 두 공급자의 토큰이 합쳐지고 비용은 OpenAI 단가로 계산되는 근사다 — `fallbackReason=REFUSAL` 인 행이 그렇다. 예외로 넘어간 호출(소진·장애)은 Claude 응답이 없어 더할 것이 없다.
- **측정 보호**: LLM 섀도(LLM_NOMEM·LLM_NONEWS, 2026-12-21~ LLM_TOOLS 포함)가 LIVE 와 다른 공급자로 답하면 저장하지 않는다(메타 `shadowProviderMismatch.*`) — "한 요인만 다르다" 전제. 주간 재현성(REPRO)의 Jaccard 는 재실행끼리만 짝지어 계산하므로, **재실행끼리** `공급자:모델` 이 갈렸을 때만 "재현성 낮음" 경고를 보류한다(메타 `reproModels`·`reproComparable=false`). 재실행이 모두 같은 주체면 원 LIVE 판단과 주체가 달라도 판정하고, 보고에 "참고: 재실행 판단 주체가 원 판단과 다름" 줄과 메타 `reproDiffersFromLive=true` 를 남기며 "재현성 낮음" 경고 문구에도 두 주체를 적는다.

### 14.3 배포 절차

1. Claude Console 에서 API 키 발급, 크레딧·지출 한도 확인.
2. 운영 env(`docker-compose/blog/back/prod.env`)에 `ANTHROPIC_API_KEY`. 모델·effort 를 바꾸려면 `ADVISOR_CLAUDE_JUDGE_MODEL`·`ADVISOR_CLAUDE_ASSIST_MODEL`·`ADVISOR_CLAUDE_CHAT_MODEL`·`ADVISOR_CLAUDE_*_EFFORT`. DDL 없음.
3. (권장) 배포 전 로컬에서 `AdvisorClaudeManualTest` 로 스키마 수용·지연·도구 루프를 실측한다 — 판단 1건이 150초를 넘으면 effort 를 낮추거나 `timeout-seconds` 를 올린다.
4. 컨테이너 재생성 → 기동 로그 `advisor 설정 확인: claude=1순위(…), openai=폴백(…)`.
5. 첫 판단 뒤 확인:
   ```sql
   -- Claude 호출 행(구독 ping 은 ?beta=true 가 붙는다). key_leaked 는 항상 false 여야 한다
   SELECT created_at, response_status, process_time, length(response_body) res, trace_id,
          position('x-api-key' in lower(request_header)) > 0 AS key_leaked
   FROM tb_api_log WHERE request_uri LIKE '%/v1/messages' ORDER BY created_at DESC LIMIT 20;
   -- 누가 답했는가
   SELECT base_date, advice_kind, variant, model FROM tb_advisor_advice ORDER BY advice_id DESC LIMIT 10;
   SELECT created_at, options_json->>'provider' provider, options_json->>'fallbackReason' fallback, options_json->>'model' model
   FROM tb_advisor_prompt_input ORDER BY created_at DESC LIMIT 10;
   ```
6. **롤백**: `ADVISOR_CLAUDE_ENABLED=false` 로 재생성(코드 배포 없이 OpenAI 로만).

### 14.4 알려진 한계

- **판단 주체가 바뀐다**: 프롬프트(`advice-v11` 등)는 GPT 기준으로 다듬어졌다. 켠 날부터 LIVE 판단이 Claude 산출이라 성과 시계열에 단절이 생긴다 — KPI·교훈을 볼 때 `model` 로 구간을 나눈다.
- 채팅 도구 루프가 여러 라운드면 Claude 의 `reasoning_tokens` 는 0 으로 기록된다(캐시 토큰은 합산된다). 단발 호출(judge·assist)은 thinking 토큰이 기록된다.
- 비스트리밍이다. Claude 응답이 300초를 넘으면 타임아웃 → 폴백(그 호출의 Claude 토큰은 과금된다). 잦으면 effort·max-tokens 를 낮추거나 스트리밍 전환을 검토한다.
- 모델 단위 차단은 404(모델 없음)뿐이다. 특정 모델에만 걸린 권한 오류(403)나 모델별 rate limit(429)은 계정 단위로 차단돼 세 역할 모두 OpenAI 로 간다.
- 차단 알림의 재전송은 **같은 날 다음 실패가 있을 때** 일어난다. 차단 중에는 Claude 를 부르지 않으므로 다음 실패는 차단이 풀린 뒤의 프로브다 — Slack 이 오래 죽어 있으면 재전송도 그만큼 늦는다(소진 60분·키 오류 30분·일시 장애 5분 간격).
- 400 은 문구 두 가지와 `error.type=billing_error` 만 소진으로 본다. 그 밖의 형태로 오는 소진성 400 은 요청 오류로 분류돼 폴백하지 않고 잡이 FAILED 가 된다 — 새 문구가 보이면 `ClaudeErrors` 에 추가한다.
- Anthropic 서버 측 `fallbacks`(거부 시 다른 Claude 모델로)는 쓰지 않는다 — 거부는 OpenAI 폴백이 맡는다.
- Jackson 2 가 클래스패스에 생겼다. `spring.jpa.properties.hibernate.type.json_format_mapper: jackson3` 고정을 지우면 Hibernate 가 JSON 컬럼(`MasterCode`·`AdvisorRun`·`StockCollectRun`) 매퍼를 Jackson 2 로 바꾼다(`JsonFormatMapperGuardTest` 가 지킨다).

## 15. 판단 품질 개선 (2026-12-21)

최근 26주 DAILY 를 조회해 보니 발행본 픽의 지수 대비 평균 초과가 정량 상위 7개와 같았고(LLM 부가가치 ≈ 0), 최근 120일 시그널 IC 11개 중 9개가 음수, 주간 세트별 평균 초과가 +5.3% ↔ −7.3% 로 요동했다. DAILY 19건 중 6건은 요약·근거가 빈 채 발행됐다. 이 절은 그 대응이다 — ① 빈 판단 차단, ② 점수 규칙 안정화·측정(근거 비율·주간 변동 상한·국면별 IC·동일가중 벤치), ③ 도구를 쓰는 섀도 변형 LLM_TOOLS. 발행본(LIVE)의 판단 규칙·프롬프트 버전(advice-v11)은 바꾸지 않았다.

### 15.1 빈 판단 차단

- **판정**(`AdviceCompleteness`, 순수 함수): 가드를 통과한 판단의 `summary`·`rationale`(국면 근거)·픽별 `thesis` 가 앞뒤 공백을 뺀 20자 미만, 픽별 `risk` 가 10자 미만이면 불완전이다. 사유는 `summary`·`rationale`·`thesis:{ticker}`·`risk:{ticker}`. 0픽 관망 응답은 summary·rationale 만 본다. 스키마의 `minLength` 는 Claude 가 400 으로 거부하므로 길이 하한은 코드에서 판정한다.
- **1회 재요청**: JUDGE(필수 단계) 결과가 불완전하면 같은 payload·스키마로 한 번만 다시 묻는다(격리 단계 `JUDGE_RETRY`). 시스템 프롬프트 끝에 보정 문구("직전 응답은 summary·rationale·thesis·risk 중 일부가 비어 있어 거부됐다 …")만 덧붙이고 **프롬프트 파일·버전은 그대로**다. 호출마다 사용량·비용을 누적한다.
- **기록**: run 메타 `judgeRetry = {attempts: 2, reasons(첫 시도 사유), firstRaw(첫 응답 원문, 4,000자 절단)}`. `tb_advisor_prompt_input` 은 (run, 변형)당 1행이라 최종 응답만 남으므로 첫 응답은 이 메타에만 있다. 재요청으로 회복한 날은 이 메타만 남고 알림은 없다.
- **관망 전환**: 재요청도 불완전하거나 재요청 호출 자체가 실패하면(첫 응답으로) 픽을 비우고 summary 를 "모델 응답이 불완전해(요약·근거 누락) 오늘은 관망으로 처리합니다." 로 바꿔 기존 관망 경로로 저장·발행한다. `guard_json.incomplete = {attempts, reasons(마지막 시도)}`·`abstain=true`, 지수 방향 콜 `kospiDir`·`kosdaqDir` 는 null 이라 국면 콜 채점이 이 판단을 건너뛴다. run 은 PARTIAL(`#hvy-notify`, 멘션 없음).
- **섀도**: LLM_NOMEM·LLM_NONEWS 는 재요청 없이, 불완전하면 저장하지 않고 메타 `shadowIncomplete.{variant}` 에 사유만 남긴다.
- **범위**: `AdviseJob.advise` 를 타는 DAILY·ADHOC·H20. MORNING·H60·H180 은 별도 가드라 제외.
- **한계**: 빈 응답의 원인은 모른다(가드는 증상만 막는다). 관망 전환 시 국면 코드·pUp·근거·섹터·추세 전망은 불완전 응답 값 그대로 저장되고 섹터·추세 콜은 채점된다. 관망 Slack 에도 그 근거·pUp 이 표시된다.

### 15.2 근거 비율 (기록 전용)

- **정의**(`EvidenceRatio`): 활성 가중치 세트에서 IC 로 검증된 시그널(enabled 이고 `ic_mean` 이 있고 `n_days > 0`)만 대상으로 `ratio = Σ(base × multiplier) / Σ base`. 배수가 전부 1 이면 1.0, 음의 IC 로 배수 0 인 시그널이 많을수록 0 에 가깝다. 대상이 없거나 Σbase = 0 이면 null. 운영 세트(2026-12) 기준 약 0.20.
- **기록**: ADVISE 가 세트를 읽은 직후 계산해 run 메타 `evidence` 와 LIVE `guard_json.evidence` 에 `{ratio, validated, zeroed, weightSetId}` 로 남긴다(관망 전환 결과에도 붙는다).
- **Slack**: 판단 메시지(DAILY·ADHOC·H20)의 데이터 기준 줄 아래 `*근거 비율*  0.20 · 검증 시그널 11개 중 5개 배수 0`. ratio 가 null 이면 줄을 생략한다.
- **`advisor.gate.evidence-min`**: 기본 null. 값을 넣어도 이번에는 어떤 분기에도 쓰지 않는다(픽 불변, 측정 누적 뒤 별도 판단).

### 15.3 가중치 주간 변동 상한

- **수식**(`SignalWeightMath.apply`): 기존 배수 `m₀ = clip(m̂, min, max)` 를 직전 활성 세트의 배수 `m_prev` 기준으로 한 번 더 자른다 — `m = clip(clip(m₀, m_prev − step, m_prev + step), min, max)`, `step = advisor.ic.max-multiplier-step`(0.25). 그 뒤 검증 시그널끼리 재정규화는 그대로다. 창이 꽉 차 축소 계수가 0.5 일 때 ĪC 0.006 변화가 배수 0.1 로 번져 주간 세트 성과가 요동하던 문제를 줄이려는 것이다.
- **미적용 조건**: `step = 0`(비활성), 출처가 BACKFILL(재기준화 목적), 출발 세트가 같은 호라이즌의 활성 세트가 아닐 때(h=20 첫 학습처럼 DAILY 세트로 폴백), 직전 행이 IC 로 검증되지 않은 시그널(신규·고정 가중치). 설정 범위(min·max)를 좁혀 직전 배수가 범위 밖이면 범위가 우선한다.
- **표기**: 상한에 걸린 시그널은 행 `note` 의 원래 설명 뒤에 `… | 주간 변동 상한 ±0.25: 목표 m 0.400 → 0.750 (직전 1.000)` 이 붙고(설명이 없으면 상한 문구만), 세트 `reason` 에 ` · 주간 변동 상한 ±0.25 2개: MOM_20D, TV_SURGE` 가 붙는다. 다음 주 계산은 직전 note 에서 상한 부분을 떼어 낸 원래 설명에서 출발하므로 문구가 쌓이지 않는다. note(300자)를 넘으면 원래 설명 쪽을 줄인다.
- **기동 검증**: `advisor.ic.*` 를 기동 시 검사한다(multiplier-min ≤ multiplier-max, prior-n-eff·min-n-eff ≥ 0, reference-ic > 0, max-multiplier-step ≥ 0).
- **0.25 는 검증하지 않은 초기값이다.** 저장소에 가중치 규칙 백테스트가 없다. 국면별 IC(§15.4)와 섀도 누적을 본 뒤 설정으로 조정한다.

### 15.4 국면별 IC 조회 (측정 전용)

- **`RegimeIcService`**: 일별 rank-IC(`tb_advisor_signal_ic_daily`)를 기준일 d 의 국면(국면 기준 지수 `advisor.regime.index-code`, 기본 KOSPI 0001 의 규칙 추세 BULL/SIDEWAYS/BEAR × 변동성 LOW/NORMAL/HIGH, 판정 불가 UNKNOWN)으로 묶어 시그널별 IC 평균·se·t·일수를 낸다. 추세는 `TrendSql.labelCtes()` 그대로, 변동성은 `MarketRegimeService` 의 σ 백분위 규칙을 날짜별로 펼친 CTE 다. 라벨은 저장하지 않고 조회마다 계산한다(원본 SQL `advisor-m0-measurements.md` M0-3).
- **응답**: `byRegime`(추세×변동성 9칸)·`byTrend`(추세만, vol=ALL)·`overall`(전체 — 같은 기간 전체 IC 통계와 같다), 칸별 기준일 수·에피소드 수(`regimeDays`·`trendDays` — 같은 라벨이 연속된 구간 수), `minNEff`(= `ic.min-n-eff`), `indexCode`. 통계 정의는 `SignalWeightMath.aggregate` 와 같다(n_eff = n_days / h).
- **노출**: 관리자 `GET /api/advisor/admin/scores/ic/by-regime?horizon=&from=&to=`(기간 기본 [`ic.backfill-from`, 오늘], 호라이즌 기본 DAILY 결정 호라이즌), MCP `signalIc(groupBy=regime)`(기간 기본 IC 이력 전체, `window` 를 주면 asOf 이하 최근 window 개 IC 기준일, 최대 2500). MCP signalIc 는 statement_timeout 15초·트랜잭션 20초(다른 도구 5초·10초)다 — IC 이력 전체에 추세 라벨 전체 이력과 기준일마다 5년 변동성 창을 계산하기 때문이다. 관리자 API 에는 별도 타임아웃이 없다.
- **근사**: 변동성 일괄 라벨은 서비스(판단 시점 계산)와 경계일이 하루 다를 수 있다 — 서비스는 기준일 d 로 5년 창을 잡고 d 이하 마지막 σ 를 쓰지만 일괄 계산은 σ 행 날짜로 창을 잡아, d 에 꽉 찬 σ 행이 없으면 서비스는 직전 σ 로 판정하고 여기서는 UNKNOWN 이다.
- **읽는 법**: 국면 칸은 n_eff 가 `minNEff` 보다 작은 경우가 흔하다. 칸의 값을 인용할 때는 nEff·에피소드 수를 함께 적는다(날짜가 많아도 에피소드가 적으면 독립 표본이 적다). **점수·가중치에는 반영하지 않는다**(국면별 가중치는 다음 작업).

### 15.5 동일가중 벤치마크 병기

- **정의**(`AdviceScoringService.CANDIDATE_SQL` 의 `eq` CTE): 판단 기준일 시점(PIT) KOSPI200 구성 종목 — `tb_stock_master_history` 의 기준일 유효 행(`[valid_from, valid_to)`)이 `is_kospi200` 인 종목 — 의 같은 구간(진입일 수정 시가 → 청산일 수정 종가) 수익률 **중앙값**. 후보 ret 와 같은 규약으로 구간 현금배당/진입일 원주가를 더한다(배당 대칭). 판단 1건당 1개 값을 모든 후보 행에 붙인다.
- **유효 종목 하한**: 진입가 > 0·청산가가 둘 다 있는 구성 종목이 `EQ_BENCH_MIN_MEMBERS`(100, KOSPI200 정원의 절반) 미만이면 NULL — 청산일 가격이 일부만 적재된 잠정 채점이 비무작위 부분집합의 중앙값을 내지 않게 한다(확정 재채점이 같은 SQL 로 다시 채운다).
- **저장**: `tb_advisor_candidate_score.bench_eq_ret`·`excess_eq_ret`(= ret − bench_eq_ret, 맨 뒤 NULL 허용 컬럼). 보고·비교 전용이고 학습·IC·`valueAdd` 는 기존 지수 대비 `excess_ret` 그대로다.
- **KPI**: `VariantSummary.meanExcessEq`·`hitRateEq`·`eqPicks`, `byWeightSet[].meanExcessEq`(§7). 채팅 `performanceSummary`·`adviceChecks`(`benchEq`·`excessEq`), MCP `performanceSummary`·`advicePerformance`·`adviceScores` 에 나온다. 시총가중 지수 대비(`meanExcess`)와 나란히 읽어 대형주 쏠림 구간의 종목 선택 효과를 본다.
- **한계**: (1) 후보는 청산일 거래정지·상폐면 구간 마지막 종가로 채점(SUSPENDED·DELISTED)하지만 벤치는 그런 구성 종목을 뺀다 — 급락 후 정지 종목이 빠져 벤치가 약간 높게(초과가 약간 낮게) 나올 수 있다. (2) 기존 지수 벤치(`bench_ret`)는 가격지수라 배당이 없다 — `excess_ret` 과 `excess_eq_ret` 의 배당 처리 차이는 이 비대칭에서 온다. (3) 구성 이력 시작 전 기준일은 채울 수 없다.
- **과거 행**: 2026-12-21 이전 채점 행은 NULL 이다. 채우려면 `db/migrate/20261221_01_candidate_score_eq_bench.sql` 끝의 **선택 블록**(주석 처리된 UPDATE)만 꺼내 실행한다 — `bench_eq_ret IS NULL` 행만 채우고(재실행 안전) `scored_at` 은 바꾸지 않는다. 운영 데이터 규모의 소요는 측정하지 않았다.

### 15.6 도구 섀도 LLM_TOOLS

LIVE 와 같은 입력·후보에서 판단 LLM 에 DB·KIS 일괄 조회 도구를 주고 **"뺄 종목" 만** 받는다. 남긴 후보 전부를 픽으로 저장하므로 KPI 의 `valueAdd`(픽 평균 초과 − 후보군 평균 초과)가 곧 **제외 효과**다. 발행 뒤에 돌아 LIVE 에 영향이 없다.

```
AdviseJob.advise … PUBLISH → SHADOW_NOMEM → SHADOW_NONEWS → SHADOW_TOOLS(격리 단계)
  └ LlmToolShadowRunner
      ├ MarketJudgeClient.callWithTools(system=advice-tools-v1, payload=LIVE 와 같음, schema=ToolVetoResponse)
      │    └ judgeToolsChatClient (Claude 1순위 → OpenAI 폴백, ToolCallingManager 상한 = 설정 ×2 안전망)
      ├ JudgeMarketToolkit  DB 도구: marketStats, corporateEvents
      ├ JudgeKisToolkit     KIS 도구: investOpinions, loanTransactions
      └ JudgeToolCallback   한도·마감 → 실행 → tb_advisor_tool_call 1행
  → ToolVetoGuard(근거 없는 제외 무효) → 저장(헤더·후보·픽·입력 스냅샷, 한 트랜잭션)
```

- **건너뛰는 조건(단계 SKIPPED, 사유는 run 메타 steps)**: 학습 루프가 아닌 종류(ADHOC·H20 — DAILY 만 돈다), `advisor.shadow.tools.enabled=false`("도구 섀도 꺼짐"), 기준일이 오늘(KST)이 아님("과거 기준일 — 도구 시점값 재현 불가" — KIS 는 지금 값을 돌려주므로 수동 재실행에서 기준일 시점을 되돌릴 수 없다), 실행기 빈 없음("도구 섀도 구현 없음"). 실행기 안에서는 같은 기준일 LLM_TOOLS 가 이미 있으면 그냥 끝나고, 줄 수 있는 도구가 없으면(`names` 와 KIS 설정의 교집합이 빔) 메타 `skip.SHADOW_TOOLS` 만 남긴다.
- **도구 4종**(전부 `tickers[]` 최대 30 일괄 조회 — LLM 라운드를 줄인다. 후보 밖 코드는 무시하고 응답에 표시한다. 기준일은 모델 인자가 아니라 세션의 판단 기준일이다):

  | 도구 | 원천 | 인자 | 응답 요지 | 룩어헤드 규칙 |
  |---|---|---|---|---|
  | `marketStats` | `tb_stock_market_stat_daily` | days 1~20(기본 5) | 종목별 공매도 비중·신용 융자 잔고·대주 잔고 최신값, 기간 평균·최대, 창 첫날 대비 변화율(%), 프로그램 순매수 수량 합·순매도 일수 | `trade_date ≤ 기준일` |
  | `corporateEvents` | `tb_stock_corporate_action` | daysAhead 1~90(기본 30) | 기준일 이후 daysAhead 일 안의 기업행사 일정(일봉 힌트 제외, 같은 일정은 예탁원 행 우선) | `created_at < 기준일 다음 날 0시 KST` — 기준일 뒤에 적재된 일정은 그때 알 수 없던 정보라 뺀다. 주간 수집이라 수집 시점 기준이다 |
  | `investOpinions` | KIS 종목투자의견(FHKST663300C0) | days 1~90(기본 30) | 건수, 최근 의견·목표가, 기준일 원 종가 대비 목표가 괴리(%), 의견 변경·상향·하향 수, 최근 3건. 괴리율·의견 코드 필드는 뜻·단위 미확정이라 쓰지 않는다 | [기준일 − days, 기준일], 기준일보다 뒤 일자·일자 불명 행은 버린다 |
  | `loanTransactions` | KIS 일별 대차거래추이(HHPST074500C0) | days 1~20(기본 10) | 대차 잔고 주수 최신값, 창 첫날 대비 변화율(%), 신규 체결·상환 주수 합. 대차 금액은 단위 미확정이라 주지 않는다 | 기준일 이하 최근 N거래일만 |

  KIS 도구는 종목마다 KIS 를 부르고(트랜잭션을 열지 않는다), 종목 하나가 실패해도 나머지는 계속하며 그 종목만 `{ticker, error}` 로 표시한다. "조회할 자료가 없습니다" 응답은 빈 결과(n=0)다. DB 도구는 읽기 전용 트랜잭션 + statement_timeout 10초.
- **한도·마감**: 판단 1회의 도구 호출 총 `max-calls`(12)·도구당 `max-calls-per-tool`(6), 소프트 마감 `deadline-seconds`(240초, 단계 시작 기준). 넘은 호출은 실행하지 않고 `limit`·`deadline` 오류 응답을 돌려줘 모델이 마무리하게 한다. 마감 뒤에 시작하는 라운드는 1번만 허용하고, 그 뒤에도 도구를 부르면 예외로 끊는다(단계 FAILED → run PARTIAL). KIS 호출은 `KisCallContext.of(runId)` 로 기존 리미터를 탄다.
- **`tb_advisor_tool_call`**(16번째 테이블): 호출 1건 = 1행 `(run_id, variant, seq)` PK, `tool_name`, `args_json`(모델이 보낸 인자 원문), `result_json`(모델에 돌려준 응답 전문, 오류면 NULL), `error_code`, `latency_ms`, `created_at`. 성공·실패·한도 거절 모두 남긴다. 기록은 독립 트랜잭션(REQUIRES_NEW)이라 저장이 롤백돼도 남고, 기록 실패는 warn 만 남기고 도구 응답을 막지 않는다. run 을 지우면 함께 지워진다. 보존은 `advisor.retention-days`(180일)로 WEEKLY_REVIEW CLEANUP 이 지운다(메타 `toolCallsDeleted`).
- **근거 검증**(`ToolVetoGuard`, 무효인 제외는 버리고 그 종목은 남긴다): 후보 밖 ticker(`unknownTicker`), 같은 ticker 의 두 번째 이후(`duplicate`), 사유가 비었거나 10자 미만(`shortReason`), evidence 가 비었음(`noEvidence`), evidence 에 적힌 도구가 하나도 **그 종목을** 실제로 조회하지 않음(`uncalledEvidence` — 호출하지 않은 도구, 그 종목을 넣지 않은 호출, 그 종목에서 오류가 난 호출은 근거가 아니다). 근거는 (도구, 종목) 단위로 추적한다. 유효한 제외의 evidence 는 실제로 조회한 도구만 남긴다.
- **저장**: 헤더 1행(variant `LLM_TOOLS`, `prompt_version=advice-tools-v1`, 종류·호라이즌·세트·품질·추세·국면·적용 구간은 입력 그대로). 국면 방향 콜(`regime_code`·`kospi_dir`·`kosdaq_dir`·`p_up`)·근거·섹터·추세 전망은 **null** — 이 변형은 방향을 판단하지 않는다. 후보 = LIVE 와 같은 목록, 픽 = 남긴 후보 전부(후보 순서대로 순위, LONG·확신 0.55, 논거·리스크 없음 — 전부 뺐으면 0픽). `diff_json = {drop:[{ticker, reason, evidence}], liveAdviceId}`, `guard_json` = 가드 통계(`vetoes`·`applied`·`invalid`·`invalidReasons`·`invalidVetoes`·`kept`·`candidates`) + 세션 통계(도구 호출·거절·오류 수, 도구별) + `rounds`·`modelToolCalls`. 입력 스냅샷 `raw_output` = 최종 응답 원문. run 메타 `shadowToolsAdviceId`·`shadowTools`(applied·invalid·kept·toolCalls·refused·toolErrors·rounds).
- **공급자 불일치**: 섀도가 LIVE 와 다른 공급자로 답했으면(둘 다 알려져 있고 다름) 저장하지 않고 메타 `shadowProviderMismatch.LLM_TOOLS` 만 남긴다(§14.2). 사용량·비용은 기록한다.
- **설정**: `advisor.shadow.tools.{enabled, max-calls, max-calls-per-tool, deadline-seconds, names}`(§2). 운영에서는 env `ADVISOR_SHADOW_TOOLS_ENABLED=true` 로 켠다. KIS 가 미설정이면 KIS 도구 2종은 자동으로 빠진다.
- **KPI 읽는 법**: `performanceSummary`·`/scores/summary` 의 LLM_TOOLS 행에서 `valueAdd` = 제외 효과(양수면 뺀 종목이 평균보다 나빴다). 후보 30개 × 거래일이라 픽 수는 많지만 **같은 날 후보끼리는 독립이 아니다** — 판정은 일 단위 평균(월 약 20개)으로 읽는다. 사전 판정 기준은 아직 등록하지 않았다.

### 15.7 배포 절차

1. **DDL 2건 선적용**(Flyway 없음, 둘 다 재실행 안전 — `AdvisorSchemaPgTest` 가 두 번 실행해 확인):
   - `psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261221_01_candidate_score_eq_bench.sql` — 채점 `bench_eq_ret`·`excess_eq_ret`. **앱보다 먼저**(새 ScoreWriter 가 두 컬럼에 쓰므로 앱이 먼저 뜨면 채점 저장이 실패한다).
   - `psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261221_02_advisor_tool_call.sql` — `tb_advisor_tool_call`. 확인 SQL 은 각 파일 머리말.
2. **앱 배포**(컨테이너 재생성). 빈 판단 차단·근거 비율·변동 상한·동일가중 벤치·국면 IC 는 바로 켜진다. **도구 섀도는 기본 꺼짐**이다.
3. **도구 섀도 켜기 전 실측**(사용자 키 필요):
   - `KIS_APP_KEY=… KIS_APP_SECRET=… ./gradlew test --tests "*KisInvestOpinionManualTest"` / `--tests "*KisLoanTransManualTest"` — TR ID·응답 필드·대차 조회구분(3 vs 1)·잔고 금액 단위 확인.
   - `ANTHROPIC_API_KEY=… ./gradlew test --tests "*AdvisorClaudeManualTest.realToolsWithStructuredOutput"` — 도구 + 구조화 출력(`output_config.format`) 결합 요청이 400 없이 돌고 최종 답이 스키마 JSON 인지.
   - 실측 전에 켜려면 `advisor.shadow.tools.names` 를 `[marketStats, corporateEvents]`(DB 도구만)로 둔다.
4. 켜기: env `ADVISOR_SHADOW_TOOLS_ENABLED=true` 로 재생성 → 기동 로그 `advisor 도구 섀도(LLM_TOOLS) 켜짐: names=…`. 다음 ADVISE 뒤 확인:
   ```sql
   SELECT a.advice_id, a.variant, a.prompt_version, jsonb_array_length(a.diff_json->'drop') drops, a.guard_json->'invalid' invalid,
          (SELECT COUNT(*) FROM tb_advisor_pick p WHERE p.advice_id = a.advice_id) kept
   FROM tb_advisor_advice a WHERE a.variant = 'LLM_TOOLS' ORDER BY a.advice_id DESC LIMIT 5;
   SELECT run_id, seq, tool_name, error_code, latency_ms, left(args_json::text, 80) args
   FROM tb_advisor_tool_call ORDER BY run_id DESC, seq LIMIT 30;
   ```
5. **롤백**: 도구 섀도만 끄려면 `ADVISOR_SHADOW_TOOLS_ENABLED=false`, 변동 상한만 끄려면 `advisor.ic.max-multiplier-step=0`. 테이블·컬럼은 남겨도 무해하다.

### 15.8 미확인·남은 문제

- **빈 응답의 원인**: 모른다. 배포 뒤 `judgeRetry.firstRaw` 와 기존 빈 판단 6건의 `raw_output`(관리자 `GET /advices/{id}/prompt`)을 비교해 좁힌다.
- **KIS 신규 2종**: TR ID·경로·응답 필드는 공식 예제로 확인했지만 실계정 실측 전이다. 대차 조회구분 값(종목 단위로 3 을 보낸다 — 예제 호출은 1)과 잔고 금액 단위(원/백만원), 투자의견 코드표·괴리 필드 단위가 미확인이다.
- **도구 + 구조화 출력 결합의 실서버 동작**: Claude·OpenAI 모두 목 서버 테스트로 요청 모양만 확인했다(`ClaudeMessagesChatModelTest`·`OpenAiResponsesChatModelTest`). 실서버는 §15.7 의 수동 테스트로 본다(OpenAI 쪽은 수동 테스트도 없다).
- **운영 성능**: 국면 IC 쿼리(IC 이력 전체 × 추세·변동성 라벨)와 동일가중 벤치 쿼리(채점 1건마다 구성 종목 가격 조인), 과거 행 채우기 SQL 의 운영 데이터 규모 소요는 측정하지 않았다.
- **ADVISE 락(25분) 안의 도구 섀도 최악 소요**: 도구 섀도는 발행 뒤 마지막 단계지만 소프트 마감 240초에 라운드 1회(판단용 Claude 최악 약 7분 + OpenAI 폴백)가 더해질 수 있다. LIVE 판단·NOMEM·NONEWS 섀도와 합친 최악 소요가 락 안에 드는지 확인하지 않았다.
- **"자료 없음" 부수효과**: KIS 가 "조회할 자료가 없습니다" 로 답하면 도구는 빈 결과로 처리하지만, 그 전에 `KisApiClient` 가 `tb_stock_kis_api_failure` 에 1행을 남긴다. 투자의견·대차 자료가 없는 종목이 많으면 실패 통계가 부풀 수 있다.
- **0.25 변동 상한·근거 비율 임계값**은 검증되지 않은 값이다(§15.3·§15.2).

## 16. advice-v12 비교 실험 (2026-12-22)

발행본(LIVE, advice-v11)은 그대로 두고, 프롬프트를 바꾼 섀도(LLM_V12)와 같은 프롬프트를 다시 부른 섀도(LLM_AA)를 나란히 쌓아 문구 효과를 잰다. 이와 함께 변형 간 날짜 대응 비교(`pairs`), 인용 판정 기록(`guard_json.cited`), 지수 방향의 시가 기준 병행 채점(`INDEX_OPEN`)을 추가했다. LIVE 의 픽·발행 결과는 바뀌지 않는다.

### 16.1 섀도 2종과 켜는 법

| 변형 | 입력 | 프롬프트 | 픽 확신도 허용값 | 읽는 법 |
|---|---|---|---|---|
| LLM_AA | LIVE 와 같음(뉴스·메모리 포함) | advice-v11 | 0.55~0.90 | AA − LIVE = 표본 잡음 |
| LLM_V12 | LIVE 와 같음 | advice-v12 | 0.45~0.90 | V12 − AA = 문구·격자의 효과 |

- **켜기**: env `ADVISOR_SHADOW_V12_ENABLED=true` 로 재생성한다(기본 꺼짐). 두 섀도는 스위치 하나로 함께 켜진다 — AA 없이 V12 만 보면 차이가 문구 때문인지 표본 잡음인지 가를 수 없다.
- **기간**: 변형마다 첫 저장일부터 `v12-weeks`·`aa-weeks`(각 26주)가 지나면 "섀도 기간 종료" 로 건너뛴다. 경계일은 포함한다.
- **advice-v12 의 차이**: 선정 순서 4단계(규칙 10), 확신도를 "진입일 시가~청산일 종가에 소속 시장 지수를 넘을 확률" 로 정의(규칙 3), 인용 이름 형식(규칙 4). `regime.pUp`·추세 전망 confidence 의 허용값은 v11 과 같은 0.55~0.90 이다.
- **0.50 미만 픽**: 가드가 제거하고 `guard_json.belowEven` 에 센다(`removed` 에도 포함). v11 격자에서는 나올 수 없다. 섀도의 제거율은 PARTIAL 경보를 울리지 않는다.
- **저장하지 않는 날**: LIVE 와 다른 공급자가 답했거나(`shadowProviderMismatch.{variant}`) 빈 판단이면(`shadowIncomplete.{variant}`) 메타만 남긴다. 한쪽이 저장되지 않거나 실패해도 다른 쪽은 돈다.
- **범위**: DAILY 만. ADHOC·H20 은 건너뛴다. run 메타 `shadowAaAdviceId`·`shadowV12AdviceId`, 입력·응답 원문은 관리자 `GET /advices/{id}/prompt` 의 `LLM_AA`·`LLM_V12` 키다.

### 16.2 호출 수와 소요 시간

- 켜면 일일 LLM 호출이 **2회** 늘어난다. LIVE 저장·발행 뒤 NOMEM → NONEWS → AA → V12 → TOOLS 순서로 하나씩 돈다.
- **ADVISE 락은 25분**(`lockAtMostFor`)이다. 섀도는 LIVE 발행 뒤에 돌므로 락이 먼저 풀려 다음 5분 주기가 깨어나도 게이트가 "이미 판단이 있습니다" 로 조용히 끝낸다. 섀도가 두 번 돌지는 않는다.
- **금요일 20:10 H20 과의 관계**: H20 은 락 이름과 잡 유형이 달라 ADVISE 를 기다리지 않는다. 수집이 늦어 ADVISE 가 19:55 에 시작하고 섀도가 길어지면 두 잡이 겹쳐 돌 수 있다.
- 호출 1건은 Claude 응답 타임아웃 300초에 재시도·OpenAI 폴백이 더해질 수 있다. 섀도를 모두 켠 날의 최악 소요는 측정하지 않았다. 켠 뒤 첫 주에 `GET /runs/{id}` 의 단계 기록으로 확인한다.

### 16.3 변형 간 날짜 대응 비교 `pairs`

- **노출**: `performanceSummary`(채팅·MCP), MCP `advicePerformance`. 쌍은 `LLM_V12-LLM_AA`, `LLM_AA-LIVE`, `LIVE-LLM_NOMEM` 이고 값은 앞 − 뒤다. 주간 보고에는 AA·V12 짝이 있을 때 `v12 비교 …` 한 줄이 나온다.
- **selection(선택 효과)**: 양쪽 모두 채점된 픽이 있는 날의 비용 차감 초과수익 평균 차.
- **overall(전체 판단 효과)**: 관망일을 현금 0(초과 = −벤치 수익률)으로 두고 포함한 차. 채점 전이거나 벤치가 없어 뺀 날은 `overallExcluded` 다.
- **날 수**: `pairedDays` 는 양쪽 판단이 모두 있는 날(미채점 포함), `aOnly`·`bOnly` 는 한쪽만 있어 뺀 날이다. `data_quality=OK` 인 판단만 쓴다. `meanJaccard` 는 픽 겹침(둘 다 관망이면 1), `aAbstainRate`·`bAbstainRate` 는 관망 비율이다.
- **판정 순서**: 먼저 `LLM_AA-LIVE` 로 같은 프롬프트에서도 생기는 차이의 크기를 본다. 그다음 `LLM_V12-LLM_AA` 를 그 크기와 견준다.
- **구간으로 읽는다**: `seDiff`·`t` 는 날짜를 독립으로 본 값이라 5거래일 보유 구간의 겹침을 반영하지 않는다. 판정은 `ciLow`~`ciHigh`(이동 블록 부트스트랩 95%, 블록 = 호라이즌, 2,000회, 시드 고정)로 한다. n 이 호라이즌의 2배(10일) 미만이면 구간이 없다. **n 이 10~20일대면 서로 다른 블록이 몇 개 없어 구간이 실제보다 좁게 나올 수 있다.**
- `tailMean` 은 차이가 가장 나쁜 하위 10% 날짜(올림, 최소 1일)의 평균, `sd` 는 날짜별 차이의 표준편차다.
- **`quantSameK`**: LIVE·LLM_AA·LLM_V12 각각에 대해, 그날 고른 픽 수 k 만큼 같은 판단의 후보를 `quant_rank` 순으로 뽑은 평균과의 차. 관망일(`abstainDays`)과 채점된 행이 없는 날(`unscoredDays`)은 뺀다.

### 16.4 인용 판정 `guard_json.cited` (기록 전용)

가드가 픽마다 `citedFeatures` 를 실제 전송한 입력과 대조해 판정별 건수를 남긴다. LIVE 와 모든 `AdviceGuard` 섀도에 붙고, 픽 결과는 바꾸지 않는다. 종목 특징 값이 어긋나면 픽을 버리는 기존 규칙(`citedMismatch`)은 그대로다.

| 키 | 뜻 |
|---|---|
| `picks` / `emptyPicks` / `total` | 검사한 픽 수(폐기될 픽 포함) / 인용이 없는 픽 수 / 인용 건수 |
| `match` | 입력 값과 일치(상대 2% 또는 절대 1e-4 안) |
| `mismatchCandidate` | 종목 특징 값 불일치 — 그 픽은 폐기된다 |
| `mismatchContext` | 시장·업종·테마 값 불일치 — 기록만 한다 |
| `nullFeature` | 입력에서 값이 null 인 열을 숫자로 인용 |
| `unknown` | 입력에 없는 이름 |
| `ambiguous` | 시장·업종·테마를 가리키는 듯하지만 출처를 특정할 수 없는 이름(`kospiR5`, `sectors.rs20`) |
| `unverified` | 조회표를 만들지 못해 대조하지 않음 |
| `groups` | 근거 그룹 수 → 픽 수. 그룹은 가격 흐름·수급·거래 활성도·업종/테마·변동성·밸류에이션·시장 7종 |

- **이름 형식**: `market.index.<code>.<col>`, `market.flow.<mkt>.<col>`, `market.global.<sym>.<col>`, `market.link.<kr>.<us>.<col>`, `market.sigma5d.<code>`, `market.trend.<code>.<col>`, `sectors.<code>.<col>`, `theme.<code>.<col>`.
- **LIVE 의 `unknown`·`ambiguous` 는 위조율이 아니다.** advice-v11 은 시장·업종 인용의 이름 형식을 알려 주지 않는다. 형식을 알려 준 V12 와 직접 비교하지 않는다.

### 16.5 지수 방향 시가 기준 병행 채점 `INDEX_OPEN`

- `tb_advisor_call_score.subject_type` 의 `INDEX` 는 기준일 종가 → 청산일 종가, `INDEX_OPEN` 은 진입일 시가 → 청산일 종가다. 예측·pUp·밴드·적중·Brier 식은 같고 기준값만 다르다. 차이가 밤사이 갭의 영향이다.
- 진입일 시가가 없거나 0 이하면 `INDEX_OPEN` 만 `MISSING`, 청산일 종가가 없으면 둘 다 `MISSING` 이다.
- **같은 예측을 두 번 채점한 것이라 합산하거나 콜 수를 두 번 세지 않는다.** 기존 적중률·Brier 는 INDEX 만 쓰고, `INDEX_OPEN` 은 `regime.openBasis {calls, hitRate, meanBrier, brierSkill, missing}` 로 따로 나온다. 콜 채점 행을 그대로 싣는 `adviceChecks`·`adviceDetail`·`adviceScores` 에는 두 행이 모두 보인다.

### 16.6 배포·채우기·롤백 순서

1. **SQL**: `psql "$DATABASE_URL" -1 -f src/main/resources/db/migrate/20261222_01_advisor_v12_shadow.sql` — 컬럼 주석만 바꾼다. 확인 SQL 은 파일 머리말.
2. **앱 배포**. `INDEX_OPEN` 채점·`guard_json.cited`·`pairs` 는 바로 켜지고 섀도 2종은 꺼져 있다.
3. **과거 행 채우기(선택)**: 같은 파일 끝의 (3-a) 주석 블록을 꺼내 실행한다. **반드시 새 코드 배포 뒤에** 한다 — 읽기 매퍼가 `Enum.valueOf` 라 이전 버전은 `INDEX_OPEN` 행을 읽는 순간 예외가 난다. 먼저 블록 머리의 SELECT 로 지수 일봉의 시가 분포를 확인한다. 이미 있는 행은 건드리지 않아 재실행해도 안전하다.
4. **섀도 켜기**: `ADVISOR_SHADOW_V12_ENABLED=true` 로 재생성. 다음 ADVISE 뒤 확인:
   ```sql
   SELECT advice_id, variant, prompt_version, guard_json->'belowEven' below_even, guard_json->'cited' cited
   FROM tb_advisor_advice WHERE advice_kind = 'DAILY' AND variant IN ('LIVE', 'LLM_AA', 'LLM_V12') ORDER BY advice_id DESC LIMIT 6;
   ```
5. **섀도만 끄기**: `ADVISOR_SHADOW_V12_ENABLED=false` 로 재생성. 쌓인 행은 남겨도 된다.
6. **이전 버전으로 롤백**: 앱을 멈추고, 이전 버전을 띄우기 **전에** `DELETE FROM tb_advisor_call_score WHERE subject_type = 'INDEX_OPEN';` 을 실행한다. 섀도를 켠 적이 있으면 `LLM_AA`·`LLM_V12` 판단 행도 같은 이유로 이전 버전의 채점(`ScoreJob.unscored` 가 모든 변형을 읽는다)을 멈추게 한다. 백업한 뒤 마이그레이션 (3-b) 의 DELETE 로 지운다.

### 16.7 알려진 한계

- **run 행의 `model`·`prompt_version`** 은 그 run 의 마지막 LLM 호출 값이다. 섀도를 켜면 LIVE 가 v11 이어도 run 은 `advice-v12` 로 보일 수 있다(도구 섀도까지 돌면 `advice-tools-v1`). 판단 헤더(`tb_advisor_advice`)의 값은 정확하다.
- **접두사 없는 지수 인용**: 후보 특징 맵에는 프롬프트로 보내지 않는 `r1`·`r5`·`close`·`distMa20`·`distMa60` 도 있다. 모델이 지수의 5일 수익률을 `r5` 라고만 적으면 종목의 r5 와 대조돼 불일치로 픽이 폐기될 수 있다. 이번 변경 전부터 있던 동작이다.
- **0.45 응답의 처리 차이**: v11 격자에서는 0.55 로 스냅돼 픽이 남고 v12 격자에서는 제거된다. 스키마 enum 이 v11 에서는 0.45 를 막으므로 enum 을 벗어난 응답에서만 생긴다.
- **근거 그룹 기준**: 가드와 advice-v12 규칙 4 는 같은 그룹을 쓴다 — 가격 흐름·수급·거래 활성도·업종·테마(`secRs60`·`secCons`·`sectors.*`·`theme.*`)·변동성·밸류에이션·시장(`market.*`). advice-v11 에는 그룹 정의가 없으므로 LIVE·LLM_AA 의 `groups` 는 가드 기준으로만 센 값이다.
- **관리자 화면**: blog-nextjs 의 콜 종류 라벨에 `INDEX_OPEN` 이 아직 없다(이번 범위 밖).
- **평가 기간·최소 검출 효과**는 아직 등록하지 않았다. 등록 전에 V12 의 우열을 판정하지 않는다.
