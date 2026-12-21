package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import kr.hvy.blog.modules.stock.client.dto.KisLoanTransResponse;
import kr.hvy.blog.modules.stock.client.dto.KisTokenResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * 종목별 일별 대차거래추이 HHPST074500C0 실측 (Spring 컨텍스트 미사용). KIS_APP_KEY / KIS_APP_SECRET 이 있을 때만 실행된다.
 * <p>
 * 경로·TR ID·파라미터는 공식 예제로 확인했지만 실측 전이다. 이 테스트로 확인할 것:
 * <ul>
 *   <li>조회구분(MRKT_DIV_CLS_CODE): 어댑터가 쓰는 3(종목)과 예제 호출값 1(코스피)·2(코스닥)의 응답이 같은 종목 값인지 — 다르면 어댑터 값을 고친다</li>
 *   <li>1회 최대 100건·응답 정렬 방향(200일 요청의 첫·끝 일자), 연속조회 헤더(tr_cont)와 이전조회KEY(CTS) 위치(최상위 키)</li>
 *   <li>잔고 금액(rmnd_amt) 단위: 잔고 주수 × 종가 대비 비율이 1 이면 원, 0.000001 이면 백만원</li>
 * </ul>
 * <pre>
 * KIS_APP_KEY=... KIS_APP_SECRET=... ./gradlew test --tests "kr.hvy.blog.modules.stock.client.KisLoanTransManualTest"
 * </pre>
 */
@Slf4j
class KisLoanTransManualTest {

  private static final String BASE_URL = "https://openapi.koreainvestment.com:9443";
  private static final String APP_KEY = System.getenv("KIS_APP_KEY");
  private static final String APP_SECRET = System.getenv("KIS_APP_SECRET");
  /** 종목 → 비교할 조회구분 (코스피 삼성전자, 코스닥 에코프로비엠) */
  private static final Map<String, List<String>> CASES = Map.of(
      "005930", List.of(KisRestMarketDataAdapter.LOAN_TRANS_DIV_STOCK, "1"),
      "247540", List.of(KisRestMarketDataAdapter.LOAN_TRANS_DIV_STOCK, "2"));

  private final RestClient client = RestClient.builder().baseUrl(BASE_URL).build();

  /** 종목별로 조회구분을 바꿔 200일을 조회해 행 수·정렬·잔고 단위·미매핑 키를 로그로 남기고, 어댑터 조회구분 응답만 기간·필수 필드를 단언한다. */
  @Test
  void loanTransRecent200Days() throws InterruptedException {
    Assumptions.assumeTrue(StringUtils.isNoneBlank(APP_KEY, APP_SECRET), "KIS_APP_KEY/KIS_APP_SECRET 미설정 → skip");
    KisTokenResponse token = issueToken();
    Assumptions.assumeTrue(StringUtils.isNotBlank(token.accessToken()), "access_token 없음 → 조회 생략");

    LocalDate to = LocalDate.now();
    LocalDate from = to.minusDays(200);
    for (Map.Entry<String, List<String>> entry : CASES.entrySet()) {
      String ticker = entry.getKey();
      for (String division : entry.getValue()) {
        Raw raw = call(token.accessToken(), division, ticker, from, to);
        KisLoanTransResponse parsed = KisJson.read(raw.body(), KisLoanTransResponse.class);
        String tag = ticker + "/" + division;
        log.info("[LOAN {}] status={}, tr_cont={}, rt_cd={}, msg_cd={}, msg={}", tag, raw.status(), raw.trCont(), parsed.rtCd(),
            parsed.msgCd(), parsed.msg1());
        log.info("[LOAN {}] 응답 최상위 키={} (CTS 위치 확인), 미매핑 행 키={}", tag, topLevelKeys(raw.body()), unmappedRowKeys(raw.body()));
        List<KisLoanTransResponse.Row> rows = parsed.output1() == null ? List.of() : parsed.output1();
        if (rows.isEmpty()) {
          log.warn("[LOAN {}] output1 비어 있음. body={}", tag, StringUtils.abbreviate(raw.body(), 800));
          Thread.sleep(300);
          continue;
        }
        log.info("[LOAN {}] rows={} (상한 100 확인), first={}, last={} (정렬 방향 확인)", tag, rows.size(), rows.get(0).tradeDate(),
            rows.get(rows.size() - 1).tradeDate());
        rows.stream().limit(3).forEach(row -> log.info("[LOAN {}] {} 종가={} 거래량={} 신규={} 상환={} 증감={} 잔고주수={} 잔고금액={} 금액/(주수×종가)={}",
            tag, row.tradeDate(), row.close(), row.volume(), row.newShares(), row.redeemedShares(), row.balanceChange(),
            row.balanceShares(), row.balanceAmount(), amountRatio(row)));
        if (KisRestMarketDataAdapter.LOAN_TRANS_DIV_STOCK.equals(division)) {
          for (KisLoanTransResponse.Row row : rows) {
            LocalDate date = KisValues.date(row.tradeDate());
            assertThat(date).as("일자 형식(YYYYMMDD): %s", row.tradeDate()).isNotNull();
            assertThat(date).as("요청 기간 안").isBetween(from, to);
            assertThat(row.balanceShares()).as("당일 잔고 주수").isNotNull();
          }
        }
        Thread.sleep(300);
      }
    }
  }

  /** 대차거래추이 1회 원본 호출. 상태·tr_cont 헤더·본문을 그대로 돌려준다. */
  private Raw call(String accessToken, String division, String ticker, LocalDate from, LocalDate to) {
    return client.get()
        .uri(builder -> builder.path(KisRestMarketDataAdapter.LOAN_TRANS_PATH)
            .queryParam("MRKT_DIV_CLS_CODE", division)
            .queryParam("MKSC_SHRN_ISCD", ticker)
            .queryParam("START_DATE", KisValues.format(from))
            .queryParam("END_DATE", KisValues.format(to))
            .queryParam("CTS", "")
            .build())
        .header("authorization", "Bearer " + accessToken)
        .header("appkey", APP_KEY)
        .header("appsecret", APP_SECRET)
        .header("tr_id", KisRestMarketDataAdapter.LOAN_TRANS_TR_ID)
        .header("custtype", "P")
        .header("tr_cont", "")
        .exchange((request, response) -> new Raw(response.getStatusCode().value(), response.getHeaders().getFirst("tr_cont"),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
  }

  /** 잔고 금액 / (잔고 주수 × 종가). 1 이면 원, 0.000001 이면 백만원 단위다. */
  private static BigDecimal amountRatio(KisLoanTransResponse.Row row) {
    BigDecimal amount = KisValues.decimal(row.balanceAmount());
    BigDecimal shares = KisValues.decimal(row.balanceShares());
    BigDecimal close = KisValues.decimal(row.close());
    if (amount == null || shares == null || close == null || shares.signum() == 0 || close.signum() == 0) {
      return null;
    }
    return amount.divide(shares.multiply(close), MathContext.DECIMAL64);
  }

  /** 응답 본문의 최상위 키 (배열 키 output1·이전조회KEY 위치 확인). */
  @SuppressWarnings("unchecked")
  private static Set<String> topLevelKeys(String body) {
    return new TreeSet<>(KisJson.read(body, Map.class).keySet());
  }

  /** output1 첫 행에서 Row 에 매핑되지 않은 키. 비어 있지 않으면 DTO 보강 후보다. */
  @SuppressWarnings("unchecked")
  private static Set<String> unmappedRowKeys(String body) {
    Object output = KisJson.read(body, Map.class).get("output1");
    if (!(output instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> first)) {
      return Set.of();
    }
    Set<String> mapped = Arrays.stream(KisLoanTransResponse.Row.class.getDeclaredFields())
        .map(field -> field.getAnnotation(JsonProperty.class))
        .filter(annotation -> annotation != null)
        .map(JsonProperty::value)
        .collect(Collectors.toSet());
    Set<String> unmapped = new TreeSet<>((Set<String>) first.keySet());
    unmapped.removeAll(mapped);
    return unmapped;
  }

  private KisTokenResponse issueToken() {
    Map<String, String> body = new LinkedHashMap<>();
    body.put("grant_type", "client_credentials");
    body.put("appkey", APP_KEY);
    body.put("appsecret", APP_SECRET);
    return client.post()
        .uri("/oauth2/tokenP")
        .contentType(MediaType.APPLICATION_JSON)
        .body(body)
        .exchange((request, response) -> {
          String responseBody = new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
          if (!response.getStatusCode().is2xxSuccessful()) {
            log.warn("[TOKEN] 발급 실패 body={}", responseBody);
            return new KisTokenResponse(null, null, null, null);
          }
          return KisJson.read(responseBody, KisTokenResponse.class);
        });
  }

  /** 원본 응답: HTTP 상태, tr_cont 헤더, 본문. */
  private record Raw(int status, String trCont, String body) {
  }
}
