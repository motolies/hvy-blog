package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 도구 섀도 출력 스키마 — 후보·도구 enum, 응답 레코드와의 왕복. 공급자 제약은 AdvisorSchemaConstraintTest 가 본다.
 */
class ToolVetoSchemaFactoryTest {

  @Test
  @DisplayName("vetoes[].ticker 는 후보 enum, evidence[] 는 준 도구 enum, summary 문자열 — 전 속성 required")
  @SuppressWarnings("unchecked")
  void 스키마모양() {
    Map<String, Object> schema = ToolVetoSchemaFactory.schema(List.of("005930", "000660"), List.of("corporateEvents", "marketStats"));

    assertThat((List<String>) schema.get("required")).containsExactly("summary", "vetoes");
    Map<String, Object> props = (Map<String, Object>) schema.get("properties");
    Map<String, Object> veto = (Map<String, Object>) ((Map<String, Object>) props.get("vetoes")).get("items");
    Map<String, Object> vetoProps = (Map<String, Object>) veto.get("properties");
    assertThat(((Map<String, Object>) vetoProps.get("ticker")).get("enum")).isEqualTo(List.of("005930", "000660"));
    assertThat(((Map<String, Object>) ((Map<String, Object>) vetoProps.get("evidence")).get("items")).get("enum"))
        .isEqualTo(List.of("corporateEvents", "marketStats"));
    assertThat(vetoProps.get("reason")).isEqualTo(Map.of("type", "string"));
    assertThat((List<String>) veto.get("required")).containsExactly("evidence", "reason", "ticker");
  }

  @Test
  @DisplayName("스키마에 맞는 응답은 ToolVetoResponse 로 읽힌다. 후보·도구가 비면 빈 enum 이 되므로 거부한다")
  void 왕복과_빈목록() {
    ToolVetoResponse parsed = AdvisorJson.read("""
        {"summary":"없음","vetoes":[{"ticker":"005930","reason":"사유","evidence":["marketStats"]}]}""", ToolVetoResponse.class);
    assertThat(parsed.vetoes()).containsExactly(new ToolVetoResponse.Veto("005930", "사유", List.of("marketStats")));

    assertThatThrownBy(() -> ToolVetoSchemaFactory.schema(List.of(), List.of("marketStats"))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ToolVetoSchemaFactory.schema(List.of("005930"), List.of())).isInstanceOf(IllegalArgumentException.class);
  }
}
