package kr.hvy.blog.modules.advisor.application.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.code.LessonScope;
import kr.hvy.blog.modules.advisor.domain.code.MarketRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.SignalCode;

/**
 * 교훈 제안 출력의 strict JSON 스키마. condition 의 각 키는 nullable 로 두되 LessonService 가 "최소 하나는 non-null" 을 검증한다.
 * nullable enum 은 anyOf 로 표현한다({@link #nullableEnum}) — Claude·OpenAI 공통 제약은 AdvisorSchemaConstraintTest 가 고정한다.
 */
public final class LessonSchemaFactory {

  private LessonSchemaFactory() {
  }

  public static String schemaJson(List<String> sectorCodes) {
    Map<String, Object> condition = AdviceSchemaFactory.object(Map.of(
        "regime", nullableEnum(List.of(MarketRegimeCode.RISK_ON.getCode(), MarketRegimeCode.NEUTRAL.getCode(), MarketRegimeCode.RISK_OFF.getCode())),
        "trend", nullableEnum(List.of(MarketTrendCode.BULL.getCode(), MarketTrendCode.SIDEWAYS.getCode(), MarketTrendCode.BEAR.getCode())),
        "signal", nullableEnum(SignalCode.scorable().stream().map(SignalCode::getCode).toList()),
        "op", nullableEnum(List.of(">=", "<", ">", "<=")),
        "pct", nullable("number"),
        "sector", sectorCodes == null || sectorCodes.isEmpty() ? nullable("string") : nullableEnum(sectorCodes)));
    Map<String, Object> evidence = AdviceSchemaFactory.object(Map.of(
        "n", Map.of("type", "integer"),
        "from", AdviceSchemaFactory.string(),
        "to", AdviceSchemaFactory.string(),
        "excess", AdviceSchemaFactory.number(),
        "t", AdviceSchemaFactory.number()));
    Map<String, Object> proposal = AdviceSchemaFactory.object(Map.of(
        "scope", AdviceSchemaFactory.enumOf(List.of(LessonScope.SIGNAL.getCode(), LessonScope.REGIME.getCode(), LessonScope.SECTOR.getCode(),
            LessonScope.CALIBRATION.getCode())),
        "condition", condition,
        "observation", AdviceSchemaFactory.string(),
        "evidence", evidence,
        "rule", AdviceSchemaFactory.string()));
    Map<String, Object> retire = AdviceSchemaFactory.object(Map.of(
        "lessonId", Map.of("type", "integer"),
        "reason", AdviceSchemaFactory.string()));
    Map<String, Object> root = AdviceSchemaFactory.object(Map.of(
        "proposals", AdviceSchemaFactory.array(proposal),
        "nullResults", AdviceSchemaFactory.array(AdviceSchemaFactory.string()),
        "retireCandidates", AdviceSchemaFactory.array(retire)));
    return AdvisorJson.write(root);
  }

  /**
   * 값 또는 null 을 받는 단순 타입 스키마({@code "type": [type, "null"]}). enum 이 없는 type 배열은 Claude·OpenAI strict 모두 받아들인다.
   */
  static Map<String, Object> nullable(String type) {
    Map<String, Object> schema = new LinkedHashMap<>();
    schema.put("type", List.of(type, "null"));
    return schema;
  }

  /**
   * 문자열 enum 또는 null 을 받는 스키마. 형제 키 없는 {@code anyOf: [{type: string, enum: [...]}, {type: null}]} 로 만든다.
   * <p>
   * 2026-12-21: {@code {"type":["string","null"],"enum":[..., null]}} 은 OpenAI strict 에서는 통했지만 Claude(2026-11-11 1순위)가
   * "Enum value ... does not match declared type" 400 으로 거부해 REFLECT·LESSONS 가 매번 실패했다. enum 목록에 null 을 넣지 않고,
   * anyOf 노드에는 type·properties 같은 형제 키를 두지 않는다(Claude 구조화 출력 규칙). 응답 값의 모양(문자열 또는 null)은 그대로라 DTO 는 바뀌지 않는다.
   */
  static Map<String, Object> nullableEnum(List<String> values) {
    Map<String, Object> schema = new LinkedHashMap<>();
    schema.put("anyOf", List.of(AdviceSchemaFactory.enumOf(values), Map.of("type", "null")));
    return schema;
  }
}
