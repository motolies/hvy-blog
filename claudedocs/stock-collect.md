# 주식(KIS) 퀀트 데이터 수집 모듈 운영 가이드

작성일 2026-09-04, 최종 갱신 2026-09-20 (거시 지표 MACRO·사건 피드 NEWS(GDELT) 잡 추가, KIS 뉴스 제목 수집 제거 — advisor 문서 §1.5).
승인 계획: `~/.claude/plans/moto-planner-agent-api-memoized-turtle.md`.

## 1. 한눈에 보기

- 원천: 한국투자증권(KIS) 실전 Open API + 종목 마스터 파일(`kospi_code/kosdaq_code/idxcode.mst.zip`) + **비 KIS 공개 원천**(2026-09-20: CBOE·미국 재무부 CSV 의 거시 지표, GDELT DOC 2.0 의 사건 시계열·헤드라인 — 키 없음, `MacroDataPort`/`EventFeedPort` 로 KIS 경계와 분리).
- 저장: PostgreSQL. 시계열은 JdbcTemplate 배치 upsert(`ON CONFLICT … WHERE … IS DISTINCT FROM`), 마스터·run·체크포인트·토큰은 JPA.
- 원칙: **원주가 정본 + 수정계수 분리**(KIS 수정주가는 조회 시점 재계산이라 저장 금지), 상폐 종목 삭제 금지(비활성 보존), 실패는 예외가 아니라 run/체크포인트 상태.
- 코드 위치: `kr.hvy.blog.modules.stock` (client / domain / repository / application), 스케줄러는 `infra/scheduler/Stock*Scheduler`.
- 관리자 API: `/api/stock/admin/collect/**` (ROLE_ADMIN).

## 2. 배포 전 체크리스트 (Flyway 없음 — psql 수기 적용)

1. 운영 DB에 순서대로 적용한다. 모두 재실행 안전(`IF NOT EXISTS` / `ON CONFLICT DO NOTHING`).
   ```bash
   psql "$DATABASE_URL" -f src/main/resources/db/stock-schema.sql    # 테이블 25개 (재실행하면 새 테이블·인덱스·COMMENT 만 반영. 2026-09-20: tb_stock_macro_daily·tb_stock_event_timeline·uk_stock_news_serial)
   psql "$DATABASE_URL" -f src/main/resources/db/stock-derived.sql   # MV 3개 + 뷰 3개 (schema 뒤에). MV 정의를 바꿨으면 stock-derived-rebuild.sql 선행(§9). 종목 일별 지표는 테이블이라 첫 적재는 POST /DERIVED_REFRESH {"force":true} (전체 ≈22분)
   psql "$DATABASE_URL" -f src/main/resources/db/stock-seed.sql      # tb_stock_global_sector_map 시드
   ```
   `schema-postgres.sql`(전체 재구축용) 은 위 세 파일의 **원문**을 `-- >>> BEGIN db/stock-*.sql` / `-- <<< END …` 마커로 감싸 그대로 포함하고, DROP 블록에 stock 테이블 25개가 있다. 수정은 `db/stock-*.sql` 원본에만 하고 복사본을 갱신한다. `StockSchemaSyncTest` 가 불일치를 잡는다.
   **기존 테이블의 새 컬럼**은 `CREATE TABLE IF NOT EXISTS` 로 반영되지 않으므로 `src/main/resources/db/migrate/<날짜>_<번호>_<내용>.sql`(`ALTER TABLE … ADD COLUMN IF NOT EXISTS`, 재실행 안전)을 먼저 적용한다. 현재: `20260908_01_financial_ratio_columns.sql`(재무 9컬럼), `20260912_01_etf_nav_rate_width.sql`(ETF NAV 비율 3컬럼 NUMERIC(12,4), 정밀도만 늘려 재작성 없음).
2. 환경변수 `KIS_APP_KEY`, `KIS_APP_SECRET` 를 주입한다(Dockerfile·yml 기본값 없음). 없으면 앱은 기동되지만 모든 수집 잡이 400으로 거부된다.
3. `scheduler.stock-*.enabled` 는 **prod 문서 4개(master·daily·overseas·weekly) 모두 `true`**(2026-09-13, 백필 완료), default 문서는 로컬·개발 보호로 `false`. `stock-macro`·`stock-eventfeed`(2026-09-20)는 양쪽 `false` 이며 `MacroSourceManualTest`·`GdeltDocManualTest` 실측 뒤 prod 에서 켠다. `@ConditionalOnProperty` 라 기동 시 평가되므로 값을 바꾸면 재기동해야 한다. 특정 잡만 끄려면 그 키만 `false`.
4. 기동 후 확인: `GET /api/stock/admin/collect/token` → `POST /api/stock/admin/collect/token/refresh` (1분 1회 게이트, 재발급 실패 시 기존 토큰 유지).
5. 테이블이 없으면 JPA 엔티티 4개(`tb_stock_master`, `tb_stock_collect_run`, `tb_stock_collect_checkpoint`, `tb_stock_kis_token`)는 `ddl-auto=validate` 로 기동이 실패하고, JdbcTemplate 테이블은 런타임 오류가 난다.

## 3. 관리자 REST

| 메서드 | 경로 | 설명 |
|---|---|---|
| POST | `/api/stock/admin/collect/{jobType}` | 잡 실행. 장시간 잡(`longRunning`)은 `kisBackfillExecutor` 에 제출 후 **202**, 짧은 잡(MASTER·HOLIDAY·VALIDATE)은 완료 후 200. 2026-09-08 부터 ADJUST_FACTOR·DERIVED_REFRESH·DAILY·WEEKLY·OVERSEAS_DAILY 도 202 (수 분 잡이 동기로 돌면 프록시 타임아웃 뒤 RUNNING 이 남아 재호출이 409) |
| POST | `/api/stock/admin/collect/reload` | 지정 종목·기간 일봉 부분 재적재(`tickers` 필수, 체크포인트 RELOAD 네임스페이스) |
| GET | `/runs?jobType=&limit=` / `/runs/{runId}` | 실행 이력 (카운터·metadata_json·실패 표본) |
| POST | `/runs/{runId}/cancel` | 협조적 취소(종목 경계에서 3초 내 감지, 인터럽트 없음). 취소 확인 조회가 DB 오류로 실패하면 취소 아님으로 보고 다음 경계에서 다시 본다 |
| GET | `/checkpoints?jobType=&status=&limit=` / `/checkpoints/summary?jobType=` | 재개 지점·진행률 |
| GET/POST | `/token`, `/token/refresh` | 토큰 상태·강제 재발급 |

요청 본문 `BackfillRequest`(모두 선택): `startDate`, `endDate`, `tickerFrom`, `tickerTo`, `tickers[]`, `indexCodes[]`, `resetCheckpoint`, `force`.
응답 코드: 같은 잡이 RUNNING 이면 **409**(`runningRunId` 포함), 형식·전제조건 오류는 **400**. 둘 다 Slack 을 울리지 않는다(API 트리거 한정 — 스케줄러 트리거가 같은 이유로 거부되면 run 없이 `[주식 수집 미실행]` 을 `#hvy-error` 로 보낸다, §8).

잡 유형(`CollectJobType`): `BACKFILL_ALL`(아래 §4 단계 순차), `MASTER`, `HOLIDAY`, `INDEX_BACKFILL`, `PRICE_BACKFILL`, `STOCK_INFO`, `VALUATION`, `MARKET_STAT`, `CORP_ACTION`, `ADJUST_FACTOR`, `INVESTOR_BACKFILL`, `ETF_NAV_BACKFILL`, `MARKET_INVESTOR_BACKFILL`, `FINANCIAL_BACKFILL`, `OVERSEAS_BACKFILL`, `DERIVED_REFRESH`, `VALIDATE`, `DAILY`, `WEEKLY`, `OVERSEAS_DAILY`, `MACRO`(거시 지표, `startDate` 로 백필), `NEWS`(GDELT 사건 피드, `startDate` 로 시계열만 백필), `RELOAD`. 비 KIS 잡 두 개도 `KIS_APP_KEY` 게이트를 지나므로(오케스트레이터 공통) 키 없는 환경에서는 400 이다.

## 4. 최초 백필 순서 (장 마감 후 19:00 KST 이후 권장)

한 번에 돌리려면 `BACKFILL_ALL` 하나면 된다. 아래 16단계를 이 순서로 하위 run 으로 실행하며(상위 run 의 `metadata_json.steps[]` 에 단계별 runId·상태·행 수),
한 단계가 실패해도 다음으로 넘어가고 재트리거하면 체크포인트부터 이어받는다. 상위 run 을 cancel 하면 진행 중인 하위 잡이 종목 경계에서 멈춘다.

```bash
B=https://<host>/api/stock/admin/collect; H='Content-Type: application/json'
curl -X POST $B/BACKFILL_ALL                             # 전 종목 2015~ 전체 (202, 4~5시간). 요청 본문은 하위 잡에 그대로 전달
curl -X POST $B/BACKFILL_ALL -H "$H" -d '{"tickerFrom":"000000","tickerTo":"099999"}'   # 종목 범위로 나눠 돌릴 때
```

단계별로 따로 돌릴 때:

```bash
curl -X POST $B/MASTER                                   # 마스터 파일 3종 → tb_stock_master·SCD2·섹터맵·지수마스터 (동기)
curl -X POST $B/HOLIDAY -H "$H" -d '{"startDate":"2026-01-01"}'   # startDate 지정 시 최대 15페이지(≈1년)
curl -X POST $B/INDEX_BACKFILL                           # 지수 마스터 전체 × 10년 (202)
curl -X POST $B/PRICE_BACKFILL -H "$H" -d '{"tickerFrom":"000000","tickerTo":"099999"}'   # 900종목씩 3일 밤 분할 권장
curl -X POST $B/STOCK_INFO                               # 상장일·상폐일 보강
curl -X POST $B/CORP_ACTION                              # 예탁원 7종 2015~ 92일 청크. 페이지 상한(100)에 걸리면 기간을 반으로 나눠 재조회 — run 메타 ksdSplits / ksdTruncatedDays(1일에서도 잘림, 0 이어야) / ksdRepeatedPages(같은 페이지 반복으로 중단된 구간 수 — 그 구간은 분할 없이 실패 기록)
curl -X POST $B/ADJUST_FACTOR                            # 계수 산출 → MV → KIS 수정주가 표본 20종목 대조
curl -X POST $B/INVESTOR_BACKFILL                        # 소급 깊이 실측 (EXHAUSTED 분포 확인)
curl -X POST $B/VALUATION                                # 오늘 스냅샷(시총·PER·PBR). 당일만 제공되므로 DAILY 로 누적 (BACKFILL_ALL 은 날짜 필터를 떼고 넘김). 오늘이 개장일이고 15:30 이후일 때만 적재, 아니면 메타 skipped 만 남김
curl -X POST $B/MARKET_STAT                              # 공매도·신용·프로그램 최근 window-days
curl -X POST $B/MARKET_INVESTOR_BACKFILL                 # 시장별(KOSPI·KOSDAQ) 투자자 15주체 2015~ (202, 영업일 역순. 호출당 ≈300일 응답이라 시장당 ≈10호출). 단위 정규화(§14) 재수집은 -d '{"resetCheckpoint":true}'
curl -X POST $B/ETF_NAV_BACKFILL                         # 활성 ETF(EF) NAV·괴리율 2015~ (202, ≈1,000종목 × 29윈도우 ≈ 30분)
# FINANCIAL_BACKFILL — 2026-11-11 16:00 KIS 재무분석 API 7종 종료로 실행 불가(400, run 미생성). BACKFILL_ALL 에서 제외, WEEKLY 는 FINANCIAL 단계를 SKIPPED 로 기록. tb_stock_financial 은 2026-11-07 수집분에서 정지(대체 원천 미정)
curl -X POST $B/OVERSEAS_BACKFILL                        # kis.overseas.symbols
curl -X POST $B/DERIVED_REFRESH -H "$H" -d '{"force":true}'   # 파생 4개 갱신. force = 지표 테이블 전체 재계산(≈22분, BACKFILL_ALL 도 이걸 넘김). 본문 없음 = 최근 140일 증분(DAILY 와 동일), {"startDate":…} = 그 날짜부터
curl -X POST $B/VALIDATE                                 # 정합성 점검
```

- 진행 확인: `GET $B/checkpoints/summary?jobType=PRICE_BACKFILL` (DONE ≥ 99% 목표, `EXHAUSTED` = KIS 소급 한계, `PAUSED` = 윈도우 상한(`kis.backfill.max-windows`) 도달·재트리거로 이어감, `FAILED` = 5회 초과).
- 날짜 창 백필(`DateWindowPaginator`)의 소급 한계 판정: 빈 창이 3회 연속이거나 빈 창이 하한일(목표 시작일·상장일 중 늦은 날)까지 덮어야 끝낸다(`EXHAUSTED`, 상장일 근처까지 받았으면 `REACHED_TARGET`). 한 번 빈 창은 장기 거래정지·자료 공백일 수 있어 창을 한 칸 더 과거로 옮겨 계속 본다 — 2026-12 전엔 첫 빈 창에서 끝내 정지 이전 이력을 영영 받지 않았다. 빈 창은 저장이 없어 체크포인트도 옮기지 않는다.
- 백필 실행기는 단일 스레드(큐 10). 다른 백필 잡을 넣으면 순서대로 돈다. 같은 잡은 409.
- 종목 동시성 `kis.backfill.concurrency`(3), 전역 한도 `kis.rate-limit`(호출 간 최소 간격 67ms ≈ 15건/초로 균등 분산. EGW00201 은 10초 안 3회 이상 몰릴 때만 간격 ×1.5(상한 500ms), 연속 성공 200회마다 ÷1.5 원복. 단발은 `KisApiClient` 재시도 5회·1초 대기가 흡수. 2026-09-12 교체, §9).
- 일시 장애·토큰(`KisApiClient`): 5xx·네트워크 오류·OPSQ0008 과 함께, HTTP 200 인데 `rt_cd` 를 읽을 수 없는 본문(점검 안내 HTML 등 JSON 아님)도 업무 오류가 아니라 같은 백오프 재시도에 태운다. 접근토큰을 얻지 못하면(발급 실패·억제 중) 그 호출을 재시도 불가 실패로 `tb_stock_kis_api_failure` 에 남긴다(`kis_msg_cd` = 토큰 응답 error_code, 없으면 `TOKEN_ISSUE` — `SystemicFailureGuard` 집계 대상). 발급이 실패하면 `kis.token.issue-interval`(60초) 동안 토큰 엔드포인트를 다시 부르지 않고, 그동안 일반 조회는 아직 만료되지 않은 기존 토큰(갱신 구간 `refresh-buffer` 안)을 쓴다 — 갱신 시점 실패가 종목마다 재발급 호출로 번지지 않게. 토큰 무효 응답 뒤의 강제 재발급은 무효라고 들은 기존 토큰으로 돌아가지 않고 실패한다.

## 5. 스케줄 (KST, `@Profile("!default")`, prod 전부 활성 2026-09-13, yml `enabled` 로 개별 on/off — 기동 시 평가)

| 스케줄러 | cron | 잡 | lockAtMostFor |
|---|---|---|---|
| `StockMasterScheduler` | 평일 05:30 | MASTER(마스터 3종 + theme_code.mst → KRX·THEME 섹터맵, 테마 실패·마스터 종목과 매칭 0건이면 THEME 만 건너뜀 `themeError`. 반영 전 검증: 시장별 ≥500건·주권(ST) ≥1,500건·직전 활성 대비 비활성화 비율 ≤ `kis.master-file.max-deactivation-ratio`(0.05) — 어기면 아무것도 반영하지 않고 FAILED, 정상 대량 상폐면 설정값을 올려 재실행) → HOLIDAY(1페이지) | 15m |
| `StockDailyCollectScheduler` | 평일 18:30 | DAILY: INDEX → PRICE → VALUATION → INVESTOR → MARKET_INVESTOR(시장별 오늘 1회, +2호출) → ETF_NAV(활성 ETF 최근 1윈도우, +≈1,000호출) → STATS(`kis.stats.enabled`, 기본 **true**, 종목당 3호출 ≈ 9.5분) → CA_HINT → VALIDATE → DERIVED(MV 3개 전체 REFRESH + 지표 30일 증분; 09-09 실측 8.5분, 창 함수 개선 후 목표 ≈4분) (총 ≈20~25분) | 40m |
| `StockOverseasScheduler` | 화~토 06:30 | OVERSEAS_DAILY | 15m |
| `StockMacroScheduler`(2026-09-20, 기본 off) | 화~토 06:35·08:35 | MACRO: `macro.series` 시리즈별 최근 10일 CSV 재수집 upsert(값 정정 시 `observed_at` 불변). 08:35 는 겨울 CBOE 게시 지연 보충 | 10m |
| `StockEventFeedScheduler`(2026-09-20, 기본 off) | 화~토 06:40 · 평일 19:20 | NEWS: GDELT 테마 6 × (기사량·톤 시계열 최근 30일 완결 UTC 일자 → `tb_stock_event_timeline` LIVE) + 헤드라인 36h → `tb_stock_news(GDELT)`. 호출 간격 6초(응답 수신 기준)·429 백오프 120초×1, 한 번에 ≈6~8분·429 가 이어지면 18분 이상(2026-12-22 실측, advisor 문서 §1.5) | 15m ×2(락 AM/PM) |
| `StockWeeklyScheduler` | 일 03:00 | WEEKLY: CORP_ACTION(±3개월) → STOCK_INFO(기업행사에만 있는 종목을 조회해 상폐일 있는 것만 비활성 마스터 행으로, 메타 `stockInfoCandidates`/`stockInfoApplied`) → ADJUST_FACTOR → FINANCIAL(정정 감지) → DERIVED_FULL(지표 테이블 전체 재계산 ≈22분 + MV ≈5분) | 2h |

- DAILY 기준일은 요청 `endDate`(자정을 넘긴 보충), 없으면 오늘(KST)이고 run.target_date·휴장일 판정·VALIDATE 가 모두 이 날짜를 쓴다(오늘 이후면 400). 기준일이 휴장일이면 run 만 남기고 끝난다(`force:true` 로 무시, failures 0 이라 Slack 없음). VALUATION(현재가 스냅샷)은 기준일 = 오늘·개장일·15:30 이후일 때만 적재하고 아니면 사유와 함께 SKIPPED 다(force 여도 같다 — 직전 개장일 값을 다른 날짜로 저장하지 않는다). VALUATION 실패 종목은 단계 끝에서 30초 뒤 1회 재시도하며(메타 `valuationRetried`·`valuationRecovered`), 1차 실패가 대상의 20% 를 넘으면 체계적 장애로 보고 재시도를 생략한다(`valuationRetrySkipped`). PRICE 단계 실패 시 DERIVED 만 건너뛴다. 단계별 상태·소요·`processed`·`failures` 는 run `metadata_json.steps[]`. 단계가 예외로 죽거나 단계 안 실패율 ≥5% 면 종목 비율과 무관하게 `#hvy-error`(§8, 2026-09-13).
- 스케줄러가 켜진 뒤 첫 주 관찰 기준: 영업일 5일 연속 DAILY SUCCESS/PARTIAL(<1%) + `steps[]` 전부 OK(STATS SKIPPED 는 설정), 소요 DAILY <30분(락 40m)·WEEKLY <90분(락 2h), Slack ERROR 0 (온 ERROR 는 run 행 또는 `[주식 수집 미실행]` 에 반드시 대응해야 하고 고아 알림은 오탐), 휴장일 run 은 SUCCESS + `skipped`.
  ```sql
  -- 최근 7일 DAILY/WEEKLY 단계별 상태·소요·처리/실패
  SELECT r.run_id, r.job_type, r.status, round(r.duration_ms/60000.0,1) AS min, s.ord, s.step->>'step' AS step, s.step->>'status' AS st,
         round((s.step->>'ms')::numeric/1000) AS sec, s.step->>'processed' AS processed, s.step->>'failures' AS failures
  FROM tb_stock_collect_run r LEFT JOIN LATERAL jsonb_array_elements(r.metadata_json->'steps') WITH ORDINALITY AS s(step, ord) ON TRUE
  WHERE r.started_at > now() - interval '7 days' AND r.job_type IN ('DAILY','WEEKLY') ORDER BY r.run_id, s.ord;
  ```
- `/admin` 스케줄러 카탈로그(`SchedulerCatalog`)에 7개(master·daily·overseas·weekly·macro·eventfeed AM/PM)가 등록되어 있다.
- 로그 정리(`LogCleanerScheduler`): `tb_stock_kis_api_failure` 90일, 종료된 `tb_stock_collect_run` 1년.

## 6. 데이터 모델

| 테이블 | 키 | 내용 |
|---|---|---|
| `tb_stock_master` / `tb_stock_master_history` | ticker / (ticker, valid_from) | 현재 상태 / SCD2(`snapshot_hash`, 구간 [valid_from, valid_to)) — 이력 시작 = 구축일 |
| `tb_stock_index_master`, `tb_stock_index_daily` | index_code / (code, date) | 업종코드 마스터(idxcode.mst), 지수 일봉. `0001` 날짜 집합 = 영업일 정본 |
| `tb_stock_market_holiday` | trade_date | 오늘·미래 개장일 판정. 과거 날짜는 `vw_stock_market_calendar`(실제 거래 발생일)가 정본이고 뷰 구간 밖일 때만 이 테이블(없으면 평일=개장) — `MarketCalendarService.isTradingDay` |
| `tb_stock_daily_price` | (ticker, date) | **원주가** OHLCV + 락구분·분할비율·mod_yn 힌트, 등락률은 전일대비/전일종가로 계산 |
| `tb_stock_valuation_daily` | (ticker, date) | 시총(원, `hts_avls`×1e8)·PER·PBR·EPS·BPS·52주·외인소진율 — 당일만 제공, 매일 누적 |
| `tb_stock_investor_daily` | (ticker, date) | 외국인·기관·개인·연기금(기금)·기타 순매수 금액/수량 (FHPTJ04160001) |
| `tb_stock_corporate_action` | uk(ticker, date, type, source) | 예탁원 7종 + 일봉 힌트(CHART_HINT), `raw_json` |
| `tb_stock_adjust_event` | (ticker, date, type) | price/volume factor, `verified` |
| `tb_stock_financial` | (ticker, period, type, revision_seq) | 손익·대차·재무비율·성장성·수익성·안정성 6종 병합(지표 19컬럼), `available_from`(LAG_45D/90D), `first_seen_at`. 확장 9컬럼이 NULL 인 기존 행에 처음 값이 오면 리비전 없이 채움 |
| `tb_stock_sector_map`, `tb_stock_global_sector_map` | | KRX 중분류 매핑(SCD, 종목당 1개) + THEME 테마 매핑(theme_code.mst, N:M, 테마명은 `sector_name`, 목록은 `SELECT DISTINCT sector_code, sector_name WHERE source='THEME' AND valid_to IS NULL`) / 국내 섹터↔미국 참조 시드 |
| `tb_stock_global_market_daily` | (symbol, date) | 해외 지수·환율(N/X)·ETF·개별주(EQ, 수정주가) |
| `tb_stock_market_stat_daily` | (ticker, date) | 공매도·신용잔고·프로그램(출처별 부분 upsert) |
| `tb_stock_etf_nav_daily` | (ticker, date) | ETF 종가·NAV·괴리율 (FHPST02440200, 활성 EF 만, ETN 제외) |
| `tb_stock_market_investor_daily` | (market_type, date) | KOSPI/KOSDAQ 투자자 15주체 순매수 대금·수량 (FHPTJ04040000, 영업일 역순 백필) |
| `tb_stock_collect_run`, `tb_stock_collect_checkpoint`, `tb_stock_kis_token`, `tb_stock_kis_api_failure` | | 운영 |

파생(`stock-derived.sql`): `mv_stock_adjust_factor`(EXP(SUM(LN)) 누적 계수, 이벤트 보유 종목만) → `vw_stock_daily_price_adj`(**가격 소비자의 유일한 진입점**) → `tb_stock_daily_metric`(**테이블**, ret 1/5/20/60/120, MA 5/20/60/120, 이격도, 52주 고점 252행, 거래대금 5/60, 외인·기관 5일 — 계산식은 `DerivedViewRefresher.DAILY_METRIC_UPSERT_SQL`, DAILY 는 최근 `kis.derived.metric-recompute-days`(30일)만 재계산·WEEKLY 는 전체; 이동평균은 누적합 − LAG, 52주 고점은 21행 블록 × 12 — §9 실행 계획 실측) → `mv_stock_index_metric` → `mv_stock_sector_daily`(현재 KRX 매핑으로 과거를 근사) / `vw_stock_universe_daily`(ST·활성·비정지·비관리·시총 1,000억·거래대금 5일 10억 하한) / `vw_stock_market_calendar`.
MV REFRESH 는 `kis.derived.concurrently`(기본 false) 를 따르고 순서는 `DerivedMetricRefreshService.REFRESH_ORDER`(계수 MV → 지표 테이블 → 지수 MV → 섹터 MV).
파생 갱신(DERIVED_REFRESH, DAILY·WEEKLY 의 파생 단계, ADJUST_FACTOR 의 계수 MV)은 PG 세션 advisory lock(`DerivedViewRefresher.withRefreshLock`, 락 전용 커넥션)으로 DB 전역 직렬화한다 — 잡 유형이 달라 run 배제가 서로를 막지 못해, 겹치면 같은 지표 행을 다른 순서로 UPSERT 해 교착이 나거나 같은 MV 를 이중 갱신할 수 있었다. 다른 갱신이 잡고 있으면 끝날 때까지 기다린다(로그 `다른 파생 갱신이 진행 중`).

이름 규약: 테이블·뷰·MV 는 전부 `tb_stock_` / `vw_stock_` / `mv_stock_` 접두사다(`\dt tb_stock_*` 로 한 번에 본다). JPA 엔티티는 `HvyPhysicalNamingStrategy` 가 클래스명에 `tb_` 를 무조건 붙이므로 `@Table` 없이 클래스명(`StockKisToken` → `tb_stock_kis_token`)으로 맞춘다.
enum 규약: stock 모듈의 public enum 은 모두 `EnumCode<String>`(hvy-common) 을 구현하고 **code == 상수명**이다(부분 인덱스 `status='RUNNING'`·체크포인트 키·REST 경로 변수가 상수명 기준). 엔티티 필드는 `domain/code/converter/*Converter`(`@Convert`), JdbcTemplate 라이터는 `getCode()` / `EnumCodes.fromCode()` 로 읽고 쓴다. `StockEnumCodeTest` 가 불변식과 누락을 잡는다.

## 7. 수정주가 계수 규칙 (`AdjustFactorCalculator`)

효력일 **이전** 거래일 가격 × price_factor, 거래량 × volume_factor.

| 행사 | 효력일 | price_factor | volume_factor |
|---|---|---|---|
| 액면분할·병합 | 변경상장일(list_dt) → 기준일 | 변경후/변경전 액면가 | 역수 |
| 무상증자 r(주당) | 권리락일 | 1/(1+r) | 1+r |
| 유상증자 r, 발행가 P, 전일종가 C | 권리락일 | (C+P·r)/((1+r)·C) | 1+r |
| 감자 r | 변경상장일 | r<1: 1/r, r>1: r | 반대 |
| 합병/분할·배당·상장 | — | 원본만 보관 (수기 판단) | — |

검증: `ADJUST_FACTOR` 잡이 이벤트 보유 종목 20개(또는 `tickers`)를 KIS 수정주가(`FID_ORG_ADJ_PRC=0`) 최근 3윈도우와 대조해 상대오차 ≤ 0.5% 면 `verified=true`. 거래량 오차는 run 메타데이터(`verification`)에 남는다 → **KIS 가 거래량도 보정하는지의 실측값**.

효력일 검산(`AdjustFactorService.plausible`): 효력일 직전 종가 → 효력일(이후 첫 거래일) 종가의 관측 비율이 계수의 1/band ~ band 배 밖이면 단위·효력일 오해로 보고 계수를 저장하지 않는다(run 메타 `implausible`). band 는 1.5(가격제한 ±30% 안의 당일 등락), 액면분할·병합·감자는 변경상장일 시초가가 기준가의 50~200% 에서 정해져 2.6 이다(2026-12 — 1.5 로는 정상 병합 `factor=10 observed=15.67` 을 지웠다. 가격이 안 바뀐 스팩 합병 `factor=5 observed=1.0` 은 여전히 밖). 같은 과거 이벤트가 매 실행 다시 걸리므로 건별 로그는 DEBUG 이고 WARN 은 요약 1줄(전체 건수 + 직전 실행 대비 신규 건, 메타 `eventsImplausibleNew`)이다.

효력일 상한(2026-09-08): 예탁원 일정은 오늘 +90일까지 들어오므로 `mv_stock_adjust_factor` 는 **효력일 ≤ 오늘(KST)** 인 이벤트만 곱한다. DAILY 가 매일 REFRESH 하므로 효력일 당일 자동 반영된다. 비율이 사전에 확정되는 분할·병합·무상증자·감자는 미리 계수를 만들어 두고, **유상증자만 권리락 전일 종가가 필요해 효력일이 지난 뒤(WEEKLY ADJUST_FACTOR)에 산출**한다 → 유상증자는 효력일~다음 일요일 최대 6일 미반영(run 메타 `eventsDeferred`).

## 8. Slack 임계 (`CollectNotifier`)

| 신호 | 채널 | 비고 |
|---|---|---|
| 잡 자체 예외(run FAILED) | `#hvy-error` + 멘션 | `afterFailure` |
| **파이프라인 단계 결손** — 단계가 예외로 죽음(`steps[].status=FAILED`) 또는 단계 안 실패율 ≥ 5%(시장별 투자자 2개 중 1개, MV 4개 중 1개) | `#hvy-error` + 멘션 | 2026-09-13. DAILY 는 종목 ≈2,700 이라 run 전체 비율로는 0.04% 로 무음이었음. 메시지에 `단계 실패: ETF_NAV[예외 …], MARKET_INVESTOR[1/2 실패]` |
| 종목 단위 실패율 ≥ 5% | `#hvy-error` + 멘션 | |
| 종목 단위 실패율 1~5% | `#hvy-notify` | |
| 종목 단위 실패율 < 1% | 로그만, run `PARTIAL` | |
| run 카운터 flush 실패 | 최소 `#hvy-notify` | 인프라 신호(floor) |
| **스케줄 트리거 거부**(KIS 키 누락·이미 실행 중·DB 오류로 run 이 생성되지 않음) | `#hvy-error` + 멘션 | 2026-09-13. `[주식 수집 미실행]`. API 트리거는 400/409 응답만, BACKFILL_ALL 하위 run 은 상위 비율 알림으로 대신함 |
| **재기동이 끊은 RUNNING run 정리**(기동 시) | `#hvy-error` + 멘션 | `[주식 수집 중단]` 한 통. run 마다 잡 유형·기준일·재실행 안내(DAILY 는 자정이 지났으면 `endDate` 지정) |
| **run 종료 기록 실패**(재시도 후에도) | `#hvy-error` + 멘션 | `[주식 수집 종료 기록 실패]`. run 이 RUNNING 으로 남아 같은 잡이 거부되므로 DB 복구 후 `POST /runs/{runId}/cancel` 또는 재기동 |

우선순위 ERROR > NOTIFY > 로그, 한 run 에 한 통. 메시지에는 종목을 나열하지 않고 결손 단계·대표 오류 3건·EGW00201 횟수만.

- 정합성(`CollectValidationService`): 당일 일봉이 0건(활성 종목 있음)이면 PRICE 단계 결손으로 `#hvy-error`(2026-12 전엔 행 수 경고가 일봉 >0 조건이라 이 경우만 빠졌다), 활성 종목 대비 당일 일봉 행 수 차이 > 2% → `#hvy-error`, 결측 목록은 행 수 비교와 같은 모집단(활성·비정지·수집 대상 증권그룹)으로 뽑는다, 결측·이상치(|등락률|>30% 이고 ±3일 기업행사 없음)·OHLC 위반·52주 편차(>1%, 계수 없는 종목) → `#hvy-notify`. PRICE 단계가 죽으면 행 수 경고(증상)와 단계 결손(원인)이 같은 run 에 2통 오는 것은 의도 — VALIDATE 를 건너뛰면 절반 처리 후 죽은 경우의 결측 목록을 잃는다.

## 9. 복구·재적재

- 프로세스 강제 종료·재배포: 기동 시 RUNNING run 을 **전부** FAILED 로 정리한다(`kis.run.reconcile-all-on-startup=true`, 단일 인스턴스 전제). 다중 인스턴스로 가면 false 로 두고 `stale-after`(6h) 기준만 쓴다. 체크포인트 `IN_PROGRESS` 는 다음 트리거가 커서부터 이어받는다. 정리한 run 이 있으면 `#hvy-error` 로 한 통 알린다(§8).
- run 종료 기록(`StockCollectOrchestrator`): 본문이 무엇을 던지든(Error 포함) 종료 상태와 최종 메타를 finally 에서 한 트랜잭션으로 기록한다(`CollectRunService.close` — 이미 취소로 닫힌 run 은 메타만). 실패하면 메타 없이 상태만 1회 재시도하고(성공하면 메타를 한 번 더 시도, 그 실패는 로그만), 상태 재시도까지 실패하면 `#hvy-error`(§8)로 알린다. Error 는 기록 뒤 다시 던진다. 2026-12 전엔 실패 경로에서 메타 저장이 종료 기록보다 먼저라 DB 순단·Error 때 run 이 RUNNING 으로 남아 다음 기동 전까지 같은 잡이 전부 거부될 수 있었다.
- 특정 종목 다시 받기: `POST /reload {"tickers":["005930"],"startDate":"2024-01-01"}` (삭제 없이 upsert 덮어쓰기).
- 체크포인트 FAILED 5회 초과 → 건너뜀. 되돌리려면 `{"tickers":[…],"resetCheckpoint":true}`.
- 같은 잡을 RUNNING 중에 다시 부르면 **409** 와 `runningRunId` 를 돌려준다. 2026-09-08 이전엔 제약 위반을 같은 세션에서 조회하다 Hibernate `null identifier` 로 500 이 났다(수정됨). 진행 중인지 모르겠으면 `GET /runs?jobType=…&limit=1` 의 status 를 본다.
- 윈도우 상한(`max-windows`) 도달은 FAILED 가 아니라 **PAUSED** 로 남고 attempt 를 소모하지 않는다. 같은 잡을 다시 트리거하면 커서부터 이어받는다. (2026-09-08 이전 상한 40 으로 FAILED 가 된 INVESTOR_BACKFILL 2,185건도 attempt 1 이라 `POST /INVESTOR_BACKFILL` 재트리거만으로 이어간다.)
- KIS 장애로 하루 결손: 다음 날 DAILY 가 최근 100건 윈도우를 재수집하므로 자동 복구. 2일 이상은 reload.
- MV 미적용 상태(psql 전): `ADJUST_FACTOR`·`DERIVED_REFRESH` 는 경고만 남기고 건너뛴다.
- **ETF NAV `numeric field overflow`(2026-09-09, 265690)**: 등락률·NAV 등락률·괴리율이 NUMERIC(8,4) 였는데 NAV 없는 날 KIS 가 10^4 이상 값을 줘 그 종목의 배치가 통째로 실패하고 체크포인트가 FAILED 로 남았다. `migrate/20260912_01_etf_nav_rate_width.sql` 로 12,4 확장 후 `POST /ETF_NAV_BACKFILL` 재트리거(FAILED 는 attempt<5 라 커서부터 이어감). 소비자는 |괴리율| ≥ 10000 을 NAV 없음으로 취급한다.
- **예탁원 연속조회 잘림(2026-09-09 로그 `연속조회 페이지 상한 도달 maxPages=30` 94회: LIST_INFO 47·DIVIDEND 43·REV_SPLIT 3·BONUS_ISSUE 1)**: 페이지네이터가 상한에서 WARN 만 남기고 부분 목록을 돌려줘 run 은 SUCCESS 였다 — 전 종목 92일 청크가 고볼륨 종류에서 거의 매번 잘렸고, 분할·무증 이벤트 누락은 수정계수 누락으로 이어진다. 수정: `TrContPaginator` 가 `PageResult(truncated, repeated)` 를 돌려주고(휴장일 15페이지·투자자 5페이지는 의도된 창이라 DEBUG), `CorporateActionCollectService` 는 잘린 기간을 반으로 나눠 재귀(상한 100, 하루에서도 잘리면 실패 기록), 같은 페이지 반복은 즉시 중단·`ksdRepeatedPages` 로 집계. 2026-12 부터 반복은 "다음 페이지가 남았는데 못 받은" 잘림이라 `PageResult.truncated=true` 로도 표시하고 WARN 을 남기며, 반복은 기간을 줄여도 다시 나오므로 그 구간은 분할하지 않고 받은 행만 저장한 뒤 실패로 기록한다(`ksdRepeatedPages` 는 구간당 1회). 같은 때부터 격리 단위도 좁혔다: 매핑(비숫자 값 등)·저장이 실패한 행만, 예상 못 한 예외는 그 종류만 실패로 기록하고 나머지 행·종류는 계속한다(전엔 한 행이 7종 루프 전체를 중단). **재적재**: `POST /CORP_ACTION`(2015~ 전체) → `POST /ADJUST_FACTOR` → 다음 WEEKLY 가 지표 전체 재계산. 페이지 크기·연속조회 지원 여부는 `KisKsdInfoManualTest` 로 실측(§10).
  ```sql
  -- 잘림 규모 추정: 92일 청크별 행 수에 같은 최댓값이 반복되면 그 값이 (30페이지 × 페이지 크기) 상한
  SELECT action_type, (record_date - DATE '2015-01-01') / 92 AS chunk, COUNT(*) FROM tb_stock_corporate_action GROUP BY 1, 2 ORDER BY 1, 3 DESC;
  ```
- **EGW00201 상시 발생(2026-09-09 로그 `창당 허용 호출 수 하향` 270회 = 3→2 64회 + 2→1 206회, 4시간)**: 재시도가 흡수해 데이터 손실은 없었지만 응답 1건마다 한 단계씩 낮춰 내내 5~10건/초로 돌았다. 적중률이 허용량과 무관하게 호출의 ≈0.3% 로 일정 → 초당 건수가 아니라 200ms 창 시작에 3건이 동시에 나가는 **버스트**가 원인이라는 가설로, 2026-09-12 리미터를 **균등 간격 예약 방식**(`min-interval-ms` 67 ≈ 15건/초)으로 교체하고 적응 하향은 10초 안 3회 이상 몰릴 때만(`burst-threshold`) 간격 ×1.5 로 바꿨다. **검증**: 교체 전후 같은 잡의 run 메타 `rateLimitHits`(Slack 요약 "EGW00201 n회") 비교. 균등 간격에서도 같은 비율이면 가설이 틀린 것이므로 `min-interval-ms` 를 80 으로 올린다(설정만).
- **MV 갱신 시간**: 2026-09-08 실측 `mv_stock_daily_metric` 6,294,938ms(105분, work_mem 4MB + CONCURRENTLY). `kis.derived.work-mem`(기본 512MB, REFRESH 세션에만 SET/RESET)과 `kis.derived.concurrently`(기본 false, 야간은 읽는 쪽이 없음)로 조정한다. work_mem 을 올리자 병렬 해시 조인이 `/dev/shm` 공유 메모리를 잡다 Docker 기본 64MB 에서 `could not resize shared memory segment … No space left on device` 로 실패했다(같은 날 실측) → `kis.derived.max-parallel-workers`(기본 0, 직렬) 로 막았고, PG 컨테이너에 `shm_size: 1g` 를 주면 2~4 로 올려 병렬 스캔을 살릴 수 있다. 그래도 25분(1,509,788ms)이라 같은 날 **테이블 증분 재계산으로 전환**했다: DAILY 는 최근 140일만 다시 계산해 upsert, WEEKLY 가 전체 재계산. 2026-09-09 실측(run 76·77): 전체 재계산 `tb_stock_daily_metric` 1,346,783ms/1,296,491ms(≈22분, 611만 행), MV 고정 비용 `mv_stock_index_metric` ≈150s + `mv_stock_adjust_factor` ≈87s + `mv_stock_sector_daily` ≈50s ≈ 5분(증분이어도 매번). 요청 해석: **본문 없음 = 증분(140일)**, `{"startDate":…}` = 그 날짜부터, `{"force":true}` = 전체 — 09-09 이전엔 본문 없는 호출이 전체로 돌았다(run 77 `metricFrom: ALL`, 수정됨). 경고 임계는 증분 10분·전체 45분(`DerivedMetricRefreshService.WARN_*`). 첫 적재 때 `startDate` 로 돌리면 일봉 백필이 목표일을 지나쳐 받은 앞 구간(≈7.3만 행, 2014-12)이 빠지므로 첫 적재는 `force` 가 맞다(run 77 의 rows 73,007 이 그 구간).
- **지표 증분 3.7분의 정체(2026-09-09 run 78 `EXPLAIN (ANALYZE, BUFFERS)`)**: SELECT 161초 = ① `idx_stock_daily_price_date` 비트맵 인덱스 스캔 33초(6,153 블록을 블록당 5ms 랜덤 읽기 — 백필이 종목별 역순으로 넣어 인덱스 리프가 흩어짐, 순차 읽기는 60MB/s 로 정상) ② 창 함수 6단계 112초(프레임 폭에 비례: 60행 25초·120행 33초·MAX 252행 36초) ③ 나머지 조인·정렬 ≈15초, 여기에 ON CONFLICT 비교 25만 행 ≈58초. ②의 원인은 `double precision` 의 AVG/SUM 에 역전이 함수(moving-aggregate)가 없어 행마다 프레임을 다시 훑는 것(`pg_aggregate.aggminvtransfn` 이 `-`; numeric·bigint 는 있음, MAX 는 전부 없음). numeric 으로 바꾸면 double↔numeric 변환이 문자열 왕복이라 오히려 느렸다(합성 99만 행 22.1초 → 24.9초). 채택: **누적합(UNBOUNDED PRECEDING) − LAG(cum, n)** 으로 이동평균, **21행 블록 MAX × 12 를 GREATEST** 로 52주 고점(252 = 21×12, 정확히 동일) → 같은 데이터 23.5초 → 6.9초, 값 차이 1e-14 이내·NULL 의미 유지. `mv_stock_index_metric` 도 같은 형태로 재정의(**rebuild 필요**). `metric-recompute-days` 140 → 30(ON CONFLICT 비교 25만 → 5.5만 행; 과거 정정은 WEEKLY 가 7일 안에 흡수). 운영 적용:
  ```bash
  psql "$DB" -c "REINDEX INDEX CONCURRENTLY idx_stock_daily_price_date"     # ①: 리프를 키 순서로 다시 배치 → 범위 읽기가 순차로. 온라인, 수 분
  psql -v ON_ERROR_STOP=1 -1 "$DB" -f src/main/resources/db/stock-derived-rebuild.sql -f src/main/resources/db/stock-derived.sql   # 지수 MV 재정의
  # 배포 후 첫 DERIVED_REFRESH(본문 없음)는 계산식이 바뀌어 30일 범위 전 행을 다시 쓰고(마지막 비트 차이), 일요일 WEEKLY 가 611만 행을 한 번 다시 쓴다
  ```
- MV 정의를 바꿨을 때(파생 재구축): `CREATE MATERIALIZED VIEW IF NOT EXISTS` 는 기존 MV 를 바꾸지 못하므로 의존 역순 DROP 후 재생성한다. 한 트랜잭션이라 소비자가 뷰 부재를 보지 않지만 수 분 락이 걸리므로 DAILY 18:30 창 밖에서 실행한다.
  ```bash
  cat src/main/resources/db/stock-derived-rebuild.sql src/main/resources/db/stock-derived.sql | psql -1 "$DATABASE_URL"
  curl -X POST $B/ADJUST_FACTOR    # 계수 재산출·대조. 최신 거래일 adj_close == raw_close 확인
  ```
- 재무 확장 9컬럼(2026-09-08)은 첫 재조회에서 기존 최신 행에 **채워지고 리비전을 올리지 않는다**(핵심 10개가 같고 확장이 전부 NULL 일 때). 채우려면 `POST /FINANCIAL_BACKFILL -d '{"resetCheckpoint":true}'` 또는 다음 WEEKLY.
- 2026-09-08 효력일 상한 도입 이전에 적재된 **미래 유상증자 계수 행**은 효력일에 잘못된 계수(최근 종가 기준)로 켜질 수 있어 1회 수기 삭제한다(다른 유형의 미래 행은 MV 술어로 무해): `DELETE FROM tb_stock_adjust_event WHERE action_type='RIGHTS_ISSUE' AND effective_date > (now() AT TIME ZONE 'Asia/Seoul')::date`.
- **`[주식 수집 미실행]` 알림 대응(2026-09-13)**: 원인이 "이미 실행 중" 이면 `GET /runs?jobType=…&limit=1` 로 RUNNING 이 끝나길 기다렸다가 `POST /{jobType}` 로 보충, "KIS_APP_KEY" 면 환경변수 확인 후 재기동. DAILY 는 다음 날 100건 윈도우로 가격·수급이 자동 복구되지만 **VALUATION 은 당일만 제공되므로 그날 안에(15:30 이후) `POST /DAILY {"force":true}`** 로 보충한다. 자정이 지났으면 본문 `{"endDate":"YYYY-MM-DD"}` 로 기준일을 지정한다 — 이때 VALUATION 은 SKIPPED(그날 스냅샷은 영구 결손, 다른 날짜로 저장하지 않는다).
- **단계 결손 알림 대응(2026-09-13)**: run `metadata_json.steps[]` 의 FAILED(또는 failures 가 processed 에 비해 큰) 단계만 단독 잡으로 재실행한다 — INDEX→`INDEX_BACKFILL`, PRICE→다음 DAILY 자동(2일 이상은 `reload`), VALUATION→`VALUATION`(당일 한정), INVESTOR→`INVESTOR_BACKFILL`, MARKET_INVESTOR→`MARKET_INVESTOR_BACKFILL`, ETF_NAV→`ETF_NAV_BACKFILL`, STATS→`MARKET_STAT`, CA_HINT→다음 DAILY, VALIDATE→`VALIDATE`, DERIVED→`DERIVED_REFRESH`(본문 없음=증분), WEEKLY 의 DERIVED_FULL→`DERIVED_REFRESH {"force":true}`. 같은 단계가 매일 실패하면 원인은 코드·경로(예: 시장별 투자자 경로 추정값 §10)이므로 억제 장치 없이 매일 온다.

## 10. 실측이 필요한 항목 (실전 키 필요, 코드가 가정한 값)

| 항목 | 가정 | 확인 방법 |
|---|---|---|
| 일봉 소급 한계 | **확인됨(2026-09-08)** — 2,720종목 전부 DONE·EXHAUSTED 0, 최소 2014-10-27 (2015 이전까지 제공) | `PRICE_BACKFILL` 체크포인트 summary |
| 상폐 종목 조회 가능 여부 | **확인됨(2026-09-07)** — 동양생명 082640 에 `lstg_abol_dt=20260831` 이 옴. 단, 응답 `pdno` 는 12자 상품번호(`00000A082640`)라 ticker 로 쓰면 varchar(10) 초과 → 요청 종목코드를 키로 쓰도록 수정. `pdno` 가 요청 코드로 끝나지 않으면 run metadata `pdnoMismatch` 에 센다 | `POST /STOCK_INFO {"tickers":["<상폐코드>"]}` → `is_active=false` 행이 6자 ticker 로 생성되는지 |
| 수정주가 모드 거래량 보정 | 미정 | `ADJUST_FACTOR` run metadata `verification` 의 volume 오차 |
| 투자자 일별 소급 깊이·페이징 | 호출당 30건(일부 60건) 확인. 2026-09-08 실측은 API 한계가 아니라 `max-windows=40` 상한(2021-10-13/14·2016-11-22/23 두 클러스터)에서 멈춘 것 → 120 으로 올려 재실행 | 재실행 후 `EXHAUSTED` 의 `earliest_loaded` 분포 (PAUSED 가 남으면 재트리거) |
| 투자자·재무 금액 단위 | **확인됨(2026-10-14/15)** — 종목·시장별 투자자 대금 모두 KIS 백만원 → 저장 시 ×1e6 원(§13·§14). 시장별 수량은 천주 그대로. 재무는 **억원** 그대로(2026-10-16 정정 — 삼성전자 202512 매출 3,336,059 = 333.6조, 백만원이면 3.3조. 주석 migrate `20261016_09`) | 종목: 삼성전자 10/13 외국인 -1,387,781 ↔ -1조3878억. 시장: KOSPI 10/13 외국인 -4,578,915 ↔ 뉴스 -4조5128억 |
| 시가총액 `hts_avls` | 억원 → ×1e8 | `tb_stock_valuation_daily.market_cap` 대조 |
| 마스터 `lstn_stcn` | **확인됨(2026-10-16)** — 천주(삼성전자 5,846,278 ↔ VALUATION 5,846,278,608 주). 천주 저장을 유지하고 주석만 정정(migrate `20261016_06`), 주 단위 정본은 `tb_stock_valuation_daily.listed_shares`. `capital` 도 헤더 표기(백만원)와 달리 원. 상폐 미지 종목의 `lstg_stqt`(주 추정)는 단위 혼재를 막기 위해 넣지 않는다 | migrate 06 끝의 "천주 가정 위반 행" SQL 이 0행 |
| 예탁원 배정율 단위 | **확인됨(2026-10-16)** — 무상·유상 `fix_rate` 는 %(디바이스 187870 무상증자 100 = 1주당 1주, 권리락일 04-28 원주가 38,300→20,600). 주당 100주로 읽어 계수 0.0099 가 저장됐던 결함을 `CorporateActionMapper.percentToRatio`(÷100)·`AdjustFactorCalculator.MAX_ISSUE_RATIO`(20)·효력일 전후 원주가 검산(`AdjustFactorService.plausible`, 1.5배 밴드 — 분할·병합·감자는 2.6배, §7)으로 막고 migrate `20261016_03` 로 기존 행 보정. 감자 `reduce_cap_rate` 는 **미확정** | 감자: `SELECT e.ticker, e.effective_date, e.price_factor, (SELECT close_price FROM tb_stock_daily_price p WHERE p.ticker=e.ticker AND p.trade_date>=e.effective_date ORDER BY trade_date LIMIT 1) / NULLIF((SELECT close_price FROM tb_stock_daily_price p WHERE p.ticker=e.ticker AND p.trade_date<e.effective_date ORDER BY trade_date DESC LIMIT 1),0) AS observed FROM tb_stock_adjust_event e WHERE e.action_type='CAPITAL_REDUCTION' AND e.effective_date<=CURRENT_DATE` 로 observed/price_factor 가 1 근처인지 |
| 수정계수 KIS 대조 창 | `verify()` 는 420일을 요청해도 KIS 가 최신 100캔들만 줘서 효력일이 ≈100거래일보다 오래된 이벤트는 비교 구간이 전부 효력일 이후 → 오차 0 → `verified=true` 로 **오판**할 수 있다(디바이스는 표본 20에 안 들어 false 로 남았을 뿐). 효력일 검산이 1차 방어선 | 후속: 표본을 "효력일 ≤ 오늘인 미검증 이벤트 보유 종목" 으로, 창을 [eff−60일, min(today, eff+80일)] 로 잡아 효력일을 걸치게 |
| ksdinfo 연속조회 | CTS 승계 없이 tr_cont=N. **2026-09-09 실측: 전 종목 92일 청크가 30페이지 상한에 걸려 잘림(94회)** → 잘리면 기간 분할(상한 100). 페이지 크기·"같은 페이지 반복" 여부는 미확인 | `KisKsdInfoManualTest`(배당 2024Q1 3페이지 + 005930 2015~) 로그 → run 메타 `ksdRepeatedPages` 가 0 이 아니면 종목별 조회로 전환 필요 |
| 해외 코드 `FX@KRW`, `SOX`, AMS 거래소 ETF | **확인됨(2026-09-08)** — yml 29심볼 전부 적재(82,805행, 2014-09~) | 심볼별 행 수가 극단적으로 적은 것만 재확인 |
| 재무 API 파라미터 대소문자 | **확인됨(2026-09-08)** — 손익·대차·재무비율 3종 116K행·2,565종목·2004~ 적재 | — |
| 재무 성장성·수익성·안정성 3종 필드명 | data.csv column_mapping 그대로(`bsop_prfi_inrt`, `cptl_ntin_rate`, `crnt_rate` 등) | `FINANCIAL_BACKFILL {"tickers":["005930"],"resetCheckpoint":true}` 후 `raw_json` 키·9컬럼 값 확인 |
| ETF NAV (FHPST02440200) | output 단일 리스트, 100건/호출, 괴리율 부호·NAV 소수 4자리 가정. **2026-09-09 실측: 265690 에서 등락률/괴리율이 10^4 이상으로 와 NUMERIC(8,4) overflow → 12,4 로 확장(migrate 20260912_01). |값| ≥ 10000 은 NAV 없음으로 해석** | `KisEtfNavManualTest`(069500) → `ETF_NAV_BACKFILL` 체크포인트 EXHAUSTED 분포. 265690 의 튀는 컬럼 확인: `SELECT trade_date, nav, change_rate, nav_change_rate, disparity_rate FROM tb_stock_etf_nav_daily WHERE ticker='265690' AND (abs(disparity_rate)>=10000 OR abs(change_rate)>=10000 OR abs(nav_change_rate)>=10000)` |
| 시장별 투자자 (FHPTJ04040000) | 경로 `inquire-investor-daily-by-market`(예제 디렉터리명 추정), `FID_INPUT_ISCD`=종합지수코드·`_1`=KSP/KSQ·`_2`=종합지수코드, 호출당 1회(응답 ≈300일, DAILY 도 전량 upsert), **확인됨(2026-10-15)** 금액 백만원·수량 천주 (KOSPI 10/13 외국인 -4,578,915 ↔ 뉴스 -4조5128억, 종목 합계 비 0.99~1.00). 저장은 원·천주(§14) | **백필 전 필수** `KisMarketInvestorManualTest`: KSP 와 KSQ 응답이 다른지, 0001 vs 1001, 응답 일수, HTS 0404 단위 대조 |
| theme_code.mst 레이아웃 | 앞 3자 테마코드 + 가변 테마명 + 줄 끝 10자 종목코드(6자 또는 A 접두) | `KisThemeFileManualTest`(@Disabled 해제, 키 불필요) 히스토그램 → `THEME_TICKER_WIDTH`·`ThemeCodeRecord.ticker()` 확정 |
| EGW00133 등 토큰 오류 코드 | `KisErrorCode` 추정값 | `tb_stock_kis_api_failure.kis_msg_cd` |

## 11. 테스트

```bash
# colima 소켓 (testcontainers-colima-socket 메모)
export DOCKER_HOST=unix:///Users/nwkim/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew test --tests "kr.hvy.blog.modules.stock.*"          # 단위 + PG 18 컨테이너(DDL·MV·upsert)
KIS_APP_KEY=… KIS_APP_SECRET=… ./gradlew test --tests "kr.hvy.blog.modules.stock.client.KisDailyChartManualTest"   # 실전 스모크
```

H2 로는 `ON CONFLICT`·부분 유니크·MV 가 검증되지 않으므로 PG 컨테이너 테스트(`*PgTest`)가 스키마 변경의 안전망이다.

## 12. 승인 계획 대비 변경점

- 관리자 경로 `/api/stock/admin/collect` (SecurityConfig `/api/*/admin/**` 는 단일 세그먼트).
- 마스터 고정폭은 공식 C 헤더 기준 KOSPI 227자 70필드 / KOSDAQ 221자 64필드(계획의 65/62 는 근사치).
- 예탁원 `stock_split` API 는 없고 `rev_split`(액면교체)이 분할·병합을 모두 담는다.
- 투자자 일별은 FHPTJ04160001 하나로 백필·증분을 모두 처리(FHKST01010900 미사용).
- 재무는 6종(손익·대차·재무비율·성장성·수익성·안정성)을 호출한다(2026-09-08 확장, 종목당 12호출). 동명 필드 `grs`·`lblt_rate` 는 전문 API(성장성·안정성) 값. `profit_growth` 는 순이익 증가율(ntin_inrt)이고 영업이익 증가율은 `operating_profit_growth`. 기존 행의 새 컬럼은 첫 재조회에서 리비전 없이 채워진다. **연간(Y)은 결산월 행만**(2026-10-16): KIS 연간 응답은 진행 중 회계연도의 최근 중간기간(12월 결산 202606)을 끝에 붙여 주므로 `FinancialRowMapper.keepAnnual` 이 버린다(결산월 변경 전 옛 회계연도는 보존). 분기(Q) 손익은 회계연도 누적(YTD). 비율 0.00 은 KIS 공란이라 NULL(차입금 의존도만 무차입 0 이 실제 값이라 0 유지). 기존 행 정리는 migrate `20261016_08`(배포 직전, 사이에 FINANCIAL_BACKFILL·WEEKLY 금지).
- P1 통계는 깊은 소급이 없어 BACKFILL_ALL 에서는 최근 창 1회, DAILY 에서 매일 누적(`kis.stats.enabled` 기본 true, 2026-09-08 부터).
- ETF NAV(계획 P1 #18)는 2026-09-08 구현. ETN 은 마스터 ticker 가 `Q` 접두 7자라 `BackfillRequest.TICKER`·KIS 종목코드 형식과 맞지 않아 제외(필요 시 코드 정규화 후 EN 그룹 추가).
- 시장별 투자자(계획 P2)는 2026-09-08 구현. 기준일 1회 호출·연속조회 없음이라 날짜 창 페이저 대신 0001 영업일 집합을 역순으로 돈다(휴장일 빈 응답을 소급 한계로 오판하지 않기 위해). 경로·파라미터 의미·금액 단위는 실측 항목(§10).
- 파생 MV 갱신은 `kis.derived.work-mem`(REFRESH 세션 한정 SET) 과 `kis.derived.concurrently`(기본 false) 로 제어한다. CONCURRENTLY 고정이던 것을 설정으로 뺐다(2026-09-08, 105분 실측).
- 종목 일별 지표 `mv_stock_daily_metric` 은 테이블 `tb_stock_daily_metric` 로 전환(2026-09-08, 전체 재계산 25분 실측). 외부 SQL 에서 MV 이름을 쓰고 있었다면 테이블명으로 바꾼다. 계산식은 그대로이며 `DerivedViewRefresher.DAILY_METRIC_UPSERT_SQL` 이 단일 출처.
- 테마 매핑(계획 P2)은 2026-09-08 구현. 테마명 마스터 테이블을 두지 않고 `tb_stock_sector_map.sector_name` 에 보관한다(`tb_stock_index_master` 에 넣으면 INDEX_BACKFILL 대상으로 새어 나감). 줄 끝 10자 종목코드의 체계(6자/A 접두/기타)는 `KisThemeFileManualTest` 로 실측 후 `ThemeCodeRecord.ticker()` 규칙 확정.
- 실시간 웹소켓·Python 분석 환경은 범위 밖(계획대로). `KisMarketDataPort` 가 확장 경계.
- 연속조회 페이지네이터는 상한 도달을 `PageResult.truncated` 로 돌려주고 스스로 WARN 하지 않는다(2026-09-12). 의도된 창(휴장일·투자자)과 잘림(예탁원)을 호출부만 구분할 수 있기 때문. 예탁원은 잘리면 기간 분할, `KsdInfoPage.repeated` 는 연속조회 미지원 신호.
- **미구현 점검(2026-09-13, 스케줄러 활성화 전 전수 대조)**: 잡 구현체 21개 = `CollectJobType` 21개, TODO·스텁·빈 구현 0건, `KisProperties` 미사용 필드 0건. 진짜 미구현은 **국내 섹터↔미국 참조 사슬 1건** — `stock-seed.sql` 의 `tb_stock_global_sector_map` 은 `tb_stock_sector_map` 에 `source='CUSTOM'` 행(SEMICON·AI_DC 등 커스텀 섹터 소속)이 있어야 의미가 있는데 그 행을 만드는 코드·API·`SectorMapRow` 상수가 없고 글로벌 맵을 읽는 코드도 없다(소속 원천을 THEME→CUSTOM 매핑표로 둘지 수기 API 로 둘지 결정 필요). 계획이 범위 밖으로 둔 것: 분봉, 실시간 웹소켓, VIX·WTI·미국 10년물. 기능 영향 없는 위생: `CorporateActionMapper.mapOne` 의 switch 문(식으로 바꾸면 완전성 검사), `CorporateActionSource.MANUAL` 데드 상수(`AdjustFactorService` 는 KSD 만 조회), 소비자 없는 `vw_stock_market_calendar`·`vw_stock_universe_daily`. 통계·재무·ETF NAV·시장별 투자자·해외·THEME·마스터 이력은 외부 분석용 원천으로 저장만 하며 파생 지표 원천은 6개(일봉·계수·투자자·밸류·지수·KRX 섹터)다.

## 13. 관리자 화면 (blog-nextjs `/admin/quant`, 2026-09-20)

Slack·psql·curl 로만 하던 운영을 화면으로 옮긴다. 화면은 **기존 관리자 REST(§3)를 그대로 호출**하고, 백엔드는 연결 고리 3건만 추가했다(아래 "신설 엔드포인트").

| 화면 | 경로 | 내용 |
|---|---|---|
| 운영 현황 | `/admin/quant` | 오늘 파이프라인(DAILY `steps[]` 스트립) · 실행 중/최근 실패 · AI 판단 게이트 · 스케줄러 "지금 실행" · KIS 토큰 |
| 수집 | `/admin/quant/collect` | 실행 이력(필터·상세·취소·재실행·실패 단계 재실행) · 수동 실행(`BackfillRequest` 폼) · 체크포인트(attemptCount) |
| AI 판단 | `/admin/quant/advisor` | 실행 이력 · 판단 이력 · KPI · 가중치·교훈 (stock-advisor.md §13) |

**스케줄러 "지금 실행" ↔ 잡 매핑** (`GET /api/stats/admin/health` 의 `schedulers[].manualTrigger`, 정본 `SchedulerCatalog`): stock-master → `MASTER` 뒤 `HOLIDAY` 순차, stock-daily → `DAILY`, stock-overseas → `OVERSEAS_DAILY`, stock-macro → `MACRO`, stock-eventfeed am/pm → `NEWS`(같은 잡이라 한 버튼), stock-weekly → `WEEKLY`. body 없이 `POST /{jobType}` 하므로 스케줄러와 같은 인자(오늘 기준)다. `enabled=false` 인 스케줄러(2026-09-20 현재 macro·eventfeed)도 잡은 수동 실행할 수 있다 — 오케스트레이터는 스케줄러와 무관하다. 스케줄러 본문이 부르는 잡을 바꾸면 `SchedulerCatalog` 의 매핑도 같이 바꾼다(`SchedulerCatalogManualTriggerTest` 는 enum 존재만 검증한다).

**재시도의 의미** — 별도 API 가 없다:
- **같은 `jobType` 재POST = 체크포인트 이어받기.** `tb_stock_collect_checkpoint` 커서부터 재개하고, `resetCheckpoint=true` 면 처음부터. attempt 5 초과 종목은 reset 없이는 영구 제외(§9).
- **종료 run "재실행"**: run `metadata` 의 startDate/endDate/tickerFrom/tickerTo/indexCodes/force 를 복원해 같은 잡을 POST 한다. `tickers` 는 metadata 에 20개까지만 남으므로(`BackfillRequest.toMetadata`) 그보다 많으면 수동 실행 탭에서 다시 지정한다. DAILY 는 `MarketClock.today()` 기준으로 돌기 때문에 어제 실패한 DAILY 를 오늘 재실행하면 오늘 기준 증분이다.
- **실패 단계 재실행**: §9 "단계 결손 알림 대응" 의 단계→잡 표를 따른다. INDEX·PRICE·CA_HINT 는 개별 재실행 대상이 아니다(다음 DAILY 자동 복구, 2일 이상 결손만 `POST /reload`). VALUATION 은 당일 한정.
- **취소**: `POST /runs/{id}/cancel` — 협조적, 다음 종목/단계 경계에서 멈추고 저장된 데이터는 남는다.

**신설 엔드포인트(2026-09-20, 전부 additive — 구 프론트와 호환)**
- `GET /runs?jobType=&status=&from=&to=&limit=` — `status`(`CollectStatus`)·기간(ISO date, `startedAt` 기준 **KST 날짜 양끝 포함**) 선택 필터. JPA `Specification` 조합이라 null 조건은 SQL 에 나타나지 않는다(`@Convert` enum 에 JPQL `:p IS NULL OR …` 을 걸면 PG 만 바인딩 타입을 거부하고 H2 는 통과시켜 테스트가 못 잡는다).
- `GET /runs/{runId}` · `POST /runs/{runId}/cancel` 의 없는 run 은 **404 + `ApiResponse FAIL`**(컨트롤러 지역 핸들러, Slack 미발송). 이전엔 전역 핸들러로 가서 500 + `#hvy-error` 였다.
- `GET /api/stats/admin/health` → `schedulers[].manualTrigger{module: STOCK|ADVISOR, jobTypes[]}`. 수동 실행 대상이 아닌 잡(공인 IP·핫딜·로그 정리·Jira·Claude)은 null.
- `GET /api/advisor/admin/gate?baseDate=` — ADVISE 게이트 판정(stock-advisor.md §13).

검증: `StockCollectAdminRunsFilterIntegrationTest`(H2, KST 경계·404)·`SchedulerCatalogManualTriggerTest`. 배포 후 prod health 응답에 `manualTrigger` 가 실리는지, 기존 `/admin` 대시보드 스케줄러 표가 그대로 렌더되는지, `#hvy-error` 에 새 400/404 알림이 늘지 않는지 24시간 관찰.

## 13. 종목 수급 금액 복구 (2026-10-14)

`StockRowMapper.toInvestorRows`는 FHPTJ04160001 금액(백만원)을 정확히 1,000,000배 하여 원으로 저장한다. 정수 범위 초과·원 미만 소수는 수집 실패다. 수량은 주 단위를 유지한다. 기타는 `etc_ntby_tr_pbmn` 우선이며, 없으면 기타법인·기타단체가 모두 있을 때만 합산한다. 금액 `NULL`은 결측, `0`은 실제 0이다.

`StockInvestorWriter`는 버전 컬럼 없이 `Long`·nullable 금액을 저장한다. MCP INVESTOR 조회·최신일과 종목·업종 파생 집계에는 버전 필터가 없다. 파생 합계는 비결측 값의 부분 합계이며 전부 결측이면 NULL이다. 시장별 수급 API와 기존 advisor 판단·픽·성과는 보존한다.

전체 복구는 [종목 수급 전체 백필](stock-investor-backfill.md)의 **중지 → 백업 → 수급만 초기화 → 배포 → 표본 → 전체 재수집 → 파생 갱신 → 조회 재개** 절차를 따른다. 백필 중 조회를 재개하지 않으며 복구하지 못한 과거 행은 백업에만 남긴다. 이번 코드 변경에서는 운영 백필을 실행하지 않는다.

## 14. 시장별 수급 금액 단위 정규화 (2026-10-15)

`StockRowMapper.toMarketInvestorRows`는 FHPTJ04040000 대금(백만원)을 정확히 1,000,000배 하여 원으로 저장한다. 정수 범위 초과·원 미만 소수는 해당 시장의 수집 실패(`recordFailure`)다. 수량은 KIS 원천 단위인 천주를 그대로 둔다(소비자 없음). 금액 `NULL`은 결측, `0`은 실제 0이다.

근거: KOSPI 2026-10-13 KIS 원본 `frgn_ntby_tr_pbmn=-4578915` ↔ 마감시황 외국인 -4조 5,128억(백만원), 종목 테이블(원) KOSPI 합계 ÷ (시장값 × 1e6) = 0.99~1.00, `frgn_ntby_qty=-4383` vs 삼성전자 한 종목 -5,943,474주(천주). 원본 조회는 `scripts/query-market-investor-daily.sh`.

영향: 그동안 `MarketToolkit.eok()`(원 ÷ 1e8)이 백만원 값을 받아 marketOverview 시장 수급이 전부 0이었고, advice 프롬프트 `market.flow`("금액(원)")에는 백만원 값이 원으로 들어갔다. 소비자(`MarketFeatureService` 5일 합·`MarketToolkit` 억원 표시·프롬프트)는 변경 없이 데이터가 원이 되면서 정확해진다. `flowProvisional=true`는 고정 라벨이며 원인이 아니다.

기존 행은 UPDATE 마이그레이션 없이 `MARKET_INVESTOR_BACKFILL {"resetCheckpoint":true}` 재수집으로 보정한다. DAILY `collectRecent`도 응답 ≈300일을 통째로 upsert 하므로 배포 후 첫 수집에서 최근 구간이 즉시 원이 되고, 5일 합산에 단위가 섞이지 않는다. 컬럼 COMMENT(원/천주)는 `migrate/20261015_01_market_investor_unit_comments.sql`로 운영 DB에 적용한다(`stock://catalog`가 라이브로 읽음). 절차는 [시장별 수급 단위 정규화](market-investor-normalization.md).
