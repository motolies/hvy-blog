package kr.hvy.blog.modules.advisor.application.judge.tool;

import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.BASE;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.candidates;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.ticker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.stock.client.KisCallContext;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.dto.KisInvestOpinionResponse;
import kr.hvy.blog.modules.stock.client.dto.KisLoanTransResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * KIS 도구 2종 — 포트는 목이다(트랙 K 통합 전). 종목별 압축·기준일 이후 행 제외·종목 하나의 실패 격리·미구현 흡수·DB 트랜잭션 없음·조회 구간.
 */
class JudgeKisToolkitTest {

  private KisMarketDataPort port;
  private PlatformTransactionManager txManager;
  private JudgeKisToolkit toolkit;
  private JudgeToolSession session;
  private ToolContext context;

  @BeforeEach
  void setUp() {
    port = mock(KisMarketDataPort.class);
    txManager = mock(PlatformTransactionManager.class);
    toolkit = new JudgeKisToolkit(new JudgeToolSupport(txManager, mock(JdbcTemplate.class)), port);
    session = new JudgeToolSession(7L, AdviceVariant.LLM_TOOLS, BASE, candidates(3), Instant.now().plusSeconds(60), 12, 6, 0);
    context = new ToolContext(session.toToolContext());
  }

  private static KisInvestOpinionResponse.Row opinion(String date, String opinion, String previous, String target) {
    return new KisInvestOpinionResponse.Row(date, opinion, "2", previous, "2", target, "9,900", "", "", "", "");
  }

  private static KisLoanTransResponse.Row loan(String date, String newShares, String redeemed, String balance) {
    return new KisLoanTransResponse.Row(date, "10000", "2", "100", "1.0", "1000", newShares, redeemed, "0", balance, "5000000");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> item(Map<String, Object> response, String ticker) {
    return ((List<Map<String, Object>>) response.get("items")).stream().filter(i -> ticker.equals(i.get("ticker"))).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("investOpinions: 종목별 건수·최근 의견·기준일 종가 대비 목표가 괴리·상향/하향·최근 3건. 기준일 뒤 행은 버리고 [기준일−days, 기준일] 로 run 컨텍스트에 종목을 붙여 부른다")
  void 투자의견_정상() {
    when(port.fetchInvestOpinion(eq(ticker(1)), any(), any(), any())).thenReturn(List.of(
        opinion("20261219", "매도", "매수", "5000"),        // 기준일 뒤 — 버린다
        opinion("20261217", "매수", "중립", "12,000"),       // 상향
        opinion("20261210", "중립", "매수", "11000"),        // 하향
        opinion("20261201", "Trading Buy", "BUY", "10000"),
        opinion("20261125", "N/R", "매수", "-")));

    Map<String, Object> r = toolkit.investOpinions(List.of(ticker(1), "999999"), null, context);

    Map<String, Object> s = item(r, ticker(1));
    assertThat(s.get("n")).isEqualTo(4);
    assertThat(s.get("latest")).isEqualTo(Map.of("date", "2026-12-17", "opinion", "매수", "targetPrice", 12000L));
    assertThat(s.get("targetUpsidePct")).as("12000 / 기준일 원 종가 10000 − 1").isEqualTo(20.0);
    assertThat(s.get("avgTargetPrice")).isEqualTo(11000L);
    assertThat(s.get("avgTargetUpsidePct")).isEqualTo(10.0);
    assertThat(s.get("opinionChanges")).as("직전 의견과 문구가 다른 행 4건(Trading Buy↔BUY·N/R↔매수 포함)").isEqualTo(4);
    assertThat(s.get("upgrades")).as("등급이 분명한 문구끼리만: 중립→매수").isEqualTo(1);
    assertThat(s.get("downgrades")).as("매수→중립").isEqualTo(1);
    assertThat((String) r.get("note")).contains("단위 실측 전");
    assertThat((List<?>) s.get("recent")).hasSize(3);
    assertThat(r.get("ignored")).isEqualTo(List.of("999999"));
    assertThat(r.get("days")).isEqualTo(30);
    assertThat(r.toString()).doesNotContain("2026-12-19");
    ArgumentCaptor<KisCallContext> ctx = ArgumentCaptor.forClass(KisCallContext.class);
    verify(port).fetchInvestOpinion(eq(ticker(1)), eq(BASE.minusDays(30)), eq(BASE), ctx.capture());
    assertThat(ctx.getValue().runId()).isEqualTo(7L);
    assertThat(ctx.getValue().targetKey()).isEqualTo(ticker(1));
    verifyNoInteractions(txManager);
    assertThat(session.covered(JudgeKisToolkit.INVEST_OPINIONS, ticker(1))).isTrue();
  }

  @Test
  @DisplayName("종목 하나가 실패해도 나머지는 계속하고 그 종목은 {ticker, error, message} — 실패 종목은 근거 추적에 넣지 않는다. 의견이 없으면 n=0")
  void 일부실패() {
    when(port.fetchInvestOpinion(eq(ticker(1)), any(), any(), any())).thenReturn(List.of());
    when(port.fetchInvestOpinion(eq(ticker(2)), any(), any(), any())).thenThrow(new IllegalStateException("KIS 500 EGW00201"));
    when(port.fetchInvestOpinion(eq(ticker(3)), any(), any(), any())).thenReturn(List.of(opinion("20261218", "매수", "매수", "9000")));

    Map<String, Object> r = toolkit.investOpinions(List.of(ticker(1), ticker(2), ticker(3)), 10, context);

    assertThat(r).doesNotContainKey("error");
    assertThat(item(r, ticker(1))).isEqualTo(Map.of("ticker", ticker(1), "n", 0));
    assertThat(item(r, ticker(2))).containsEntry("error", "kis_error");
    assertThat((String) item(r, ticker(2)).get("message")).contains("EGW00201");
    assertThat(item(r, ticker(3)).get("targetUpsidePct")).isEqualTo(-10.0);
    assertThat(item(r, ticker(3)).get("opinionChanges")).as("매수→매수 는 변경 아님").isEqualTo(0);
    assertThat(session.covered(JudgeKisToolkit.INVEST_OPINIONS, ticker(2))).isFalse();
    assertThat(session.covered(JudgeKisToolkit.INVEST_OPINIONS, ticker(3))).isTrue();
    assertThat(session.stats()).containsEntry("tickerErrors", 1);
  }

  @Test
  @DisplayName("포트가 미구현(UnsupportedOperationException)이면 종목마다 unsupported 로 흡수한다 — 도구 호출 자체는 실패가 아니다")
  void 미구현흡수() {
    when(port.fetchLoanTransDaily(any(), any(), any(), any())).thenThrow(new UnsupportedOperationException("미구현"));

    Map<String, Object> r = toolkit.loanTransactions(List.of(ticker(1), ticker(2)), 5, context);

    assertThat(r).doesNotContainKey("error");
    assertThat(item(r, ticker(1))).containsEntry("error", "unsupported");
    assertThat(item(r, ticker(2))).containsEntry("error", "unsupported");
    assertThat(session.covered(JudgeKisToolkit.LOAN_TRANSACTIONS, ticker(1))).isFalse();
    assertThat(session.stats()).containsEntry("tickerErrors", 2);
  }

  @Test
  @DisplayName("loanTransactions: 기준일 이하 최근 N거래일 창의 잔고 주수 최신값·변화율·체결/상환 합(금액 없음). 기준일 뒤 행 제외, 조회 구간은 N거래일을 덮는 달력 일수")
  void 대차거래() {
    when(port.fetchLoanTransDaily(eq(ticker(1)), any(), any(), any())).thenReturn(List.of(
        loan("20261221", "999", "0", "99999"),     // 기준일 뒤
        loan("20261218", "300", "100", "1,300"),
        loan("20261217", "200", "100", "1100"),
        loan("20261216", "100", "50", "1000"),
        loan("20261215", "50", "x", "900")));       // 창(3) 밖

    Map<String, Object> r = toolkit.loanTransactions(List.of(ticker(1)), 3, context);

    Map<String, Object> s = item(r, ticker(1));
    assertThat(s.get("n")).isEqualTo(3);
    assertThat(s.get("latestDate")).isEqualTo("2026-12-18");
    assertThat(s.get("balanceShares")).isEqualTo(1300L);
    assertThat(s.get("balanceSharesChgPct")).isEqualTo(30.0);
    assertThat(s.get("newSharesSum")).isEqualTo(600L);
    assertThat(s.get("redeemedSharesSum")).isEqualTo(250L);
    assertThat(s).as("대차 금액은 단위(원/백만원) 미확정이라 주지 않는다").doesNotContainKey("balanceAmount");
    assertThat(r.toString()).doesNotContain("5000000");
    assertThat((String) r.get("note")).contains("단위 실측 전");
    verify(port).fetchLoanTransDaily(eq(ticker(1)), eq(BASE.minusDays(3 * 2 + 7)), eq(BASE), any());
    assertThat(toolkit.loanTransactions(List.of(ticker(1)), 99, context).get("days")).isEqualTo(20);
  }

  @Test
  @DisplayName("투자의견 등급: 강력매수 5 > 매수·비중확대 4 > 중립·보유 3 > 비중축소 2 > 매도 1, 모르는 문구는 null")
  void 의견등급() {
    assertThat(JudgeKisToolkit.opinionRank("강력 매수")).isEqualTo(5);
    assertThat(JudgeKisToolkit.opinionRank("Strong Buy")).isEqualTo(5);
    assertThat(JudgeKisToolkit.opinionRank("매수")).isEqualTo(4);
    assertThat(JudgeKisToolkit.opinionRank("Outperform")).isEqualTo(4);
    assertThat(JudgeKisToolkit.opinionRank("중립")).isEqualTo(3);
    assertThat(JudgeKisToolkit.opinionRank("Marketperform")).isEqualTo(3);
    assertThat(JudgeKisToolkit.opinionRank("Underperform")).isEqualTo(2);
    assertThat(JudgeKisToolkit.opinionRank("매도")).isEqualTo(1);
    assertThat(JudgeKisToolkit.opinionRank("N/R")).isNull();
    assertThat(JudgeKisToolkit.opinionRank(null)).isNull();
    assertThat(JudgeKisToolkit.number("abc")).isNull();
    assertThat(JudgeKisToolkit.number("+1,234")).isEqualTo(1234L);
  }
}
