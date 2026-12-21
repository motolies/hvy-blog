package kr.hvy.blog.modules.stock.client.macro;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import kr.hvy.blog.modules.stock.domain.code.MacroSeries;
import kr.hvy.blog.modules.stock.domain.code.MacroSource;
import kr.hvy.blog.modules.stock.domain.model.MacroObservation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 재무부 CSV 파싱: 큰따옴표 헤더("2 Yr", "10 Yr")를 이름으로 찾고, 최신순 입력·N/A 결측·연말 연도 경계를 처리한다.
 */
class TreasuryCsvAdapterTest {

  private static final String CSV = """
      Date,"1 Mo","1.5 Month","2 Mo","3 Mo","4 Mo","6 Mo","1 Yr","2 Yr","3 Yr","5 Yr","7 Yr","10 Yr","20 Yr","30 Yr"
      09/18/2026,3.97,3.98,4.10,4.14,4.24,4.24,4.44,4.76,4.83,4.86,4.93,5.01,5.38,5.34
      09/17/2026,3.97,3.98,4.09,4.12,4.23,4.20,4.40,4.67,4.75,4.78,4.86,4.94,5.32,5.29
      09/16/2026,3.97,3.98,4.09,4.12,4.23,4.20,4.40,N/A,4.75,4.78,4.86,,5.32,5.29
      """;

  @Test
  @DisplayName("10년물: 만기 열을 헤더 이름으로 찾아 [from, to] 만 남긴다")
  void parseTenYear() {
    List<MacroObservation> rows = TreasuryCsvAdapter.parse(CSV, MacroSeries.UST10Y, LocalDate.of(2026, 9, 17), LocalDate.of(2026, 9, 18), 1);
    assertThat(rows).extracting(MacroObservation::obsDate).containsExactly(LocalDate.of(2026, 9, 18), LocalDate.of(2026, 9, 17));
    assertThat(rows.getFirst().value()).isEqualByComparingTo(new BigDecimal("5.01"));
    assertThat(rows.getFirst().source()).isEqualTo(MacroSource.TREASURY);
    assertThat(rows.getFirst().availableFrom()).isEqualTo(LocalDate.of(2026, 9, 19));
  }

  @Test
  @DisplayName("2년물: N/A·빈 값은 행을 만들지 않는다")
  void missingIsDropped() {
    List<MacroObservation> two = TreasuryCsvAdapter.parse(CSV, MacroSeries.UST2Y, LocalDate.MIN, LocalDate.MAX, 1);
    assertThat(two).extracting(MacroObservation::obsDate).containsExactly(LocalDate.of(2026, 9, 18), LocalDate.of(2026, 9, 17));
    List<MacroObservation> ten = TreasuryCsvAdapter.parse(CSV, MacroSeries.UST10Y, LocalDate.MIN, LocalDate.MAX, 1);
    assertThat(ten).as("09/16 의 10 Yr 이 빈 값").hasSize(2);
  }

  @Test
  @DisplayName("URL 의 {year} 자리 표시자")
  void yearPlaceholder() {
    assertThat("https://x/{year}/all?field_tdr_date_value={year}".replace(TreasuryCsvAdapter.YEAR_PLACEHOLDER, "2026"))
        .isEqualTo("https://x/2026/all?field_tdr_date_value=2026");
  }

  private static final kr.hvy.blog.modules.stock.domain.model.MacroSeriesSpec SPEC = new kr.hvy.blog.modules.stock.domain.model.MacroSeriesSpec(
      MacroSeries.UST10Y, MacroSource.TREASURY, "https://x.test/{year}/all?field_tdr_date_value={year}");
  private static final String CSV_2026 = """
      Date,"2 Yr","10 Yr"
      12/31/2026,4.10,4.55
      12/30/2026,4.12,4.57
      """;

  @Test
  @DisplayName("연초에 새 연도 파일이 404 면 실패하지 않는다 — 구간이 전년에 걸치면 이미 받은 전년 파일만, 새해 안이면 전년 파일로 대체")
  void newYearFileNotFoundFallsBackToPreviousYear() {
    org.springframework.web.client.RestClient.Builder builder = org.springframework.web.client.RestClient.builder();
    org.springframework.test.web.client.MockRestServiceServer server =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
    // 1) [2026-12-28, 2027-01-02]: 2026 파일 → 2027 파일 404 → 전년은 이미 받았으니 추가 호출 없음
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://x.test/2026/all?field_tdr_date_value=2026"))
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(CSV_2026, org.springframework.http.MediaType.TEXT_PLAIN));
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://x.test/2027/all?field_tdr_date_value=2027"))
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(org.springframework.http.HttpStatus.NOT_FOUND));
    // 2) [2027-01-02, 2027-01-05]: 2027 파일 404 → 2026 파일로 대체(그 구간 관측치는 없음)
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://x.test/2027/all?field_tdr_date_value=2027"))
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(org.springframework.http.HttpStatus.NOT_FOUND));
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://x.test/2026/all?field_tdr_date_value=2026"))
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(CSV_2026, org.springframework.http.MediaType.TEXT_PLAIN));
    TreasuryCsvAdapter adapter = new TreasuryCsvAdapter(builder.build(), new kr.hvy.blog.modules.stock.client.MacroProperties());

    var crossing = adapter.fetch(SPEC, LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 2));
    assertThat(crossing.rows()).extracting(MacroObservation::obsDate).containsExactly(LocalDate.of(2026, 12, 31), LocalDate.of(2026, 12, 30));
    var newYearOnly = adapter.fetch(SPEC, LocalDate.of(2027, 1, 2), LocalDate.of(2027, 1, 5));
    assertThat(newYearOnly.rows()).isEmpty();
    server.verify();
  }

  @Test
  @DisplayName("마지막 해가 아닌 연도의 404 는 그대로 실패한다(백필 구간 중간 파일 누락을 숨기지 않음)")
  void notFoundForPastYearStillFails() {
    org.springframework.web.client.RestClient.Builder builder = org.springframework.web.client.RestClient.builder();
    org.springframework.test.web.client.MockRestServiceServer server =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://x.test/2025/all?field_tdr_date_value=2025"))
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(org.springframework.http.HttpStatus.NOT_FOUND));
    TreasuryCsvAdapter adapter = new TreasuryCsvAdapter(builder.build(), new kr.hvy.blog.modules.stock.client.MacroProperties());

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.fetch(SPEC, LocalDate.of(2025, 12, 1), LocalDate.of(2026, 1, 5)))
        .isInstanceOf(org.springframework.web.client.HttpClientErrorException.NotFound.class);
  }
}
