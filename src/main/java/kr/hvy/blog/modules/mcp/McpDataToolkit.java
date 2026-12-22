package kr.hvy.blog.modules.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.MetricColumn;
import kr.hvy.blog.modules.advisor.domain.code.ScreenOp;
import kr.hvy.blog.modules.advisor.application.service.AdvisorKpiService;
import kr.hvy.blog.modules.advisor.application.service.RegimeIcService;
import kr.hvy.blog.modules.advisor.application.service.SignalWeightMath;
import kr.hvy.blog.modules.advisor.repository.jdbc.*;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "mcp.enabled", havingValue = "true")
public class McpDataToolkit {
  private final McpReadService reader;
  private final AdviceWriter advices;
  private final ScoreWriter scores;
  private final MorningCheckWriter morning;
  private final IntradayCheckWriter intraday;
  private final PickNoteRepository notes;
  private final SignalIcWriter ic;
  private final AdvisorProperties properties;
  private final AdvisorKpiService kpi;
  private final WeightSetRepository weightSets;
  private final StockLookupReader lookup;
  private final RegimeIcService regimeIc;

  /** screenStocks 필터 수 상한·종목 수 상한 */
  static final int SCREEN_MAX_FILTERS = 5;
  static final int SCREEN_MAX = 50;
  /** signalIc groupBy=regime 의 window 상한(IC 기준일 수, 약 10년) */
  static final int REGIME_MAX_WINDOW = 2500;

  /** screenStocks 필터 인자: column 은 metricTopN 과 같은 허용 컬럼, op 는 GTE|GT|LTE|LT(또는 >= > <= <), value 는 컬럼 단위 그대로 */
  public record ScreenFilterArg(
      @ToolParam(description = "지표 컬럼: ret_1d, ret_5d, ret_20d, ret_60d, ret_120d, dist_ma20, dist_ma60, dist_high_52w, tv_ratio_5_60, foreign_net_5d, institution_net_5d") String column,
      @ToolParam(description = "비교 연산자: GTE(>=), GT(>), LTE(<=), LT(<)") String op,
      @ToolParam(description = "기준값. 수익률·이격·비율은 소수(0.03 = 3%), 순매수는 원") double value) {
  }

  @Tool(name = "screenStocks", description = "다중 조건 스크리닝(metricTopN 과 같은 유니버스: 주권·활성·시총 1,000억·거래대금 10억 이상). filters 를 전부 만족하는 종목을 sort 컬럼 순으로 "
      + "최대 limit(기본 20, 최대 50)개. '거래대금 5/60 비율 3배 이상이면서 20일 수익률 3% 미만' 같은 질문용 — filters=[{column:tv_ratio_5_60,op:GTE,value:3},{column:ret_20d,op:LT,value:0.03}]. "
      + "값 단위는 컬럼 단위 그대로(수익률·이격·비율은 소수, 순매수는 원 — 억원 환산 없음). matched 는 조건 만족 총수, truncated 는 limit 에 잘렸는지. asOf 생략 시 마지막 지표일.")
  public Map<String, Object> screenStocks(
      @ToolParam(description = "필터 목록(1~5개, AND)") List<ScreenFilterArg> filters,
      @ToolParam(description = "정렬 컬럼(허용 컬럼 중 하나, 예: ret_20d)") String sort,
      @ToolParam(required = false, description = "desc(기본) 또는 asc") String order,
      @ToolParam(required = false, description = "KOSPI 또는 KOSDAQ, 생략하면 양시장") String market,
      @ToolParam(required = false, description = "종목 수 1~50 (기본 20)") Integer limit,
      @ToolParam(required = false, description = "기준 거래일 yyyy-MM-dd, 생략·미래면 마지막 지표일") String asOf) {
    if (filters == null || filters.isEmpty() || filters.size() > SCREEN_MAX_FILTERS) {
      throw new IllegalArgumentException("filters 는 1~" + SCREEN_MAX_FILTERS + "개");
    }
    MetricColumn sortColumn = MetricColumn.parse(sort).orElseThrow(() -> new IllegalArgumentException("지원하지 않는 정렬 컬럼 '" + sort + "'. 허용: " + MetricColumn.allowedList()));
    List<StockLookupReader.ScreenFilter> parsed = new ArrayList<>();
    for (ScreenFilterArg f : filters) {
      MetricColumn column = MetricColumn.parse(f.column()).orElseThrow(() -> new IllegalArgumentException("지원하지 않는 컬럼 '" + f.column() + "'. 허용: " + MetricColumn.allowedList()));
      ScreenOp op = ScreenOp.parse(f.op()).orElseThrow(() -> new IllegalArgumentException("지원하지 않는 연산자 '" + f.op() + "'. 허용: " + ScreenOp.allowedList()));
      if (!Double.isFinite(f.value())) throw new IllegalArgumentException("value 는 유한한 숫자");
      parsed.add(new StockLookupReader.ScreenFilter(column, op, f.value()));
    }
    String mkt = market == null || market.isBlank() ? null : market.trim().toUpperCase();
    if (mkt != null && !mkt.equals("KOSPI") && !mkt.equals("KOSDAQ")) throw new IllegalArgumentException("market 은 KOSPI 또는 KOSDAQ");
    boolean descending = order == null || !order.trim().equalsIgnoreCase("asc");
    int n = limit == null || limit <= 0 ? 20 : Math.min(limit, SCREEN_MAX);
    var date = lookup.latestMetricDate(McpReadService.end(asOf));
    if (date.isEmpty()) return Map.of("error", "no_data", "message", "지표가 없습니다");
    StockLookupReader.ScreenResult result = lookup.screen(parsed, sortColumn, descending, mkt, n, date.get());
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("asOf", date.get().toString());
    m.put("filters", parsed.stream().map(f -> Map.of("column", f.column().getColumn(), "op", f.op().name(), "value", f.value())).toList());
    m.put("sort", sortColumn.getColumn());
    m.put("order", descending ? "desc" : "asc");
    if (mkt != null) m.put("market", mkt);
    m.put("matched", result.matched());
    m.put("n", result.rows().size());
    m.put("truncated", result.matched() > result.rows().size());
    Map<String, String> units = new LinkedHashMap<>();
    units.put(sortColumn.getColumn(), unit(sortColumn));
    parsed.forEach(f -> units.put(f.column().getColumn(), unit(f.column())));
    m.put("units", units);
    m.put("items", result.rows().stream().map(r -> {
      Map<String, Object> x = new LinkedHashMap<>();
      x.put("tk", r.ticker());
      x.put("nm", r.name());
      x.put("mkt", r.market());
      x.put("v", r.values());
      return x;
    }).toList());
    return m;
  }

  /** 지표 컬럼 단위 표기: 순매수 금액은 원, 나머지(수익률·이격·비율)는 소수 비율 */
  private static String unit(MetricColumn column) {
    return column == MetricColumn.FOREIGN_NET_5D || column == MetricColumn.INSTITUTION_NET_5D ? "원" : "비율";
  }

  @Tool(description = "종목 마스터. 현재 상태이며 과거 상태를 보증하지 않는다. 먼저 resolveStock으로 확인한 ticker 사용.")
  public Map<String, Object> stockMaster(String ticker) { return reader.master(ticker); }

  @Tool(description = "종목 시계열. type: PRICE(수정주가), RAW_PRICE(원주가), METRIC, VALUATION, INVESTOR, MARKET_STAT, ETF_NAV(원가격), MASTER_HISTORY, ADJUST_EVENT. 기간 기본 최근 90일, limit 기본 50 최대 250. nextCursor를 같은 필터로 전달.")
  public Map<String, Object> stockSeries(String ticker, String type,
      @ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.series(true, type, ticker, from, to, null, limit, cursor);
  }
  @Tool(description = "재무 이력. available_from 및 first_seen_at KST 날짜가 asOf 이하인 행만, 최신 available_from 순(내림차순)으로 제공. limit 기본 50 최대 250. 금액·비율 단위는 stock://guide 확인.")
  public Map<String, Object> stockFinancials(String ticker, @ToolParam(required = false) String asOf,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.financials(ticker, asOf, limit, cursor);
  }
  @Tool(description = "기업행사 이력. effective_date 내림차순(최신순). from 생략 시 전체 이력, limit 기본 50 최대 250.")
  public Map<String, Object> stockCorporateActions(String ticker, @ToolParam(required = false) String from,
      @ToolParam(required = false) String to, @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.actions(ticker, from, to, limit, cursor);
  }
  @Tool(description = "기준일에 유효한 종목 섹터. 과거 구성 복원은 근사값이며 stock://guide 확인.")
  public Map<String, Object> stockSectors(String ticker, @ToolParam(required = false) String asOf,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.sectors(ticker, asOf, limit, cursor);
  }
  @Tool(description = "시장 시계열. type: INDEX, INDEX_METRIC, BREADTH, MARKET_INVESTOR, SECTOR, GLOBAL, MACRO, EVENT. code는 stock://catalog 확인. EVENT source 기본 LIVE, BACKFILL 명시 가능. MACRO 게시 지연 적용. 기간 기본 90일, limit 50 최대 250.")
  public Map<String, Object> marketSeries(String type, String code, @ToolParam(required = false) String from,
      @ToolParam(required = false) String to, @ToolParam(required = false) String source,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.series(false, type, code, from, to, source, limit, cursor);
  }
  @Tool(description = "저장된 advice 목록. kind 기본 DAILY, variant 기본 LIVE(그 밖 QUANT_TOPN·QUANT_TOPN_BROAD·LLM_NOMEM·LLM_NONEWS·LLM_TOOLS·LLM_AA·LLM_V12). 기간 기본 최근 90일. "
      + "limit 기본 50 최대 250, 날짜·고유키 순 페이지. "
      + "기본 summary=true 는 헤더 컬럼만(+pick_count, 0=관망)이고 summary=false 는 32컬럼 전체(trend/outlook/regime/guard/diff JSON 포함, 1건 ≈10KB). 상세는 adviceDetail. "
      + "LLM_TOOLS(2026-12-21~, 도구 제외 판단 섀도)의 픽은 남긴 후보 전부이고 뺀 후보는 diff_json.drop 이다. "
      + "LLM_AA(2026-12-22~)는 LIVE 와 같은 입력·프롬프트(advice-v11)의 재실행, LLM_V12(2026-12-22~)는 같은 입력에 advice-v12 프롬프트이며 비교 실험이 켜진 기간에만 있다. "
      + "LIVE guard_json.evidence 는 근거 비율(기록 전용), guard_json.incomplete 가 있으면 빈 판단이라 관망으로 바꾼 날이다(2026-12-21~). "
      + "guard_json.cited 는 인용 판정 건수(2026-12-22~, 기록 전용)이며 LIVE 의 unknown·ambiguous 는 위조율이 아니다.")
  public Map<String, Object> listAdvices(@ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) String kind, @ToolParam(required = false) String variant,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor,
      @ToolParam(required = false, description = "기본 true(헤더만). false 면 전체 컬럼") Boolean summary) {
    return reader.advices(from, to, kind, variant, limit, cursor, summary == null || summary);
  }
  @Tool(description = "advice ID 상세: 후보·픽·근거·점검·채점·노트. 0픽은 관망, 빈 채점은 아직 미채점. 프롬프트 원문은 제공하지 않는다. "
      + "callScores 의 INDEX 는 기준일 종가→청산일 종가, INDEX_OPEN(2026-12-22~)은 진입일 시가→청산일 종가다 — 같은 예측을 두 구간으로 채점한 것이라 합산·중복 집계하지 않는다(기존 적중률·Brier 는 INDEX 기준).")
  public McpAdviceDetail adviceDetail(long adviceId) {
    var header = advices.findById(adviceId).orElseThrow(() -> new NoSuchElementException("판단이 없습니다"));
    return new McpAdviceDetail(McpAdviceHeader.from(header), advices.candidates(adviceId), advices.picks(adviceId), scores.candidateScores(adviceId),
        scores.callScores(adviceId), intraday.findByAdvice(adviceId), morning.findByAdvice(adviceId).orElse(null), notes.findByAdvice(adviceId));
  }
  @Tool(description = "advice ID의 채점. horizon 생략 시 그 판단 종류의 설정 호라이즌. 비어 있으면 미채점. "
      + "candidateScores 의 benchEqRet·excessEqRet 는 KOSPI200 구성 종목 중앙값(동일가중 벤치) 대비로 2026-12-21~ 채점분만 있고 그 전 행은 null 이다. "
      + "callScores 의 INDEX 는 기준일 종가→청산일 종가, INDEX_OPEN(2026-12-22~)은 진입일 시가→청산일 종가다 — 같은 예측을 두 구간으로 채점한 것이라 합산·중복 집계하지 않는다(기존 적중률·Brier 는 INDEX 기준).")
  public Map<String, Object> adviceScores(long adviceId, @ToolParam(required = false) Integer horizon) {
    var header = advices.findById(adviceId).orElseThrow(() -> new NoSuchElementException("판단이 없습니다"));
    int h = horizon == null ? properties.horizonOf(header.adviceKind()).orElseThrow(() -> new IllegalArgumentException("설정에 없는 호라이즌")) : requireHorizon(horizon);
    return Map.of("adviceId", adviceId, "horizonDays", h,
        "candidateScores", scores.candidateScores(adviceId).stream().filter(r -> r.horizonDays() == h).toList(),
        "callScores", scores.callScores(adviceId).stream().filter(r -> r.horizonDays() == h).toList());
  }
  @Tool(description = "시그널 IC 통계. 기존 호라이즌별 ic-window 및 n_eff 계산. asOf 이하 거래일 window(기본 설정, 최대 250). "
      + "groupBy=regime 이면 기준일 국면(KOSPI 규칙 추세 BULL/SIDEWAYS/BEAR × 변동성 LOW/NORMAL/HIGH, 판정 불가 UNKNOWN)별 IC 평균·se·t·일수다(측정 전용, 점수에 반영 안 함): "
      + "regimeIc.byRegime(추세×변동성)·byTrend(추세만, vol=ALL)·overall(전체)과 칸별 기준일 수·에피소드 수(regimeDays·trendDays). "
      + "기간은 asOf 이하 IC 기준일 전체(ic.backfill-from 부터)이고 window 를 주면 최근 window 개(최대 2500). "
      + "국면 칸은 표본이 작다 — nEff(=IC일수/호라이즌)가 minNEff 보다 작거나 에피소드가 적은 칸을 인용할 때는 그 nEff·에피소드 수와 표본이 작다는 사실을 함께 말할 것.")
  public Map<String, Object> signalIc(@ToolParam(required = false) String asOf, @ToolParam(required = false) Integer horizon,
      @ToolParam(required = false) Integer window,
      @ToolParam(required = false, description = "생략하면 기존 창 통계, regime 이면 국면별 IC") String groupBy) {
    int h = horizon == null ? properties.getHorizonDays() : requireHorizon(horizon);
    if (groupBy != null && !groupBy.isBlank()) {
      return signalIcByRegime(asOf, h, window, groupBy);
    }
    int w = window == null ? properties.icWindowDays(h) : Math.max(5, Math.min(250, window));
    return Map.of("requestedAsOf", McpReadService.end(asOf).toString(), "horizonDays", h, "window", w,
        "statistics", SignalWeightMath.aggregate(ic.window(h, McpReadService.end(asOf), w), h));
  }

  /**
   * signalIc 의 국면별 응답. 기간 끝은 asOf, 시작은 window 가 없으면 ic.backfill-from(IC 이력 전체), 있으면 asOf 이하 최근 window 개 IC 기준일의 첫날.
   */
  private Map<String, Object> signalIcByRegime(String asOf, int h, Integer window, String groupBy) {
    if (!groupBy.trim().equalsIgnoreCase("regime")) {
      throw new IllegalArgumentException("groupBy 는 regime 만 지원합니다: " + groupBy);
    }
    java.time.LocalDate to = McpReadService.end(asOf);
    Integer w = window == null ? null : Math.max(5, Math.min(REGIME_MAX_WINDOW, window));
    java.time.LocalDate from = w == null ? java.time.LocalDate.parse(properties.getIc().getBackfillFrom()) : regimeIc.windowStart(h, to, w).orElse(to);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("requestedAsOf", to.toString());
    m.put("groupBy", "regime");
    if (w != null) m.put("window", w);
    m.put("regimeIc", regimeIc.report(h, from, to));
    return m;
  }
  @Tool(description = "호라이즌별 가중치 세트와 시그널 가중치 이력. 기간 필터는 as_of(IC 창 마지막 실현 기준일, 생성일 아님 — 생성 시각은 created_at) 기준 최근 90일, "
      + "limit 50 최대 250. 2026-12-21~ 세트는 주간 배수 변동 상한(advisor.ic.max-multiplier-step)에 걸린 시그널 note 끝에 "
      + "'| 주간 변동 상한 ±0.25: 목표 m … → … (직전 …)' 가 붙는다.")
  public Map<String, Object> adviceWeights(@ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) Integer horizon, @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    return reader.weights(from, to, horizon == null ? properties.getHorizonDays() : requireHorizon(horizon), limit, cursor);
  }
  @Tool(description = "교훈 이력. 생성일 기간 기본 최근 90일, limit 50 최대 250. gate 는 교훈 생성 게이트(누적 DAILY LIVE 픽 livePicks ≥ minPicks) — "
      + "active=false 면 교훈이 아직 만들어지지 않는 단계라 items 가 비는 것이 정상이다.")
  public Map<String, Object> adviceLessons(@ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) {
    Map<String, Object> result = new java.util.LinkedHashMap<>(reader.lessons(from, to, limit, cursor));
    // 2026-10-16(MCP 2차 점검): "교훈 90일간 0건" 이 파이프라인 고장으로 읽혔다 — 실제로는 WeeklyReviewJob 의 누적 픽 게이트 미달. 같은 식을 함께 싣는다
    int live = advices.countLivePicks(AdviceKind.DAILY);
    int min = properties.getLesson().getMinPicks();
    result.put("gate", Map.of("kind", AdviceKind.DAILY.getCode(), "livePicks", live, "minPicks", min, "active", live >= min));
    return result;
  }
  @Tool(description = "픽 노트 이력. 기준일 기간 기본 최근 90일, limit 50 최대 250. 원가격 필드 단위 원.")
  public Map<String, Object> adviceNotes(@ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) Integer limit, @ToolParam(required = false) String cursor) { return reader.notes(from, to, limit, cursor); }

  @Tool(description = "데이터 해석 안내. topic: stock, advice, catalog. 리소스를 지원하지 않는 클라이언트에서도 사용 가능.")
  public Map<String, Object> dataGuide(String topic) {
    return switch (topic) {
      case "stock" -> Map.of("guide", McpConfig.STOCK_GUIDE);
      case "advice" -> Map.of("guide", McpConfig.ADVICE_GUIDE);
      case "catalog" -> reader.catalog();
      default -> throw new IllegalArgumentException("topic: stock, advice, catalog");
    };
  }

  @Tool(description = "지표 유무와 무관하게 데이터별·판단 종류별 최신 기준일을 확인. 다른 조회 전에 호출. disabled 는 설정으로 꺼진 수집·입력(flag·sources) — "
      + "그 sources 의 날짜가 멈췄거나 null 이어도 장애가 아니다.")
  public Map<String, Object> dataFreshness() { return reader.freshness(); }

  /**
   * advicePerformance 응답: 기존 성과 요약(ScoreSummaryResponse 와 같은 필드)에 변형 간 날짜 대응 비교(pairs)와 정량 상위 k 대조(quantSameK)를 더한 모양.
   */
  public record AdvicePerformance(java.time.LocalDate from, java.time.LocalDate to, int horizonDays,
                                  List<AdvisorKpiService.VariantSummary> variants, AdvisorKpiService.RegimeSummary regime,
                                  List<AdvisorKpiService.CalibrationRow> calibration, List<AdvisorKpiService.RecentPick> recent, String note, AdviceKind kind,
                                  List<Map<String, Object>> pairs, List<Map<String, Object>> quantSameK) {
  }

  @Tool(description = "판단 성과·표본 수·보정표·최근 픽. 기본 최근 90일, DAILY, 해당 종류의 설정 호라이즌. 미채점·판단 없음은 정상 빈 결과. "
      + "pairs 는 같은 기준일끼리 짝지은 변형 차이(a-b, 비용 차감)다: LLM_AA-LIVE 가 같은 프롬프트 재실행의 잡음 기준선이고 LLM_V12-LLM_AA 가 문구 효과라, 문구 효과는 잡음 기준선과 견줘 읽는다. "
      + "표본은 픽 수가 아니라 짝지은 날 수(n)다. selection 은 양쪽 모두 픽이 있는 날, overall 은 관망일을 현금(−지수 수익률)으로 포함한 차이. "
      + "seDiff·t 는 보유 구간 겹침을 무시하므로 ciLow~ciHigh(블록 부트스트랩 95%, 표본 부족이면 없음)로 판단한다. "
      + "quantSameK 는 변형 − 같은 수의 정량 상위 후보. regime.openBasis 는 같은 방향 콜을 진입일 시가 기준으로 채점한 값(missing = 시가 누락 등으로 채점하지 못한 콜).")
  public AdvicePerformance advicePerformance(
      @ToolParam(required = false) String from, @ToolParam(required = false) String to,
      @ToolParam(required = false) String kind, @ToolParam(required = false) Integer horizon) {
    var end = McpReadService.end(to);
    var start = start(from, end);
    var selected = kind == null ? kr.hvy.blog.modules.advisor.domain.code.AdviceKind.DAILY
        : kr.hvy.blog.modules.advisor.domain.code.AdviceKind.valueOf(kind);
    int h = horizon == null ? properties.horizonOf(selected).orElseThrow(() -> new IllegalArgumentException("설정에 없는 판단 종류"))
        : requireHorizon(horizon);
    return new AdvicePerformance(start, end, h,
        kpi.variantSummaries(start, end, selected, h),
        kpi.regimeSummary(kr.hvy.blog.modules.advisor.domain.code.AdviceVariant.LIVE, start, end, selected, h),
        kpi.calibration(start, end, selected, h), kpi.recentPicks(start, end, 20, selected, h),
        "수익률은 비율. 표본 수·미채점·데이터 품질을 확인하세요. " + kpi.verdictLabel(selected), selected,
        kpi.pairBlock(start, end, selected, h), kpi.quantSameKBlock(start, end, selected, h));
  }

  @Tool(description = "같은 기준일 MORNING과 DAILY 성과 대응 비교. 기본 최근 90일, 표본 수·평균차·표준오차 제공.")
  public kr.hvy.blog.modules.advisor.application.service.AdvisorKpiService.MorningVsDaily morningPerformanceComparison(
      @ToolParam(required = false) String from, @ToolParam(required = false) String to) {
    var end = McpReadService.end(to);
    return kpi.morningVsDaily(start(from, end), end);
  }

  @Tool(description = "현재 활성 가중치. 이력 기간과 무관. horizon 기본 DAILY 설정. 없으면 active=null. asOf 는 IC 창의 마지막 실현 기준일 d(d+h 거래일 수익률까지 "
      + "확정된 마지막 날)로 생성 시각(createdAt)보다 h 거래일 이상 이르다. weight 0 = 음의 IC 로 점수에서 빠짐(2026-10-16~ 하한 0), enabled=false = 점수 제외 시그널.")
  public Map<String, Object> activeAdviceWeights(@ToolParam(required = false) Integer horizon) {
    int h = horizon == null ? properties.getHorizonDays() : requireHorizon(horizon);
    Map<String, Object> result = new java.util.LinkedHashMap<>();
    result.put("horizonDays", h);
    result.put("active", weightSets.active(h).orElse(null));
    return result;
  }

  private java.time.LocalDate start(String from, java.time.LocalDate end) {
    var start = from == null || from.isBlank() ? end.minusDays(90) : java.time.LocalDate.parse(from);
    if (start.isAfter(end)) throw new IllegalArgumentException("from must precede to");
    return start;
  }

  private int requireHorizon(int horizon) {
    if (!properties.getHorizons().containsKey(horizon)) throw new IllegalArgumentException("설정에 없는 호라이즌");
    return horizon;
  }
}
