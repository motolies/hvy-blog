package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.List;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 근거 비율 = Σ(base × multiplier) / Σ base, 대상은 IC 로 검증된 활성 시그널(2026-12-21, 기록 전용).
 */
class EvidenceRatioTest {

  @Test
  @DisplayName("운영 세트(2026-12) 픽스처: 검증 11개 중 5개 배수 0, 비율 ≈ 0.204 — VALUE_RANK(IC 없음)·RS_INDEX(비활성)는 대상 밖")
  void productionWeightSet() {
    List<SignalWeightRow> rows = new ArrayList<>();
    rows.add(validated("FOREIGN_FLOW", 0.12, 0.376));
    rows.add(validated("INST_FLOW", 0.08, 0.300));
    rows.add(validated("NEAR_HIGH_52W", 0.10, 0.506));
    rows.add(validated("SECTOR_MOM_20D", 0.05, 0.324));
    rows.add(validated("TV_SURGE", 0.10, 0.021));
    rows.add(validated("VOL_20D", 0.03, 2.0));
    rows.add(validated("MOM_20D", 0.12, 0));
    rows.add(validated("MOM_60D", 0.10, 0));
    rows.add(validated("TREND_MA", 0.12, 0));
    rows.add(validated("SECTOR_STRENGTH", 0.10, 0));
    rows.add(validated("SECTOR_MOM_60D", 0.05, 0));
    // 비학습(IC 없음) — 배수 1.0 이지만 대상이 아니다
    rows.add(SignalWeightRow.builder().signalCode("VALUE_RANK").baseWeight(0.05).multiplier(1.0).weight(0.05).enabled(true).build());
    // 비활성(표현식 없음) — IC 가 있어도 대상이 아니다
    rows.add(SignalWeightRow.builder().signalCode("RS_INDEX").baseWeight(0.0).multiplier(1.0).weight(0).enabled(false).icMean(0.01).nDays(120).build());
    WeightSet set = WeightSet.builder().weightSetId(7L).source(WeightSetSource.WEEKLY).active(true).weights(rows).build();

    EvidenceRatio evidence = EvidenceRatio.of(set);

    // Σ base = 0.97, Σ base × m = 0.04512 + 0.024 + 0.0506 + 0.0162 + 0.0021 + 0.06 = 0.19802
    assertThat(evidence.validated()).isEqualTo(11);
    assertThat(evidence.zeroed()).isEqualTo(5);
    assertThat(evidence.ratio()).isCloseTo(0.19802 / 0.97, within(1e-9)).isCloseTo(0.20, within(0.01));
    assertThat(evidence.toJson(7L)).containsExactly(
        org.assertj.core.api.Assertions.entry("ratio", evidence.ratio()), org.assertj.core.api.Assertions.entry("validated", 11),
        org.assertj.core.api.Assertions.entry("zeroed", 5), org.assertj.core.api.Assertions.entry("weightSetId", 7L));
  }

  @Test
  @DisplayName("IC 가 없는 세트(시드)·n_days 0·빈 세트는 대상 0 — 비율 null, 키는 남는다")
  void noValidatedSignals() {
    List<SignalWeightRow> seed = List.of(
        SignalWeightRow.builder().signalCode("MOM_20D").baseWeight(0.12).multiplier(1).weight(0.12).enabled(true).build(),
        SignalWeightRow.builder().signalCode("MOM_60D").baseWeight(0.10).multiplier(1).weight(0.10).enabled(true).icMean(0.02).nDays(0).build());
    EvidenceRatio evidence = EvidenceRatio.of(seed);
    assertThat(evidence).isEqualTo(new EvidenceRatio(null, 0, 0));
    assertThat(evidence.toJson(1L)).containsKey("ratio").containsEntry("validated", 0);

    assertThat(EvidenceRatio.of((WeightSet) null)).isEqualTo(new EvidenceRatio(null, 0, 0));
    assertThat(EvidenceRatio.of(List.of())).isEqualTo(new EvidenceRatio(null, 0, 0));
  }

  @Test
  @DisplayName("배수가 전부 1 이면 1.0, 검증 시그널의 base 합이 0 이면 null")
  void boundaries() {
    assertThat(EvidenceRatio.of(List.of(validated("MOM_20D", 0.12, 1.0), validated("INST_FLOW", 0.08, 1.0))).ratio()).isCloseTo(1.0, within(1e-12));
    EvidenceRatio zeroBase = EvidenceRatio.of(List.of(validated("RS_INDEX", 0.0, 0)));
    assertThat(zeroBase.ratio()).isNull();
    assertThat(zeroBase.validated()).isEqualTo(1);
    assertThat(zeroBase.zeroed()).isEqualTo(1);
  }

  /** IC 로 검증된 활성 행 (ic_mean·n_days 있음) */
  private static SignalWeightRow validated(String code, double base, double multiplier) {
    return SignalWeightRow.builder().signalCode(code).baseWeight(base).multiplier(multiplier).weight(base * multiplier).enabled(true)
        .icMean(multiplier == 0 ? -0.02 : 0.01).nDays(120).build();
  }
}
