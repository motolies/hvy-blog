package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * strict 스키마 규약: 모든 객체 additionalProperties=false·전 속성 required, 후보 티커·섹터가 enum 으로 박힌다. 매수 전용이라 픽 direction 이 없다.
 */
class AdviceSchemaFactoryTest {

  @Test
  @DisplayName("후보 티커·섹터 코드가 enum 으로 들어가고 strict 규칙을 지킨다")
  @SuppressWarnings("unchecked")
  void schemaHasEnumsAndStrictShape() {
    Map<String, Object> schema = AdviceSchemaFactory.schema(List.of("005930", "000660"), List.of("G2510"));
    assertStrict(schema);
    Map<String, Object> props = (Map<String, Object>) schema.get("properties");
    assertThat(props).containsKeys("regime", "trendOutlook", "sectors", "picks", "summary");
    Map<String, Object> outlook = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) props.get("trendOutlook")).get("properties")).get("kospi");
    Map<String, Object> outlookProps = (Map<String, Object>) outlook.get("properties");
    assertThat(outlookProps).containsOnlyKeys("confidence", "invalidation", "persist");
    assertThat((List<String>) ((Map<String, Object>) outlookProps.get("persist")).get("enum")).containsExactly("WITHIN_5D", "ABOUT_20D", "BEYOND_20D");
    assertThat((List<String>) ((Map<String, Object>) outlookProps.get("invalidation")).get("enum"))
        .containsExactly("NONE", "BELOW_MA20", "BELOW_MA60", "ABOVE_MA20", "ABOVE_MA60");
    assertThat((List<String>) ((Map<String, Object>) outlookProps.get("confidence")).get("enum")).isEqualTo(AdviceSchemaFactory.CONVICTIONS);
    Map<String, Object> pick = (Map<String, Object>) ((Map<String, Object>) props.get("picks")).get("items");
    Map<String, Object> pickProps = (Map<String, Object>) pick.get("properties");
    assertThat((List<String>) ((Map<String, Object>) pickProps.get("ticker")).get("enum")).containsExactly("005930", "000660");
    assertThat((List<String>) ((Map<String, Object>) pickProps.get("conviction")).get("enum")).isEqualTo(AdviceSchemaFactory.CONVICTIONS);
    assertThat(pickProps).as("매수 전용(advice-v9): 픽에 direction 이 없다 — 모든 픽은 LONG").doesNotContainKey("direction")
        .containsOnlyKeys("ticker", "conviction", "thesis", "risk", "citedFeatures", "citedNews");
    assertThat((Map<String, Object>) props.get("picks")).as("빈 배열(관망)이 스키마상 정상 — minItems 없음").doesNotContainKey("minItems");
    Map<String, Object> sector = (Map<String, Object>) ((Map<String, Object>) props.get("sectors")).get("items");
    assertThat((List<String>) ((Map<String, Object>) ((Map<String, Object>) sector.get("properties")).get("code")).get("enum")).containsExactly("G2510");

    assertThat(pickProps).containsKey("citedNews");
    assertThat((Map<String, Object>) ((Map<String, Object>) pickProps.get("citedNews")).get("items")).as("뉴스 없으면 자유 문자열 배열")
        .containsEntry("type", "string").doesNotContainKey("enum");
    Map<String, Object> withNews = AdviceSchemaFactory.schema(List.of("005930"), List.of(), List.of("N1", "N2"));
    Map<String, Object> newsPick = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) withNews.get("properties")).get("picks")).get("items");
    Map<String, Object> citedNews = (Map<String, Object>) ((Map<String, Object>) newsPick.get("properties")).get("citedNews");
    assertThat((List<String>) ((Map<String, Object>) citedNews.get("items")).get("enum")).as("그날 헤드라인 id 가 enum 으로").containsExactly("N1", "N2");
    assertStrict(withNews);

    String json = AdviceSchemaFactory.schemaJson(List.of("005930"), List.of());
    assertThat(json).contains("\"additionalProperties\":false").contains("\"enum\":[\"005930\"]");
    Map<String, Object> noSectors = AdviceSchemaFactory.schema(List.of("005930"), List.of());
    Map<String, Object> sectorItems = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) noSectors.get("properties")).get("sectors")).get("items");
    Map<String, Object> sectorCode = (Map<String, Object>) ((Map<String, Object>) sectorItems.get("properties")).get("code");
    assertThat(sectorCode).as("섹터 코드가 없으면 자유 문자열").containsEntry("type", "string").doesNotContainKey("enum");
  }

  @Test
  @DisplayName("픽 확신도 격자를 안 주면 기존 격자와 같은 JSON 이다 (발행본 스키마 불변)")
  void defaultGridKeepsSchemaJson() {
    List<String> tickers = List.of("005930", "000660");
    List<String> sectors = List.of("G2510");
    List<String> news = List.of("N1", "N2");

    assertThat(AdviceSchemaFactory.schemaJson(tickers, sectors, news))
        .isEqualTo(AdviceSchemaFactory.schemaJson(tickers, sectors, news, AdviceSchemaFactory.CONVICTIONS))
        .doesNotContain("\"0.45\"", "\"0.50\"");
  }

  @Test
  @DisplayName("V12 격자는 픽 conviction enum 에만 들어가고 pUp·추세 전망 confidence 는 기존 격자 그대로다")
  @SuppressWarnings("unchecked")
  void v12GridAppliesToPickConvictionOnly() {
    assertThat(AdviceSchemaFactory.CONVICTIONS_V12).startsWith("0.45", "0.50").endsWith(AdviceSchemaFactory.CONVICTIONS.toArray(String[]::new)).hasSize(10);
    Map<String, Object> schema = AdviceSchemaFactory.schema(List.of("005930"), List.of("G2510"), List.of(), AdviceSchemaFactory.CONVICTIONS_V12);
    assertStrict(schema);
    Map<String, Object> props = (Map<String, Object>) schema.get("properties");

    Map<String, Object> pick = (Map<String, Object>) ((Map<String, Object>) props.get("picks")).get("items");
    assertThat(enumAt(pick, "conviction")).isEqualTo(AdviceSchemaFactory.CONVICTIONS_V12).contains("0.45");
    assertThat(enumAt((Map<String, Object>) props.get("regime"), "pUp")).isEqualTo(AdviceSchemaFactory.CONVICTIONS).doesNotContain("0.45");
    Map<String, Object> outlooks = (Map<String, Object>) ((Map<String, Object>) props.get("trendOutlook")).get("properties");
    for (String index : List.of("kospi", "kosdaq")) {
      assertThat(enumAt((Map<String, Object>) outlooks.get(index), "confidence")).as(index).isEqualTo(AdviceSchemaFactory.CONVICTIONS).doesNotContain("0.45");
    }
  }

  /** 객체 스키마의 속성 enum 값 */
  @SuppressWarnings("unchecked")
  private static List<String> enumAt(Map<String, Object> object, String property) {
    return (List<String>) ((Map<String, Object>) ((Map<String, Object>) object.get("properties")).get(property)).get("enum");
  }

  @SuppressWarnings("unchecked")
  private static void assertStrict(Map<String, Object> node) {
    if ("object".equals(node.get("type"))) {
      assertThat(node.get("additionalProperties")).isEqualTo(false);
      Map<String, Object> props = (Map<String, Object>) node.get("properties");
      assertThat((List<String>) node.get("required")).containsExactlyInAnyOrderElementsOf(props.keySet());
      props.values().forEach(v -> assertStrict((Map<String, Object>) v));
    } else if ("array".equals(node.get("type"))) {
      assertStrict((Map<String, Object>) node.get("items"));
    }
  }
}
