package kr.hvy.blog.modules.advisor.application.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.SignalCode;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;

/**
 * IC → 가중치 배수 산식 (순수 함수, 단위 테스트 대상).
 * <pre>
 * ĪC = mean(IC_d), se = std(IC_d) / √n_eff, t = ĪC / se, n_eff = n_days / horizon (5일 겹침 보정)
 * raw = ĪC / IC_ref,  m̂ = 1 + n_eff/(n_eff + prior) · (raw − 1),  m₀ = clip(m̂, min(기본 0), max)
 * 주간 변동 상한(2026-12-21, step = ic.max-multiplier-step): m = clip(clip(m₀, m_prev − step, m_prev + step), min, max) — 조건을 모두 만족할 때만, 아니면 m = m₀
 *   (step &gt; 0 · 출처 ≠ BACKFILL · current 가 같은 호라이즌의 직전 활성 세트 · 직전 행이 IC 로 검증된 행(enabled, icMean ≠ null, nDays &gt; 0))
 * weight = base · m, 이후 IC 로 검증된 시그널끼리만 Σweight = Σbase 로 재정규화하고, 검증되지 않은 시그널(VALUE_RANK·IC 없음)은 base 그대로.
 * 음의 IC 는 부호를 뒤집지 않고 하한(0 = 점수에서 빠짐)까지만 내리며 flagged.
 * </pre>
 * 변동 상한은 창이 꽉 차 축소 계수가 0.5 일 때 ĪC 0.006 변화가 배수 0.1 로 번져 주간 세트 성과가 요동한 문제(+5% ↔ −7%)를 줄이려는 것이다.
 * 상한에 걸린 시그널은 행 note 의 원래 설명 뒤에 "원래 설명 | {@value #STEP_NOTE_PREFIX} ±step: 목표 m … → … (직전 …)" 로 덧붙는다(설명이 없으면 상한 문구만).
 * 다음 주 계산은 직전 note 에서 상한 부분을 떼어 낸 원래 설명에서 출발한다 — 다시 걸리면 새 수치로 다시 붙고, 아니면 설명만 남는다(문구가 쌓이지 않는다).
 * note 컬럼(VARCHAR 300)을 넘으면 원래 설명 쪽을 줄여 상한 수치를 온전히 남긴다.
 * 설정 범위(min·max)를 좁혀 직전 배수가 범위 밖이면 범위가 우선한다.
 * 하한 0·검증 시그널 재정규화는 2026-10-16 부터다. 그 전 세트는 하한 0.5 와 활성 전체 재정규화였는데, n_eff 게이트(24)와 prior(24)가 같아
 * 축소 계수가 늘 0.5 라 ĪC ≤ 0 이면 t 와 무관하게 0.5 에 붙었고(MOM_60D t=−2.16 도 0.5), 다른 배수가 낮아진 만큼 VALUE_RANK 가 IC 검증 없이 커졌다.
 * n_eff = prior 일 때 m̂ = (1 + ĪC/IC_ref)/2 라 ĪC ≤ −IC_ref(−0.03)이면 0 이다. 표현식이 없는 행(옛 세트의 RS_INDEX)은 비활성으로 내린다.
 * 픽 적중률 EMA 를 쓰지 않는 이유: 픽은 합성 점수의 결과라 시그널별 적중률이 정의되지 않고, 하루 5~10건은 유효 표본이 너무 작다(2026-09-13 검토).
 */
public final class SignalWeightMath {

  /** 주간 변동 상한 표지 — 행 note 에 이 문구가 있으면 상한에 걸린 행이고, 다음 세트는 이 문구부터 끝까지를 떼어 낸다 */
  public static final String STEP_NOTE_PREFIX = "주간 변동 상한";

  /** 원래 설명과 상한 문구 사이 구분자 */
  static final String STEP_NOTE_SEPARATOR = " | ";

  /** tb_advisor_signal_weight.note 컬럼 길이 */
  static final int NOTE_MAX_LENGTH = 300;

  /** 상한 판정 허용 오차: 직전 배수가 6자리 반올림이라 경계값(m_prev ± step)과 같은 목표를 "상한 발동" 으로 보지 않게 한다 */
  private static final double STEP_EPSILON = 1e-9;

  private SignalWeightMath() {
  }

  /** 시그널 1개의 창 통계 */
  public record IcStat(String signalCode, int nDays, double nEff, double mean, double se, double tStat) {
  }

  /**
   * 창 안 IC 행을 시그널별 통계로 집계한다.
   */
  public static Map<String, IcStat> aggregate(List<SignalIcRow> rows, int horizonDays) {
    Map<String, List<Double>> byCode = new LinkedHashMap<>();
    for (SignalIcRow row : rows) {
      byCode.computeIfAbsent(row.signalCode(), k -> new ArrayList<>()).add(row.rankIc());
    }
    Map<String, IcStat> stats = new LinkedHashMap<>();
    for (Map.Entry<String, List<Double>> e : byCode.entrySet()) {
      List<Double> ics = e.getValue();
      int n = ics.size();
      double mean = ics.stream().mapToDouble(Double::doubleValue).average().orElse(0);
      double var = n < 2 ? 0 : ics.stream().mapToDouble(v -> (v - mean) * (v - mean)).sum() / (n - 1);
      double nEff = (double) n / Math.max(1, horizonDays);
      double se = nEff <= 0 ? Double.NaN : Math.sqrt(var / nEff);
      double t = se > 0 ? mean / se : 0;
      stats.put(e.getKey(), new IcStat(e.getKey(), n, nEff, mean, se, t));
    }
    return stats;
  }

  /**
   * 변동 상한 없이(step = 0) 새 가중치 행을 만든다 — 상한 도입 전 산식 그대로(기존 호출·수치 고정 테스트 호환).
   */
  public static List<SignalWeightRow> apply(Map<String, IcStat> stats, List<SignalWeightRow> current, AdvisorProperties.Ic ic) {
    return apply(stats, current, ic, 0.0);
  }

  /**
   * 출처·직전 세트 관계로 주간 변동 상한을 정해 새 가중치 행을 만든다. 상한 폭은 {@link #stepLimit} 이 정한다.
   *
   * @param source              새 세트의 출처 (BACKFILL 이면 상한 없음 — 재기준화 목적)
   * @param sameHorizonPrevious current 가 같은 호라이즌의 직전 활성 세트인지. h=20 첫 학습처럼 DAILY 세트로 폴백했으면 false(상한 없음)
   */
  public static List<SignalWeightRow> apply(Map<String, IcStat> stats, List<SignalWeightRow> current, AdvisorProperties.Ic ic,
      WeightSetSource source, boolean sameHorizonPrevious) {
    return apply(stats, current, ic, stepLimit(ic, source, sameHorizonPrevious));
  }

  /**
   * 이번 세트에 적용할 주간 배수 변동 상한 폭. ic.max-multiplier-step &gt; 0 이고 출처가 BACKFILL 이 아니며 current 가 같은 호라이즌의 직전 활성 세트일 때만
   * 그 값이고, 아니면 0(비활성)이다. 시그널별 "직전 행이 IC 로 검증됐는지" 는 apply 가 행마다 본다.
   */
  public static double stepLimit(AdvisorProperties.Ic ic, WeightSetSource source, boolean sameHorizonPrevious) {
    double step = ic.getMaxMultiplierStep();
    return step > 0 && source != WeightSetSource.BACKFILL && sameHorizonPrevious ? step : 0.0;
  }

  /**
   * 통계로 새 가중치 행을 만든다. 학습 대상이 아니거나 통계가 없는 시그널은 배수 1.0 이고 재정규화에서 빠져 사전 가중치를 그대로 쓴다.
   * 표현식이 없는(점수에 들어가지 않는) 시그널 행은 비활성·가중치 0 으로 내린다.
   * 게이트(n_eff ≥ min) 는 호출자가 판단한다 — 여기서는 주어진 통계를 그대로 반영한다.
   * <p>
   * maxStep &gt; 0 이면 [min, max] 로 자른 배수를 current 행의 배수(직전 세트) 대비 ±maxStep 안으로 한 번 더 자른다 — 직전 행이 IC 로 검증된
   * 시그널에만 적용하고, 걸린 시그널은 note 에 남긴다. 그 뒤 재정규화는 상한 없는 경우와 같다(검증 시그널끼리 Σbase 보존).
   *
   * @param maxStep 배수 변동 상한 폭, 0 이하면 비활성(결과가 상한 도입 전과 같다)
   */
  private static List<SignalWeightRow> apply(Map<String, IcStat> stats, List<SignalWeightRow> current, AdvisorProperties.Ic ic, double maxStep) {
    List<SignalWeightRow> updated = new ArrayList<>();
    List<Boolean> validated = new ArrayList<>();
    double baseSum = 0;
    double weightedSum = 0;
    for (SignalWeightRow w : current) {
      SignalCode code = SignalCode.valueOf(w.signalCode());
      boolean enabled = w.enabled() && code.isScorable();
      IcStat stat = code.isLearnable() ? stats.get(w.signalCode()) : null;
      boolean hasIc = stat != null && stat.nDays() > 0;
      double multiplier = 1.0;
      boolean flagged = false;
      Double mean = null;
      Double se = null;
      Double t = null;
      Integer nDays = null;
      // 지난 세트의 상한 문구를 떼어 낸 원래 설명에서 출발한다 — 이번 주 다시 걸릴 때만 새 수치로 붙인다
      String note = stripStepNote(w.note());
      if (w.enabled() && !code.isScorable()) {
        note = "점수·IC 제외(표현식 없음) — 비활성";
      } else if (code.isLearnable() && !hasIc) {
        note = "IC 없음 — 배수 1.0, 사전 가중치 고정";
      }
      if (hasIc) {
        double raw = stat.mean() / ic.getReferenceIc();
        double shrink = stat.nEff() / (stat.nEff() + ic.getPriorNEff());
        double estimated = 1 + shrink * (raw - 1);
        multiplier = Math.max(ic.getMultiplierMin(), Math.min(ic.getMultiplierMax(), estimated));
        if (maxStep > 0 && validatedRow(w)) {
          double stepped = Math.max(w.multiplier() - maxStep, Math.min(w.multiplier() + maxStep, multiplier));
          stepped = Math.max(ic.getMultiplierMin(), Math.min(ic.getMultiplierMax(), stepped));
          if (Math.abs(stepped - multiplier) > STEP_EPSILON) {
            note = appendStepNote(note,
                String.format("%s ±%.2f: 목표 m %.3f → %.3f (직전 %.3f)", STEP_NOTE_PREFIX, maxStep, multiplier, stepped, w.multiplier()));
            multiplier = stepped;
          }
        }
        flagged = stat.mean() < 0 || stat.tStat() < -2;
        mean = stat.mean();
        se = stat.se();
        t = stat.tStat();
        nDays = stat.nDays();
      }
      double weight = w.baseWeight() * multiplier;
      if (enabled && hasIc) {
        baseSum += w.baseWeight();
        weightedSum += weight;
      }
      validated.add(enabled && hasIc);
      updated.add(w.toBuilder().enabled(enabled).multiplier(round(multiplier)).weight(weight).icMean(mean).icSe(se).tStat(t).nDays(nDays)
          .flagged(flagged).note(note).build());
    }
    // 재정규화: IC 로 검증된 시그널의 가중치 합이 그 사전 합과 같게(종합 점수 스케일 고정). 검증 안 된 시그널은 사전 가중치 그대로
    double scale = weightedSum == 0 ? 1.0 : baseSum / weightedSum;
    List<SignalWeightRow> normalized = new ArrayList<>();
    for (int i = 0; i < updated.size(); i++) {
      SignalWeightRow w = updated.get(i);
      double weight = !w.enabled() ? 0.0 : validated.get(i) ? w.weight() * scale : w.weight();
      normalized.add(w.toBuilder().weight(round(weight)).build());
    }
    return normalized;
  }

  /**
   * 직전 세트 행이 IC 로 검증된 행인지 (활성 · IC 평균 있음 · IC 일수 &gt; 0). 신규·고정 가중치 시그널은 아니므로 변동 상한 없이 새 값을 쓴다.
   */
  static boolean validatedRow(SignalWeightRow w) {
    return w.enabled() && w.icMean() != null && w.nDays() != null && w.nDays() > 0;
  }

  /**
   * 이 행의 배수가 주간 변동 상한에 걸려 잘렸는지 (note 에 상한 표지가 있는지로 판정 — 원래 설명 뒤에 붙으므로 접두가 아니다).
   */
  public static boolean isStepCapped(SignalWeightRow w) {
    return w.note() != null && w.note().contains(STEP_NOTE_PREFIX);
  }

  /**
   * note 에서 상한 부분(표지부터 끝까지와 그 앞 구분자)을 떼어 원래 설명을 돌려준다. 표지가 없으면 그대로(상한 도입 전 note 는 손대지 않는다),
   * note 전체가 상한 문구였으면 null.
   */
  static String stripStepNote(String note) {
    int at = note == null ? -1 : note.indexOf(STEP_NOTE_PREFIX);
    if (at < 0) {
      return note;
    }
    String head = note.substring(0, at);
    if (head.endsWith(STEP_NOTE_SEPARATOR)) {
      head = head.substring(0, head.length() - STEP_NOTE_SEPARATOR.length());
    }
    head = head.strip();
    return head.isEmpty() ? null : head;
  }

  /**
   * 원래 설명 뒤에 구분자와 상한 문구를 붙인다. 설명이 없거나 공백이면 상한 문구만. 합친 길이가 note 컬럼(300)을 넘으면 설명 쪽을 줄여("…") 상한 수치를 온전히 남긴다.
   */
  static String appendStepNote(String description, String stepNote) {
    if (description == null || description.isBlank()) {
      return truncate(stepNote, NOTE_MAX_LENGTH);
    }
    int room = NOTE_MAX_LENGTH - STEP_NOTE_SEPARATOR.length() - stepNote.length();
    if (room <= 1) {
      return truncate(stepNote, NOTE_MAX_LENGTH);
    }
    String head = description.length() <= room ? description : description.substring(0, room - 1) + "…";
    return head + STEP_NOTE_SEPARATOR + stepNote;
  }

  /** 최대 길이로 자른다 (넘으면 끝을 "…" 로) */
  private static String truncate(String text, int max) {
    return text.length() <= max ? text : text.substring(0, max - 1) + "…";
  }

  /**
   * 검증된(IC 있는) 활성 시그널 가중치가 모두 0 인 퇴화 세트인지 — 전 시그널 ĪC ≤ −IC_ref 면 점수가 비학습 시그널만 남는다(경고용).
   */
  public static boolean learnedWeightsAllZero(List<SignalWeightRow> rows) {
    List<SignalWeightRow> learned = rows.stream()
        .filter(w -> w.enabled() && w.nDays() != null && w.nDays() > 0 && SignalCode.valueOf(w.signalCode()).isLearnable())
        .toList();
    return !learned.isEmpty() && learned.stream().allMatch(w -> w.weight() == 0.0);
  }

  /**
   * IC 통계가 있는 학습 대상 시그널 중 가장 작은 n_eff (게이트 판정용). 통계가 하나도 없으면 0.
   * 통계가 없는 시그널(값이 전부 NULL 이거나 순위가 전부 동률)은 배수 1.0 을 유지하므로 게이트를 막지 않는다.
   */
  public static double minLearnableNEff(Map<String, IcStat> stats) {
    return SignalCode.learnable().stream()
        .filter(s -> stats.containsKey(s.getCode()))
        .mapToDouble(s -> stats.get(s.getCode()).nEff())
        .min().orElse(0);
  }

  static double round(double v) {
    return Math.round(v * 1e6) / 1e6;
  }
}
