package kr.hvy.blog.modules.advisor.application.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 도구 섀도(LLM_TOOLS, advice-tools-v1) 출력 스키마 {@code ToolVetoResponse}. 공급자 공통 제약(AdvisorSchemaConstraintTest)을 지킨다 —
 * 모든 object 는 additionalProperties=false·전 속성 required, 길이·개수 제약 키워드 없음(길이 한도는 프롬프트와 가드가 맡는다).
 * <ul>
 *   <li>vetoes[].ticker: 그날 후보 enum — 후보 밖 종목코드를 스키마가 막는다</li>
 *   <li>vetoes[].evidence[]: 이번 호출에 준 도구 이름 enum — 주지 않은 도구를 근거로 쓰지 못하게 한다</li>
 * </ul>
 * 헬퍼(object·array·enumOf·string)는 {@link AdviceSchemaFactory} 것을 쓴다(속성 이름순 고정 → 해시·비교 안정).
 */
public final class ToolVetoSchemaFactory {

  private ToolVetoSchemaFactory() {
  }

  /**
   * 스키마 맵. 두 목록 모두 비어 있으면 안 된다 — 빈 enum 은 공급자가 거부한다.
   *
   * @param candidateTickers 후보 종목코드(입력 순서)
   * @param toolNames        LLM 에 준 도구 이름
   * @throws IllegalArgumentException 후보나 도구가 없을 때
   */
  public static Map<String, Object> schema(List<String> candidateTickers, List<String> toolNames) {
    if (candidateTickers == null || candidateTickers.isEmpty()) {
      throw new IllegalArgumentException("도구 섀도 스키마: 후보가 없습니다");
    }
    if (toolNames == null || toolNames.isEmpty()) {
      throw new IllegalArgumentException("도구 섀도 스키마: 도구가 없습니다");
    }
    Map<String, Object> veto = new LinkedHashMap<>();
    veto.put("ticker", AdviceSchemaFactory.enumOf(List.copyOf(candidateTickers)));
    veto.put("reason", AdviceSchemaFactory.string());
    veto.put("evidence", AdviceSchemaFactory.array(AdviceSchemaFactory.enumOf(List.copyOf(toolNames))));

    Map<String, Object> root = new LinkedHashMap<>();
    root.put("vetoes", AdviceSchemaFactory.array(AdviceSchemaFactory.object(veto)));
    root.put("summary", AdviceSchemaFactory.string());
    return AdviceSchemaFactory.object(root);
  }

  /**
   * 스키마 JSON 문자열.
   */
  public static String schemaJson(List<String> candidateTickers, List<String> toolNames) {
    return AdvisorJson.write(schema(candidateTickers, toolNames));
  }
}
