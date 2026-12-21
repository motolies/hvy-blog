package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.SignalCode;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IC → 가중치 배수 산식을 수치로 고정한다 (축소·클립·재정규화·플래그·게이트·주간 변동 상한).
 */
class SignalWeightMathTest {

  private final AdvisorProperties.Ic ic = new AdvisorProperties.Ic(); // window 120, ref 0.03, prior 24, min 24, clip 0~2.0

  @Test
  @DisplayName("창 통계: 평균·표준오차(√n_eff 보정)·t 를 계산한다")
  void aggregateComputesStats() {
    List<SignalIcRow> rows = new ArrayList<>();
    for (int i = 0; i < 120; i++) {
      rows.add(new SignalIcRow("MOM_20D", LocalDate.of(2026, 1, 1).plusDays(i), 5, i % 2 == 0 ? 0.05 : 0.01, 1000));
    }
    Map<String, SignalWeightMath.IcStat> stats = SignalWeightMath.aggregate(rows, 5);
    SignalWeightMath.IcStat s = stats.get("MOM_20D");
    assertThat(s.nDays()).isEqualTo(120);
    assertThat(s.nEff()).isEqualTo(24.0);
    assertThat(s.mean()).isCloseTo(0.03, within(1e-9));
    double std = Math.sqrt(120.0 / 119.0 * 0.02 * 0.02); // 표본 표준편차
    assertThat(s.se()).isCloseTo(std / Math.sqrt(24), within(1e-9));
    assertThat(s.tStat()).isCloseTo(0.03 / (std / Math.sqrt(24)), within(1e-6));
  }

  @Test
  @DisplayName("배수 = 1 + n_eff/(n_eff+prior)·(ĪC/ref − 1), clip [0, 2.0], 음의 IC 는 0 까지 + flagged, IC 로 검증된 시그널끼리만 재정규화하고 밸류·IC 없음은 사전 가중치 고정")
  void applyShrinksClipsFlagsAndRenormalizes() {
    Map<String, SignalWeightMath.IcStat> stats = Map.of(
        "MOM_20D", new SignalWeightMath.IcStat("MOM_20D", 120, 24, 0.045, 0.01, 4.5),     // raw 1.5 → m̂ = 1 + 0.5·0.5 = 1.25
        "TV_SURGE", new SignalWeightMath.IcStat("TV_SURGE", 120, 24, 0.30, 0.01, 30),      // raw 10 → clip 2.0
        "VOL_20D", new SignalWeightMath.IcStat("VOL_20D", 120, 24, -0.02, 0.01, -2.0),     // raw −2/3 → m̂ = 1/6, flagged
        "TREND_MA", new SignalWeightMath.IcStat("TREND_MA", 120, 24, -0.06, 0.01, -6.0),   // raw −2 → m̂ = −0.5 → 하한 0, flagged
        "VALUE_RANK", new SignalWeightMath.IcStat("VALUE_RANK", 120, 24, 0.10, 0.01, 10)); // 학습 대상 아님 → 1.0
    List<SignalWeightRow> current = seed();

    List<SignalWeightRow> updated = SignalWeightMath.apply(stats, current, ic);
    Map<String, SignalWeightRow> byCode = new java.util.HashMap<>();
    updated.forEach(w -> byCode.put(w.signalCode(), w));

    assertThat(byCode.get("MOM_20D").multiplier()).isCloseTo(1.25, within(1e-6));
    assertThat(byCode.get("TV_SURGE").multiplier()).isEqualTo(2.0);
    assertThat(byCode.get("VOL_20D").multiplier()).isCloseTo(1.0 / 6, within(1e-6));
    assertThat(byCode.get("VOL_20D").flagged()).isTrue();
    assertThat(byCode.get("TREND_MA").multiplier()).as("ĪC ≤ −ref 는 하한 0").isEqualTo(0.0);
    assertThat(byCode.get("TREND_MA").weight()).as("부호를 뒤집지 않고 0 — 점수에서 빠진다").isEqualTo(0.0);
    assertThat(byCode.get("TREND_MA").enabled()).isTrue();
    assertThat(byCode.get("TREND_MA").flagged()).isTrue();
    assertThat(byCode.get("VALUE_RANK").multiplier()).isEqualTo(1.0);
    assertThat(byCode.get("VALUE_RANK").icMean()).isNull();
    assertThat(byCode.get("VALUE_RANK").weight()).as("IC 로 검증되지 않은 밸류는 재정규화에서 빠져 사전 가중치 그대로").isEqualTo(0.05);
    assertThat(byCode.get("MOM_60D").multiplier()).as("통계 없는 시그널은 1.0").isEqualTo(1.0);
    assertThat(byCode.get("MOM_60D").weight()).as("통계 없는 학습 시그널도 사전 가중치 고정").isEqualTo(0.10);
    assertThat(byCode.get("GLOBAL_LINK").weight()).as("비활성은 0").isEqualTo(0.0);

    // 검증된 4개(MOM_20D·TV_SURGE·VOL_20D·TREND_MA)의 합 = 그 사전 합 0.37, 전체 활성 합 = 사전 합 1.02
    double validated = byCode.get("MOM_20D").weight() + byCode.get("TV_SURGE").weight() + byCode.get("VOL_20D").weight() + byCode.get("TREND_MA").weight();
    assertThat(validated).isCloseTo(0.12 + 0.10 + 0.03 + 0.12, within(1e-5));
    double sum = updated.stream().filter(SignalWeightRow::enabled).mapToDouble(SignalWeightRow::weight).sum();
    double baseSum = SignalCode.scorable().stream().mapToDouble(SignalCode::getBaseWeight).sum();
    assertThat(sum).as("활성 가중치 합 = 사전 합 Σbase(1.02, 소수 6자리 반올림 오차 허용)").isCloseTo(baseSum, within(1e-5));
    assertThat(byCode.get("SECTOR_MOM_60D").multiplier()).as("새 섹터 시그널도 통계 없으면 1.0").isEqualTo(1.0);
    assertThat(byCode.get("MOM_60D").note()).as("통계 없는 학습 시그널은 표시").isEqualTo("IC 없음 — 배수 1.0, 사전 가중치 고정");
    // 검증된 시그널끼리는 비율 보존: MOM_20D : TV_SURGE = (0.12·1.25) : (0.10·2.0). 소수 6자리 반올림이라 비율 오차 1e-4 까지 허용
    assertThat(byCode.get("MOM_20D").weight() / byCode.get("TV_SURGE").weight()).isCloseTo(0.15 / 0.20, within(1e-4));
    assertThat(SignalWeightMath.learnedWeightsAllZero(updated)).isFalse();
  }

  @Test
  @DisplayName("옛 세트에 남은 RS_INDEX 행(표현식 없음)은 통계가 있어도 비활성·가중치 0 이고 재정규화에 들어가지 않는다")
  void legacyRsIndexRowIsDisabled() {
    List<SignalWeightRow> current = new ArrayList<>(seed());
    current.removeIf(w -> w.signalCode().equals("RS_INDEX"));
    current.add(SignalWeightRow.builder().signalCode("RS_INDEX").baseWeight(0.08).multiplier(0.5).weight(0.065876).enabled(true).flagged(true).build());
    Map<String, SignalWeightMath.IcStat> stats = Map.of(
        "RS_INDEX", new SignalWeightMath.IcStat("RS_INDEX", 120, 24, -0.035, 0.036, -0.98),
        "MOM_20D", new SignalWeightMath.IcStat("MOM_20D", 120, 24, 0.045, 0.01, 4.5));

    List<SignalWeightRow> updated = SignalWeightMath.apply(stats, current, ic);
    SignalWeightRow rs = updated.stream().filter(w -> w.signalCode().equals("RS_INDEX")).findFirst().orElseThrow();
    assertThat(rs.enabled()).isFalse();
    assertThat(rs.weight()).isEqualTo(0.0);
    assertThat(rs.icMean()).as("남은 RS_INDEX IC 통계는 보지 않는다").isNull();
    assertThat(rs.flagged()).isFalse();
    assertThat(rs.note()).isEqualTo("점수·IC 제외(표현식 없음) — 비활성");
    SignalWeightRow mom = updated.stream().filter(w -> w.signalCode().equals("MOM_20D")).findFirst().orElseThrow();
    assertThat(mom.weight()).as("검증 시그널이 MOM_20D 하나면 재정규화로 사전 가중치에 돌아온다").isCloseTo(0.12, within(1e-6));
  }

  @Test
  @DisplayName("학습 시그널 가중치가 전부 0 이면 퇴화 세트로 본다")
  void learnedWeightsAllZero() {
    Map<String, SignalWeightMath.IcStat> stats = new java.util.HashMap<>();
    for (SignalCode s : SignalCode.learnable()) {
      stats.put(s.getCode(), new SignalWeightMath.IcStat(s.getCode(), 120, 24, -0.05, 0.01, -5));
    }
    List<SignalWeightRow> updated = SignalWeightMath.apply(stats, seed(), ic);
    assertThat(SignalWeightMath.learnedWeightsAllZero(updated)).isTrue();
    assertThat(updated.stream().filter(w -> w.signalCode().equals("VALUE_RANK")).findFirst().orElseThrow().weight()).isEqualTo(0.05);
  }

  @Test
  @DisplayName("게이트용 최소 n_eff 는 통계가 있는 학습 시그널 중 가장 작은 값이고(없는 시그널은 게이트를 막지 않음), 통계가 전혀 없으면 0")
  void minLearnableNEff() {
    Map<String, SignalWeightMath.IcStat> stats = new java.util.HashMap<>();
    for (SignalCode s : SignalCode.learnable()) {
      stats.put(s.getCode(), new SignalWeightMath.IcStat(s.getCode(), 100, 20, 0.02, 0.01, 2));
    }
    assertThat(SignalWeightMath.minLearnableNEff(stats)).isEqualTo(20.0);
    stats.put("TV_SURGE", new SignalWeightMath.IcStat("TV_SURGE", 50, 10, 0.02, 0.01, 2));
    assertThat(SignalWeightMath.minLearnableNEff(stats)).isEqualTo(10.0);
    stats.remove("SECTOR_MOM_60D");
    assertThat(SignalWeightMath.minLearnableNEff(stats)).as("값이 전부 NULL 인 시그널이 세트 갱신을 막으면 안 된다").isEqualTo(10.0);
    assertThat(SignalWeightMath.minLearnableNEff(Map.of())).isEqualTo(0.0);
  }

  // ========== 주간 배수 변동 상한 (2026-12-21, ic.max-multiplier-step 기본 0.25) ==========

  /** 상한 테스트 공용 통계: MOM_20D 목표 1.25, TV_SURGE 목표 2.0, VOL_20D 목표 1/6, TREND_MA 목표 0 (applyShrinksClipsFlagsAndRenormalizes 와 같다) */
  private static Map<String, SignalWeightMath.IcStat> capStats() {
    return Map.of(
        "MOM_20D", new SignalWeightMath.IcStat("MOM_20D", 120, 24, 0.045, 0.01, 4.5),
        "TV_SURGE", new SignalWeightMath.IcStat("TV_SURGE", 120, 24, 0.30, 0.01, 30),
        "VOL_20D", new SignalWeightMath.IcStat("VOL_20D", 120, 24, -0.02, 0.01, -2.0),
        "TREND_MA", new SignalWeightMath.IcStat("TREND_MA", 120, 24, -0.06, 0.01, -6.0));
  }

  @Test
  @DisplayName("변동 상한: [min,max] 로 자른 목표를 직전 배수 ±0.25 로 한 번 더 자른다 — 위(0.5→0.75)·아래(1.0→0.75) 양방향, 범위 안 목표는 그대로, 걸린 시그널만 설명 뒤에 상한 문구")
  void stepCapLimitsBothDirections() {
    List<SignalWeightRow> previous = validated(Map.of("MOM_20D", 0.5, "TV_SURGE", 1.9, "VOL_20D", 1.0, "TREND_MA", 0.2));

    Map<String, SignalWeightRow> byCode = byCode(SignalWeightMath.apply(capStats(), previous, ic, WeightSetSource.WEEKLY, true));

    assertThat(byCode.get("MOM_20D").multiplier()).as("목표 1.25, 직전 0.5 → 위로 0.75 까지").isCloseTo(0.75, within(1e-9));
    assertThat(byCode.get("MOM_20D").note()).isEqualTo("MOM_20D 설명 | 주간 변동 상한 ±0.25: 목표 m 1.250 → 0.750 (직전 0.500)");
    assertThat(byCode.get("VOL_20D").multiplier()).as("목표 1/6, 직전 1.0 → 아래로 0.75 까지").isCloseTo(0.75, within(1e-9));
    assertThat(byCode.get("VOL_20D").note()).isEqualTo("VOL_20D 설명 | 주간 변동 상한 ±0.25: 목표 m 0.167 → 0.750 (직전 1.000)");
    assertThat(byCode.get("VOL_20D").flagged()).as("플래그는 IC 부호 기준 그대로").isTrue();
    assertThat(byCode.get("TV_SURGE").multiplier()).as("목표 2.0 이 직전 1.9 ± 0.25 안").isEqualTo(2.0);
    assertThat(byCode.get("TV_SURGE").note()).as("상한에 안 걸리면 설명 그대로").isEqualTo("TV_SURGE 설명");
    assertThat(byCode.get("TREND_MA").multiplier()).as("목표 0 이 직전 0.2 − 0.25 = −0.05 보다 위 — 하한 0 그대로").isEqualTo(0.0);
    assertThat(byCode.get("TREND_MA").note()).isEqualTo("TREND_MA 설명");
    assertThat(SignalWeightMath.isStepCapped(byCode.get("MOM_20D"))).isTrue();
    assertThat(SignalWeightMath.isStepCapped(byCode.get("TV_SURGE"))).isFalse();
  }

  @Test
  @DisplayName("변동 상한 뒤 재정규화: 검증 시그널 가중치 합은 그 사전 합(0.37)으로 보존되고 비율은 base·상한 배수를 따른다. 미검증 시그널은 사전 가중치 고정")
  void stepCapThenRenormalizesValidatedSignals() {
    List<SignalWeightRow> previous = validated(Map.of("MOM_20D", 0.5, "TV_SURGE", 1.9, "VOL_20D", 1.0, "TREND_MA", 0.2));

    List<SignalWeightRow> updated = SignalWeightMath.apply(capStats(), previous, ic, WeightSetSource.WEEKLY, true);
    Map<String, SignalWeightRow> byCode = byCode(updated);

    double validatedSum = byCode.get("MOM_20D").weight() + byCode.get("TV_SURGE").weight() + byCode.get("VOL_20D").weight() + byCode.get("TREND_MA").weight();
    assertThat(validatedSum).isCloseTo(0.12 + 0.10 + 0.03 + 0.12, within(1e-5));
    // MOM_20D : TV_SURGE = (0.12·0.75) : (0.10·2.0) — 상한 배수로 비율이 정해진다
    assertThat(byCode.get("MOM_20D").weight() / byCode.get("TV_SURGE").weight()).isCloseTo(0.09 / 0.20, within(1e-4));
    assertThat(byCode.get("VALUE_RANK").weight()).isEqualTo(0.05);
    assertThat(byCode.get("MOM_60D").weight()).as("통계 없는 학습 시그널은 사전 가중치 고정").isEqualTo(0.10);
    double sum = updated.stream().filter(SignalWeightRow::enabled).mapToDouble(SignalWeightRow::weight).sum();
    double baseSum = SignalCode.scorable().stream().mapToDouble(SignalCode::getBaseWeight).sum();
    assertThat(sum).isCloseTo(baseSum, within(1e-5));
  }

  @Test
  @DisplayName("step=0 은 비활성 — 상한 도입 전 산식(3인자 apply)과 행 전체가 같다. 3인자 apply 는 step 과 무관하게 상한이 없다")
  void zeroStepIsIdenticalToLegacy() {
    List<SignalWeightRow> previous = validated(Map.of("MOM_20D", 0.5, "TV_SURGE", 1.9, "VOL_20D", 1.0, "TREND_MA", 0.2));
    List<SignalWeightRow> legacy = SignalWeightMath.apply(capStats(), previous, ic);
    assertThat(byCode(legacy).get("MOM_20D").multiplier()).as("기본 step 0.25 여도 3인자는 상한 없음").isCloseTo(1.25, within(1e-9));

    AdvisorProperties.Ic off = new AdvisorProperties.Ic();
    off.setMaxMultiplierStep(0);
    assertThat(SignalWeightMath.apply(capStats(), previous, off, WeightSetSource.WEEKLY, true)).isEqualTo(legacy);
    assertThat(SignalWeightMath.stepLimit(off, WeightSetSource.WEEKLY, true)).isZero();
  }

  @Test
  @DisplayName("BACKFILL(재기준화)과 같은 호라이즌이 아닌 폴백 세트(h=20 첫 학습)에는 상한을 적용하지 않는다")
  void noStepCapForBackfillOrFallback() {
    List<SignalWeightRow> previous = validated(Map.of("MOM_20D", 0.5, "TV_SURGE", 1.9, "VOL_20D", 1.0, "TREND_MA", 0.2));
    List<SignalWeightRow> legacy = SignalWeightMath.apply(capStats(), previous, ic);

    assertThat(SignalWeightMath.apply(capStats(), previous, ic, WeightSetSource.BACKFILL, true)).isEqualTo(legacy);
    assertThat(SignalWeightMath.apply(capStats(), previous, ic, WeightSetSource.WEEKLY, false)).as("DAILY 세트로 폴백").isEqualTo(legacy);
    assertThat(SignalWeightMath.stepLimit(ic, WeightSetSource.WEEKLY, true)).isEqualTo(0.25);
    assertThat(SignalWeightMath.stepLimit(ic, WeightSetSource.MANUAL, true)).isEqualTo(0.25);
    assertThat(SignalWeightMath.stepLimit(ic, WeightSetSource.BACKFILL, true)).isZero();
    assertThat(SignalWeightMath.stepLimit(ic, WeightSetSource.WEEKLY, false)).isZero();
  }

  @Test
  @DisplayName("직전 행이 IC 로 검증되지 않은 시그널(신규·IC 없음·IC 일수 0)은 상한 없이 새 값을 쓴다")
  void noStepCapWhenPreviousRowUnvalidated() {
    List<SignalWeightRow> previous = new ArrayList<>(validated(Map.of("TV_SURGE", 1.0, "VOL_20D", 1.0)));
    // MOM_20D: 직전 IC 없음(seed 그대로, 배수 1.0) / TREND_MA: IC 평균은 있으나 일수 0
    previous.replaceAll(w -> w.signalCode().equals("TREND_MA") ? w.toBuilder().multiplier(1.0).icMean(0.01).nDays(0).build() : w);

    Map<String, SignalWeightRow> byCode = byCode(SignalWeightMath.apply(capStats(), previous, ic, WeightSetSource.WEEKLY, true));

    assertThat(byCode.get("MOM_20D").multiplier()).as("직전 미검증 → 1.25 그대로").isCloseTo(1.25, within(1e-9));
    assertThat(byCode.get("MOM_20D").note()).as("시드 행(설명 없음) 그대로 — 상한 문구 없음").isNull();
    assertThat(byCode.get("TREND_MA").multiplier()).as("직전 일수 0 → 0 그대로").isEqualTo(0.0);
    assertThat(byCode.get("TV_SURGE").multiplier()).as("직전 검증 1.0 → 1.25 로 제한").isCloseTo(1.25, within(1e-9));
    assertThat(byCode.get("VOL_20D").multiplier()).as("직전 검증 1.0 → 0.75 로 제한").isCloseTo(0.75, within(1e-9));
  }

  @Test
  @DisplayName("여러 주 연속 적용하면 목표 배수(1.5)에 주당 0.25 씩 다가가 도달하고, 도달한 주부터 상한 문구가 빠져 설명만 남는다")
  void stepCapConvergesWeekByWeek() {
    // ĪC 0.06, n_eff 24 = prior → m̂ = 1 + 0.5·(2 − 1) = 1.5. 직전은 IC 음수로 0 까지 내려갔던 검증 행
    Map<String, SignalWeightMath.IcStat> stats = Map.of("MOM_20D", new SignalWeightMath.IcStat("MOM_20D", 120, 24, 0.06, 0.01, 6));
    List<SignalWeightRow> current = validated(Map.of("MOM_20D", 0.0));
    List<Double> path = new ArrayList<>();
    List<Boolean> capped = new ArrayList<>();
    for (int week = 0; week < 8; week++) {
      current = SignalWeightMath.apply(stats, current, ic, WeightSetSource.WEEKLY, true);
      SignalWeightRow mom = byCode(current).get("MOM_20D");
      path.add(mom.multiplier());
      capped.add(SignalWeightMath.isStepCapped(mom));
    }
    assertThat(path).containsExactly(0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.5, 1.5);
    assertThat(capped).containsExactly(true, true, true, true, true, false, false, false);
    assertThat(byCode(current).get("MOM_20D").note()).as("지난 주 상한 문구는 빠지고 설명만 남는다").isEqualTo("MOM_20D 설명");
  }

  @Test
  @DisplayName("설명이 있는 시그널이 상한 → 다음 주 상한 해제를 거쳐도 원래 설명이 그대로 남는다")
  void descriptionSurvivesCapAndRelease() {
    // MOM_20D 목표 1.25: 직전 0.9 → 1.15(상한) → 다음 주 직전 1.15 ± 0.25 안이라 1.25(해제) → 그다음 주도 1.25
    List<SignalWeightRow> current = withNote(validated(Map.of("MOM_20D", 0.9)), "MOM_20D", "20일 모멘텀");

    current = SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true);
    SignalWeightRow capped = byCode(current).get("MOM_20D");
    assertThat(capped.multiplier()).isCloseTo(1.15, within(1e-9));
    assertThat(capped.note()).isEqualTo("20일 모멘텀 | 주간 변동 상한 ±0.25: 목표 m 1.250 → 1.150 (직전 0.900)");
    assertThat(SignalWeightMath.isStepCapped(capped)).as("상한 표지가 설명 뒤에 있어도 판정").isTrue();

    current = SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true);
    SignalWeightRow released = byCode(current).get("MOM_20D");
    assertThat(released.multiplier()).isCloseTo(1.25, within(1e-9));
    assertThat(released.note()).as("해제된 주: 원래 설명만").isEqualTo("20일 모멘텀");
    assertThat(SignalWeightMath.isStepCapped(released)).isFalse();

    current = SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true);
    assertThat(byCode(current).get("MOM_20D").note()).isEqualTo("20일 모멘텀");
  }

  @Test
  @DisplayName("연속 두 주 상한에 걸려도 상한 문구는 새 수치로 바뀔 뿐 중복으로 쌓이지 않는다")
  void consecutiveCapsDoNotStackNotes() {
    List<SignalWeightRow> current = withNote(validated(Map.of("MOM_20D", 0.0)), "MOM_20D", "20일 모멘텀");

    current = SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true);
    assertThat(byCode(current).get("MOM_20D").note()).isEqualTo("20일 모멘텀 | 주간 변동 상한 ±0.25: 목표 m 1.250 → 0.250 (직전 0.000)");
    current = SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true);
    String note = byCode(current).get("MOM_20D").note();
    assertThat(note).isEqualTo("20일 모멘텀 | 주간 변동 상한 ±0.25: 목표 m 1.250 → 0.500 (직전 0.250)");
    assertThat(note.split("주간 변동 상한", -1)).as("상한 표지 1회").hasSize(2);
    assertThat(note.split(" \\| ", -1)).as("구분자 1회").hasSize(2);
  }

  @Test
  @DisplayName("설명 + 상한 문구가 note 컬럼(300자)을 넘으면 설명 쪽을 줄여 상한 수치를 온전히 남기고, 설명이 null·공백이면 상한 문구만")
  void longDescriptionIsTruncatedBeforeStepNote() {
    String longDescription = "가".repeat(290);
    List<SignalWeightRow> current = withNote(validated(Map.of("MOM_20D", 0.5)), "MOM_20D", longDescription);

    String note = byCode(SignalWeightMath.apply(capStats(), current, ic, WeightSetSource.WEEKLY, true)).get("MOM_20D").note();
    String stepText = "주간 변동 상한 ±0.25: 목표 m 1.250 → 0.750 (직전 0.500)";
    assertThat(note).hasSize(300).endsWith(" | " + stepText).startsWith("가".repeat(10)).contains("… | ");
    assertThat(SignalWeightMath.stripStepNote(note)).as("다음 주 출발점은 줄어든 설명").endsWith("…").doesNotContain("주간 변동 상한");

    assertThat(SignalWeightMath.appendStepNote(null, stepText)).isEqualTo(stepText);
    assertThat(SignalWeightMath.appendStepNote("  ", stepText)).isEqualTo(stepText);
    assertThat(SignalWeightMath.stripStepNote(stepText)).as("note 전체가 상한 문구면 null").isNull();
    assertThat(SignalWeightMath.stripStepNote("20일 모멘텀")).as("상한 표지 없는 note 는 손대지 않는다").isEqualTo("20일 모멘텀");
    assertThat(SignalWeightMath.stripStepNote(null)).isNull();
  }

  /** 시드 행 중 지정 시그널을 "직전 세트에서 IC 로 검증된 행"(icMean·nDays 있음, 배수 지정, note "코드 설명")으로 바꾼다 */
  private static List<SignalWeightRow> validated(Map<String, Double> multipliers) {
    List<SignalWeightRow> rows = new ArrayList<>();
    for (SignalWeightRow w : seed()) {
      Double m = multipliers.get(w.signalCode());
      rows.add(m == null ? w : w.toBuilder().multiplier(m).weight(w.baseWeight() * m).icMean(0.01).icSe(0.01).tStat(1.0).nDays(120)
          .note(w.signalCode() + " 설명").build());
    }
    return rows;
  }

  /** 지정 시그널 행의 note 를 바꾼다 */
  private static List<SignalWeightRow> withNote(List<SignalWeightRow> rows, String code, String note) {
    return rows.stream().map(w -> w.signalCode().equals(code) ? w.toBuilder().note(note).build() : w).toList();
  }

  private static Map<String, SignalWeightRow> byCode(List<SignalWeightRow> rows) {
    Map<String, SignalWeightRow> byCode = new java.util.HashMap<>();
    rows.forEach(w -> byCode.put(w.signalCode(), w));
    return byCode;
  }

  private static List<SignalWeightRow> seed() {
    List<SignalWeightRow> rows = new ArrayList<>();
    for (SignalCode s : SignalCode.values()) {
      rows.add(SignalWeightRow.builder().signalCode(s.getCode()).baseWeight(s.getBaseWeight()).multiplier(1.0).weight(s.getBaseWeight())
          .enabled(s.getBaseWeight() > 0).flagged(false).build());
    }
    return rows;
  }
}
