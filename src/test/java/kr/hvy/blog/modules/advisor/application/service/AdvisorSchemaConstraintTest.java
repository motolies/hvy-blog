package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 구조화 출력 스키마 6종(Advice·MorningAdvice·LongTermNarrative·Lesson·Note·ToolVeto)이 공급자 제약을 지키는지 고정한다(2026-12-21).
 * <p>
 * 같은 스키마를 Claude(1순위, output_config.format)와 OpenAI(폴백, strict json_schema)에 그대로 보내므로 둘의 교집합을 지켜야 한다. Claude 규칙
 * (platform.claude.com 구조화 출력 스키마 규칙): anyOf 는 type·properties 와 같은 노드에 둘 수 없고, 수치·문자열 길이·배열 크기 제약과 oneOf·not 은 400,
 * 요청 하나의 union(anyOf·type 배열) 파라미터 ≤16, optional 파라미터 ≤24. 2026-11-11 Claude 전환 뒤 type 배열 + null enum
 * ({"type":["string","null"],"enum":[…,null]}) 이 "Enum value … does not match declared type" 400 으로 REFLECT 를 매번 실패시켰다.
 * 목 서버 테스트(ProviderFallbackJudgeTest)는 스키마를 원문 그대로 전달하는지만 보므로, 공급자가 거부할 모양은 여기서 막는다.
 */
class AdvisorSchemaConstraintTest {

  /** 두 공급자 어느 쪽이든 거부하는 키워드 */
  static final Set<String> FORBIDDEN = Set.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minLength", "maxLength",
      "maxItems", "uniqueItems", "oneOf", "not");
  static final int MAX_UNION = 16;
  static final int MAX_OPTIONAL = 24;

  /** 위반 집계 결과 */
  record Count(int unions, int optionals) {
  }

  /** 운영 팩토리 6종 — 후보·섹터·뉴스가 있는 경우와 빈 경우(자유 문자열·nullable 문자열 분기)를 모두 */
  static Stream<Arguments> schemas() {
    List<String> tickers = List.of("005930", "000660");
    List<String> sectors = List.of("G25", "G45");
    return Stream.of(
        Arguments.of("Advice", AdviceSchemaFactory.schemaJson(tickers, sectors, List.of("N1", "N2"))),
        Arguments.of("Advice(섹터·뉴스 없음)", AdviceSchemaFactory.schemaJson(tickers, List.of(), List.of())),
        Arguments.of("MorningAdvice", MorningAdviceSchemaFactory.schemaJson(tickers, List.of("035420"), List.of("005930", "000660", "035420"))),
        Arguments.of("MorningAdvice(저녁 관망)", MorningAdviceSchemaFactory.schemaJson(List.of(), List.of(), tickers)),
        Arguments.of("LongTermNarrative", LongTermNarrativeSchemaFactory.schemaJson(tickers)),
        Arguments.of("Lesson", LessonSchemaFactory.schemaJson(sectors)),
        Arguments.of("Lesson(섹터 없음)", LessonSchemaFactory.schemaJson(List.of())),
        Arguments.of("Note", NoteSchemaFactory.schemaJson(tickers, sectors)),
        Arguments.of("Note(섹터 없음)", NoteSchemaFactory.schemaJson(tickers, List.of())),
        Arguments.of("ToolVeto", ToolVetoSchemaFactory.schemaJson(tickers, List.of("corporateEvents", "investOpinions", "loanTransactions", "marketStats"))),
        Arguments.of("ToolVeto(DB 도구만)", ToolVetoSchemaFactory.schemaJson(tickers, List.of("marketStats"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("schemas")
  @DisplayName("스키마가 Claude·OpenAI 공통 제약을 지킨다: type 배열+enum 금지, anyOf 형제 키 금지, strict object, 금지 키워드 없음, union ≤16·optional ≤24")
  void schemaMeetsProviderConstraints(String name, String schemaJson) {
    Count count = assertProviderSafe(AdvisorJson.readMap(schemaJson));

    assertThat(count.unions()).as("%s: union(anyOf·type 배열) 파라미터 수", name).isLessThanOrEqualTo(MAX_UNION);
    assertThat(count.optionals()).as("%s: optional 파라미터 수", name).isLessThanOrEqualTo(MAX_OPTIONAL);
  }

  @Test
  @DisplayName("nullable enum 은 형제 키 없는 anyOf[{string enum}, {null}] 이고 enum 목록에 null 이 없다 — Lesson condition.regime·Note tags.regime")
  @SuppressWarnings("unchecked")
  void nullableEnumIsAnyOf() {
    Map<String, Object> lesson = AdvisorJson.readMap(LessonSchemaFactory.schemaJson(List.of("G25")));
    Map<String, Object> proposal = (Map<String, Object>) ((Map<String, Object>) props(lesson).get("proposals")).get("items");
    Map<String, Object> regime = (Map<String, Object>) props((Map<String, Object>) props(proposal).get("condition")).get("regime");
    assertThat(regime).containsOnlyKeys("anyOf");
    List<Map<String, Object>> branches = (List<Map<String, Object>>) regime.get("anyOf");
    assertThat(branches).hasSize(2);
    assertThat(branches.get(0)).containsEntry("type", "string");
    assertThat((List<Object>) branches.get(0).get("enum")).containsExactly("RISK_ON", "NEUTRAL", "RISK_OFF").doesNotContainNull();
    assertThat(branches.get(1)).isEqualTo(Map.of("type", "null"));

    Map<String, Object> note = (Map<String, Object>) ((Map<String, Object>) props(AdvisorJson.readMap(NoteSchemaFactory.schemaJson(List.of("005930"),
        List.of("G25")))).get("notes")).get("items");
    Map<String, Object> tags = (Map<String, Object>) props(note).get("tags");
    assertThat((Map<String, Object>) props(tags).get("sector")).containsOnlyKeys("anyOf");
    assertThat((Map<String, Object>) props(note).get("hypothesis")).as("nullable 문자열은 enum 없는 타입 배열 그대로")
        .isEqualTo(Map.of("type", List.of("string", "null")));
  }

  @Test
  @DisplayName("회귀(2026-12-21): 옛 nullable enum 모양(type 배열 + null 을 넣은 enum)과 anyOf 에 type 을 함께 둔 모양은 검사가 잡는다")
  void checkerRejectsShapesClaudeRejects() {
    String oldNullableEnum = """
        {"type":"object","properties":{"regime":{"type":["string","null"],"enum":["RISK_ON","NEUTRAL",null]}},
         "required":["regime"],"additionalProperties":false}""";
    assertThatThrownBy(() -> assertProviderSafe(AdvisorJson.readMap(oldNullableEnum))).isInstanceOf(AssertionError.class)
        .hasMessageContaining("type 배열");

    String anyOfWithType = """
        {"type":"object","properties":{"regime":{"type":"string","anyOf":[{"type":"string","enum":["A"]},{"type":"null"}]}},
         "required":["regime"],"additionalProperties":false}""";
    assertThatThrownBy(() -> assertProviderSafe(AdvisorJson.readMap(anyOfWithType))).isInstanceOf(AssertionError.class)
        .hasMessageContaining("anyOf");

    String optional = """
        {"type":"object","properties":{"a":{"type":"string"},"b":{"type":"string","maxLength":10}},"required":["a"],"additionalProperties":false}""";
    assertThatThrownBy(() -> assertProviderSafe(AdvisorJson.readMap(optional))).isInstanceOf(AssertionError.class);
  }

  /**
   * 스키마 트리를 재귀로 돌며 공급자 제약을 단언하고 union·optional 파라미터 수를 센다.
   */
  static Count assertProviderSafe(Map<String, Object> root) {
    int[] counts = new int[2];
    walk(root, "$", counts);
    return new Count(counts[0], counts[1]);
  }

  /**
   * 노드 1개 검사 후 properties·items·anyOf 하위로 내려간다. counts[0] = union 노드 수, counts[1] = optional 속성 수.
   */
  @SuppressWarnings("unchecked")
  private static void walk(Map<String, Object> node, String path, int[] counts) {
    assertThat(node.keySet()).as("%s: 금지 키워드", path).doesNotContainAnyElementsOf(FORBIDDEN);
    if (node.get("minItems") instanceof Number n) {
      assertThat(n.intValue()).as("%s: minItems 는 0·1 만", path).isBetween(0, 1);
    }
    Object type = node.get("type");
    if (type instanceof List<?>) {
      counts[0]++;
      assertThat(node).as("%s: type 배열 노드에 enum 을 함께 두면 Claude 가 400 — anyOf 로 나눈다", path).doesNotContainKey("enum");
    }
    if (node.containsKey("anyOf")) {
      counts[0]++;
      assertThat(node).as("%s: anyOf 노드에 type·properties 를 함께 두면 Claude 가 400", path).doesNotContainKeys("type", "properties");
      List<Map<String, Object>> branches = (List<Map<String, Object>>) node.get("anyOf");
      for (int i = 0; i < branches.size(); i++) {
        walk(branches.get(i), path + ".anyOf[" + i + "]", counts);
      }
    }
    if (node.get("enum") instanceof List<?> values) {
      assertThat(values).as("%s: 빈 enum 은 공급자가 거부", path).isNotEmpty();
    }
    if ("object".equals(type) || (type instanceof List<?> types && types.contains("object"))) {
      assertThat(node.get("additionalProperties")).as("%s: additionalProperties=false", path).isEqualTo(false);
      Map<String, Object> properties = (Map<String, Object>) node.getOrDefault("properties", Map.of());
      List<String> required = (List<String>) node.getOrDefault("required", List.of());
      counts[1] += (int) properties.keySet().stream().filter(k -> !required.contains(k)).count();
      assertThat(required).as("%s: 모든 속성이 required", path).containsExactlyInAnyOrderElementsOf(properties.keySet());
      properties.forEach((key, child) -> walk((Map<String, Object>) child, path + "." + key, counts));
    }
    if (node.get("items") instanceof Map<?, ?> items) {
      walk((Map<String, Object>) items, path + "[]", counts);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> props(Map<String, Object> node) {
    return (Map<String, Object>) node.get("properties");
  }
}
