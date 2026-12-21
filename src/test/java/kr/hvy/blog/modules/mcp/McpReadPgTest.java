package kr.hvy.blog.modules.mcp;

import static org.assertj.core.api.Assertions.*;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class McpReadPgTest {
  @Container static final PostgreSQLContainer PG = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
  JdbcTemplate jdbc;
  McpReadService reader;
  TransactionTemplate tx;

  @BeforeAll static void schema() throws Exception {
    try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())) {
      for (String file : List.of("stock-schema.sql", "stock-derived.sql", "advisor-schema.sql"))
        ScriptUtils.executeSqlScript(c, new ClassPathResource("db/" + file));
    }
  }
  @BeforeEach void setup() {
    var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    jdbc = new JdbcTemplate(ds);
    reader = new McpReadService(new NamedParameterJdbcTemplate(ds), JsonMapper.builder().build(),
        new org.springframework.mock.env.MockEnvironment().withProperty("scheduler.stock-macro.enabled", "false"));
    tx = McpConfig.readTransaction(new DataSourceTransactionManager(ds));
    jdbc.execute("TRUNCATE tb_stock_investor_daily, tb_stock_daily_price, tb_stock_adjust_event, tb_stock_financial, tb_stock_macro_daily, tb_stock_event_timeline, "
        + "tb_stock_news, tb_stock_global_market_daily, tb_stock_corporate_action, tb_stock_index_master, tb_stock_index_daily, tb_advisor_advice CASCADE");
    jdbc.execute("REFRESH MATERIALIZED VIEW mv_stock_adjust_factor");
  }
  @SuppressWarnings("unchecked") List<Map<String, Object>> items(Map<String, Object> result) { return (List<Map<String, Object>>) result.get("items"); }

  @Test void investorPublishesAmountsAndFreshnessWithoutVersion() {
    jdbc.execute("INSERT INTO tb_stock_investor_daily(ticker,trade_date,foreign_net_amt) VALUES "
        + "('005930','2026-01-01',-1387781000000),('005930','2026-01-02',0)");
    var result = reader.series(true,"INVESTOR","005930","2026-01-01","2026-01-02",null,50,null);
    assertThat(items(result)).hasSize(2);
    assertThat(items(result).getFirst().get("foreign_net_amt_won")).isEqualTo(-1_387_781_000_000L);
    assertThat(items(result).getFirst().get("institution_net_amt")).isNull();
    assertThat(items(result).getLast().get("foreign_net_amt_won")).isEqualTo(0);
    assertThat(items(result).getFirst()).doesNotContainKey("normalization_version");
    assertThat(result.get("dataAsOf")).isEqualTo("2026-01-02");
    assertThat(((Map<?, ?>) reader.freshness().get("dataAsOf")).get("INVESTOR")).isEqualTo("2026-01-02");
  }

  @Test void adjustedPriceAndContinuousPages() {
    for (int day = 1; day <= 4; day++) jdbc.update("INSERT INTO tb_stock_daily_price(ticker,trade_date,open_price,high_price,low_price,close_price,volume,trading_value) VALUES ('005930',?::date,100,100,100,100,10,1000)", "2026-01-0" + day);
    jdbc.execute("INSERT INTO tb_stock_adjust_event VALUES ('005930','2026-01-03','SPLIT',0.5,2,true,now())");
    jdbc.execute("REFRESH MATERIALIZED VIEW mv_stock_adjust_factor");
    var first = reader.series(true,"PRICE","005930","2026-01-01","2026-01-04",null,2,null);
    assertThat(items(first)).hasSize(2);
    assertThat(((Number) items(first).getFirst().get("adj_close")).doubleValue()).isEqualTo(50);
    assertThat(((Number) items(first).getFirst().get("raw_close")).doubleValue()).isEqualTo(100);
    // 2026-10-16: % 컬럼은 _pct 별칭으로만 나간다(물리 컬럼명은 응답에 없다). 카탈로그 필드명도 별칭
    assertThat(items(first).getFirst()).containsKey("change_rate_pct").doesNotContainKey("change_rate");
    @SuppressWarnings("unchecked") var fields = (Map<String, List<Map<String, Object>>>) reader.catalog().get("fields");
    assertThat(fields.get("vw_stock_daily_price_adj")).extracting(f -> f.get("field")).contains("change_rate_pct").doesNotContain("change_rate");
    // 뷰 컬럼엔 COMMENT 가 없어 description 이 null 이고, 원본 테이블은 DB 주석을 그대로 싣는다
    assertThat(fields.get("tb_stock_daily_price").stream().filter(f -> "change_rate_pct".equals(f.get("field"))).findFirst().orElseThrow().get("description"))
        .asString().contains("%");
    var second = reader.series(true,"PRICE","005930","2026-01-01","2026-01-04",null,2,(String) first.get("nextCursor"));
    assertThat(items(second)).extracting(x -> x.get("trade_date")).containsExactly("2026-01-03","2026-01-04");
    assertThat(second.get("nextCursor")).isNull();
    assertThatThrownBy(() -> reader.series(true,"PRICE","000001","2026-01-01","2026-01-04",null,2,(String) first.get("nextCursor"))).isInstanceOf(IllegalArgumentException.class);
  }
  @Test void financialBitemporalCutoffAndCompositeKeys() {
    jdbc.execute("INSERT INTO tb_stock_financial(ticker,fiscal_period,period_type,revision_seq,available_from,available_rule,first_seen_at,revenue) VALUES "
        + "('005930','202512','Y',0,'2026-01-01','TEST','2026-01-02T00:00:00+09:00',null),"
        + "('005930','202512','Y',1,'2026-01-01','TEST','2026-01-04T00:00:00+09:00',999),"
        + "('005930','202509','Q',0,'2026-01-01','TEST','2026-01-01T00:00:00+09:00',100),"
        + "('005930','202603','Q',0,'2026-04-01','TEST','2026-01-01T00:00:00+09:00',100)");
    var first = reader.financials("005930","2026-01-03",1,null);
    var second = reader.financials("005930","2026-01-03",1,(String)first.get("nextCursor"));
    assertThat(items(first)).hasSize(1);
    assertThat(items(second)).hasSize(1);
    // 2026-10-16: 최신순 — 같은 available_from 이면 키(202512|Y) 가 202509|Q 보다 앞, 역방향 커서로 이어진다
    assertThat(first.get("order")).isEqualTo("desc");
    assertThat(items(first).getFirst().get("fiscal_period")).isEqualTo("202512");
    assertThat(items(first).getFirst().get("revenue_eok")).isNull();
    assertThat(items(second).getFirst().get("fiscal_period")).isEqualTo("202509");
    assertThat(items(second).getFirst().get("revenue_eok")).isEqualTo(100);
    assertThat(second.get("nextCursor")).isNull();
  }
  @Test void listAdvicesSummaryByDefaultWithPickCount() {
    long runId = jdbc.queryForObject("INSERT INTO tb_advisor_run(job_type,trigger_type,status,created_at,updated_at) VALUES ('ADVISE','API','SUCCEEDED',now(),now()) RETURNING run_id", Long.class);
    long adviceId = jdbc.queryForObject("INSERT INTO tb_advisor_advice(run_id,base_date,advice_kind,variant,summary,trend_json) VALUES (?,'2026-01-02','DAILY','LIVE','요약','[{\"code\":\"BEAR\"}]'::jsonb) RETURNING advice_id", Long.class, runId);
    long abstain = jdbc.queryForObject("INSERT INTO tb_advisor_advice(run_id,base_date,advice_kind,variant,summary) VALUES (?,'2026-01-03','DAILY','LIVE','관망') RETURNING advice_id", Long.class, runId);
    jdbc.update("INSERT INTO tb_advisor_candidate(advice_id,ticker,quant_rank,quant_score,market_type,bench_index_code,signal_json) VALUES (?,'005930',1,0.7,'KOSPI','0001','{}'::jsonb),(?,'000660',2,0.6,'KOSPI','0001','{}'::jsonb)", adviceId, adviceId);
    jdbc.update("INSERT INTO tb_advisor_pick(advice_id,ticker,pick_rank,direction,conviction) VALUES (?,'005930',1,'LONG',0.7),(?,'000660',2,'LONG',0.6)", adviceId, adviceId);
    var summary = reader.advices("2026-01-01","2026-01-05",null,null,50,null);
    assertThat(summary.get("mode")).isEqualTo("summary");
    assertThat(items(summary)).hasSize(2);
    assertThat(items(summary).getFirst()).containsEntry("pick_count", 2).containsEntry("summary", "요약").containsKey("base_date").doesNotContainKeys("trend_json", "regime_json", "guard_json");
    assertThat(items(summary).getLast()).containsEntry("pick_count", 0);
    var full = reader.advices("2026-01-01","2026-01-05",null,null,50,null,false);
    assertThat(full.get("mode")).isEqualTo("full");
    assertThat(items(full).getFirst()).containsKey("trend_json").doesNotContainKey("pick_count");
    assertThat(reader.catalog().get("fields").toString()).doesNotContain("tb_advisor_advice:summary");
    assertThat(abstain).isPositive();
  }

  @Test void corporateActionsDefaultToFullHistoryNewestFirst() {
    jdbc.execute("INSERT INTO tb_stock_corporate_action(ticker,effective_date,action_type,ratio_after,source) VALUES "
        + "('187870','2015-03-02','SPLIT',0.2,'KSD'),('187870','2026-04-28','BONUS_ISSUE',1,'KSD')");
    var all = reader.actions("187870", null, null, 50, null);
    assertThat(all.get("order")).isEqualTo("desc");
    assertThat(all.get("from")).isEqualTo("0001-01-01");
    assertThat(items(all)).extracting(x -> x.get("effective_date")).containsExactly("2026-04-28", "2015-03-02");
    assertThat(all.get("dataAsOf")).as("내림차순이면 첫 항목이 최대 날짜").isEqualTo("2026-04-28");
    var paged = reader.actions("187870", null, null, 1, null);
    assertThat(items(paged)).hasSize(1);
    assertThat(items(reader.actions("187870", null, null, 1, (String) paged.get("nextCursor"))).getFirst().get("effective_date")).isEqualTo("2015-03-02");
    assertThat(items(reader.actions("187870", "2026-01-01", null, 50, null))).hasSize(1);
  }
  @Test void macroPublicationDelayAndLiveBackfill() {
    jdbc.execute("INSERT INTO tb_stock_macro_daily(series_code,obs_date,value,source,available_from) VALUES ('VIX','2026-01-01',20,'CBOE','2026-01-02'),('VIX','2026-01-02',30,'CBOE','2026-01-03')");
    assertThat(items(reader.series(false,"MACRO","VIX","2026-01-01","2026-01-02",null,50,null))).hasSize(1);
    jdbc.execute("INSERT INTO tb_stock_event_timeline(theme_code,obs_date,source,article_vol) VALUES ('WAR','2026-01-01','LIVE',10),('WAR','2026-01-01','BACKFILL',20)");
    assertThat(items(reader.series(false,"EVENT","WAR","2026-01-01","2026-01-02",null,50,null)).getFirst().get("article_vol")).isEqualTo(10);
    assertThat(items(reader.series(false,"EVENT","WAR","2026-01-01","2026-01-02","BACKFILL",50,null)).getFirst().get("article_vol")).isEqualTo(20);
    assertThat(items(reader.advices("2026-01-01","2026-01-02",null,null,50,null))).isEmpty();
  }
  @Test void sqlDeadlineAndReadOnlyEnforced() {
    assertThatThrownBy(() -> tx.execute(s -> {
      jdbc.execute("SET LOCAL statement_timeout = 50");
      jdbc.execute("SELECT pg_sleep(0.2)"); return null;
    })).isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
    assertThatThrownBy(() -> tx.execute(s -> {
      jdbc.execute("SET TRANSACTION READ ONLY");
      jdbc.update("INSERT INTO tb_stock_adjust_event VALUES ('WRITE','2026-01-01','SPLIT',1,1,true,now())");
      return null;
    })).hasRootCauseMessage("ERROR: cannot execute INSERT in a read-only transaction");
    // Tool boundary config uses the requested production 5 second statement timeout.
    tx.execute(s -> { jdbc.execute("SET LOCAL statement_timeout = 5000");
      assertThat(jdbc.queryForObject("SHOW statement_timeout",String.class)).isEqualTo("5s"); return null; });
  }
  @Test void explicitProjectionDoesNotPublishNewColumns() {
    jdbc.execute("ALTER TABLE tb_stock_master ADD COLUMN IF NOT EXISTS secret_future_column text");
    jdbc.execute("INSERT INTO tb_stock_master(ticker,stock_name,market_type,security_group,created_at,updated_at,secret_future_column) "
        + "VALUES ('SAFE','Safe','KOSPI','ST',now(),now(),'must-not-leak') ON CONFLICT (ticker) DO NOTHING");
    assertThat(reader.master("SAFE").toString()).doesNotContain("secret_future_column", "must-not-leak", "created_by");
    assertThat(reader.catalog().toString()).doesNotContain("secret_future_column");
  }

  @Test void allSourcesAndFreshnessWorkWithoutMetrics() {
    for (String type : McpReadService.STOCK.keySet())
      assertThat(reader.series(true,type,"005930",null,null,null,null,null)).containsKey("items");
    for (String type : McpReadService.MARKET.keySet())
      assertThat(reader.series(false,type,"0001",null,null,null,null,null)).containsKey("items");
    assertThat(reader.freshness()).containsKeys("dataAsOf", "latestAdviceByKind");
    assertThatThrownBy(() -> reader.series(true,"PRICE","005930","invalid",null,null,null,null)).isInstanceOf(java.time.format.DateTimeParseException.class);
    assertThatThrownBy(() -> reader.series(true,"PRICE","005930",null,null,null,null,"bad-cursor")).isInstanceOf(IllegalArgumentException.class);
    var future = reader.series(true,"PRICE","005930",null,"2999-01-01",null,null,null);
    assertThat(future.get("requestedAsOf")).isEqualTo("2999-01-01");
    assertThat(future.get("queryTo")).isEqualTo(kr.hvy.blog.modules.stock.domain.model.MarketClock.today().toString());
  }

  @Test void perToolStatementTimeout() {
    // screeningTop 실시간 경로(2026-10-16 P1-7)·signalIc 국면별 조회(2026-12-21)만 15s(트랜잭션 20s), 나머지는 5s(10s)
    var manager = tx.getTransactionManager(); // jdbc 와 같은 DataSource 여야 SET LOCAL 이 같은 커넥션에 적용된다
    for (var expected : Map.of("screeningTop", "15s", "signalIc", "15s", "testRead", "5s").entrySet()) {
      var callback = org.mockito.Mockito.mock(org.springframework.ai.tool.ToolCallback.class);
      org.mockito.Mockito.when(callback.getToolDefinition()).thenReturn(org.springframework.ai.tool.definition.ToolDefinition.builder()
          .name(expected.getKey()).description("t").inputSchema("{\"type\":\"object\"}").build());
      org.mockito.Mockito.when(callback.call(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> "{\"statementTimeout\":\"" + jdbc.queryForObject("SHOW statement_timeout", String.class) + "\"}");
      var result = McpConfig.call(callback, Map.of(), JsonMapper.builder().build(),
          McpConfig.readTransaction(manager, McpConfig.TRANSACTION_TIMEOUT_S.getOrDefault(expected.getKey(), 10)), jdbc);
      assertThat(result.isError()).as(expected.getKey()).isFalse();
      assertThat(result.structuredContent().toString()).as(expected.getKey()).contains("statementTimeout=" + expected.getValue());
    }
  }

  @Test void toolBoundaryClassifiesTimeoutAndPreventsWrites() {
    var callback = org.mockito.Mockito.mock(org.springframework.ai.tool.ToolCallback.class);
    org.mockito.Mockito.when(callback.getToolDefinition()).thenReturn(org.springframework.ai.tool.definition.ToolDefinition.builder()
        .name("testRead").description("Read test").inputSchema("{\"type\":\"object\"}").build());
    org.mockito.Mockito.when(callback.call(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
        .thenAnswer(invocation -> {
          jdbc.execute("SET LOCAL statement_timeout = 20");
          jdbc.execute("SELECT pg_sleep(0.1)");
          return "{}";
        });
    var timeout = McpConfig.call(callback, Map.of(), JsonMapper.builder().build(), tx, jdbc);
    assertThat(timeout.isError()).isTrue();
    assertThat(timeout.structuredContent().toString()).contains("timeout");
    org.mockito.Mockito.when(callback.call(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
        .thenAnswer(invocation -> {
          jdbc.execute("INSERT INTO tb_stock_adjust_event VALUES ('WRITE','2026-01-01','SPLIT',1,1,true,now())");
          return "{}";
        });
    var write = McpConfig.call(callback, Map.of(), JsonMapper.builder().build(), tx, jdbc);
    assertThat(write.isError()).isTrue();
    assertThat(write.structuredContent().toString()).contains("internal").doesNotContain("INSERT", "tb_stock");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM tb_stock_adjust_event WHERE ticker='WRITE'", Integer.class)).isZero();
  }

  @Test void freshnessListsDisabledCollectors() {
    // 2026-10-16: 설정으로 꺼진 수집(MACRO·EVENT·NEWS)은 disabled 로 함께 보인다 — 멈춘 날짜를 장애로 읽지 않게. kis.stats 는 기본 true 라 없다
    @SuppressWarnings("unchecked") List<Map<String, Object>> disabled = (List<Map<String, Object>>) reader.freshness().get("disabled");
    assertThat(disabled).extracting(m -> m.get("flag"))
        .containsExactly("scheduler.stock-macro.enabled", "scheduler.stock-eventfeed.enabled", "advisor.news.enabled");
    assertThat(disabled.getFirst()).containsEntry("sources", List.of("MACRO"));
    var on = new McpReadService(new NamedParameterJdbcTemplate(jdbc.getDataSource()), JsonMapper.builder().build(),
        new org.springframework.mock.env.MockEnvironment().withProperty("scheduler.stock-macro.enabled", "true").withProperty("scheduler.stock-eventfeed.enabled", "true")
            .withProperty("advisor.news.enabled", "true").withProperty("kis.stats.enabled", "false"));
    assertThat(on.disabledSwitches()).extracting(m -> m.get("flag")).containsExactly("kis.stats.enabled");
  }

  @Test void freshnessShapeAndLatestDatePerSource() {
    // NEWS 는 KST 날짜: 01-02 23:30 과 01-03 00:10 (KST) → 최신은 01-03. 미래 가격 행은 제외돼 RAW_PRICE 는 01-05.
    jdbc.execute("INSERT INTO tb_stock_news(source,published_at,title,title_hash) VALUES ('GDELT','2026-01-02T23:30:00+09:00','a','\\x01'),('GDELT','2026-01-03T00:10:00+09:00','b','\\x02')");
    String future = kr.hvy.blog.modules.stock.domain.model.MarketClock.today().plusDays(1).toString();
    jdbc.update("INSERT INTO tb_stock_daily_price(ticker,trade_date,open_price,high_price,low_price,close_price,volume,trading_value) VALUES ('005930','2026-01-05',1,1,1,1,1,1),('005930',?::date,1,1,1,1,1,1)", future);
    jdbc.execute("INSERT INTO tb_stock_global_market_daily(symbol,trade_date,market_div,close_price) VALUES ('SPX','2026-01-06','N',100)");
    jdbc.execute("INSERT INTO tb_stock_financial(ticker,fiscal_period,period_type,revision_seq,available_from,available_rule) VALUES ('005930','202512','Y',0,'2026-01-07','TEST')");
    var result = reader.freshness();
    assertThat(result.keySet()).containsExactly("today", "dataAsOf", "disabled", "latestAdviceByKind");
    @SuppressWarnings("unchecked") Map<String, Object> dataAsOf = (Map<String, Object>) result.get("dataAsOf");
    var expectedKeys = new java.util.HashSet<>(McpReadService.STOCK.keySet());
    expectedKeys.addAll(McpReadService.MARKET.keySet());
    expectedKeys.addAll(List.of("FINANCIAL", "NEWS"));
    assertThat(dataAsOf.keySet()).containsExactlyInAnyOrderElementsOf(expectedKeys);
    assertThat(dataAsOf.values()).allMatch(v -> v == null || v.toString().matches("\\d{4}-\\d{2}-\\d{2}"));
    assertThat(dataAsOf).containsEntry("NEWS", "2026-01-03").containsEntry("RAW_PRICE", "2026-01-05").containsEntry("PRICE", "2026-01-05")
        .containsEntry("GLOBAL", "2026-01-06").containsEntry("FINANCIAL", "2026-01-07").containsEntry("METRIC", null).containsEntry("EVENT", null);
  }

  @Test void freshnessIndexesExist() {
    // 정본 스키마(stock-schema/stock-derived)와 migrate 20261016_02 가 어긋나지 않게 고정한다
    List<String> names = jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE indexname IN ('idx_mv_stock_index_metric_date','idx_mv_stock_sector_daily_date',"
        + "'idx_mv_stock_market_breadth_daily_date','idx_stock_global_market_daily_date','idx_stock_financial_available_from') ORDER BY 1", String.class);
    assertThat(names).hasSize(5);
  }

  @Test void catalogUsesOnlyDataTables() {
    jdbc.execute("INSERT INTO tb_stock_index_master(index_code,index_name,is_active) VALUES ('0001','코스피',true)");
    jdbc.execute("INSERT INTO tb_stock_index_daily(index_code,trade_date,open_price,high_price,low_price,close_price) VALUES ('0001','2026-01-02',100,100,100,100),('1032','2026-01-02',50,50,50,50)");
    var catalog = reader.catalog();
    assertThat(catalog).containsKeys("INDEX","SECTOR","EVENT","fields");
    assertThat(catalog.toString()).doesNotContain("access_token","tb_advisor_chat","raw_json");
    // 2026-10-16: 지수 카탈로그에 업종명·활성, 마스터에 없는 코드(1032)는 code 만. 시계열 응답은 최상위 codeName
    @SuppressWarnings("unchecked") var index = (List<Map<String, Object>>) catalog.get("INDEX");
    assertThat(index).contains(Map.of("code", "0001", "name", "코스피", "active", true), Map.of("code", "1032"));
    assertThat(reader.series(false, "INDEX", "0001", "2026-01-01", "2026-01-03", null, 50, null)).containsEntry("codeName", "코스피");
    assertThat(reader.series(false, "INDEX", "1032", "2026-01-01", "2026-01-03", null, 50, null)).doesNotContainKey("codeName");
    assertThat(reader.series(true, "RAW_PRICE", "005930", null, null, null, 50, null)).doesNotContainKey("codeName");
  }
}
