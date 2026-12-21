package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.hvy.blog.modules.advisor.application.chat.tool.ToolJson;
import kr.hvy.blog.modules.stock.domain.code.CorporateActionType;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 도구 판단(LLM_TOOLS)의 DB 도구 2종 — 일괄 조회형(tickers[] 최대 30)이라 LLM 라운드를 줄인다. 기준일은 모델 인자가 아니라 세션의 판단 기준일이고,
 * 어떤 SQL 도 기준일보다 미래의 관측값을 읽지 않는다(룩어헤드 금지).
 * <ul>
 *   <li>{@value #MARKET_STATS}: tb_stock_market_stat_daily(공매도·신용·대주·프로그램매매)의 기준일 이하 최근 N거래일을 종목별 최신값 + 기간 변화로 압축</li>
 *   <li>{@value #CORPORATE_EVENTS}: tb_stock_corporate_action 의 기준일 이후 daysAhead 일 안 기업행사 일정. 주간 수집이라 "수집 시점 기준" 이며,
 *       기준일이 끝나기 전에 적재된 행만 본다 — 기준일 시점에 이미 공시·수집된 일정만 "예정" 으로 돌려준다</li>
 * </ul>
 * 도구 이름은 {@code AdvisorProperties.Tools.KNOWN_NAMES} 와 같아야 한다.
 */
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
@RequiredArgsConstructor
public class JudgeMarketToolkit {

  public static final String MARKET_STATS = "marketStats";
  public static final String CORPORATE_EVENTS = "corporateEvents";
  static final int STATS_DEFAULT_DAYS = 5;
  static final int STATS_MAX_DAYS = 20;
  static final int EVENTS_DEFAULT_DAYS = 30;
  static final int EVENTS_MAX_DAYS = 90;
  static final String TICKERS_DESC = "후보 종목코드 배열(최대 30). 여러 종목을 한 번에 넣는다. 후보가 아닌 코드는 무시된다";

  /** 종목별 기준일 이하 최근 :days 거래일. :floor 는 스캔 하한(거래일 N 개를 넉넉히 덮는 달력 일수) */
  static final String MARKET_STATS_SQL = """
      SELECT t.ticker, t.trade_date, t.short_sale_ratio, t.credit_loan_qty, t.credit_loan_ratio, t.stock_loan_qty, t.program_net_qty
        FROM (SELECT s.ticker, s.trade_date, s.short_sale_ratio, s.credit_loan_qty, s.credit_loan_ratio, s.stock_loan_qty, s.program_net_qty,
                     ROW_NUMBER() OVER (PARTITION BY s.ticker ORDER BY s.trade_date DESC) AS rn
                FROM tb_stock_market_stat_daily s
               WHERE s.ticker IN (:tickers) AND s.trade_date <= :baseDate AND s.trade_date >= :floor) t
       WHERE t.rn <= :days
       ORDER BY t.ticker, t.trade_date
      """;

  /**
   * 기준일 이후 :until 까지의 기업행사(일봉 힌트 제외). 같은 (종목, 효력일, 유형)이 출처별로 겹치면 예탁원(KSD) 행 하나만.
   * created_at &lt; :cutoff(기준일 다음 날 0시 KST) — 기준일 뒤에 적재된 일정은 기준일 시점에 알 수 없었던 정보다.
   */
  static final String CORPORATE_EVENTS_SQL = """
      SELECT DISTINCT ON (a.ticker, a.effective_date, a.action_type)
             a.ticker, a.effective_date, a.action_type, a.ratio_before, a.ratio_after, a.cash_amount, a.source
        FROM tb_stock_corporate_action a
       WHERE a.ticker IN (:tickers) AND a.effective_date > :baseDate AND a.effective_date <= :until
         AND a.action_type <> 'CHART_HINT' AND a.created_at < :cutoff
       ORDER BY a.ticker, a.effective_date, a.action_type, (a.source = 'KSD') DESC, a.created_at DESC
      """;
  static final String CORPORATE_COLLECTED_SQL = "SELECT MAX(created_at) FROM tb_stock_corporate_action WHERE source = 'KSD' AND created_at < :cutoff";

  static final String STATS_NOTE = "…Pct 는 %(1=1%), …ChgPct 는 창 첫날 대비 마지막 날 변화율(%), …Qty 는 주, programNetQtySum 은 프로그램 순매수 수량(주) 합, "
      + "programNetSellDays 는 프로그램 순매수 수량이 음수인 날 수. 값이 없는 칸은 수집 결측";
  static final String EVENTS_NOTE = "주간 수집(예탁원) 자료의 수집 시점 기준 — 수집 뒤 공시된 일정은 없을 수 있다. daysAhead 는 기준일부터의 달력 일수. "
      + "newSharesPerShare 는 주당 신주 배정 주수, …Price·cashPerShare 는 원, faceValue… 는 액면가(원), listedShares 는 주. "
      + "감자·합병분할은 비율 단위가 확정되지 않아 일정만 준다";

  private final JudgeToolSupport support;
  private final NamedParameterJdbcTemplate jdbc;

  @Tool(name = MARKET_STATS, description = "후보 종목들의 최근 N거래일(기준일 이하) 공매도 비중·신용 융자 잔고·대주 잔고·프로그램 순매수를 종목별로 압축해 돌려준다: "
      + "최신값, 기간 평균·최대, 창 첫날 대비 변화율(%), 프로그램 순매수 합·순매도 일수. 공매도·신용·대차 급증이나 프로그램 대량 순매도를 확인할 때 쓴다.")
  public Map<String, Object> marketStats(
      @ToolParam(description = TICKERS_DESC) List<String> tickers,
      @ToolParam(required = false, description = "거래일 수 1~20 (기본 5)") Integer days, ToolContext context) {
    return support.query(MARKET_STATS, context, session -> {
      JudgeToolSession.Tickers accepted = session.accept(tickers);
      if (accepted.accepted().isEmpty()) {
        return accepted.annotate(ToolJson.error(ToolJson.ERROR_BAD_ARGUMENT, "후보 종목코드가 없습니다", session.baseDate()));
      }
      int n = JudgeToolSupport.clamp(days, STATS_DEFAULT_DAYS, STATS_MAX_DAYS);
      LocalDate base = session.baseDate();
      MapSqlParameterSource params = new MapSqlParameterSource()
          .addValue("tickers", accepted.accepted())
          .addValue("baseDate", base)
          .addValue("floor", base.minusDays(n * 3L + 10))
          .addValue("days", n);
      List<StatRow> rows = jdbc.query(MARKET_STATS_SQL, params, JudgeMarketToolkit::statRow);
      Map<String, List<StatRow>> byTicker = new LinkedHashMap<>();
      for (StatRow row : rows) {
        byTicker.computeIfAbsent(row.ticker(), k -> new ArrayList<>()).add(row);
      }
      List<Map<String, Object>> items = new ArrayList<>();
      List<String> missing = new ArrayList<>();
      for (String ticker : accepted.accepted()) {
        List<StatRow> series = byTicker.get(ticker);
        if (series == null || series.isEmpty()) {
          missing.add(ticker);
        } else {
          items.add(summarizeStats(ticker, series));
        }
      }
      session.cover(MARKET_STATS, accepted.accepted());
      Map<String, Object> m = ToolJson.obj();
      m.put("asOf", base.toString());
      m.put("days", n);
      m.put("items", items);
      if (!missing.isEmpty()) {
        m.put("missing", missing);
      }
      m.put("note", STATS_NOTE);
      return accepted.annotate(m);
    });
  }

  @Tool(name = CORPORATE_EVENTS, description = "후보 종목들의 기준일 이후 daysAhead일 안 기업행사 일정(유상증자·무상증자·합병분할·감자·액면분할/병합·추가상장·배당)을 돌려준다. "
      + "희석·권리락·거래정지 위험이 window 구간에 걸리는지 확인할 때 쓴다. 주간 수집 자료라 수집 시점 기준이다. none 은 일정이 없는 종목.")
  public Map<String, Object> corporateEvents(
      @ToolParam(description = TICKERS_DESC) List<String> tickers,
      @ToolParam(required = false, description = "기준일 이후 달력 일수 1~90 (기본 30)") Integer daysAhead, ToolContext context) {
    return support.query(CORPORATE_EVENTS, context, session -> {
      JudgeToolSession.Tickers accepted = session.accept(tickers);
      if (accepted.accepted().isEmpty()) {
        return accepted.annotate(ToolJson.error(ToolJson.ERROR_BAD_ARGUMENT, "후보 종목코드가 없습니다", session.baseDate()));
      }
      int ahead = JudgeToolSupport.clamp(daysAhead, EVENTS_DEFAULT_DAYS, EVENTS_MAX_DAYS);
      LocalDate base = session.baseDate();
      OffsetDateTime cutoff = cutoff(base);
      MapSqlParameterSource params = new MapSqlParameterSource()
          .addValue("tickers", accepted.accepted())
          .addValue("baseDate", base)
          .addValue("until", base.plusDays(ahead))
          .addValue("cutoff", cutoff);
      List<EventRow> rows = jdbc.query(CORPORATE_EVENTS_SQL, params, JudgeMarketToolkit::eventRow);
      Map<String, List<Map<String, Object>>> byTicker = new LinkedHashMap<>();
      for (EventRow row : rows) {
        byTicker.computeIfAbsent(row.ticker(), k -> new ArrayList<>()).add(event(row, base));
      }
      List<Map<String, Object>> items = new ArrayList<>();
      List<String> none = new ArrayList<>();
      for (String ticker : accepted.accepted()) {
        List<Map<String, Object>> events = byTicker.get(ticker);
        if (events == null) {
          none.add(ticker);
        } else {
          Map<String, Object> item = ToolJson.obj();
          item.put("ticker", ticker);
          item.put("events", events);
          items.add(item);
        }
      }
      session.cover(CORPORATE_EVENTS, accepted.accepted());
      Timestamp collected = jdbc.queryForObject(CORPORATE_COLLECTED_SQL, new MapSqlParameterSource("cutoff", cutoff), Timestamp.class);
      Map<String, Object> m = ToolJson.obj();
      m.put("asOf", base.toString());
      m.put("daysAhead", ahead);
      ToolJson.put(m, "collectedThrough", collected == null ? null : collected.toInstant().atZone(MarketClock.KST).toLocalDate().toString());
      m.put("items", items);
      if (!none.isEmpty()) {
        m.put("none", none);
      }
      m.put("note", EVENTS_NOTE);
      return accepted.annotate(m);
    });
  }

  /**
   * 기준일 다음 날 0시(KST) — 이 시각 전에 적재된 행만 기준일 시점에 알 수 있던 정보다.
   */
  static OffsetDateTime cutoff(LocalDate baseDate) {
    Instant next = baseDate.plusDays(1).atStartOfDay(MarketClock.KST).toInstant();
    return next.atOffset(ZoneOffset.UTC);
  }

  /**
   * 시장 통계 1행. 단위가 DDL 주석으로 확정된 칸만 읽는다(비율 %, 잔고·수량 주). program_net_amt·short_sale_amt·credit_loan_amt 는 수집 원문 금액이라
   * 단위가 확정되지 않아(stock-schema.sql 의 COMMENT 에 단위 없음, StockMarketStatCollectService 가 변환 없이 저장) 읽지 않는다 — 원/백만원 오독이 제외 사유를 틀어지게 한다
   */
  record StatRow(String ticker, LocalDate date, BigDecimal shortSaleRatio, Long creditLoanQty, BigDecimal creditLoanRatio, Long stockLoanQty,
                 Long programNetQty) {
  }

  /** 기업행사 1행 */
  record EventRow(String ticker, LocalDate effectiveDate, String actionType, BigDecimal ratioBefore, BigDecimal ratioAfter, BigDecimal cashAmount,
                  String source) {
  }

  private static StatRow statRow(ResultSet rs, int i) throws SQLException {
    return new StatRow(rs.getString("ticker"), rs.getObject("trade_date", LocalDate.class), rs.getBigDecimal("short_sale_ratio"),
        longOrNull(rs, "credit_loan_qty"), rs.getBigDecimal("credit_loan_ratio"), longOrNull(rs, "stock_loan_qty"), longOrNull(rs, "program_net_qty"));
  }

  private static EventRow eventRow(ResultSet rs, int i) throws SQLException {
    return new EventRow(rs.getString("ticker"), rs.getObject("effective_date", LocalDate.class), rs.getString("action_type"),
        rs.getBigDecimal("ratio_before"), rs.getBigDecimal("ratio_after"), rs.getBigDecimal("cash_amount"), rs.getString("source"));
  }

  private static Long longOrNull(ResultSet rs, String column) throws SQLException {
    long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }

  /**
   * 종목 1개의 시계열(오래된 순) → 압축 행. 최신값은 창 안의 마지막 비결측 값이다(출처별 수집 시각이 달라 마지막 날 칸이 빌 수 있다).
   */
  static Map<String, Object> summarizeStats(String ticker, List<StatRow> series) {
    Map<String, Object> m = ToolJson.obj();
    m.put("ticker", ticker);
    m.put("n", series.size());
    m.put("from", series.getFirst().date().toString());
    m.put("latestDate", series.getLast().date().toString());
    List<BigDecimal> shortRatios = series.stream().map(StatRow::shortSaleRatio).filter(Objects::nonNull).toList();
    if (!shortRatios.isEmpty()) {
      m.put("shortSaleRatioPct", JudgeToolSupport.r2(shortRatios.getLast()));
      m.put("shortSaleRatioAvgPct", JudgeToolSupport.r2(shortRatios.stream().mapToDouble(BigDecimal::doubleValue).average().orElse(Double.NaN)));
      m.put("shortSaleRatioMaxPct", JudgeToolSupport.r2(shortRatios.stream().mapToDouble(BigDecimal::doubleValue).max().orElse(Double.NaN)));
    }
    List<BigDecimal> creditRatios = series.stream().map(StatRow::creditLoanRatio).filter(Objects::nonNull).toList();
    if (!creditRatios.isEmpty()) {
      m.put("creditLoanRatioPct", JudgeToolSupport.r2(creditRatios.getLast()));
    }
    List<Long> credit = series.stream().map(StatRow::creditLoanQty).filter(Objects::nonNull).toList();
    if (!credit.isEmpty()) {
      m.put("creditLoanQty", credit.getLast());
      ToolJson.put(m, "creditLoanQtyChgPct", JudgeToolSupport.changePct(credit.getFirst(), credit.getLast()));
    }
    List<Long> stockLoan = series.stream().map(StatRow::stockLoanQty).filter(Objects::nonNull).toList();
    if (!stockLoan.isEmpty()) {
      m.put("stockLoanQty", stockLoan.getLast());
      ToolJson.put(m, "stockLoanQtyChgPct", JudgeToolSupport.changePct(stockLoan.getFirst(), stockLoan.getLast()));
    }
    List<Long> programQty = series.stream().map(StatRow::programNetQty).filter(Objects::nonNull).toList();
    if (!programQty.isEmpty()) {
      m.put("programNetQtySum", programQty.stream().mapToLong(Long::longValue).sum());
      m.put("programNetSellDays", programQty.stream().filter(q -> q < 0).count());
    }
    return m;
  }

  /**
   * 기업행사 1행 → 응답 항목. 수치는 단위·뜻이 확정된 유형만 이름을 붙여 싣는다(CorporateActionMapper 의 칸 매핑, stock-schema.sql 의 ratio_after·cash_amount
   * COMMENT 근거): 무상·유상증자 ratio_after = 주당 신주 배정 주수, cash_amount = 원(유상 발행가·추가상장 발행가·주당 배당금), 액면분할·병합 ratio_before/after =
   * 액면가(원), 추가상장 ratio_after = 상장 주식수. 감자(reduce_cap_rate)·합병분할(merge_rate) 비율과 배당 주식배당률은 단위가 확정되지 않아 싣지 않는다.
   */
  static Map<String, Object> event(EventRow row, LocalDate baseDate) {
    Map<String, Object> m = ToolJson.obj();
    m.put("type", row.actionType());
    ToolJson.put(m, "typeName", typeName(row.actionType()));
    m.put("effectiveDate", row.effectiveDate().toString());
    m.put("daysAhead", ChronoUnit.DAYS.between(baseDate, row.effectiveDate()));
    switch (row.actionType()) {
      case "RIGHTS_ISSUE" -> {
        ToolJson.put(m, "newSharesPerShare", row.ratioAfter() == null ? null : ToolJson.r4(row.ratioAfter()));
        ToolJson.put(m, "issuePrice", row.cashAmount() == null ? null : ToolJson.r0(row.cashAmount()));
      }
      case "BONUS_ISSUE" -> ToolJson.put(m, "newSharesPerShare", row.ratioAfter() == null ? null : ToolJson.r4(row.ratioAfter()));
      case "SPLIT", "REVERSE_SPLIT" -> {
        ToolJson.put(m, "faceValueBefore", row.ratioBefore() == null ? null : ToolJson.r0(row.ratioBefore()));
        ToolJson.put(m, "faceValueAfter", row.ratioAfter() == null ? null : ToolJson.r0(row.ratioAfter()));
      }
      case "LISTING" -> {
        ToolJson.put(m, "listedShares", row.ratioAfter() == null ? null : ToolJson.r0(row.ratioAfter()));
        ToolJson.put(m, "issuePrice", row.cashAmount() == null ? null : ToolJson.r0(row.cashAmount()));
      }
      case "DIVIDEND" -> ToolJson.put(m, "cashPerShare", row.cashAmount() == null ? null : ToolJson.r0(row.cashAmount()));
      default -> {
        // 감자·합병분할: 일정만(비율 단위 미확정)
      }
    }
    m.put("source", row.source());
    return m;
  }

  /**
   * 유형 코드의 한글 이름(모르는 코드는 null).
   */
  static String typeName(String code) {
    for (CorporateActionType type : CorporateActionType.values()) {
      if (type.getCode().equals(code)) {
        return type.getDesc();
      }
    }
    return null;
  }
}
