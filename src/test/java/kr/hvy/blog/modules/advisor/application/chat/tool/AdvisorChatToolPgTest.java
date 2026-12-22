package kr.hvy.blog.modules.advisor.application.chat.tool;

import static kr.hvy.blog.modules.advisor.AdvisorSyntheticData.BASE;
import static kr.hvy.blog.modules.advisor.AdvisorSyntheticData.DATES;
import static kr.hvy.blog.modules.advisor.AdvisorSyntheticData.seedStockData;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.application.chat.AdhocAdviceRequester;
import kr.hvy.blog.modules.advisor.application.chat.AdvisorChatProperties;
import kr.hvy.blog.modules.advisor.application.service.AdvisorKpiService;
import kr.hvy.blog.modules.advisor.application.service.CandidateScreeningService;
import kr.hvy.blog.modules.advisor.application.service.GlobalLinkService;
import kr.hvy.blog.modules.advisor.application.service.MarketFeatureService;
import kr.hvy.blog.modules.advisor.application.service.MarketRegimeService;
import kr.hvy.blog.modules.advisor.application.service.ThemeStrengthService;
import kr.hvy.blog.modules.advisor.application.service.MarketTrendService;
import kr.hvy.blog.modules.advisor.application.service.TradingCalendar;
import kr.hvy.blog.modules.advisor.AdvisorSyntheticData;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.MetricColumn;
import kr.hvy.blog.modules.advisor.domain.code.ScreenOp;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalValue;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.IntradayCheckWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.MorningCheckWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ScoreWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.StockLookupReader;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import kr.hvy.blog.modules.stock.application.service.MarketCalendarService;
import kr.hvy.blog.modules.stock.domain.code.MarketType;
import kr.hvy.blog.modules.stock.domain.model.MarketInvestorRow;
import kr.hvy.blog.modules.stock.repository.jdbc.BatchUpsertSupport;
import kr.hvy.blog.modules.stock.repository.jdbc.DerivedViewRefresher;
import kr.hvy.blog.modules.stock.repository.jdbc.StockMarketInvestorWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.StockNewsWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 채팅 봇 도구 14종을 실제 PostgreSQL + 합성 데이터(40종목 × 30거래일)로 검증한다 — 반환 형태·asOf 존재·룩어헤드 불변식(미래 기준일 → 마지막 거래일 클램프)·
 * 상한·데이터 없음의 오류 형태·요청 범위(호출 이름·기준일) 기록. Docker 소켓은 colima 사용 시 DOCKER_HOST.
 */
@Testcontainers
class AdvisorChatToolPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  /** 합성 데이터 마지막 날 + 30일 — 어떤 도구도 이 날짜의 행을 만들거나 새어 나가게 하면 안 된다 */
  static final LocalDate FUTURE = BASE.plusDays(30);

  private JdbcTemplate jdbc;
  private ChatRequestScope scope;
  private ToolContext context;
  private MarketToolkit market;
  private StockToolkit stock;
  private AdviceToolkit advice;
  private CalendarToolkit calendar;

  @BeforeAll
  static void schemaAndData() throws Exception {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-derived.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-seed.sql"));
    }
    seedStockData(new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())));
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(ds);
    AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
    properties.setMarkets(List.of("KOSPI", "KOSDAQ"));
    AdvisorChatProperties chat = new AdvisorChatProperties(new MockEnvironment(), properties);
    MarketCalendarService calendarService = mock(MarketCalendarService.class);
    when(calendarService.isTradingDay(any())).thenAnswer(inv -> {
      DayOfWeek day = ((LocalDate) inv.getArgument(0)).getDayOfWeek();
      return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    });
    StockLookupReader reader = new StockLookupReader(jdbc);
    ToolSupport support = new ToolSupport(new DataSourceTransactionManager(ds), jdbc, chat, reader);
    MarketTrendService trends = new MarketTrendService(named, properties);
    GlobalLinkService links = new GlobalLinkService(named, properties);
    TradingCalendar tradingCalendar = new TradingCalendar(calendarService);
    MarketRegimeService regimes = new MarketRegimeService(named, properties, new ThemeStrengthService(named, properties));
    MarketFeatureService features = new MarketFeatureService(named, properties, trends, tradingCalendar, links, regimes);
    WeightSetRepository weightSets = new WeightSetRepository(jdbc);
    AdviceWriter adviceWriter = new AdviceWriter(jdbc);
    market = new MarketToolkit(support, features, trends, links, properties, regimes);
    stock = new StockToolkit(support, reader, new DerivedViewRefresher(jdbc), new StockNewsWriter(new BatchUpsertSupport(jdbc), jdbc));
    advice = new AdviceToolkit(support, adviceWriter, new ScoreWriter(new BatchUpsertSupport(jdbc), jdbc), new MorningCheckWriter(jdbc),
        new IntradayCheckWriter(jdbc), new CandidateScreeningService(named, weightSets, properties), weightSets, new AdvisorKpiService(named, properties), properties,
        new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("requester", mock(AdhocAdviceRequester.class))).getBeanProvider(AdhocAdviceRequester.class));
    calendar = new CalendarToolkit(support, reader, features, adviceWriter, tradingCalendar);
    scope = new ChatRequestScope(Instant.now().plusSeconds(60));
    context = new ToolContext(scope.toToolContext());
  }

  @Test
  void investorWonAmounts_DisplayWithExistingEokPrecision() {
    // 계획에 주어진 누적값의 표시 회귀. 원본 5일 fixture 검증을 대체하지 않는다.
    assertThat(StockToolkit.eok(-2_879_831_000_000d)).isEqualTo(-28_798.3);
    assertThat(StockToolkit.eok(-1_546_966_000_000d)).isEqualTo(-15_469.7);
    assertThat(StockToolkit.eok(null)).isNull();
    assertThat(StockToolkit.eok(0d)).isZero();
  }

  @Test
  @DisplayName("시장 수급 원 금액은 억원 정수로 표시된다 — KOSPI 2026-10-13 외국인 -4조5789억 → frgn1 -45789 (0 이던 회귀)")
  void marketOverviewFlowsInEok() {
    // MarketInvestorRow 인자 순서: (amt, qty) × 15 — 외국인·개인·기관 대금만 넣고 나머지는 결측
    new StockMarketInvestorWriter(new BatchUpsertSupport(jdbc)).upsert(List.of(new MarketInvestorRow(MarketType.KOSPI, BASE,
        -4_578_915_000_000L, -4_383L, null, null, null, null, 2_316_934_000_000L, null, 1_668_512_000_000L, null,
        null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null)));
    try {
      Map<String, Object> overview = market.marketOverview(BASE.toString(), context);
      assertThat(overview).containsEntry("flowUnit", "억원");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> flows = (List<Map<String, Object>>) overview.get("flows");
      assertThat(flows).anySatisfy(f -> assertThat(f).containsEntry("market", "KOSPI")
          .containsEntry("frgn1", -45789L).containsEntry("indi1", 23169L).containsEntry("inst1", 16685L).containsEntry("frgn5", -45789L));
    } finally {
      jdbc.update("DELETE FROM tb_stock_market_investor_daily WHERE market_type = 'KOSPI' AND trade_date = ?", BASE);
    }
  }

  @Test
  @DisplayName("시장 개요·추세·연동 — 미래 기준일을 넣어도 마지막 거래일로 클램프되고 asOf 가 실린다")
  void marketToolsClampFuture() {
    Map<String, Object> overview = market.marketOverview(FUTURE.toString(), context);
    assertThat(overview).containsEntry("asOf", BASE.toString()).containsKeys("indices", "flows", "global", "sectorsTop", "trend", "dataAsOf", "window");
    assertThat(overview).doesNotContainKey("error");

    Map<String, Object> trend = market.marketTrend(FUTURE.toString(), context);
    assertThat(trend).containsEntry("asOf", BASE.toString());
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) trend.get("items");
    assertThat(items).extracting(i -> i.get("index")).containsExactlyInAnyOrder("0001", "1001");
    assertThat(items.getFirst()).containsKeys("code", "score", "components", "days");

    // 미국 데이터가 없는 합성 세트 — 예외가 아니라 no_data
    Map<String, Object> link = market.globalLink("KOSPI", "SPX", null, context);
    assertThat(link).containsEntry("error", ToolJson.ERROR_NO_DATA);

    assertThat(scope.calls()).containsExactly("marketOverview", "marketTrend", "globalLink");
    assertThat(scope.earliestAsOf()).contains(BASE);
  }

  @Test
  @DisplayName("종목 해석 — 코드·이름 일부로 찾고 모르는 이름은 no_data")
  void resolveStock() {
    Map<String, Object> byCode = stock.resolveStock("T05", context);
    assertThat(byCode).containsEntry("n", 1);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) byCode.get("items");
    assertThat(items.getFirst()).containsEntry("tk", "T05").containsEntry("nm", "종목5").containsEntry("mkt", "KOSDAQ").containsEntry("grp", "ST").containsEntry("act", true);

    Map<String, Object> byName = stock.resolveStock("종목1", context);
    assertThat(byName).containsEntry("n", 11).containsEntry("truncated", false);   // 종목1, 종목10~19 → 11행 (상한 20 안)
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> named = (List<Map<String, Object>>) byName.get("items");
    assertThat(named.getFirst()).containsEntry("nm", "종목1");   // 정확 일치 우선
    Map<String, Object> many = stock.resolveStock("종목", context);
    assertThat(many).containsEntry("n", StockToolkit.RESOLVE_LIMIT).containsEntry("truncated", true);   // 40행 → 20 상한·잘림 표시

    // 2026-10-16(P2): 정확 일치 > 접두 일치, 같은 등급 안에서 주권(ST) > ETN, 활성보다 정확 일치가 앞 — "삼성" 이 ETN 8개로 차던 결함
    jdbc.update("INSERT INTO tb_stock_master (ticker, stock_name, market_type, security_group, is_active, created_at, updated_at) VALUES "
        + "('ZZ1', '테스트 레버리지 ETN', 'KOSPI', 'EN', TRUE, NOW(), NOW()), ('ZZ2', '테스트전자', 'KOSPI', 'ST', TRUE, NOW(), NOW()), ('ZZ3', '테스트', 'KOSPI', 'ST', FALSE, NOW(), NOW())");
    try {
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> ordered = (List<Map<String, Object>>) stock.resolveStock("테스트", context).get("items");
      assertThat(ordered).extracting(x -> x.get("tk")).containsExactly("ZZ3", "ZZ2", "ZZ1");
    } finally {
      jdbc.update("DELETE FROM tb_stock_master WHERE ticker IN ('ZZ1', 'ZZ2', 'ZZ3')");
    }

    assertThat(stock.resolveStock("없는회사", context)).containsEntry("error", ToolJson.ERROR_NO_DATA);
    assertThat(stock.resolveStock("%_", context)).containsEntry("error", ToolJson.ERROR_NO_DATA);   // LIKE 와일드카드는 이스케이프
  }

  @Test
  @DisplayName("종목 스냅샷·시계열 — 수정 종가, 미래 기준일 클램프, 모르는 종목은 no_data")
  void snapshotAndSeries() {
    Map<String, Object> snap = stock.stockSnapshot("T10", FUTURE.toString(), context);
    assertThat(snap).containsEntry("tk", "T10").containsEntry("nm", "종목10").containsEntry("asOf", BASE.toString()).containsEntry("sector", "섹터2");
    assertThat(snap).containsEntry("close", 100L + 10L * (DATES.size() - 1));
    assertThat(snap).containsKey("r20").doesNotContainKey("per");   // 밸류 스냅샷 없음 → 키 생략

    Map<String, Object> series = stock.priceSeries("T10", FUTURE.toString(), 10, context);
    assertThat(series).containsEntry("n", 10).containsEntry("to", BASE.toString());
    @SuppressWarnings("unchecked")
    List<Long> closes = (List<Long>) series.get("c");
    assertThat(closes).hasSize(10).isSorted();
    assertThat(closes.getLast()).isEqualTo(100L + 10L * (DATES.size() - 1));

    Map<String, Object> all = stock.priceSeries("T10", null, 250, context);
    assertThat(all).containsEntry("n", DATES.size());

    assertThat(stock.stockSnapshot("ZZZ", null, context)).containsEntry("error", ToolJson.ERROR_NO_DATA);
    assertThat(stock.priceSeries("ZZZ", null, null, context)).containsEntry("error", ToolJson.ERROR_NO_DATA);
    assertThat(scope.earliestAsOf()).contains(BASE);
  }

  @Test
  @DisplayName("지표 상위 N — enum 밖 컬럼은 SQL 에 닿지 않고, 정렬·시장·상한이 지켜진다")
  void metricTopN() {
    assertThat(stock.metricTopN("close; DROP TABLE tb_stock_master", null, null, 5, null, context)).containsEntry("error", ToolJson.ERROR_BAD_ARGUMENT);
    assertThat(stock.metricTopN("ret_20d", null, "NYSE", 5, null, context)).containsEntry("error", ToolJson.ERROR_BAD_ARGUMENT);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_stock_master", Long.class)).isEqualTo(40L);

    Map<String, Object> top = stock.metricTopN("ret_20d", "desc", "KOSPI", 50, FUTURE.toString(), context);
    assertThat(top).containsEntry("asOf", BASE.toString()).containsEntry("col", "ret_20d").containsEntry("market", "KOSPI").containsEntry("n", StockToolkit.TOPN_CAP);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) top.get("items");
    assertThat(items).allSatisfy(i -> assertThat(i).containsEntry("mkt", "KOSPI"));
    assertThat(items.getFirst()).containsEntry("tk", "T38");   // ret_20d = i/40 → KOSPI(짝수) 최대 38
    List<Double> values = items.stream().map(i -> (Double) i.get("v")).toList();
    assertThat(values).isSortedAccordingTo((a, b) -> Double.compare(b, a));

    Map<String, Object> asc = stock.metricTopN("RET_20D", "asc", null, 3, null, context);
    assertThat(asc).containsEntry("n", 3);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> ascItems = (List<Map<String, Object>>) asc.get("items");
    assertThat(ascItems.getFirst()).containsEntry("tk", "T00");

    Map<String, Object> money = stock.metricTopN("foreign_net_5d", null, null, 2, null, context);
    assertThat(money).containsEntry("unit", "억원");
  }

  @Test
  @DisplayName("뉴스 제목 — 수집이 없으면 빈 목록과 안내(오류 아님)")
  void newsEmptyIsNormal() {
    Map<String, Object> news = stock.newsHeadlines(null, 48, context);
    assertThat(news).containsEntry("n", 0).containsEntry("hours", 48).containsKey("note").doesNotContainKey("error");
    assertThat(stock.newsHeadlines("T01", 500, context)).containsEntry("hours", StockToolkit.NEWS_MAX_HOURS);
  }

  @Test
  @DisplayName("판단 도구 — 판단이 없으면 no_data, 스크리닝은 시드 가중치로 동작하고 상한을 지킨다")
  void adviceTools() {
    assertThat(advice.latestAdvice(null, null, context)).containsEntry("error", ToolJson.ERROR_NO_DATA);
    assertThat(advice.adviceChecks(FUTURE.toString(), context)).containsEntry("error", ToolJson.ERROR_NO_DATA);

    Map<String, Object> screen = advice.screeningTop(FUTURE.toString(), 99, null, context);
    assertThat(screen).containsEntry("asOf", BASE.toString()).containsEntry("source", "LIVE").containsKeys("universe", "cut", "weightSetId");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) screen.get("items");
    assertThat(items).isNotEmpty().hasSizeLessThanOrEqualTo(AdviceToolkit.SCREEN_CAP);
    assertThat(items.getFirst()).containsKeys("rank", "tk", "nm", "score", "sig");

    Map<String, Object> perf = advice.performanceSummary(4, context);
    assertThat(perf).containsKeys("from", "to", "variants", "regime", "trendOutlook", "morning", "note");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> variants = (List<Map<String, Object>>) perf.get("variants");
    assertThat(variants).extracting(v -> v.get("variant")).contains("LIVE", "QUANT_TOPN");
    assertThat(variants).as("동일가중 벤치(2026-12-21): 채점이 없으면 eqPicks 0, null 값 키(meanExcessEq·hitRateEq)는 빠진다")
        .allSatisfy(v -> assertThat(v).containsEntry("eqPicks", 0).doesNotContainKeys("meanExcessEq", "hitRateEq"));
    assertThat((String) perf.get("note")).contains("표본");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> pairs = (List<Map<String, Object>>) perf.get("pairs");
    assertThat(pairs).extracting(p -> p.get("pair")).containsExactly("LLM_V12-LLM_AA", "LLM_AA-LIVE", "LIVE-LLM_NOMEM");
    assertThat(pairs).as("짝이 없으면 날 수만").allSatisfy(p -> assertThat(p).containsEntry("pairedDays", 0).doesNotContainKey("selection"));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> quantSameK = (List<Map<String, Object>>) perf.get("quantSameK");
    assertThat(quantSameK).extracting(q -> q.get("variant")).containsExactly("LIVE", "LLM_AA", "LLM_V12");
    @SuppressWarnings("unchecked")
    Map<String, Object> regime = (Map<String, Object>) perf.get("regime");
    assertThat(regime.get("openBasis")).isEqualTo(Map.of("calls", 0, "missing", 0));
    assertThat(scope.calls()).containsExactly("latestAdvice", "adviceChecks", "screeningTop", "performanceSummary");
  }

  @Test
  @DisplayName("chat-v2 판단 도구 — latestAdvice(kind)·horizonPicks·compareAdvice 가 종류를 섞지 않고, 없는 종류는 '아직 발행 전' no_data")
  void adviceKindTools() {
    Long runId = jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES ('ADVISE', 'API', 'SUCCESS', NOW(), NOW()) RETURNING run_id", Long.class);
    AdviceWriter writer = new AdviceWriter(jdbc);
    LocalDate d = DATES.get(20);
    try {
      long daily = insertAdvice(writer, runId, AdviceKind.DAILY, d, List.of(1, 2, 3), List.of(1, 2));
      long adhoc = insertAdvice(writer, runId, AdviceKind.ADHOC, d.plusDays(1), List.of(4, 5), List.of(4));

      Map<String, Object> latest = advice.latestAdvice(null, null, context);
      assertThat(latest).containsEntry("adviceId", daily).containsEntry("kind", "DAILY");
      assertThat(advice.latestAdvice(null, "adhoc", context)).containsEntry("adviceId", adhoc).containsEntry("kind", "ADHOC");
      assertThat(advice.latestAdvice(null, "WEEKLY", context)).containsEntry("error", ToolJson.ERROR_BAD_ARGUMENT);
      Map<String, Object> h20 = advice.horizonPicks(20, null, context);
      assertThat(h20).containsEntry("error", ToolJson.ERROR_NO_DATA);
      assertThat((String) h20.get("message")).contains("H20").contains("아직 발행 전");
      assertThat(advice.horizonPicks(5, null, context)).containsEntry("adviceId", daily);
      assertThat(advice.horizonPicks(7, null, context)).containsEntry("error", ToolJson.ERROR_BAD_ARGUMENT);

      Map<String, Object> noMorning = advice.compareAdvice(null, context);
      assertThat(noMorning).containsEntry("error", ToolJson.ERROR_NO_DATA).containsEntry("eveningAdviceId", daily);

      long morning = insertAdvice(writer, runId, AdviceKind.MORNING, d, List.of(1, 2, 3), List.of(2, 3));
      Map<String, Object> compared = advice.compareAdvice(d.toString(), context);
      assertThat(compared).containsEntry("eveningAdviceId", daily).containsEntry("morningAdviceId", morning).containsEntry("declared", false);
      assertThat(compared.get("counts")).isEqualTo(Map.of("KEEP", 1L, "ADD", 1L, "DROP", 1L));
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> changes = (List<Map<String, Object>>) compared.get("changes");
      assertThat(changes).extracting(c -> c.get("action")).containsExactly("KEEP", "ADD", "DROP");
      assertThat(changes.get(2)).containsEntry("tk", AdvisorSyntheticData.ticker(1)).containsKey("nm").doesNotContainKey("morning");
      assertThat(scope.calls()).contains("latestAdvice", "horizonPicks", "compareAdvice");
    } finally {
      jdbc.update("DELETE FROM tb_advisor_advice WHERE run_id = ?", runId);
      jdbc.update("DELETE FROM tb_advisor_run WHERE run_id = ?", runId);
    }
  }

  @Test
  @DisplayName("StockLookupReader.screen(2026-10-16 screenStocks) — 유니버스 안 다중 조건 AND, 정렬·limit·matched, 시장 필터")
  void screenMultiFilter() {
    StockLookupReader reader = new StockLookupReader(jdbc);
    // 합성 시드: ret_20d = i/40, tv_ratio_5_60 = 1 + ((i·7) mod 40)/40 → ret_20d ≥ 0.5 는 i ≥ 20 (20종목)
    StockLookupReader.ScreenResult all = reader.screen(List.of(new StockLookupReader.ScreenFilter(MetricColumn.RET_20D, ScreenOp.GTE, 0.5)),
        MetricColumn.RET_20D, true, null, 5, BASE);
    assertThat(all.matched()).isEqualTo(20);
    assertThat(all.rows()).hasSize(5);
    assertThat(all.rows().getFirst().ticker()).isEqualTo("T39");
    assertThat(all.rows().getFirst().values()).containsEntry("ret_20d", 39 / 40.0);
    StockLookupReader.ScreenResult kospi = reader.screen(List.of(new StockLookupReader.ScreenFilter(MetricColumn.RET_20D, ScreenOp.GTE, 0.5),
        new StockLookupReader.ScreenFilter(MetricColumn.TV_RATIO_5_60, ScreenOp.GT, 1.0)), MetricColumn.TV_RATIO_5_60, false, "KOSPI", 50, BASE);
    assertThat(kospi.matched()).as("짝수 i(KOSPI) 10개 중 tv_ratio 가 1 초과인 것").isLessThanOrEqualTo(10).isPositive();
    assertThat(kospi.rows()).allMatch(r -> "KOSPI".equals(r.market()) && r.values().get("tv_ratio_5_60") > 1.0 && r.values().get("ret_20d") >= 0.5);
    assertThat(reader.screen(List.of(new StockLookupReader.ScreenFilter(MetricColumn.RET_20D, ScreenOp.LT, -1)), MetricColumn.RET_20D, true, null, 5, BASE).matched()).isZero();
  }

  @Test
  @DisplayName("screeningTop — 기준일 DAILY LIVE 판단의 저장 후보가 있으면 세트와 무관하게 STORED(그날 세트, 다르면 activeWeightSetId 병기), live=true 만 LIVE 로 재계산")
  void screeningTopPrefersStoredCandidates() {
    Long runId = jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES ('ADVISE', 'API', 'SUCCESS', NOW(), NOW()) RETURNING run_id", Long.class);
    AdviceWriter writer = new AdviceWriter(jdbc);
    long activeSet = new WeightSetRepository(jdbc).active(5).orElseThrow().weightSetId();
    long adviceId = writer.insertHeader(AdviceHeader.builder().runId(runId).baseDate(BASE).adviceKind(AdviceKind.DAILY).variant(AdviceVariant.LIVE)
        .horizonDays(5).dataQuality(DataQuality.OK).promptVersion("advice-v10").model("m").weightSetId(activeSet).build());
    try {
      writer.insertCandidates(adviceId, List.of(
          CandidateRow.builder().ticker("T39").quantRank(1).quantScore(0.9).stockName("종목39").marketType("KOSPI").benchIndexCode("0001").sectorName("섹터3")
              .signals(Map.of("MOM_20D", new SignalValue(0.98, 0.12, 0.975))).build(),
          CandidateRow.builder().ticker("T38").quantRank(2).quantScore(0.8).stockName("종목38").marketType("KOSPI").benchIndexCode("0001")
              .signals(Map.of("MOM_20D", new SignalValue(0.95, 0.12, 0.95))).build(),
          CandidateRow.builder().ticker("T37").quantRank(3).quantScore(0.7).stockName("종목37").marketType("KOSDAQ").benchIndexCode("1001")
              .signals(Map.of()).build()));

      Map<String, Object> stored = advice.screeningTop(BASE.toString(), 2, null, context);
      assertThat(stored).containsEntry("source", "STORED").containsEntry("adviceId", adviceId).containsEntry("weightSetId", activeSet)
          .doesNotContainKeys("universe", "cut", "activeWeightSetId");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> items = (List<Map<String, Object>>) stored.get("items");
      assertThat(items).hasSize(2);
      assertThat(items.get(0)).containsEntry("rank", 1).containsEntry("tk", "T39").containsEntry("sector", "섹터3").containsEntry("score", 0.9);
      assertThat(items.get(1)).containsEntry("rank", 2).containsEntry("tk", "T38").doesNotContainKey("sector");
      @SuppressWarnings("unchecked")
      Map<String, Object> sig = (Map<String, Object>) items.get(0).get("sig");
      assertThat(sig).containsEntry("MOM_20D", 0.98);

      // 2차 점검(2026-10-16): 그날 판단이 다른 세트(여기서는 세트 없음)를 썼어도 그날 본 후보를 준다 — 현재 세트로 다시 계산하면 날짜마다 세트가 섞인다
      jdbc.update("UPDATE tb_advisor_advice SET weight_set_id = NULL WHERE advice_id = ?", adviceId);
      Map<String, Object> otherSet = advice.screeningTop(BASE.toString(), 2, null, context);
      assertThat(otherSet).containsEntry("source", "STORED").containsEntry("activeWeightSetId", activeSet).doesNotContainKey("weightSetId");
      assertThat((String) otherSet.get("note")).contains("현재 활성 세트와 다르다");

      Map<String, Object> live = advice.screeningTop(BASE.toString(), 2, true, context);
      assertThat(live).containsEntry("source", "LIVE").containsEntry("weightSetId", activeSet).containsKeys("universe", "cut");
    } finally {
      jdbc.update("DELETE FROM tb_advisor_advice WHERE run_id = ?", runId);
      jdbc.update("DELETE FROM tb_advisor_run WHERE run_id = ?", runId);
    }
  }

  /**
   * 헤더·후보·픽을 저장한다. 픽 순위는 목록 순서.
   */
  private static long insertAdvice(AdviceWriter writer, long runId, AdviceKind kind, LocalDate baseDate, List<Integer> candidates, List<Integer> picks) {
    long id = writer.insertHeader(AdviceHeader.builder().runId(runId).baseDate(baseDate).adviceKind(kind).variant(AdviceVariant.LIVE).horizonDays(5)
        .dataQuality(DataQuality.OK).promptVersion("advice-v6").model("m").build());
    writer.insertCandidates(id, candidates.stream().map(i -> CandidateRow.builder().ticker(AdvisorSyntheticData.ticker(i)).quantRank(i).quantScore(0.5)
        .stockName("종목" + i).marketType("KOSPI").benchIndexCode("0001").signals(Map.of()).build()).toList());
    List<PickRow> rows = new java.util.ArrayList<>();
    for (int r = 0; r < picks.size(); r++) {
      rows.add(PickRow.builder().ticker(AdvisorSyntheticData.ticker(picks.get(r))).pickRank(r + 1).direction(PickDirection.LONG).conviction(0.6)
          .thesis("근거").build());
    }
    writer.insertPicks(id, rows);
    return id;
  }

  @Test
  @DisplayName("달력·신선도 — 마지막 거래일과 거래일 목록")
  void calendarTools() {
    Map<String, Object> fresh = calendar.dataFreshness(context);
    assertThat(fresh).containsEntry("lastTradingDayWithData", BASE.toString()).containsKeys("today", "dataAsOf", "schedule");

    Map<String, Object> next = calendar.tradingDays(BASE.toString(), null, 3, context);
    assertThat(next).containsEntry("n", 3);
    @SuppressWarnings("unchecked")
    List<String> days = (List<String>) next.get("days");
    assertThat(days).allSatisfy(d -> assertThat(LocalDate.parse(d)).isAfter(BASE));

    Map<String, Object> range = calendar.tradingDays(BASE.toString(), BASE.plusDays(7).toString(), null, context);
    assertThat((Integer) range.get("n")).isEqualTo(5);

    Map<String, Object> capped = calendar.tradingDays(null, null, 500, context);
    assertThat(capped).containsEntry("n", CalendarToolkit.MAX_DAYS);
  }

  @Test
  @DisplayName("마감을 넘긴 요청은 SQL 없이 deadline 오류를 돌려주고 호출은 기록된다")
  void deadlineExceeded() {
    ChatRequestScope expired = new ChatRequestScope(Instant.now().minusSeconds(1));
    ToolContext expiredContext = new ToolContext(expired.toToolContext());
    Map<String, Object> result = stock.resolveStock("T01", expiredContext);
    assertThat(result).containsEntry("error", ToolJson.ERROR_DEADLINE);
    assertThat(expired.calls()).containsExactly("resolveStock");
  }

  @Test
  @DisplayName("ToolContext 없이 직접 불러도(테스트·수동) 동작한다")
  void worksWithoutScope() {
    assertThat(stock.resolveStock("T02", null)).containsEntry("n", 1);
  }
}
