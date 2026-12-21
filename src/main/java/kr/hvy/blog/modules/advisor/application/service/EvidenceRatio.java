package kr.hvy.blog.modules.advisor.application.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;

/**
 * 근거 비율(2026-12-21, 기록 전용). 활성 가중치 세트에서 IC 로 검증된 시그널이 사전 가중치 대비 얼마나 살아남았는지 본다.
 * <pre>
 * 대상   = enabled 이고 IC 통계가 있는 행 (ic_mean IS NOT NULL AND n_days > 0) — 비학습(VALUE_RANK)·IC 없음·비활성 행은 빠진다
 * ratio  = Σ(base × multiplier) / Σ base   (대상만, 분모 0 이면 null)
 * </pre>
 * 배수가 전부 1 이면 1.0, 음의 IC 로 배수 0 인 시그널이 많을수록 0 에 가깝다 — 정량 점수가 "검증된 근거" 를 얼마나 갖고 있는지의 요약이다.
 * 운영 세트(2026-12) 기준 약 0.20 이다. 점수 계산(SignalWeightMath)과는 독립된 읽기 전용 계산이며 픽을 바꾸지 않는다.
 *
 * @param ratio     근거 비율 (대상이 없거나 Σ base = 0 이면 null)
 * @param validated 대상 시그널 수
 * @param zeroed    대상 중 배수가 0 인 시그널 수
 */
public record EvidenceRatio(Double ratio, int validated, int zeroed) {

  /**
   * 세트의 시그널 행으로 계산한다. 세트나 행이 없으면 빈 결과(null, 0, 0).
   */
  public static EvidenceRatio of(WeightSet weightSet) {
    return of(weightSet == null ? null : weightSet.weights());
  }

  /**
   * 시그널 행 목록으로 계산한다.
   */
  public static EvidenceRatio of(List<SignalWeightRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return new EvidenceRatio(null, 0, 0);
    }
    double weighted = 0;
    double base = 0;
    int validated = 0;
    int zeroed = 0;
    for (SignalWeightRow row : rows) {
      if (!isValidated(row)) {
        continue;
      }
      validated++;
      if (row.multiplier() == 0) {
        zeroed++;
      }
      weighted += row.baseWeight() * row.multiplier();
      base += row.baseWeight();
    }
    return new EvidenceRatio(base > 0 ? weighted / base : null, validated, zeroed);
  }

  /** IC 로 검증된 활성 행인가 — enabled 이고 ic_mean 이 있고 n_days > 0 */
  static boolean isValidated(SignalWeightRow row) {
    return row != null && row.enabled() && row.icMean() != null && row.nDays() != null && row.nDays() > 0;
  }

  /**
   * run 메타·guard_json 에 싣는 형태 {ratio, validated, zeroed, weightSetId}. ratio 가 null 이어도 키는 남긴다.
   */
  public Map<String, Object> toJson(Long weightSetId) {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("ratio", ratio);
    json.put("validated", validated);
    json.put("zeroed", zeroed);
    json.put("weightSetId", weightSetId);
    return json;
  }
}
