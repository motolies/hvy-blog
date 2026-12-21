package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import kr.hvy.blog.modules.advisor.application.chat.tool.ToolJson;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisValues;
import kr.hvy.blog.modules.stock.client.dto.KisInvestOpinionResponse;
import kr.hvy.blog.modules.stock.client.dto.KisLoanTransResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 도구 판단(LLM_TOOLS)의 KIS 도구 2종 — 종목마다 KIS 를 부르고 종목별로 압축한다. DB 트랜잭션을 열지 않는다(커넥션을 쥔 채 외부 호출 금지).
 * <ul>
 *   <li>{@value #INVEST_OPINIONS}: 종목투자의견 [기준일 − days, 기준일] — 건수, 최근 의견·목표가, 기준일 원 종가 대비 목표가 괴리(%), 기간 내 의견 상향·하향 수</li>
 *   <li>{@value #LOAN_TRANSACTIONS}: 일별 대차거래추이 — 기준일 이하 최근 N거래일의 대차 잔고 최신값과 기간 증감</li>
 * </ul>
 * 종목 하나가 실패해도 나머지는 계속하고 그 종목은 {@code {ticker, error, message}} 로 표시한다(KisApiException·재시도 소진 포함). 포트가 아직 구현되지 않았으면
 * (UnsupportedOperationException, KIS 신규 API 트랙 통합 전) 같은 방식으로 흡수한다. 자료 없음은 어댑터가 빈 목록으로 준다(n=0). KIS 호출은 세션의 run 소속
 * 컨텍스트로 기존 리미터를 탄다. 어댑터가 [from, to] 밖·일자 불명 행을 이미 지우지만 기준일보다 미래 일자의 행은 여기서도 버린다(룩어헤드 방어).
 * <p>
 * 단위(트랙 K, 2026-12-21 — KIS 예제 근거·실측 전): 목표가·종가 원, 대차 주수 주. 대차 금액(rmnd_amt)은 원/백만원 미확정이라 응답에 넣지 않고,
 * 괴리율(dprt·nday_dprt)·선물괴리(stft_esdg)·의견 코드(invt_opnn_cls_code)는 뜻·단위가 확정되지 않아 쓰지 않는다. 증권사 구분 필드가 없어(한 일자에 여러 행 가능)
 * 행끼리 목표가를 비교하지 않고, 의견 변경은 각 행의 현재·직전 의견 문구로만 센다.
 * <p>
 * DTO 필드 접근은 {@link #opinion}·{@link #loanDay} 두 매핑 메서드에만 있다 — KIS 응답 필드가 실측으로 보정되면 여기만 고친다.
 * {@code KisProperties.isConfigured()} 가 false 면 이 도구들은 LLM 에 주지 않는다(LlmToolShadowRunner).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
@RequiredArgsConstructor
public class JudgeKisToolkit {

  public static final String INVEST_OPINIONS = "investOpinions";
  public static final String LOAN_TRANSACTIONS = "loanTransactions";
  static final int OPINION_DEFAULT_DAYS = 30;
  static final int OPINION_MAX_DAYS = 90;
  static final int LOAN_DEFAULT_DAYS = 10;
  static final int LOAN_MAX_DAYS = 20;
  /** 최근 의견 표본 수 */
  static final int RECENT_OPINIONS = 3;
  static final int MESSAGE_LIMIT = 200;
  static final String ERROR_UNSUPPORTED = "unsupported";
  static final String ERROR_KIS = "kis_error";

  static final String OPINION_NOTE = "targetPrice·avgTargetPrice 는 원(단위 실측 전 — KIS 예제 근거), targetUpsidePct 는 기준일 종가 대비 목표가 괴리(%, 음수면 "
      + "목표가가 종가 아래). opinionChanges 는 직전 의견과 문구가 다른 건수, upgrades/downgrades 는 그중 의견 문구로 등급이 분명히 오르내린 건수"
      + "(알 수 없는 문구는 세지 않는다). 증권사 구분이 없어 행끼리 목표가를 비교하지 않는다. n=0 은 기간 내 의견 없음";
  static final String LOAN_NOTE = "balanceShares 는 대차 잔고 주수, balanceSharesChgPct 는 창 첫날 대비 마지막 날 변화율(%), newSharesSum/redeemedSharesSum 은 "
      + "기간 신규 체결·상환 주수 합(주 — 단위 실측 전, KIS 예제 근거). 대차 금액은 단위가 확정되지 않아 주지 않는다";

  private final JudgeToolSupport support;
  private final KisMarketDataPort port;

  @Tool(name = INVEST_OPINIONS, description = "후보 종목들의 최근 days일(기준일까지) 증권사 투자의견·목표가를 종목별로 압축해 돌려준다: 건수, 최근 의견·목표가, "
      + "기준일 종가 대비 목표가 괴리(%), 의견 변경·상향·하향 수, 최근 의견 3건. 투자의견 하향·목표가 하회를 확인할 때 쓴다. 종목별 error 는 그 종목 조회 실패다.")
  public Map<String, Object> investOpinions(
      @ToolParam(description = JudgeMarketToolkit.TICKERS_DESC) List<String> tickers,
      @ToolParam(required = false, description = "기준일까지 달력 일수 1~90 (기본 30)") Integer days, ToolContext context) {
    return support.external(INVEST_OPINIONS, context, session -> {
      int n = JudgeToolSupport.clamp(days, OPINION_DEFAULT_DAYS, OPINION_MAX_DAYS);
      LocalDate base = session.baseDate();
      return perTicker(INVEST_OPINIONS, session, tickers, n, OPINION_NOTE, ticker -> {
        List<Opinion> rows = port.fetchInvestOpinion(ticker, base.minusDays(n), base, session.kisContext().withTarget(ticker)).stream()
            .map(JudgeKisToolkit::opinion).filter(o -> o.date() != null && !o.date().isAfter(base)).toList();
        return summarizeOpinions(ticker, rows, session.refRawClose(ticker));
      });
    });
  }

  @Tool(name = LOAN_TRANSACTIONS, description = "후보 종목들의 최근 N거래일(기준일 이하) 대차거래 잔고와 증감을 종목별로 압축해 돌려준다: 최신 잔고 주수, 창 첫날 대비 변화율(%), "
      + "신규 체결·상환 주수 합. 대차 잔고 급증(공매도 대기 물량)을 확인할 때 쓴다. 종목별 error 는 그 종목 조회 실패다.")
  public Map<String, Object> loanTransactions(
      @ToolParam(description = JudgeMarketToolkit.TICKERS_DESC) List<String> tickers,
      @ToolParam(required = false, description = "거래일 수 1~20 (기본 10)") Integer days, ToolContext context) {
    return support.external(LOAN_TRANSACTIONS, context, session -> {
      int n = JudgeToolSupport.clamp(days, LOAN_DEFAULT_DAYS, LOAN_MAX_DAYS);
      LocalDate base = session.baseDate();
      return perTicker(LOAN_TRANSACTIONS, session, tickers, n, LOAN_NOTE, ticker -> {
        // 거래일 N개를 덮는 달력 구간(주말·휴장 여유). 호출당 최대 100건이라 20거래일이면 한 번에 온다
        List<LoanDay> rows = port.fetchLoanTransDaily(ticker, base.minusDays(n * 2L + 7), base, session.kisContext().withTarget(ticker)).stream()
            .map(JudgeKisToolkit::loanDay).filter(d -> d.date() != null && !d.date().isAfter(base))
            .sorted(Comparator.comparing(LoanDay::date)).toList();
        List<LoanDay> window = rows.size() > n ? rows.subList(rows.size() - n, rows.size()) : rows;
        return summarizeLoans(ticker, window);
      });
    });
  }

  /**
   * 종목마다 조회 → 압축. 종목 하나의 실패(미구현 포함)는 그 종목 항목의 error 로 남기고 계속한다. 성공한 종목만 근거 추적(cover)에 넣는다.
   */
  private Map<String, Object> perTicker(String tool, JudgeToolSession session, List<String> tickers, int days, String note,
      Function<String, Map<String, Object>> fetch) {
    JudgeToolSession.Tickers accepted = session.accept(tickers);
    if (accepted.accepted().isEmpty()) {
      return accepted.annotate(ToolJson.error(ToolJson.ERROR_BAD_ARGUMENT, "후보 종목코드가 없습니다", session.baseDate()));
    }
    List<Map<String, Object>> items = new ArrayList<>();
    List<String> ok = new ArrayList<>();
    for (String ticker : accepted.accepted()) {
      try {
        items.add(fetch.apply(ticker));
        ok.add(ticker);
      } catch (UnsupportedOperationException e) {
        session.tickerError();
        items.add(tickerError(ticker, ERROR_UNSUPPORTED, "KIS API 미구현"));
      } catch (RuntimeException e) {
        session.tickerError();
        log.warn("도구 판단 KIS 종목 실패: tool={}, ticker={}, runId={}, cause={}", tool, ticker, session.runId(), e.toString());
        items.add(tickerError(ticker, ERROR_KIS, StringUtils.abbreviate(StringUtils.defaultString(e.getMessage(), e.getClass().getSimpleName()),
            MESSAGE_LIMIT)));
      }
    }
    session.cover(tool, ok);
    Map<String, Object> m = ToolJson.obj();
    m.put("asOf", session.baseDate().toString());
    m.put("days", days);
    m.put("items", items);
    m.put("note", note);
    return accepted.annotate(m);
  }

  private static Map<String, Object> tickerError(String ticker, String code, String message) {
    Map<String, Object> m = ToolJson.obj();
    m.put("ticker", ticker);
    m.put("error", code);
    m.put("message", message);
    return m;
  }

  /** 투자의견 1건(매핑 뒤) */
  record Opinion(LocalDate date, String opinion, String previousOpinion, Long targetPrice, Long previousClose) {
  }

  /** 대차거래 1일(매핑 뒤) — 주수만. 잔고 금액(rmnd_amt)은 단위(원/백만원)가 확정되지 않아 읽지 않는다 */
  record LoanDay(LocalDate date, Long newShares, Long redeemedShares, Long balanceShares) {
  }

  /**
   * KIS 투자의견 행 → 판단용 값. <b>DTO 필드 접근은 여기뿐이다.</b> 숫자가 아닌 칸은 결측(null)으로 둔다.
   */
  static Opinion opinion(KisInvestOpinionResponse.Row row) {
    return new Opinion(KisValues.date(row.tradeDate()), StringUtils.trimToNull(row.opinion()), StringUtils.trimToNull(row.previousOpinion()),
        number(row.targetPrice()), number(row.previousClose()));
  }

  /**
   * KIS 대차거래 행 → 판단용 값. <b>DTO 필드 접근은 여기뿐이다.</b>
   */
  static LoanDay loanDay(KisLoanTransResponse.Row row) {
    return new LoanDay(KisValues.date(row.tradeDate()), number(row.newShares()), number(row.redeemedShares()), number(row.balanceShares()));
  }

  /**
   * KIS 숫자 문자열 → Long(관대한 파싱, 숫자가 아니면 null).
   */
  static Long number(String raw) {
    try {
      return KisValues.longValue(raw);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /**
   * 종목 1개의 투자의견(기준일 이하) → 압축 항목. 목표가 괴리는 후보의 기준일 원 종가로 계산하고, 없으면 KIS 가 준 전일 종가로 대신한다.
   */
  static Map<String, Object> summarizeOpinions(String ticker, List<Opinion> rows, BigDecimal refRawClose) {
    List<Opinion> sorted = rows.stream().sorted(Comparator.comparing(Opinion::date).reversed()).toList();
    Map<String, Object> m = ToolJson.obj();
    m.put("ticker", ticker);
    m.put("n", sorted.size());
    if (sorted.isEmpty()) {
      return m;
    }
    Opinion latest = sorted.getFirst();
    Number reference = refRawClose != null ? refRawClose : latest.previousClose();
    Map<String, Object> latestJson = ToolJson.obj();
    latestJson.put("date", latest.date().toString());
    ToolJson.put(latestJson, "opinion", latest.opinion());
    ToolJson.put(latestJson, "targetPrice", positive(latest.targetPrice()));
    m.put("latest", latestJson);
    ToolJson.put(m, "targetUpsidePct", JudgeToolSupport.gapPct(positive(latest.targetPrice()), reference));
    List<Long> targets = sorted.stream().map(Opinion::targetPrice).map(JudgeKisToolkit::positive).filter(Objects::nonNull).toList();
    if (!targets.isEmpty()) {
      double avg = targets.stream().mapToLong(Long::longValue).average().orElse(Double.NaN);
      m.put("avgTargetPrice", ToolJson.r0(avg));
      ToolJson.put(m, "avgTargetUpsidePct", JudgeToolSupport.gapPct(avg, reference));
    }
    int changes = 0;
    int up = 0;
    int down = 0;
    for (Opinion o : sorted) {
      if (o.opinion() == null || o.previousOpinion() == null || o.opinion().equals(o.previousOpinion())) {
        continue;
      }
      changes++;
      Integer now = opinionRank(o.opinion());
      Integer before = opinionRank(o.previousOpinion());
      if (now != null && before != null) {
        up += now > before ? 1 : 0;
        down += now < before ? 1 : 0;
      }
    }
    m.put("opinionChanges", changes);
    m.put("upgrades", up);
    m.put("downgrades", down);
    List<Map<String, Object>> recent = new ArrayList<>();
    for (Opinion o : sorted.subList(0, Math.min(RECENT_OPINIONS, sorted.size()))) {
      Map<String, Object> r = ToolJson.obj();
      r.put("date", o.date().toString());
      ToolJson.put(r, "opinion", o.opinion());
      ToolJson.put(r, "previous", o.previousOpinion());
      ToolJson.put(r, "targetPrice", positive(o.targetPrice()));
      recent.add(r);
    }
    m.put("recent", recent);
    return m;
  }

  /**
   * 투자의견 문구 → 등급(1 매도 … 5 강력매수). 모르는 문구는 null(상향·하향에 세지 않는다). 증권사마다 표기가 달라 키워드로 판정한다 —
   * "강력·적극·STRONG" 이 붙은 매수가 5, 매수·비중확대·OUTPERFORM 이 4, 중립·보유·시장수익률 이 3, 비중축소·UNDERPERFORM 이 2, 매도·SELL 이 1.
   */
  static Integer opinionRank(String opinion) {
    if (opinion == null) {
      return null;
    }
    String o = opinion.replace(" ", "").toUpperCase(Locale.ROOT);
    boolean buy = o.contains("매수") || o.contains("BUY");
    if (buy && (o.contains("강력") || o.contains("적극") || o.contains("STRONG"))) {
      return 5;
    }
    if (o.contains("비중축소") || o.contains("UNDERPERFORM") || o.contains("UNDERWEIGHT") || o.contains("REDUCE")) {
      return 2;
    }
    if (o.contains("매도") || o.contains("SELL")) {
      return 1;
    }
    if (buy || o.contains("비중확대") || o.contains("OUTPERFORM") || o.contains("OVERWEIGHT")) {
      return 4;
    }
    if (o.contains("중립") || o.contains("보유") || o.contains("HOLD") || o.contains("NEUTRAL") || o.contains("시장수익률") || o.contains("MARKETPERFORM")) {
      return 3;
    }
    return null;
  }

  /**
   * 종목 1개의 대차거래 창(오래된 순) → 압축 항목.
   */
  static Map<String, Object> summarizeLoans(String ticker, List<LoanDay> window) {
    Map<String, Object> m = ToolJson.obj();
    m.put("ticker", ticker);
    m.put("n", window.size());
    if (window.isEmpty()) {
      return m;
    }
    LoanDay last = window.getLast();
    m.put("latestDate", last.date().toString());
    List<Long> balances = window.stream().map(LoanDay::balanceShares).filter(Objects::nonNull).toList();
    if (!balances.isEmpty()) {
      m.put("balanceShares", balances.getLast());
      ToolJson.put(m, "balanceSharesChgPct", JudgeToolSupport.changePct(balances.getFirst(), balances.getLast()));
    }
    m.put("newSharesSum", window.stream().map(LoanDay::newShares).filter(Objects::nonNull).mapToLong(Long::longValue).sum());
    m.put("redeemedSharesSum", window.stream().map(LoanDay::redeemedShares).filter(Objects::nonNull).mapToLong(Long::longValue).sum());
    return m;
  }

  private static Long positive(Long value) {
    return value == null || value <= 0 ? null : value;
  }
}
