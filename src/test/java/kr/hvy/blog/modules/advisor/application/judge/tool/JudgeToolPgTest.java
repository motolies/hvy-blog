package kr.hvy.blog.modules.advisor.application.judge.tool;

import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.BASE;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.candidates;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.input;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.ticker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import kr.hvy.blog.modules.advisor.application.service.AdvisorExecution;
import kr.hvy.blog.modules.advisor.application.service.AdvisorJson;
import kr.hvy.blog.modules.advisor.application.service.MarketJudgeClient;
import kr.hvy.blog.modules.advisor.application.service.PromptResources;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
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
 * 도구 판단(LLM_TOOLS) DB 도구·호출 기록·저장을 실제 PostgreSQL 로 검증한다 — 기준일 경계(미래 행·기준일 뒤 적재 행 미포함), 후보 밖 무시, 최대 개수,
 * 호출 기록 순번·한도 거절 기록, 30후보 저장(픽 30행까지 제약 위반 없음). Docker 소켓은 colima 사용 시 DOCKER_HOST.
 */
@Testcontainers
class JudgeToolPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  private static final String OUTSIDER = "999999";

  private JdbcTemplate jdbc;
  private JudgeMarketToolkit market;
  private JudgeKisToolkit kis;
  private ToolCallWriter writer;
  private DataSourceTransactionManager txManager;
  private KisMarketDataPort port;

  @BeforeAll
  static void schemaAndData() throws Exception {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-derived.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-schema.sql"));
    }
    JdbcTemplate seed = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    // 시장 통계: 000001 은 12-08 ~ 12-22 평일(기준일 12-18 뒤 2일은 99% 공매도 — 새면 안 된다), 후보 밖 999999 도 같은 행, 000002 는 행 없음
    for (String tk : List.of(ticker(1), OUTSIDER)) {
      for (LocalDate d = LocalDate.of(2026, 12, 8); !d.isAfter(LocalDate.of(2026, 12, 22)); d = d.plusDays(1)) {
        if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
          continue;
        }
        int dom = d.getDayOfMonth();
        double ratio = d.isAfter(BASE) ? 99.0 : dom / 10.0;
        long program = dom % 2 == 0 ? -100 : 100;
        seed.update("INSERT INTO tb_stock_market_stat_daily (ticker, trade_date, short_sale_ratio, credit_loan_qty, credit_loan_ratio, stock_loan_qty, "
            + "program_net_qty, program_net_amt) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", tk, d, ratio, 1000L + dom * 10L, 0.5, 500L, program, program * 1000);
      }
    }
    // 기업행사: 기준일 12-18 KST
    insertAction(seed, ticker(1), "2026-12-28", "RIGHTS_ISSUE", "KSD", "2026-12-12T09:00:00+09:00", 0.25, 12000);
    insertAction(seed, ticker(1), "2026-12-28", "RIGHTS_ISSUE", "MANUAL", "2026-12-12T09:00:00+09:00", 0.30, 11000);   // KSD 가 이긴다
    insertAction(seed, ticker(1), "2027-02-28", "MERGER_SPLIT", "KSD", "2026-12-12T09:00:00+09:00", 1.5, null);      // 72일 뒤 — 기본 30일 밖
    insertAction(seed, ticker(1), "2026-12-18", "DIVIDEND", "KSD", "2026-12-12T09:00:00+09:00", null, 500);           // 기준일 당일 — 이후가 아니다
    insertAction(seed, ticker(2), "2026-12-24", "CAPITAL_REDUCTION", "KSD", "2026-12-19T10:00:00+09:00", 0.5, null); // 기준일 뒤 적재 — 룩어헤드
    insertAction(seed, ticker(3), "2026-12-22", "CHART_HINT", "CHART_HINT", "2026-12-12T09:00:00+09:00", null, null); // 일봉 힌트 — 일정 아님
    insertAction(seed, OUTSIDER, "2026-12-28", "RIGHTS_ISSUE", "KSD", "2026-12-12T09:00:00+09:00", 0.25, 12000);
  }

  private static void insertAction(JdbcTemplate jdbc, String ticker, String effective, String type, String source, String createdAt, Double ratio,
      Integer cash) {
    jdbc.update("INSERT INTO tb_stock_corporate_action (ticker, effective_date, action_type, ratio_after, cash_amount, source, created_at) "
        + "VALUES (?, ?::date, ?, ?, ?, ?, ?::timestamptz)", ticker, effective, type, ratio, cash, source, createdAt);
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    txManager = new DataSourceTransactionManager(ds);
    JudgeToolSupport support = new JudgeToolSupport(txManager, jdbc);
    market = new JudgeMarketToolkit(support, new NamedParameterJdbcTemplate(ds));
    port = mock(KisMarketDataPort.class);
    kis = new JudgeKisToolkit(support, port);
    writer = new ToolCallWriter(jdbc);
  }

  private long insertRun() {
    return jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES ('ADVISE', 'API', 'SUCCESS', NOW(), NOW()) RETURNING run_id", Long.class);
  }

  private static JudgeToolSession session(long runId, int candidates, int maxCalls, int maxPerTool) {
    return new JudgeToolSession(runId, AdviceVariant.LLM_TOOLS, BASE, candidates(candidates), Instant.now().plusSeconds(60), maxCalls, maxPerTool, 0);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> item(Map<String, Object> response, String ticker) {
    return ((List<Map<String, Object>>) response.get("items")).stream().filter(i -> ticker.equals(i.get("ticker"))).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("marketStats: 기준일 이하 최근 N거래일만 압축한다(기준일 뒤 99% 행 미포함). 행 없는 후보는 missing, 후보 밖은 ignored")
  void marketStats_기준일경계() {
    JudgeToolSession session = session(1L, 5, 12, 6);

    Map<String, Object> r = market.marketStats(List.of(ticker(1), ticker(2), OUTSIDER, ticker(1)), 5, new ToolContext(session.toToolContext()));

    assertThat(r).doesNotContainKey("error");
    assertThat(r.get("asOf")).isEqualTo("2026-12-18");
    assertThat(r.get("days")).isEqualTo(5);
    assertThat((List<Map<String, Object>>) r.get("items")).hasSize(1);
    Map<String, Object> s = item(r, ticker(1));
    assertThat(s.get("n")).isEqualTo(5);
    assertThat(s.get("from")).isEqualTo("2026-12-14");
    assertThat(s.get("latestDate")).as("기준일 뒤 12-21·22 는 읽지 않는다").isEqualTo("2026-12-18");
    assertThat(s.get("shortSaleRatioPct")).isEqualTo(1.8);
    assertThat(s.get("shortSaleRatioAvgPct")).isEqualTo(1.6);
    assertThat(s.get("shortSaleRatioMaxPct")).as("미래의 99% 가 최대값으로 새지 않는다").isEqualTo(1.8);
    assertThat(s.get("creditLoanQty")).isEqualTo(1180L);
    assertThat(s.get("creditLoanQtyChgPct")).as("(1180−1140)/1140").isEqualTo(3.51);
    assertThat(s.get("stockLoanQtyChgPct")).isEqualTo(0.0);
    assertThat(s.get("programNetQtySum")).isEqualTo(-100L);
    assertThat(s.get("programNetSellDays")).isEqualTo(3L);
    assertThat(s).as("프로그램 순매수 금액은 단위 미확정이라 주지 않는다(수량만)").doesNotContainKey("programNetAmtSum");
    assertThat(AdvisorJson.write(r)).as("금액 칸(program_net_amt = 수량×1000)이 새지 않는다").doesNotContain("-100000");
    assertThat(r.get("missing")).isEqualTo(List.of(ticker(2)));
    assertThat(r.get("ignored")).isEqualTo(List.of(OUTSIDER));
    assertThat(session.covered(JudgeMarketToolkit.MARKET_STATS, ticker(1))).isTrue();
    assertThat(session.covered(JudgeMarketToolkit.MARKET_STATS, ticker(2))).as("행이 없어도 조회는 했다").isTrue();
    assertThat(session.covered(JudgeMarketToolkit.MARKET_STATS, ticker(3))).isFalse();
    assertThat(AdvisorJson.write(r)).doesNotContain("99.0").doesNotContain("2026-12-21");
  }

  @Test
  @DisplayName("marketStats: days 는 1~20 으로 클램프하고(기본 5), 후보가 하나도 없으면 bad_argument + ignored")
  void marketStats_클램프와_후보없음() {
    JudgeToolSession session = session(1L, 5, 12, 6);
    ToolContext context = new ToolContext(session.toToolContext());

    Map<String, Object> clamped = market.marketStats(List.of(ticker(1)), 999, context);
    assertThat(clamped.get("days")).isEqualTo(20);
    assertThat(item(clamped, ticker(1)).get("n")).as("12-08 ~ 12-18 평일 9일뿐").isEqualTo(9);
    assertThat(market.marketStats(List.of(ticker(1)), null, context).get("days")).isEqualTo(5);

    Map<String, Object> none = market.marketStats(List.of(OUTSIDER, " "), 5, context);
    assertThat(none.get("error")).isEqualTo("bad_argument");
    assertThat(none.get("ignored")).isEqualTo(List.of(OUTSIDER));
  }

  @Test
  @DisplayName("corporateEvents: 기준일 이후 daysAhead 일 안·기준일 끝 전에 적재된 일정만, 출처 중복은 KSD 하나. 기준일 당일·일봉 힌트·기준일 뒤 적재는 제외")
  void corporateEvents_경계() {
    JudgeToolSession session = session(1L, 5, 12, 6);
    ToolContext context = new ToolContext(session.toToolContext());

    Map<String, Object> r = market.corporateEvents(List.of(ticker(1), ticker(2), ticker(3), OUTSIDER), null, context);

    assertThat(r.get("daysAhead")).isEqualTo(30);
    assertThat(r.get("collectedThrough")).as("기준일 뒤 적재(12-19) 는 수집 기준에도 넣지 않는다").isEqualTo("2026-12-12");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> events = (List<Map<String, Object>>) item(r, ticker(1)).get("events");
    assertThat(events).hasSize(1);
    assertThat(events.get(0)).containsEntry("type", "RIGHTS_ISSUE").containsEntry("typeName", "유상증자").containsEntry("effectiveDate", "2026-12-28")
        .containsEntry("daysAhead", 10L).containsEntry("newSharesPerShare", 0.25).containsEntry("issuePrice", 12000L).containsEntry("source", "KSD");
    assertThat(r.get("none")).as("감자는 기준일 뒤 적재, 일봉 힌트는 일정 아님").isEqualTo(List.of(ticker(2), ticker(3)));
    assertThat(r.get("ignored")).isEqualTo(List.of(OUTSIDER));
    assertThat(session.covered(JudgeMarketToolkit.CORPORATE_EVENTS, ticker(2))).isTrue();

    Map<String, Object> wide = market.corporateEvents(List.of(ticker(1)), 90, context);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> wideEvents = (List<Map<String, Object>>) item(wide, ticker(1)).get("events");
    assertThat(wideEvents).extracting(e -> e.get("type")).containsExactly("RIGHTS_ISSUE", "MERGER_SPLIT");
    assertThat(wideEvents.get(1)).as("합병비율은 단위 미확정이라 일정만").containsOnlyKeys("type", "typeName", "effectiveDate", "daysAhead", "source");
    assertThat(market.corporateEvents(List.of(ticker(1)), 500, context).get("daysAhead")).isEqualTo(90);
  }

  @Test
  @DisplayName("tickers 는 후보 최대 30개까지 — 후보가 32개면 앞 30개만 조회하고 truncated 표시")
  void 최대개수() {
    JudgeToolSession session = session(1L, 32, 12, 6);
    List<String> all = candidates(32).stream().map(CandidateRow::ticker).toList();

    Map<String, Object> r = market.marketStats(all, 5, new ToolContext(session.toToolContext()));

    assertThat(r.get("truncated")).isEqualTo(true);
    assertThat(session.covered(JudgeMarketToolkit.MARKET_STATS, ticker(30))).isTrue();
    assertThat(session.covered(JudgeMarketToolkit.MARKET_STATS, ticker(31))).isFalse();
  }

  @Test
  @DisplayName("ToolCallWriter: 저장·순번 최댓값·조회·보존 기간 삭제")
  void toolCallWriter() {
    long runId = insertRun();
    writer.insert(new ToolCallWriter.Row(runId, AdviceVariant.LLM_TOOLS, 1, "marketStats", "{\"tickers\":[\"000001\"]}", "{\"items\":[]}", null, 12));
    writer.insert(new ToolCallWriter.Row(runId, AdviceVariant.LLM_TOOLS, 2, "marketStats", "{}", null, "limit", 0));

    assertThat(writer.maxSeq(runId, AdviceVariant.LLM_TOOLS)).isEqualTo(2);
    assertThat(writer.maxSeq(runId, AdviceVariant.LIVE)).isZero();
    List<ToolCallWriter.Row> rows = writer.findByRun(runId, AdviceVariant.LLM_TOOLS);
    assertThat(rows).extracting(ToolCallWriter.Row::seq).containsExactly(1, 2);
    assertThat(AdvisorJson.readMap(rows.get(0).argsJson())).isEqualTo(Map.of("tickers", List.of("000001")));
    assertThat(rows.get(1).resultJson()).isNull();
    assertThat(rows.get(1).errorCode()).isEqualTo("limit");

    jdbc.update("UPDATE tb_advisor_tool_call SET created_at = NOW() - INTERVAL '40 days' WHERE run_id = ? AND seq = 1", runId);
    assertThat(writer.deleteOlderThan(30)).isEqualTo(1);
    assertThat(writer.findByRun(runId, AdviceVariant.LLM_TOOLS)).extracting(ToolCallWriter.Row::seq).containsExactly(2);
  }

  @Test
  @DisplayName("JudgeToolCallback + 실제 DB: 호출마다 순번이 오르고, 도구당 한도를 넘은 호출은 실행 없이 limit 응답 + error_code 기록(result_json NULL)")
  void 호출기록과_한도() {
    long runId = insertRun();
    JudgeToolSession session = new JudgeToolSession(runId, AdviceVariant.LLM_TOOLS, BASE, candidates(5), Instant.now().plusSeconds(60), 3, 1, 0);
    ToolContext context = new ToolContext(session.toToolContext());
    Map<String, ToolCallback> tools = callbacks();

    String first = tools.get("marketStats").call("{\"tickers\":[\"000001\"],\"days\":5}", context);
    String refused = tools.get("marketStats").call("{\"tickers\":[\"000001\"]}", context);
    String events = tools.get("corporateEvents").call("{\"tickers\":[\"000001\"]}", context);

    assertThat(AdvisorJson.readMap(first)).containsKey("items");
    assertThat(AdvisorJson.readMap(refused)).containsEntry("error", "limit");
    assertThat(AdvisorJson.readMap(events)).containsKey("items");
    List<ToolCallWriter.Row> rows = writer.findByRun(runId, AdviceVariant.LLM_TOOLS);
    assertThat(rows).extracting(ToolCallWriter.Row::seq).containsExactly(1, 2, 3);
    assertThat(rows).extracting(ToolCallWriter.Row::toolName).containsExactly("marketStats", "marketStats", "corporateEvents");
    assertThat(rows).extracting(ToolCallWriter.Row::errorCode).containsExactly(null, "limit", null);
    assertThat(rows.get(0).resultJson()).contains("\"items\"");
    assertThat(rows.get(1).resultJson()).isNull();
    assertThat(AdvisorJson.readMap(rows.get(0).argsJson())).containsEntry("days", 5);
    assertThat(session.stats()).containsEntry("toolCalls", 2).containsEntry("refused", 1);

    // 같은 run 에서 새 세션을 열면 기존 최대 순번 다음부터 잇는다(PK 충돌 없음)
    JudgeToolSession again = new JudgeToolSession(runId, AdviceVariant.LLM_TOOLS, BASE, candidates(5), Instant.now().plusSeconds(60), 3, 1,
        writer.maxSeq(runId, AdviceVariant.LLM_TOOLS));
    tools.get("marketStats").call("{\"tickers\":[\"000001\"]}", new ToolContext(again.toToolContext()));
    assertThat(writer.maxSeq(runId, AdviceVariant.LLM_TOOLS)).isEqualTo(4);
  }

  /** 운영과 같은 방식으로 감싼 DB 도구 콜백(이름 → 콜백) */
  private Map<String, ToolCallback> callbacks() {
    return java.util.Arrays.stream(org.springframework.ai.support.ToolCallbacks.from(market))
        .collect(java.util.stream.Collectors.toMap(c -> c.getToolDefinition().name(), c -> (ToolCallback) new JudgeToolCallback(c, writer)));
  }

  @Test
  @DisplayName("러너 + 실제 DB: 30후보 중 도구로 조회한 2종목을 빼면 헤더 1·후보 30·픽 28(LONG·0.55·후보 순)·diff_json.drop 2·입력 스냅샷·도구 기록이 남는다")
  void 러너_저장() {
    long runId = insertRun();
    List<CandidateRow> included = candidates(30);
    AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
    properties.getShadow().getTools().setNames(List.of("marketStats", "corporateEvents"));
    MarketJudgeClient judge = mock(MarketJudgeClient.class);
    ToolVetoResponse reply = new ToolVetoResponse(List.of(
        new ToolVetoResponse.Veto(ticker(1), "12-28 유상증자 권리락이 보유 구간 직후라 희석 위험이 크다", List.of("corporateEvents")),
        new ToolVetoResponse.Veto(ticker(2), "공매도 비중이 5일 평균보다 높아 하락 압력이 이어질 수 있다", List.of("marketStats"))),
        "유상증자 1종목과 공매도 부담 1종목을 뺐다");
    when(judge.callWithTools(any(), any(), any(), eq(ToolVetoResponse.class), any(), any(), any())).thenAnswer(invocation -> {
      // 도구 루프 흉내: 모델이 두 도구를 한 번씩 부른 뒤 답한다
      List<ToolCallback> tools = invocation.getArgument(4);
      ToolContext context = new ToolContext(invocation.getArgument(5));
      for (ToolCallback tool : tools) {
        tool.call("{\"tickers\":[\"000001\",\"000002\"]}", context);
      }
      MarketJudgeClient.CallResult<ToolVetoResponse> call = new MarketJudgeClient.CallResult<>(reply, AdvisorJson.write(reply), new DefaultUsage(100, 20),
          0, 0, "claude-x", "msg_1", Map.of("model", "claude-x"), null);
      return new MarketJudgeClient.ToolsResult<>(call, 3, 2);
    });
    LlmToolShadowRunner runner = new LlmToolShadowRunner(properties, new KisProperties(), judge, new PromptResources(), new AdviceWriter(jdbc),
        new PromptInputWriter(jdbc), writer, market, kis, txManager);
    AdvisorExecution execution = new AdvisorExecution(AdvisorRun.builder().runId(runId).jobType(AdvisorJobType.ADVISE).triggerType(AdvisorTriggerType.API).build(), BASE, properties);

    runner.run(execution, input(included, null));

    AdviceWriter advices = new AdviceWriter(jdbc);
    AdviceHeader header = advices.find(BASE, AdviceKind.DAILY, AdviceVariant.LLM_TOOLS).orElseThrow();
    assertThat(header.promptVersion()).isEqualTo("advice-tools-v1");
    assertThat(header.kospiDir()).isNull();
    assertThat(header.regimeCode()).isNull();
    assertThat(header.entryDate()).isEqualTo(BASE.plusDays(3));
    assertThat(header.diffJson()).containsEntry("liveAdviceId", 77);
    assertThat((List<?>) header.diffJson().get("drop")).hasSize(2);
    assertThat(header.guard()).containsEntry("applied", 2).containsEntry("toolCalls", 2).containsEntry("kept", 28);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_candidate WHERE advice_id = ?", Integer.class, header.adviceId())).isEqualTo(30);
    List<PickRow> picks = advices.picks(header.adviceId());
    assertThat(picks).hasSize(28);
    assertThat(picks.get(0).ticker()).isEqualTo(ticker(3));
    assertThat(picks.get(0).pickRank()).isEqualTo(1);
    assertThat(picks.get(27).pickRank()).isEqualTo(28);
    assertThat(picks).allSatisfy(p -> assertThat(p.conviction()).isEqualTo(0.55));
    assertThat(new PromptInputWriter(jdbc).find(runId, AdviceVariant.LLM_TOOLS)).hasValueSatisfying(row -> {
      assertThat(row.promptVersion()).isEqualTo("advice-tools-v1");
      assertThat(row.rawOutput()).contains("유상증자");
    });
    assertThat(writer.findByRun(runId, AdviceVariant.LLM_TOOLS)).hasSize(2);
    assertThat(execution.metadata(LlmToolShadowRunner.ADVICE_ID_KEY)).isEqualTo(header.adviceId());

    // 재실행: 같은 기준일·종류의 LLM_TOOLS 가 있으면 LLM 을 부르지 않는다
    runner.run(execution, input(included, null));
    org.mockito.Mockito.verify(judge, org.mockito.Mockito.times(1)).callWithTools(any(), any(), any(), any(), any(), any(), any());
  }
}
