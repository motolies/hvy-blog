package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import kr.hvy.blog.modules.stock.client.dto.KisInvestOpinionResponse;
import kr.hvy.blog.modules.stock.client.dto.KisLoanTransResponse;
import kr.hvy.blog.modules.stock.client.paginator.TrContPaginator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;

/**
 * KIS 신규 어댑터 2종(종목투자의견·대차거래추이)의 요청 모양과 응답 해석을 고정한다.
 * 경로·TR ID·파라미터 키·응답 배열 키는 KIS 공식 예제(open-trading-api examples_llm)로 확인한 값이고, 샘플 JSON 은 그 응답 형태로 직접 만들었다.
 */
class KisRestMarketDataAdapterTest {

  private static final String OK_HEAD = "\"rt_cd\":\"0\",\"msg_cd\":\"MCA00000\",\"msg1\":\"정상처리 되었습니다.\"";
  private static final String NO_DATA = "{\"rt_cd\":\"7\",\"msg_cd\":\"KIER2620\",\"msg1\":\"조회할 자료가 없습니다\"}";
  private static final String REJECTED = "{\"rt_cd\":\"1\",\"msg_cd\":\"OPSQ0001\",\"msg1\":\"호출 전처리 오류 입니다.\"}";
  private static final String TICKER = "005930";

  private final RestClient.Builder builder = RestClient.builder().baseUrl("https://kis.test");
  private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
  private final KisTokenManager tokenManager = mock(KisTokenManager.class);
  private final KisApiFailureRecorder failureRecorder = mock(KisApiFailureRecorder.class);
  private final KisRestMarketDataAdapter adapter = adapter();

  @Nested
  @DisplayName("종목투자의견 FHKST663300C0")
  class InvestOpinion {

    private final LocalDate from = LocalDate.of(2026, 9, 1);
    private final LocalDate to = LocalDate.of(2026, 12, 18);

    @Test
    @DisplayName("예제와 같은 경로·TR ID·FID 파라미터(날짜 YYYYMMDD)로 부르고, output 배열을 기간 안 행만 최신 일자 먼저 돌려준다")
    void requestShapeAndParsing() {
      expectOpinion("").andRespond(withSuccess(opinionBody(
          opinionRow("20261020", "중립", "75000"),
          opinionRow("20261219", "매수", "99000"),
          opinionRow("", "매수", "1"),
          opinionRow("20261215", "매수", "120000")), MediaType.APPLICATION_JSON));

      List<KisInvestOpinionResponse.Row> rows = adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).extracting(KisInvestOpinionResponse.Row::tradeDate)
          .as("기준일(to) 이후·일자 불명 행은 버리고 최신 먼저").containsExactly("20261215", "20261020");
      KisInvestOpinionResponse.Row latest = rows.get(0);
      assertThat(latest.opinion()).isEqualTo("매수");
      assertThat(latest.opinionCode()).isEqualTo("2");
      assertThat(latest.previousOpinion()).isEqualTo("중립");
      assertThat(latest.targetPrice()).isEqualTo("120000");
      assertThat(latest.previousClose()).isEqualTo("75000");
      assertThat(latest.gapRate()).isEqualTo("-37.50");
      server.verify();
    }

    @Test
    @DisplayName("응답 헤더 tr_cont=M 이면 같은 파라미터에 tr_cont=N 으로 다음 페이지를 받아 합친다")
    void followsTrContContinuation() {
      expectOpinion("").andRespond(withSuccess(opinionBody(opinionRow("20261215", "매수", "120000")), MediaType.APPLICATION_JSON)
          .header("tr_cont", "M"));
      expectOpinion("N").andRespond(withSuccess(opinionBody(opinionRow("20261001", "중립", "80000")), MediaType.APPLICATION_JSON)
          .header("tr_cont", "D"));

      List<KisInvestOpinionResponse.Row> rows = adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).extracting(KisInvestOpinionResponse.Row::tradeDate).containsExactly("20261215", "20261001");
      server.verify();
    }

    @Test
    @DisplayName("다음 페이지가 계속 있어도 페이지 상한에서 멈춘다")
    void stopsAtPageCap() {
      for (int page = 0; page < KisRestMarketDataAdapter.INVEST_OPINION_MAX_PAGES; page++) {
        String date = KisValues.format(to.minusDays(page));
        expectOpinion(page == 0 ? "" : "N").andRespond(withSuccess(opinionBody(opinionRow(date, "매수", "100000")),
            MediaType.APPLICATION_JSON).header("tr_cont", "M"));
      }

      List<KisInvestOpinionResponse.Row> rows = adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(KisRestMarketDataAdapter.INVEST_OPINION_MAX_PAGES);
      server.verify();
    }

    @Test
    @DisplayName("승계 키 없이 같은 페이지가 반복되면 즉시 멈추고 중복 행을 넣지 않는다")
    void stopsOnRepeatedPage() {
      String page = opinionBody(opinionRow("20261215", "매수", "120000"));
      expectOpinion("").andRespond(withSuccess(page, MediaType.APPLICATION_JSON).header("tr_cont", "M"));
      expectOpinion("N").andRespond(withSuccess(page, MediaType.APPLICATION_JSON).header("tr_cont", "M"));

      List<KisInvestOpinionResponse.Row> rows = adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(1);
      server.verify();
    }

    @Test
    @DisplayName("빈 배열·배열 없음은 빈 목록이다")
    void emptyOutput() {
      expectOpinion("").andRespond(withSuccess("{" + OK_HEAD + ",\"output\":[]}", MediaType.APPLICATION_JSON));
      expectOpinion("").andRespond(withSuccess("{" + OK_HEAD + "}", MediaType.APPLICATION_JSON));

      assertThat(adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L))).isEmpty();
      assertThat(adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L))).isEmpty();
      server.verify();
    }

    @Test
    @DisplayName("자료 없음(KIER2620)은 의견이 없는 정상 상황이라 빈 목록이다")
    void noDataIsEmpty() {
      expectOpinion("").andRespond(withSuccess(NO_DATA, MediaType.APPLICATION_JSON));

      assertThat(adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(7L))).isEmpty();
      server.verify();
    }

    @Test
    @DisplayName("그 밖의 업무 오류는 KisApiException 으로 던진다")
    void otherBusinessErrorPropagates() {
      expectOpinion("").andRespond(withSuccess(REJECTED, MediaType.APPLICATION_JSON));

      assertThatThrownBy(() -> adapter.fetchInvestOpinion(TICKER, from, to, KisCallContext.of(1L)))
          .isInstanceOfSatisfying(KisApiException.class, e -> assertThat(e.getMsgCd()).isEqualTo("OPSQ0001"));
      server.verify();
    }

    /** 종목투자의견 요청 1건의 경로·헤더·쿼리를 고정한다. */
    private ResponseActions expectOpinion(String trCont) {
      return server.expect(once(), method(HttpMethod.GET))
          .andExpect(path(KisRestMarketDataAdapter.INVEST_OPINION_PATH))
          .andExpect(header("tr_id", KisRestMarketDataAdapter.INVEST_OPINION_TR_ID))
          .andExpect(header("tr_cont", trCont))
          .andExpect(queryParam("FID_COND_MRKT_DIV_CODE", "J"))
          .andExpect(queryParam("FID_COND_SCR_DIV_CODE", "16633"))
          .andExpect(queryParam("FID_INPUT_ISCD", TICKER))
          .andExpect(queryParam("FID_INPUT_DATE_1", "20260901"))
          .andExpect(queryParam("FID_INPUT_DATE_2", "20261218"));
    }
  }

  @Nested
  @DisplayName("종목별 일별 대차거래추이 HHPST074500C0")
  class LoanTrans {

    private final LocalDate to = LocalDate.of(2026, 12, 18);

    @Test
    @DisplayName("예제와 같은 경로·TR ID·파라미터(조회구분 3, CTS 공백)로 1회 부르고, output1 배열을 기간 안 행만 최신 일자 먼저 돌려준다")
    void requestShapeAndParsing() {
      LocalDate from = to.minusDays(30);
      expectLoan(from, to).andRespond(withSuccess(loanBody(List.of(
          loanRow(to.minusDays(10), 900),
          loanRow(to.plusDays(1), 999),
          loanRow(to, 1000),
          loanRow(from.minusDays(1), 1))), MediaType.APPLICATION_JSON));

      List<KisLoanTransResponse.Row> rows = adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).extracting(KisLoanTransResponse.Row::tradeDate).containsExactly("20261218", "20261208");
      KisLoanTransResponse.Row latest = rows.get(0);
      assertThat(latest.close()).isEqualTo("75000");
      assertThat(latest.newShares()).isEqualTo("120");
      assertThat(latest.redeemedShares()).isEqualTo("80");
      assertThat(latest.balanceChange()).isEqualTo("40");
      assertThat(latest.balanceShares()).isEqualTo("1000");
      assertThat(latest.balanceAmount()).isEqualTo("75000000");
      server.verify();
    }

    @Test
    @DisplayName("100건이 꽉 차고 과거 구간이 남으면 종료일을 받은 최고(最古) 일자 전날로 옮겨 한 번 더 부른다")
    void fullPageMovesWindowToOlder() {
      LocalDate from = to.minusDays(200);
      LocalDate oldestOfFirst = to.minusDays(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE - 1);
      expectLoan(from, to).andRespond(withSuccess(loanBody(descendingRows(to, KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE)),
          MediaType.APPLICATION_JSON));
      expectLoan(from, oldestOfFirst.minusDays(1)).andRespond(withSuccess(loanBody(descendingRows(oldestOfFirst.minusDays(1), 30)),
          MediaType.APPLICATION_JSON));

      List<KisLoanTransResponse.Row> rows = adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE + 30);
      assertThat(rows.get(0).tradeDate()).isEqualTo("20261218");
      assertThat(rows.get(rows.size() - 1).tradeDate()).isEqualTo(KisValues.format(oldestOfFirst.minusDays(30)));
      server.verify();
    }

    @Test
    @DisplayName("응답이 오래된 순으로 와서 시작일부터 꽉 차면 시작일을 받은 최근 일자 다음날로 옮긴다")
    void ascendingFullPageMovesWindowToNewer() {
      LocalDate from = to.minusDays(150);
      LocalDate newestOfFirst = from.plusDays(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE - 1);
      List<String> ascending = new ArrayList<>();
      for (int i = 0; i < KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE; i++) {
        ascending.add(loanRow(from.plusDays(i), i));
      }
      expectLoan(from, to).andRespond(withSuccess(loanBody(ascending), MediaType.APPLICATION_JSON));
      expectLoan(newestOfFirst.plusDays(1), to).andRespond(withSuccess(loanBody(descendingRows(to, 20)), MediaType.APPLICATION_JSON));

      List<KisLoanTransResponse.Row> rows = adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE + 20);
      assertThat(rows.get(0).tradeDate()).as("최신 일자 먼저").isEqualTo("20261218");
      server.verify();
    }

    @Test
    @DisplayName("옮긴 기간에도 같은 일자만 돌아오면(기간 파라미터 무시) 새 일자가 없어 바로 멈춘다")
    void stopsWhenNoNewDates() {
      LocalDate from = to.minusDays(300);
      List<String> page = descendingRows(to, KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE);
      LocalDate oldest = to.minusDays(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE - 1);
      expectLoan(from, to).andRespond(withSuccess(loanBody(page), MediaType.APPLICATION_JSON));
      expectLoan(from, oldest.minusDays(1)).andRespond(withSuccess(loanBody(page), MediaType.APPLICATION_JSON));

      List<KisLoanTransResponse.Row> rows = adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE);
      server.verify();
    }

    @Test
    @DisplayName("계속 꽉 찬 응답이 와도 호출 상한에서 멈춘다")
    void stopsAtCallCap() {
      LocalDate from = to.minusYears(3);
      LocalDate windowTo = to;
      for (int call = 0; call < KisRestMarketDataAdapter.LOAN_TRANS_MAX_PAGES; call++) {
        expectLoan(from, windowTo).andRespond(withSuccess(loanBody(descendingRows(windowTo, KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE)),
            MediaType.APPLICATION_JSON));
        windowTo = windowTo.minusDays(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE);
      }

      List<KisLoanTransResponse.Row> rows = adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L));

      assertThat(rows).hasSize(KisRestMarketDataAdapter.LOAN_TRANS_PAGE_SIZE * KisRestMarketDataAdapter.LOAN_TRANS_MAX_PAGES);
      server.verify();
    }

    @Test
    @DisplayName("빈 배열·자료 없음(KIER2620)은 빈 목록, 그 밖의 업무 오류는 던진다")
    void emptyNoDataAndError() {
      LocalDate from = to.minusDays(30);
      expectLoan(from, to).andRespond(withSuccess("{" + OK_HEAD + ",\"output1\":[]}", MediaType.APPLICATION_JSON));
      expectLoan(from, to).andRespond(withSuccess(NO_DATA, MediaType.APPLICATION_JSON));
      expectLoan(from, to).andRespond(withSuccess(REJECTED, MediaType.APPLICATION_JSON));

      assertThat(adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L))).isEmpty();
      assertThat(adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L))).isEmpty();
      assertThatThrownBy(() -> adapter.fetchLoanTransDaily(TICKER, from, to, KisCallContext.of(1L)))
          .isInstanceOfSatisfying(KisApiException.class, e -> assertThat(e.getMsgCd()).isEqualTo("OPSQ0001"));
      server.verify();
    }

    /** 대차거래추이 요청 1건의 경로·헤더·쿼리를 고정한다. */
    private ResponseActions expectLoan(LocalDate from, LocalDate to) {
      return server.expect(once(), method(HttpMethod.GET))
          .andExpect(path(KisRestMarketDataAdapter.LOAN_TRANS_PATH))
          .andExpect(header("tr_id", KisRestMarketDataAdapter.LOAN_TRANS_TR_ID))
          .andExpect(header("tr_cont", ""))
          .andExpect(queryParam("MRKT_DIV_CLS_CODE", "3"))
          .andExpect(queryParam("MKSC_SHRN_ISCD", TICKER))
          .andExpect(queryParam("START_DATE", KisValues.format(from)))
          .andExpect(queryParam("END_DATE", KisValues.format(to)))
          .andExpect(queryParam("CTS", ""));
    }

    /** newest 부터 하루씩 과거로 count 개 행 (최신순). */
    private List<String> descendingRows(LocalDate newest, int count) {
      List<String> rows = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        rows.add(loanRow(newest.minusDays(i), 1000 - i));
      }
      return rows;
    }
  }

  /** 요청 경로(쿼리 제외)가 같은지 본다. */
  private static RequestMatcher path(String expected) {
    return request -> assertThat(request.getURI().getPath()).isEqualTo(expected);
  }

  private static String opinionRow(String date, String opinion, String targetPrice) {
    return "{\"stck_bsop_date\":\"" + date + "\",\"invt_opnn\":\"" + opinion + "\",\"invt_opnn_cls_code\":\"2\","
        + "\"rgbf_invt_opnn\":\"중립\",\"rgbf_invt_opnn_cls_code\":\"3\",\"hts_goal_prc\":\"" + targetPrice + "\","
        + "\"stck_prdy_clpr\":\"75000\",\"stck_nday_esdg\":\"-45000\",\"nday_dprt\":\"-37.50\",\"stft_esdg\":\"0\",\"dprt\":\"-37.50\"}";
  }

  private static String opinionBody(String... rows) {
    return "{" + OK_HEAD + ",\"output\":[" + String.join(",", rows) + "]}";
  }

  private static String loanRow(LocalDate date, long balanceShares) {
    return "{\"bsop_date\":\"" + KisValues.format(date) + "\",\"stck_prpr\":\"75000\",\"prdy_vrss_sign\":\"2\",\"prdy_vrss\":\"500\","
        + "\"prdy_ctrt\":\"0.67\",\"acml_vol\":\"12000000\",\"new_stcn\":\"120\",\"rdmp_stcn\":\"80\",\"prdy_rmnd_vrss\":\"40\","
        + "\"rmnd_stcn\":\"" + balanceShares + "\",\"rmnd_amt\":\"" + balanceShares * 75000 + "\"}";
  }

  private static String loanBody(List<String> rows) {
    return "{" + OK_HEAD + ",\"output1\":[" + String.join(",", rows) + "]}";
  }

  private KisRestMarketDataAdapter adapter() {
    when(tokenManager.getAccessToken()).thenReturn("token");
    KisProperties properties = new KisProperties();
    properties.setAppKey("key");
    properties.setAppSecret("secret");
    KisApiClient client = new KisApiClient(builder.build(), properties, tokenManager, mock(KisRateLimiter.class), failureRecorder);
    return new KisRestMarketDataAdapter(client, new TrContPaginator(client), properties);
  }
}
