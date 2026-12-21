package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import kr.hvy.blog.modules.stock.client.dto.KisInvestOpinionResponse;
import kr.hvy.blog.modules.stock.client.dto.KisTokenResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * 국내주식 종목투자의견 FHKST663300C0 실측 (Spring 컨텍스트 미사용). KIS_APP_KEY / KIS_APP_SECRET 이 있을 때만 실행된다.
 * <p>
 * 경로·TR ID·파라미터는 공식 예제로 확인했지만 실측 전이다. 이 테스트로 확인할 것:
 * <ul>
 *   <li>응답 배열 키(output)·행 수·연속조회 헤더(tr_cont), 응답 정렬 방향</li>
 *   <li>DTO 에 매핑되지 않은 응답 키 — 증권사(회원사)명 같은 필드가 있으면 KisInvestOpinionResponse.Row 에 추가한다</li>
 *   <li>날짜 형식: 예제 호출값 YYYYMMDD 와 설명 칸 표기 00YYYYMMDD 의 응답 행 수 비교</li>
 *   <li>괴리율(dprt)이 (목표가 − 전일종가) / 전일종가 × 100 과 맞는지 — 단위·의미 확인</li>
 * </ul>
 * <pre>
 * KIS_APP_KEY=... KIS_APP_SECRET=... ./gradlew test --tests "kr.hvy.blog.modules.stock.client.KisInvestOpinionManualTest"
 * </pre>
 */
@Slf4j
class KisInvestOpinionManualTest {

  private static final String BASE_URL = "https://openapi.koreainvestment.com:9443";
  private static final String APP_KEY = System.getenv("KIS_APP_KEY");
  private static final String APP_SECRET = System.getenv("KIS_APP_SECRET");
  private static final List<String> TICKERS = List.of("005930", "000660");

  private final RestClient client = RestClient.builder().baseUrl(BASE_URL).build();

  /** 최근 180일 투자의견을 종목별로 조회해 행 수·필드·미매핑 키·괴리율 의미를 로그로 남기고, 기간·필수 필드만 단언한다. */
  @Test
  void investOpinionRecent180Days() throws InterruptedException {
    Assumptions.assumeTrue(StringUtils.isNoneBlank(APP_KEY, APP_SECRET), "KIS_APP_KEY/KIS_APP_SECRET 미설정 → skip");
    KisTokenResponse token = issueToken();
    Assumptions.assumeTrue(StringUtils.isNotBlank(token.accessToken()), "access_token 없음 → 조회 생략");

    LocalDate to = LocalDate.now();
    LocalDate from = to.minusDays(180);
    for (String ticker : TICKERS) {
      Raw raw = call(token.accessToken(), ticker, KisValues.format(from), KisValues.format(to));
      KisInvestOpinionResponse parsed = KisJson.read(raw.body(), KisInvestOpinionResponse.class);
      log.info("[OPINION {}] status={}, tr_cont={}, rt_cd={}, msg_cd={}, msg={}", ticker, raw.status(), raw.trCont(), parsed.rtCd(),
          parsed.msgCd(), parsed.msg1());
      log.info("[OPINION {}] 응답 최상위 키={}, 미매핑 행 키={}", ticker, topLevelKeys(raw.body()), unmappedRowKeys(raw.body()));
      List<KisInvestOpinionResponse.Row> rows = parsed.output() == null ? List.of() : parsed.output();
      if (rows.isEmpty()) {
        log.warn("[OPINION {}] output 비어 있음. body={}", ticker, StringUtils.abbreviate(raw.body(), 800));
        continue;
      }
      log.info("[OPINION {}] rows={}, first={}, last={} (정렬 방향 확인)", ticker, rows.size(), rows.get(0).tradeDate(),
          rows.get(rows.size() - 1).tradeDate());
      rows.stream().limit(5).forEach(row -> log.info("[OPINION {}] {} 의견={}({}) 직전={}({}) 목표가={} 전일종가={} 괴리율={} 계산괴리율={} N일괴리={}/{} 선물괴리={}",
          ticker, row.tradeDate(), row.opinion(), row.opinionCode(), row.previousOpinion(), row.previousOpinionCode(), row.targetPrice(),
          row.previousClose(), row.gapRate(), computedGapRate(row), row.nDayGap(), row.nDayGapRate(), row.futuresGap()));
      for (KisInvestOpinionResponse.Row row : rows) {
        LocalDate date = KisValues.date(row.tradeDate());
        assertThat(date).as("영업일자 형식(YYYYMMDD): %s", row.tradeDate()).isNotNull();
        assertThat(date).as("요청 기간 안").isBetween(from, to);
        assertThat(row.opinion()).as("투자의견").isNotNull();
      }

      Thread.sleep(300);
      Raw prefixed = call(token.accessToken(), ticker, "00" + KisValues.format(from), "00" + KisValues.format(to));
      KisInvestOpinionResponse prefixedParsed = KisJson.read(prefixed.body(), KisInvestOpinionResponse.class);
      log.info("[OPINION {}] 날짜 00 접두 형식: rt_cd={}, msg={}, rows={} (YYYYMMDD 는 {}행)", ticker, prefixedParsed.rtCd(), prefixedParsed.msg1(),
          prefixedParsed.output() == null ? 0 : prefixedParsed.output().size(), rows.size());
      Thread.sleep(300);
    }
  }

  /** 투자의견 1회 원본 호출. 상태·tr_cont 헤더·본문을 그대로 돌려준다. */
  private Raw call(String accessToken, String ticker, String date1, String date2) {
    return client.get()
        .uri(builder -> builder.path(KisRestMarketDataAdapter.INVEST_OPINION_PATH)
            .queryParam("FID_COND_MRKT_DIV_CODE", "J")
            .queryParam("FID_COND_SCR_DIV_CODE", "16633")
            .queryParam("FID_INPUT_ISCD", ticker)
            .queryParam("FID_INPUT_DATE_1", date1)
            .queryParam("FID_INPUT_DATE_2", date2)
            .build())
        .header("authorization", "Bearer " + accessToken)
        .header("appkey", APP_KEY)
        .header("appsecret", APP_SECRET)
        .header("tr_id", KisRestMarketDataAdapter.INVEST_OPINION_TR_ID)
        .header("custtype", "P")
        .header("tr_cont", "")
        .exchange((request, response) -> new Raw(response.getStatusCode().value(), response.getHeaders().getFirst("tr_cont"),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
  }

  /** (목표가 − 전일종가) / 전일종가 × 100. 응답 괴리율(dprt)과 비교해 의미를 확인한다. */
  private static BigDecimal computedGapRate(KisInvestOpinionResponse.Row row) {
    BigDecimal target = KisValues.decimal(row.targetPrice());
    BigDecimal close = KisValues.decimal(row.previousClose());
    if (target == null || close == null || close.signum() == 0) {
      return null;
    }
    return target.subtract(close).multiply(BigDecimal.valueOf(100)).divide(close, 2, RoundingMode.HALF_UP);
  }

  /** 응답 본문의 최상위 키 (배열 키가 output 인지 확인). */
  @SuppressWarnings("unchecked")
  private static Set<String> topLevelKeys(String body) {
    return new TreeSet<>(KisJson.read(body, Map.class).keySet());
  }

  /** output 첫 행에서 Row 에 매핑되지 않은 키. 비어 있지 않으면 DTO 보강 후보다. */
  @SuppressWarnings("unchecked")
  private static Set<String> unmappedRowKeys(String body) {
    Object output = KisJson.read(body, Map.class).get("output");
    if (!(output instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> first)) {
      return Set.of();
    }
    Set<String> mapped = Arrays.stream(KisInvestOpinionResponse.Row.class.getDeclaredFields())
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
