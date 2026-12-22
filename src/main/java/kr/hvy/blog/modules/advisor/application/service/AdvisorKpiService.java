package kr.hvy.blog.modules.advisor.application.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * KPI 집계 (결정 호라이즌만). 시그널 층은 IC, LLM 층은 픽 평균 초과수익 − 후보군 평균 초과수익 ± se 가 1차 KPI 이고 승률은 보조, Brier 는 보정 전용.
 * <p>
 * 학습·KPI 는 LONG 픽만(AVOID 는 별도 집계), data_quality=OK 인 판단만 센다. 셀 t>2 는 우연으로 ≈5% 나오므로 판정은 최소 6개월 뒤에.
 * <p>
 * 멀티 호라이즌(M5): 변형 요약·국면·보정·최근 픽은 (종류, 호라이즌) 을 받는 버전이 있다 — 인자 없는 버전은 DAILY·결정 호라이즌(5)으로 기존 결과와 같다.
 * 프롬프트 실적 블록·Slack 스코어보드·교훈 입력(보정 표)·300 게이트는 계속 DAILY 만 본다.
 */
@Service
@RequiredArgsConstructor
public class AdvisorKpiService {

  /**
   * 판정 불가 라벨(M8): 가중치를 학습하지 않는(learn=false) 호라이즌의 판단 — 60·180거래일은 격주·월간 표본에 겹치는 코호트라 n_eff 가 작아 2년 안에 판정할 수 없다.
   * Slack(LongTermAdviceMessage)과 KPI 요약(VariantSummary.verdictLabel)이 같은 문구를 쓴다.
   */
  public static final String UNJUDGEABLE_LABEL = "판정 불가: 표본 부족, 2년 이상 필요";

  /**
   * 변형 1개의 요약. verdictLabel(M8)은 판정 불가 종류(H60·H180)일 때만 {@link #UNJUDGEABLE_LABEL}, 그 밖은 null — 컴포넌트는 맨 뒤에 추가했다.
   * <p>
   * 매수 전용(2026-09-27): poolMeanExcess 는 LONG 픽이 있는 판단의 후보군만 — 픽과 같은 날끼리 비교해야 부가가치(valueAdd)가 선택의 가치다.
   * 관망 판단(LONG 픽 0개)은 abstainDays(채점된 관망 판단 수)와 abstainPoolMeanExcess(그날들의 후보군 평균)로 따로 본다 — 음수면 관망이 맞았다.
   * avoidMeanExcess·avoidPicks 는 v9 이전 AVOID 행용으로 남긴다. 컴포넌트는 맨 뒤에 추가했다.
   * byWeightSet(2026-10-16): 판단이 쓴 가중치 세트(weight_set_id)별 LONG 픽 KPI — 세트가 바뀐 기간의 합계가 서로 다른 점수 규칙을 섞기 때문이다.
   * <p>
   * 동일가중 벤치(2026-12-21): meanExcessEq·hitRateEq·eqPicks 는 같은 LONG 픽 집합(picks 와 같은 조건) 중 excess_eq_ret(KOSPI200 구성 종목 중앙값 대비 초과)이
   * 있는 행만 센다 — 시총가중 지수 대비(meanExcess)와 나란히 읽어 대형주 쏠림 구간의 종목 선택 효과를 분리한다. 그 전 채점분·구성 이력 이전 기준일은 NULL 이라
   * eqPicks &lt; picks 일 수 있다(같은 표본끼리 비교하려면 eqPicks 를 확인). 학습·IC·valueAdd 는 바꾸지 않는다. 컴포넌트는 맨 뒤에 추가했다.
   */
  public record VariantSummary(AdviceVariant variant, int advices, int picks, Double hitRate, Double meanExcess, Double seExcess, Double meanCostAdj,
                               Double poolMeanExcess, Double valueAdd, Double avoidMeanExcess, int avoidPicks, String verdictLabel, int abstainDays,
                               Double abstainPoolMeanExcess, List<WeightSetSlice> byWeightSet, Double meanExcessEq, Double hitRateEq, int eqPicks) {

    /** 동일가중 벤치 이전 모양 — 기존 호출·테스트 호환용 */
    public VariantSummary(AdviceVariant variant, int advices, int picks, Double hitRate, Double meanExcess, Double seExcess, Double meanCostAdj,
        Double poolMeanExcess, Double valueAdd, Double avoidMeanExcess, int avoidPicks, String verdictLabel, int abstainDays, Double abstainPoolMeanExcess,
        List<WeightSetSlice> byWeightSet) {
      this(variant, advices, picks, hitRate, meanExcess, seExcess, meanCostAdj, poolMeanExcess, valueAdd, avoidMeanExcess, avoidPicks, verdictLabel,
          abstainDays, abstainPoolMeanExcess, byWeightSet, null, null, 0);
    }

    /** 세트별 분해 이전 모양 — 기존 호출·테스트 호환용 */
    public VariantSummary(AdviceVariant variant, int advices, int picks, Double hitRate, Double meanExcess, Double seExcess, Double meanCostAdj,
        Double poolMeanExcess, Double valueAdd, Double avoidMeanExcess, int avoidPicks, String verdictLabel, int abstainDays, Double abstainPoolMeanExcess) {
      this(variant, advices, picks, hitRate, meanExcess, seExcess, meanCostAdj, poolMeanExcess, valueAdd, avoidMeanExcess, avoidPicks, verdictLabel,
          abstainDays, abstainPoolMeanExcess, List.of());
    }

    /** 관망 지표 이전 모양 — 기존 호출·테스트 호환용 */
    public VariantSummary(AdviceVariant variant, int advices, int picks, Double hitRate, Double meanExcess, Double seExcess, Double meanCostAdj,
        Double poolMeanExcess, Double valueAdd, Double avoidMeanExcess, int avoidPicks, String verdictLabel) {
      this(variant, advices, picks, hitRate, meanExcess, seExcess, meanCostAdj, poolMeanExcess, valueAdd, avoidMeanExcess, avoidPicks, verdictLabel, 0, null);
    }

    /** M8 이전 모양(라벨 없음) — 기존 호출·테스트 호환용 */
    public VariantSummary(AdviceVariant variant, int advices, int picks, Double hitRate, Double meanExcess, Double seExcess, Double meanCostAdj,
        Double poolMeanExcess, Double valueAdd, Double avoidMeanExcess, int avoidPicks) {
      this(variant, advices, picks, hitRate, meanExcess, seExcess, meanCostAdj, poolMeanExcess, valueAdd, avoidMeanExcess, avoidPicks, null);
    }
  }

  /**
   * 가중치 세트 1개의 LONG 픽 KPI. weightSetId 가 null 이면 세트 없이 판단한 행(시드 전·수동).
   * meanExcessEq(2026-12-21)는 그 세트 픽 중 동일가중 벤치 대비 초과가 있는 행의 평균(없으면 null).
   */
  public record WeightSetSlice(Long weightSetId, int advices, int picks, Double hitRate, Double meanExcess, Double meanExcessEq) {

    /** 동일가중 벤치 이전 모양 — 기존 호출·테스트 호환용 */
    public WeightSetSlice(Long weightSetId, int advices, int picks, Double hitRate, Double meanExcess) {
      this(weightSetId, advices, picks, hitRate, meanExcess, null);
    }
  }

  /**
   * 국면 콜 요약. calls·hitRate·meanBrier·brierSkill 은 기준일 종가 → 청산일 종가(INDEX) 기준이고, openBasis(2026-12-22)는 같은 예측을 진입일 시가 → 청산일 종가
   * (INDEX_OPEN)로 병행 채점한 요약이다 — 밤사이 갭을 뺀 실제 보유 구간의 방향이다. 컴포넌트는 맨 뒤에 추가했다.
   */
  public record RegimeSummary(int calls, Double hitRate, Double meanBrier, Double brierSkill, OpenBasis openBasis) {

    /** 시가 기준 병기 이전 모양 — 기존 호출·테스트 호환용 */
    public RegimeSummary(int calls, Double hitRate, Double meanBrier, Double brierSkill) {
      this(calls, hitRate, meanBrier, brierSkill, null);
    }
  }

  /** 진입일 시가 기준 국면 콜 요약. calls 는 채점된 콜, missing 은 시가 누락 등으로 채점하지 못한 콜 수(적중률·Brier 에서 빠진다) */
  public record OpenBasis(int calls, Double hitRate, Double meanBrier, Double brierSkill, int missing) {
  }

  /** 신뢰도 버킷 보정 행 */
  public record CalibrationRow(double conviction, int n, Double hitRate, Double meanExcess) {
  }

  /** 최근 채점 1건 (Slack 표시용) */
  public record RecentPick(LocalDate baseDate, String ticker, String stockName, double conviction, Double excess, Boolean hit) {
  }

  private final NamedParameterJdbcTemplate jdbc;
  private final AdvisorProperties properties;

  /**
   * DAILY·결정 호라이즌의 변형별 요약.
   */
  public List<VariantSummary> variantSummaries(LocalDate from, LocalDate to) {
    return variantSummaries(from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 종류·호라이즌의 변형별 요약 (예: H20·20, DAILY·20 진단).
   */
  public List<VariantSummary> variantSummaries(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    List<VariantSummary> result = new ArrayList<>();
    for (AdviceVariant variant : AdviceVariant.values()) {
      result.add(variantSummary(variant, from, to, kind, horizonDays));
    }
    return result;
  }

  /**
   * DAILY·결정 호라이즌의 변형 요약.
   */
  public VariantSummary variantSummary(AdviceVariant variant, LocalDate from, LocalDate to) {
    return variantSummary(variant, from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 변형별 픽 KPI: 승률(초과수익>0), 평균 초과수익 ± se, 비용 차감 평균, 후보군 평균(LONG 픽이 있는 판단만), 부가가치(픽 − 후보군), 관망 판단 수·그날 후보군 평균,
   * 동일가중 벤치 대비 평균·승률·표본 수(같은 픽 행 중 excess_eq_ret 이 있는 것 — AVG·COUNT 가 NULL 을 건너뛰므로 기존 집계 조건·값은 그대로다).
   * kind·h 의 채점 행만 센다.
   */
  public VariantSummary variantSummary(AdviceVariant variant, LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("variant", variant.getCode());
    Map<String, Object> pick = jdbc.queryForMap("""
        SELECT COUNT(DISTINCT a.advice_id) AS advices, COUNT(*) AS n,
               AVG(CASE WHEN s.excess_ret > 0 THEN 1.0 ELSE 0.0 END) AS hit_rate,
               AVG(s.excess_ret) AS mean_excess, STDDEV_SAMP(s.excess_ret) AS sd_excess, AVG(s.cost_adj_excess) AS mean_cost_adj,
               COUNT(s.excess_eq_ret) AS eq_n, AVG(s.excess_eq_ret) AS mean_excess_eq,
               AVG(CASE WHEN s.excess_eq_ret IS NULL THEN NULL WHEN s.excess_eq_ret > 0 THEN 1.0 ELSE 0.0 END) AS hit_rate_eq
        FROM tb_advisor_pick pk
                 JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                 JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
          AND pk.direction = 'LONG' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
        """, p);
    Map<String, Object> avoid = jdbc.queryForMap("""
        SELECT COUNT(*) AS n, AVG(s.excess_ret) AS mean_excess
        FROM tb_advisor_pick pk
                 JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                 JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
          AND pk.direction = 'AVOID' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
        """, p);
    // 후보군은 LONG 픽이 있는 판단(picked)과 관망 판단(abstain)으로 나눈다 — 관망일 후보군이 부가가치의 기준선에 섞이면 픽이 없던 날의 시장이 비교를 흔든다
    Map<String, Object> pool = jdbc.queryForMap("""
        SELECT AVG(s.excess_ret) FILTER (WHERE x.picked) AS mean_excess,
               COUNT(DISTINCT a.advice_id) FILTER (WHERE NOT x.picked) AS abstain_days,
               AVG(s.excess_ret) FILTER (WHERE NOT x.picked) AS abstain_mean_excess
        FROM tb_advisor_candidate_score s
                 JOIN tb_advisor_advice a ON a.advice_id = s.advice_id
                 CROSS JOIN LATERAL (SELECT EXISTS (SELECT 1 FROM tb_advisor_pick pk WHERE pk.advice_id = a.advice_id AND pk.direction = 'LONG') AS picked) x
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
          AND s.horizon_days = :h AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
        """, p);
    // 세트별 분해: 위 LONG 픽 집계와 같은 조건을 판단의 weight_set_id 로 나눈다
    List<WeightSetSlice> bySet = jdbc.query("""
        SELECT a.weight_set_id, COUNT(DISTINCT a.advice_id) AS advices, COUNT(*) AS n,
               AVG(CASE WHEN s.excess_ret > 0 THEN 1.0 ELSE 0.0 END) AS hit_rate, AVG(s.excess_ret) AS mean_excess,
               AVG(s.excess_eq_ret) AS mean_excess_eq
        FROM tb_advisor_pick pk
                 JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                 JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
          AND pk.direction = 'LONG' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
        GROUP BY a.weight_set_id ORDER BY a.weight_set_id NULLS FIRST
        """, p, (rs, i) -> new WeightSetSlice(rs.getObject("weight_set_id") == null ? null : rs.getLong("weight_set_id"), rs.getInt("advices"),
        rs.getInt("n"), d(rs.getObject("hit_rate")), d(rs.getObject("mean_excess")), d(rs.getObject("mean_excess_eq"))));
    int n = ((Number) pick.get("n")).intValue();
    Double mean = d(pick.get("mean_excess"));
    Double sd = d(pick.get("sd_excess"));
    Double se = mean == null || sd == null || n < 2 ? null : sd / Math.sqrt(n);
    Double poolMean = d(pool.get("mean_excess"));
    return new VariantSummary(variant, ((Number) pick.get("advices")).intValue(), n, d(pick.get("hit_rate")), mean, se, d(pick.get("mean_cost_adj")),
        poolMean, mean == null || poolMean == null ? null : mean - poolMean, d(avoid.get("mean_excess")), ((Number) avoid.get("n")).intValue(),
        verdictLabel(kind), ((Number) pool.get("abstain_days")).intValue(), d(pool.get("abstain_mean_excess")), bySet,
        d(pick.get("mean_excess_eq")), d(pick.get("hit_rate_eq")), ((Number) pick.get("eq_n")).intValue());
  }

  /**
   * 종류의 판정 라벨: 결정 호라이즌이 advisor.horizons 에서 learn=false(모니터링 전용 — 기본 H60·H180)면 {@link #UNJUDGEABLE_LABEL}, 아니면 null.
   * 설정 맵 기반이라 호라이즌을 학습 대상으로 바꾸면 라벨도 함께 사라진다.
   */
  public String verdictLabel(AdviceKind kind) {
    java.util.OptionalInt h = properties.horizonOf(kind);
    return h.isPresent() && !properties.isLearnHorizon(h.getAsInt()) ? UNJUDGEABLE_LABEL : null;
  }

  /**
   * DAILY·결정 호라이즌의 국면 콜 요약.
   */
  public RegimeSummary regimeSummary(AdviceVariant variant, LocalDate from, LocalDate to) {
    return regimeSummary(variant, from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 국면(지수 방향) 콜 요약: 적중률·평균 Brier·Brier skill = 1 − Brier/0.25. kind·h 의 채점 행만 센다. 진입일 시가 기준(INDEX_OPEN)은 openBasis 로 따로 낸다.
   */
  public RegimeSummary regimeSummary(AdviceVariant variant, LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("variant", variant.getCode());
    Map<String, Object> row = jdbc.queryForMap("""
        SELECT COUNT(*) AS n, AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) AS hit_rate, AVG(c.brier) AS brier
        FROM tb_advisor_call_score c JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND c.subject_type = 'INDEX' AND c.horizon_days = :h AND c.status = 'SCORED'
        """, p);
    Double brier = d(row.get("brier"));
    return new RegimeSummary(((Number) row.get("n")).intValue(), d(row.get("hit_rate")), brier, brierSkill(brier), openBasis(p));
  }

  /**
   * regimeSummary 와 같은 조건의 INDEX_OPEN 집계. 행이 없으면(병행 채점 이전 기간) calls·missing 0.
   */
  private OpenBasis openBasis(Map<String, Object> p) {
    Map<String, Object> row = jdbc.queryForMap("""
        SELECT COUNT(*) FILTER (WHERE c.status = 'SCORED') AS n, COUNT(*) FILTER (WHERE c.status = 'MISSING') AS missing,
               AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) FILTER (WHERE c.status = 'SCORED') AS hit_rate,
               AVG(c.brier) FILTER (WHERE c.status = 'SCORED') AS brier
        FROM tb_advisor_call_score c JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND c.subject_type = 'INDEX_OPEN' AND c.horizon_days = :h
        """, p);
    Double brier = d(row.get("brier"));
    return new OpenBasis(((Number) row.get("n")).intValue(), d(row.get("hit_rate")), brier, brierSkill(brier), ((Number) row.get("missing")).intValue());
  }

  /** Brier skill = 1 − Brier/0.25 (0.25 = 항상 0.5 로 답할 때의 Brier) */
  private static Double brierSkill(Double brier) {
    return brier == null ? null : 1 - brier / 0.25;
  }

  /** 추세 전망 콜 요약 (h = trend.score-horizon-days): 지속 버킷 적중률·Brier(적중 기준), 무효화 신호 적중률 */
  public record TrendSummary(int calls, Double hitRate, Double meanBrier, int invalidationCalls, Double invalidationHitRate) {
  }

  /**
   * 추세 지속(TREND)·무효화(TREND_INV) 콜 요약. INDEX 의 국면 요약과 Brier 정의가 달라 따로 보고한다.
   */
  public TrendSummary trendSummary(AdviceVariant variant, LocalDate from, LocalDate to) {
    Map<String, Object> p = params(from, to);
    p.put("variant", variant.getCode());
    p.put("th", properties.getTrend().getScoreHorizonDays());
    Map<String, Object> row = jdbc.queryForMap("""
        SELECT COUNT(*) FILTER (WHERE c.subject_type = 'TREND') AS n,
               AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) FILTER (WHERE c.subject_type = 'TREND') AS hit_rate,
               AVG(c.brier) FILTER (WHERE c.subject_type = 'TREND') AS brier,
               COUNT(*) FILTER (WHERE c.subject_type = 'TREND_INV') AS inv_n,
               AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) FILTER (WHERE c.subject_type = 'TREND_INV') AS inv_hit_rate
        FROM tb_advisor_call_score c JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
        WHERE a.advice_kind = 'DAILY' AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND c.subject_type IN ('TREND', 'TREND_INV')
          AND c.horizon_days = :th AND c.status = 'SCORED'
        """, p);
    return new TrendSummary(((Number) row.get("n")).intValue(), d(row.get("hit_rate")), d(row.get("brier")),
        ((Number) row.get("inv_n")).intValue(), d(row.get("inv_hit_rate")));
  }

  /**
   * 아침 점검 갭 판정 요약 (h=1): n·적중률·CAUTION 비율, 임계 σ 기준별 분해(byBasis).
   * HOLD 는 |실제 갭| &lt; 임계면 적중이라 임계가 큰 CLOSE 기준(종가 σ ≈ 갭 σ 의 2배)에서는 자동 적중에 가깝다 — 전체 적중률만 보면 기준 전환 전후가 섞인다.
   */
  public record MorningSummary(int calls, Double hitRate, Double cautionRate, List<MorningBasisRow> byBasis) {

    /** byBasis 없는 생성(과거 호출부·테스트 호환) */
    public MorningSummary(int calls, Double hitRate, Double cautionRate) {
      this(calls, hitRate, cautionRate, List.of());
    }
  }

  /**
   * 아침 점검 임계 기준별 요약. basis = GAP(밤사이 갭 σ) | CLOSE(종가 σ — detail_json 에 sigmaBasis 가 없는 2026-10-16 이전 행) |
   * FALLBACK(σ 를 못 구해 고정 임계 0.5% 를 쓴 행). meanThreshold 평균 임계, meanAbsGap 평균 |실제 갭|.
   */
  public record MorningBasisRow(String basis, int calls, Double hitRate, Double cautionRate, Double meanThreshold, Double meanAbsGap) {
  }

  /**
   * 아침 점검(MORNING) 콜 요약 — 예상 갭 부호·크기 판정이 D+1 시가 갭과 맞은 비율. 기준별 분해는 점검 행(tb_advisor_morning_check, 판단당 1행)의
   * detail_json.index.&lt;지수코드&gt; 에서 읽는다(콜 subject_code 가 지수 코드).
   */
  public MorningSummary morningSummary(AdviceVariant variant, LocalDate from, LocalDate to) {
    Map<String, Object> p = params(from, to);
    p.put("variant", variant.getCode());
    Map<String, Object> row = jdbc.queryForMap("""
        SELECT COUNT(*) AS n, AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) AS hit_rate,
               AVG(CASE WHEN c.predicted = 'CAUTION' THEN 1.0 ELSE 0.0 END) AS caution_rate
        FROM tb_advisor_call_score c JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
        WHERE a.advice_kind = 'DAILY' AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND c.subject_type = 'MORNING' AND c.horizon_days = 1 AND c.status = 'SCORED'
        """, p);
    // jsonb ? 연산자는 명명 파라미터 파서와 충돌하므로 ->> IS NULL 로 키 유무를 본다. sigma 키는 null 이면 저장되지 않는다(AdvisorJson NON_NULL)
    List<MorningBasisRow> byBasis = jdbc.query("""
        SELECT CASE WHEN mc.detail_json -> 'index' -> c.subject_code ->> 'sigmaBasis' IS NULL THEN 'CLOSE'
                    WHEN COALESCE((mc.detail_json -> 'index' -> c.subject_code ->> 'sigma')::double precision, 0) <= 0 THEN 'FALLBACK'
                    ELSE mc.detail_json -> 'index' -> c.subject_code ->> 'sigmaBasis' END AS basis,
               COUNT(*) AS n, AVG(CASE WHEN c.hit THEN 1.0 ELSE 0.0 END) AS hit_rate,
               AVG(CASE WHEN c.predicted = 'CAUTION' THEN 1.0 ELSE 0.0 END) AS caution_rate,
               AVG(c.band) AS mean_threshold, AVG(ABS(c.actual_ret)) AS mean_abs_gap
        FROM tb_advisor_call_score c JOIN tb_advisor_advice a ON a.advice_id = c.advice_id
                 LEFT JOIN tb_advisor_morning_check mc ON mc.advice_id = a.advice_id
        WHERE a.advice_kind = 'DAILY' AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND c.subject_type = 'MORNING' AND c.horizon_days = 1 AND c.status = 'SCORED'
        GROUP BY 1 ORDER BY 1
        """, p, (rs, i) -> new MorningBasisRow(rs.getString("basis"), rs.getInt("n"), d(rs.getObject("hit_rate")), d(rs.getObject("caution_rate")),
        d(rs.getObject("mean_threshold")), d(rs.getObject("mean_abs_gap"))));
    return new MorningSummary(((Number) row.get("n")).intValue(), d(row.get("hit_rate")), d(row.get("caution_rate")), byBasis);
  }

  /**
   * 같은 기준일 아침 재판정·저녁 판단 1쌍: LONG 픽 평균 초과수익(결정 호라이즌)과 그날이 트리거일이었는지 (diff_json.triggers.any),
   * 아침 조치 수(keep·add 는 픽 action, drop 은 diff_json.drop 길이 — 2026-10-16 P1-11: "차이 0" 이 전부 KEEP 때문임을 응답만으로 읽게 한다).
   */
  public record MorningPair(LocalDate baseDate, double dailyMean, double morningMean, int dailyPicks, int morningPicks, boolean triggered,
                            int keep, int add, int drop) {

    public double diff() {
      return morningMean - dailyMean;
    }

    /** ADD 나 DROP 이 하나라도 있으면 아침이 저녁을 바꾼 날 */
    public boolean changed() {
      return add > 0 || drop > 0;
    }
  }

  /** 아침 조치 집계: days 짝 수, changedDays ADD·DROP 이 있던 날 수, keep/add/drop 합, keepRatio = keep / (keep+add+drop) (조치 0건이면 null) */
  public record ActionSummary(int days, int changedDays, int keep, int add, int drop, Double keepRatio) {

    static ActionSummary of(List<MorningPair> pairs) {
      int keep = pairs.stream().mapToInt(MorningPair::keep).sum();
      int add = pairs.stream().mapToInt(MorningPair::add).sum();
      int drop = pairs.stream().mapToInt(MorningPair::drop).sum();
      int total = keep + add + drop;
      return new ActionSummary(pairs.size(), (int) pairs.stream().filter(MorningPair::changed).count(), keep, add, drop,
          total == 0 ? null : (double) keep / total);
    }
  }

  /** 대응 차이(MORNING − DAILY, 변형 a − b 등) 요약: n = 기준일 수, t = mean / se (n < 2 면 se·t 는 null) */
  public record PairedDiff(int n, Double meanDiff, Double seDiff, Double t) {
  }

  /**
   * 아침 재판정 대응 비교 KPI (M4): 전체·트리거일·비트리거일. 사전 등록 판정(40거래일 뒤 트리거일 t &gt; 2 면 유지)의 근거다.
   */
  public record MorningVsDaily(LocalDate from, LocalDate to, int horizonDays, PairedDiff all, PairedDiff triggered, PairedDiff untriggered,
                               List<MorningPair> pairs, ActionSummary actions) {
  }

  /**
   * MORNING − DAILY 대응 비교. 같은 기준일에서 아침 판단(parent_advice_id 로 묶인 저녁 판단)과 저녁 판단의 LONG 픽 평균 초과수익 차이를 날짜 단위로 구하고,
   * 날짜들의 평균·se(표본 표준편차/√n)·t 를 낸다. 두 판단이 같은 창·같은 후보군이라 후보군 평균이 소거되어 차이가 곧 밤사이 정보의 가치다.
   * <p>
   * 짝의 단위가 픽이 아니라 날짜인 이유: 같은 날 픽들은 같은 시장 충격을 공유해 독립이 아니다 — 픽 단위 se 는 과소추정된다.
   * <p>
   * 매수 전용(2026-09-27): 한쪽만 관망(LONG 픽 0개 — 아침이 전부 DROP 했거나 저녁이 관망하고 아침이 ADD)이면 관망 쪽 초과수익을 0(현금)으로 두고 짝을 세운다 —
   * "빼거나 더한 결정" 의 가치가 곧 그 차이다. 양쪽 다 관망인 날, LONG 픽이 있는데 아직 채점되지 않은 쪽이 있는 날은 빠진다. data_quality=OK 인 저녁만 센다.
   * 현금 0 은 시장 대비 초과가 아니라 "포지션 없음" 의 근사다(엄밀히는 −시장 수익률) — 사전 등록 판정도 이 정의로 읽는다.
   */
  public MorningVsDaily morningVsDaily(LocalDate from, LocalDate to) {
    List<MorningPair> pairs = jdbc.query("""
        WITH pick AS (
            SELECT pk.advice_id, AVG(s.excess_ret) AS mean_excess, COUNT(*) AS n
            FROM tb_advisor_pick pk
                     JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                     JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
            WHERE a.advice_kind IN ('DAILY', 'MORNING') AND a.variant = 'LIVE' AND a.base_date BETWEEN :from AND :to
              AND pk.direction = 'LONG' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
            GROUP BY pk.advice_id
        ),
        side AS (
            SELECT a.advice_id, EXISTS (SELECT 1 FROM tb_advisor_pick pk WHERE pk.advice_id = a.advice_id AND pk.direction = 'LONG') AS has_long
            FROM tb_advisor_advice a
            WHERE a.advice_kind IN ('DAILY', 'MORNING') AND a.variant = 'LIVE' AND a.base_date BETWEEN :from AND :to
        )
        SELECT m.base_date, COALESCE(pd.mean_excess, 0) AS daily_mean, COALESCE(pm.mean_excess, 0) AS morning_mean,
               COALESCE(pd.n, 0) AS daily_n, COALESCE(pm.n, 0) AS morning_n,
               COALESCE((m.diff_json -> 'triggers' ->> 'any')::boolean, FALSE) AS triggered,
               (SELECT COUNT(*) FROM tb_advisor_pick pk WHERE pk.advice_id = m.advice_id AND pk.action = 'KEEP') AS keep_n,
               (SELECT COUNT(*) FROM tb_advisor_pick pk WHERE pk.advice_id = m.advice_id AND pk.action = 'ADD') AS add_n,
               CASE WHEN jsonb_typeof(m.diff_json -> 'drop') = 'array' THEN jsonb_array_length(m.diff_json -> 'drop') ELSE 0 END AS drop_n
        FROM tb_advisor_advice m
                 JOIN tb_advisor_advice d ON d.advice_id = m.parent_advice_id
                 JOIN side sm ON sm.advice_id = m.advice_id
                 JOIN side sd ON sd.advice_id = d.advice_id
                 LEFT JOIN pick pm ON pm.advice_id = m.advice_id
                 LEFT JOIN pick pd ON pd.advice_id = d.advice_id
        WHERE m.advice_kind = 'MORNING' AND m.variant = 'LIVE' AND d.advice_kind = 'DAILY' AND d.variant = 'LIVE'
          AND m.base_date BETWEEN :from AND :to AND d.data_quality = 'OK'
          AND (sm.has_long OR sd.has_long)
          AND (pm.advice_id IS NOT NULL OR NOT sm.has_long)
          AND (pd.advice_id IS NOT NULL OR NOT sd.has_long)
        ORDER BY m.base_date
        """, params(from, to), (rs, i) -> new MorningPair(rs.getObject("base_date", LocalDate.class), rs.getDouble("daily_mean"), rs.getDouble("morning_mean"),
        rs.getInt("daily_n"), rs.getInt("morning_n"), rs.getBoolean("triggered"), rs.getInt("keep_n"), rs.getInt("add_n"), rs.getInt("drop_n")));
    return new MorningVsDaily(from, to, properties.getHorizonDays(), paired(pairs.stream().map(MorningPair::diff).toList()),
        paired(pairs.stream().filter(MorningPair::triggered).map(MorningPair::diff).toList()),
        paired(pairs.stream().filter(p -> !p.triggered()).map(MorningPair::diff).toList()), pairs, ActionSummary.of(pairs));
  }

  /**
   * 차이 목록의 평균·se·t. 비면 전부 null, 1개면 평균만.
   */
  static PairedDiff paired(List<Double> diffs) {
    int n = diffs.size();
    if (n == 0) {
      return new PairedDiff(0, null, null, null);
    }
    double mean = diffs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    if (n < 2) {
      return new PairedDiff(n, mean, null, null);
    }
    double ss = diffs.stream().mapToDouble(d -> (d - mean) * (d - mean)).sum();
    double se = Math.sqrt(ss / (n - 1)) / Math.sqrt(n);
    return new PairedDiff(n, mean, se, se > 0 ? mean / se : null);
  }

  /** 하방(tailMean)으로 보는 날짜 비율 */
  static final double TAIL_RATIO = 0.1;

  /**
   * 날짜별 차이열 1개의 요약. diff 의 se·t 는 날짜를 독립으로 본 값이라 보유 구간 겹침(h 거래일)을 반영하지 않는다 — 판정은 블록 부트스트랩 95% 구간(ciLow~ciHigh,
   * 표본이 h×2 미만이면 null)으로 한다. sd 는 날짜별 차이의 표본 표준편차, tailMean 은 가장 나쁜 하위 10% 날짜(올림, 최소 1일)의 평균이다.
   */
  public record DiffStats(PairedDiff diff, Double sd, Double ciLow, Double ciHigh, Double tailMean) {

    /** 날짜 순서의 차이열에서 요약을 만든다. 블록 길이는 보유 호라이즌 */
    static DiffStats of(List<Double> diffs, int blockLen) {
      PairedDiff paired = paired(diffs);
      BlockBootstrap.Ci ci = BlockBootstrap.meanCi(diffs, blockLen, BlockBootstrap.DEFAULT_RESAMPLES, BlockBootstrap.DEFAULT_SEED);
      int tail = (int) Math.ceil(diffs.size() * TAIL_RATIO);
      Double tailMean = tail == 0 ? null : diffs.stream().sorted().limit(tail).mapToDouble(Double::doubleValue).average().orElseThrow();
      return new DiffStats(paired, paired.seDiff() == null ? null : paired.seDiff() * Math.sqrt(paired.n()), ci == null ? null : ci.low(),
          ci == null ? null : ci.high(), tailMean);
    }
  }

  /**
   * 같은 기준일의 두 변형 1쌍. picks 는 고른 LONG 픽 수(채점 여부와 무관), mean 은 채점된 LONG 픽의 비용 차감 초과수익 동일가중 평균(없으면 null),
   * portfolio 는 관망일을 현금 0 으로 둔 값(픽이 있으면 mean, 관망이면 −벤치 수익률, 아직 채점 전이거나 벤치를 못 구하면 null), jaccard 는 픽 집합의 겹침(둘 다 관망이면 1).
   */
  public record VariantPair(LocalDate baseDate, int aPicks, int bPicks, Double aMean, Double bMean, double jaccard, Double aPortfolio, Double bPortfolio) {
  }

  /**
   * 변형 a − b 의 날짜 대응 비교. selection(선택 효과)은 양쪽 모두 채점된 픽이 있는 날, overall(전체 판단 효과)은 관망일까지 포함한 portfolio 차이다.
   * pairedDays 는 양쪽 판단 행이 모두 있는 날(미채점 포함 — meanJaccard·관망률의 표본), aOnly·bOnly 는 한쪽 행만 있어 뺀 날,
   * overallExcluded 는 짝은 있으나 portfolio 를 못 구해(채점 전·전부 결측·벤치 없음) overall 에서 뺀 날 수다.
   */
  public record VariantComparison(AdviceVariant a, AdviceVariant b, LocalDate from, LocalDate to, int horizonDays, DiffStats selection, DiffStats overall,
                                  int pairedDays, int aOnly, int bOnly, int overallExcluded, Double meanJaccard, Double aAbstainRate, Double bAbstainRate,
                                  List<VariantPair> pairs) {
  }

  /** 변형 − 같은 판단 후보의 정량 상위 k(k = 그날 고른 픽 수). abstainDays 는 k=0 이라, unscoredDays 는 어느 한쪽에 채점된 행이 없어 뺀 날 수 */
  public record QuantSameK(AdviceVariant variant, DiffStats stats, int abstainDays, int unscoredDays) {
  }

  /** 판단 1건의 날짜 비교 재료: LONG 픽 티커, 채점된 픽의 비용 차감 평균, 후보 채점 행의 벤치 수익률 평균 */
  private record DaySide(LocalDate baseDate, Set<String> tickers, Double mean, Double bench) {

    /** 픽이 있으면 픽 평균, 관망이면 현금 0 의 초과수익(−벤치) */
    Double portfolio() {
      if (!tickers.isEmpty()) {
        return mean;
      }
      return bench == null ? null : -bench;
    }
  }

  /**
   * DAILY·결정 호라이즌의 변형 a − b 날짜 대응 비교.
   */
  public VariantComparison variantVsVariant(AdviceVariant a, AdviceVariant b, LocalDate from, LocalDate to) {
    return variantVsVariant(a, b, from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 변형 a − b 날짜 대응 비교 (kind·h). 같은 기준일은 같은 시장 충격·같은 후보군을 공유하므로 날짜 단위로 짝지어야 변형의 차이만 남는다.
   * LLM_AA − LIVE 가 표본 잡음, LLM_V12 − LLM_AA 가 문구 효과다. 픽·채점 조건은 {@link #variantSummary} 와 같다.
   */
  public VariantComparison variantVsVariant(AdviceVariant a, AdviceVariant b, LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<LocalDate, DaySide> aSides = daySides(a, from, to, kind, horizonDays);
    Map<LocalDate, DaySide> bSides = daySides(b, from, to, kind, horizonDays);
    List<VariantPair> pairs = new ArrayList<>();
    for (DaySide x : aSides.values()) {
      DaySide y = bSides.get(x.baseDate());
      if (y != null) {
        pairs.add(new VariantPair(x.baseDate(), x.tickers().size(), y.tickers().size(), x.mean(), y.mean(), WeeklyReviewJob.jaccard(x.tickers(), y.tickers()),
            x.portfolio(), y.portfolio()));
      }
    }
    List<Double> selection = pairs.stream().filter(p -> p.aMean() != null && p.bMean() != null).map(p -> p.aMean() - p.bMean()).toList();
    List<Double> overall = pairs.stream().filter(p -> p.aPortfolio() != null && p.bPortfolio() != null).map(p -> p.aPortfolio() - p.bPortfolio()).toList();
    int n = pairs.size();
    return new VariantComparison(a, b, from, to, horizonDays, DiffStats.of(selection, horizonDays), DiffStats.of(overall, horizonDays), n,
        aSides.size() - n, bSides.size() - n, n - overall.size(),
        n == 0 ? null : pairs.stream().mapToDouble(VariantPair::jaccard).average().orElseThrow(),
        n == 0 ? null : (double) pairs.stream().filter(p -> p.aPicks() == 0).count() / n,
        n == 0 ? null : (double) pairs.stream().filter(p -> p.bPicks() == 0).count() / n, pairs);
  }

  /**
   * 변형의 기준일별 비교 재료 (날짜 오름차순). (base_date, advice_kind, variant) 가 유일하므로 날짜당 1행이다. 후보의 소속 시장이 섞이면 벤치는 후보 구성 비율로 평균된다.
   */
  private Map<LocalDate, DaySide> daySides(AdviceVariant variant, LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("variant", variant.getCode());
    Map<LocalDate, DaySide> sides = new LinkedHashMap<>();
    jdbc.query("""
        SELECT a.base_date,
               (SELECT STRING_AGG(pk.ticker, ',') FROM tb_advisor_pick pk WHERE pk.advice_id = a.advice_id AND pk.direction = 'LONG') AS tickers,
               (SELECT AVG(s.cost_adj_excess)
                FROM tb_advisor_pick pk
                         JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
                WHERE pk.advice_id = a.advice_id AND pk.direction = 'LONG' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL) AS mean,
               (SELECT AVG(s.bench_ret) FROM tb_advisor_candidate_score s
                WHERE s.advice_id = a.advice_id AND s.horizon_days = :h AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL) AS bench
        FROM tb_advisor_advice a
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
        ORDER BY a.base_date
        """, p, (rs, i) -> {
      String tickers = rs.getString("tickers");
      return new DaySide(rs.getObject("base_date", LocalDate.class), tickers == null ? Set.of() : Set.of(tickers.split(",")), d(rs.getObject("mean")),
          d(rs.getObject("bench")));
    }).forEach(side -> sides.put(side.baseDate(), side));
    return sides;
  }

  /**
   * DAILY·결정 호라이즌의 변형 − 정량 상위 k 비교.
   */
  public QuantSameK vsQuantSameK(AdviceVariant variant, LocalDate from, LocalDate to) {
    return vsQuantSameK(variant, from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 날짜마다 그 변형이 고른 픽 수 k 만큼 같은 판단의 후보를 quant_rank 순으로 뽑은 평균과의 차이(비용 차감, kind·h). 고른 개수를 맞춰 "몇 개를 골랐나" 가 아니라
   * "무엇을 골랐나" 만 비교한다. 상위 k 중 결측(MISSING)은 다음 순위로 채우지 않고 평균에서만 뺀다 — 픽 쪽 결측 처리와 같다.
   */
  public QuantSameK vsQuantSameK(AdviceVariant variant, LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("variant", variant.getCode());
    int[] excluded = new int[2];
    List<Double> diffs = jdbc.query("""
        SELECT x.base_date, COUNT(*) FILTER (WHERE x.picked) AS k,
               AVG(x.v) FILTER (WHERE x.picked) AS pick_mean, AVG(x.v) FILTER (WHERE x.rn <= x.k) AS top_mean
        FROM (SELECT a.base_date, pk.ticker IS NOT NULL AS picked, COUNT(pk.ticker) OVER (PARTITION BY a.advice_id) AS k,
                     ROW_NUMBER() OVER (PARTITION BY a.advice_id ORDER BY c.quant_rank, c.ticker) AS rn,
                     CASE WHEN s.status <> 'MISSING' AND s.excess_ret IS NOT NULL THEN s.cost_adj_excess END AS v
              FROM tb_advisor_advice a
                       JOIN tb_advisor_candidate c ON c.advice_id = a.advice_id
                       LEFT JOIN tb_advisor_pick pk ON pk.advice_id = c.advice_id AND pk.ticker = c.ticker AND pk.direction = 'LONG'
                       LEFT JOIN tb_advisor_candidate_score s ON s.advice_id = c.advice_id AND s.ticker = c.ticker AND s.horizon_days = :h
              WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK') x
        GROUP BY x.base_date ORDER BY x.base_date
        """, p, (rs, i) -> {
      if (rs.getInt("k") == 0) {
        excluded[0]++;
        return null;
      }
      Double pickMean = d(rs.getObject("pick_mean"));
      Double topMean = d(rs.getObject("top_mean"));
      if (pickMean == null || topMean == null) {
        excluded[1]++;
        return null;
      }
      return pickMean - topMean;
    }).stream().filter(Objects::nonNull).toList();
    return new QuantSameK(variant, DiffStats.of(diffs, horizonDays), excluded[0], excluded[1]);
  }

  /**
   * 도구 응답용 변형 쌍 블록: 문구 효과(V12−AA)·표본 잡음(AA−LIVE)·메모리 효과(LIVE−NOMEM). 짝이 없으면 pairedDays 0 만 싣고, 날짜별 행은 응답 크기 때문에 뺀다.
   */
  public List<Map<String, Object>> pairBlock(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    return List.of(pairRow(variantVsVariant(AdviceVariant.LLM_V12, AdviceVariant.LLM_AA, from, to, kind, horizonDays)),
        pairRow(variantVsVariant(AdviceVariant.LLM_AA, AdviceVariant.LIVE, from, to, kind, horizonDays)),
        pairRow(variantVsVariant(AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM, from, to, kind, horizonDays)));
  }

  /**
   * 도구 응답용 정량 상위 k 대조 블록 (LIVE·LLM_AA·LLM_V12).
   */
  public List<Map<String, Object>> quantSameKBlock(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (AdviceVariant variant : List.of(AdviceVariant.LIVE, AdviceVariant.LLM_AA, AdviceVariant.LLM_V12)) {
      QuantSameK q = vsQuantSameK(variant, from, to, kind, horizonDays);
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("variant", variant.getCode());
      row.putAll(statsRow(q.stats()));
      row.put("abstainDays", q.abstainDays());
      row.put("unscoredDays", q.unscoredDays());
      rows.add(row);
    }
    return rows;
  }

  /** 변형 쌍 1개의 응답 행 (짝이 없으면 쌍 이름·날 수만) */
  private static Map<String, Object> pairRow(VariantComparison c) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("pair", c.a().getCode() + "-" + c.b().getCode());
    row.put("pairedDays", c.pairedDays());
    row.put("aOnly", c.aOnly());
    row.put("bOnly", c.bOnly());
    if (c.pairedDays() == 0) {
      return row;
    }
    row.put("selection", statsRow(c.selection()));
    row.put("overall", statsRow(c.overall()));
    row.put("overallExcluded", c.overallExcluded());
    row.put("meanJaccard", round(c.meanJaccard()));
    row.put("aAbstainRate", round(c.aAbstainRate()));
    row.put("bAbstainRate", round(c.bAbstainRate()));
    return row;
  }

  /** 차이열 요약의 응답 행 (값이 없는 키는 싣지 않는다) */
  private static Map<String, Object> statsRow(DiffStats s) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("n", s.diff().n());
    putIfPresent(row, "meanDiff", s.diff().meanDiff());
    putIfPresent(row, "seDiff", s.diff().seDiff());
    putIfPresent(row, "t", s.diff().t());
    putIfPresent(row, "ciLow", s.ciLow());
    putIfPresent(row, "ciHigh", s.ciHigh());
    putIfPresent(row, "sd", s.sd());
    putIfPresent(row, "tailMean", s.tailMean());
    return row;
  }

  private static void putIfPresent(Map<String, Object> row, String key, Double value) {
    if (value != null) {
      row.put(key, round(value));
    }
  }

  /**
   * DAILY·결정 호라이즌 보정 표 — 교훈(WEEKLY_REVIEW)·프롬프트 실적 블록의 입력.
   */
  public List<CalibrationRow> calibration(LocalDate from, LocalDate to) {
    return calibration(from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 신뢰도 버킷별 보정 표 (LIVE, LONG, kind·h).
   */
  public List<CalibrationRow> calibration(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    return calibration(from, to, kind, horizonDays, AdviceVariant.LIVE);
  }

  /**
   * 변형별 신뢰도 버킷 보정 표 (LONG, kind·h). 버킷은 저장된 확신도 그대로라 LLM_V12 는 0.45·0.50 도 나온다.
   */
  public List<CalibrationRow> calibration(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays, AdviceVariant variant) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("variant", variant.getCode());
    return jdbc.query("""
        SELECT pk.conviction, COUNT(*) AS n, AVG(CASE WHEN s.excess_ret > 0 THEN 1.0 ELSE 0.0 END) AS hit_rate, AVG(s.excess_ret) AS mean_excess
        FROM tb_advisor_pick pk
                 JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                 JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
        WHERE a.advice_kind = :kind AND a.variant = :variant AND a.base_date BETWEEN :from AND :to AND a.data_quality = 'OK'
          AND pk.direction = 'LONG' AND s.status <> 'MISSING' AND s.excess_ret IS NOT NULL
        GROUP BY pk.conviction ORDER BY pk.conviction
        """, p, (rs, i) -> new CalibrationRow(rs.getDouble("conviction"), rs.getInt("n"), d(rs.getObject("hit_rate")), d(rs.getObject("mean_excess"))));
  }

  /**
   * DAILY·결정 호라이즌의 최근 채점 LIVE 픽.
   */
  public List<RecentPick> recentPicks(LocalDate from, LocalDate to, int limit) {
    return recentPicks(from, to, limit, AdviceKind.DAILY, properties.getHorizonDays());
  }

  /**
   * 최근 채점된 LIVE 픽 (최신순, kind·h).
   */
  public List<RecentPick> recentPicks(LocalDate from, LocalDate to, int limit, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = params(from, to, kind, horizonDays);
    p.put("limit", limit);
    return jdbc.query("""
        SELECT a.base_date, pk.ticker, c.stock_name, pk.conviction, s.excess_ret
        FROM tb_advisor_pick pk
                 JOIN tb_advisor_advice a ON a.advice_id = pk.advice_id
                 JOIN tb_advisor_candidate c ON c.advice_id = pk.advice_id AND c.ticker = pk.ticker
                 JOIN tb_advisor_candidate_score s ON s.advice_id = pk.advice_id AND s.ticker = pk.ticker AND s.horizon_days = :h
        WHERE a.advice_kind = :kind AND a.variant = 'LIVE' AND a.base_date BETWEEN :from AND :to AND pk.direction = 'LONG' AND s.status <> 'MISSING'
        ORDER BY a.base_date DESC, pk.pick_rank LIMIT :limit
        """, p, (rs, i) -> {
      Double excess = d(rs.getObject("excess_ret"));
      return new RecentPick(rs.getObject("base_date", LocalDate.class), rs.getString("ticker"), rs.getString("stock_name"), rs.getDouble("conviction"),
          excess, excess == null ? null : excess > 0);
    });
  }

  /**
   * 프롬프트 실적 블록 (≤300 토큰 목표): 최근 창의 n·승률·초과수익±se·부가가치·국면 적중·보정 표. 종목명은 넣지 않는다(티커 애착 방지).
   */
  public Map<String, Object> promptScoreboard(LocalDate from, LocalDate to) {
    VariantSummary live = variantSummary(AdviceVariant.LIVE, from, to);
    RegimeSummary regime = regimeSummary(AdviceVariant.LIVE, from, to);
    Map<String, Object> block = new LinkedHashMap<>();
    block.put("window", from + "~" + to);
    Map<String, Object> picks = new LinkedHashMap<>();
    picks.put("n", live.picks());
    picks.put("hitRate", round(live.hitRate()));
    picks.put("meanExcess", round(live.meanExcess()));
    picks.put("seExcess", round(live.seExcess()));
    picks.put("valueAddVsPool", round(live.valueAdd()));
    block.put("picks", picks);
    Map<String, Object> reg = new LinkedHashMap<>();
    reg.put("n", regime.calls());
    reg.put("hitRate", round(regime.hitRate()));
    reg.put("brierSkill", round(regime.brierSkill()));
    block.put("regime", reg);
    List<Map<String, Object>> cal = new ArrayList<>();
    for (CalibrationRow r : calibration(from, to)) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("conviction", r.conviction());
      row.put("n", r.n());
      row.put("realizedHitRate", round(r.hitRate()));
      cal.add(row);
    }
    block.put("calibration", cal);
    return block;
  }

  /**
   * Slack 스코어보드 줄 (전일 채점·최근 창 요약).
   */
  public List<String> slackLines(LocalDate from, LocalDate to) {
    VariantSummary live = variantSummary(AdviceVariant.LIVE, from, to);
    if (live.picks() == 0) {
      return List.of();
    }
    RegimeSummary regime = regimeSummary(AdviceVariant.LIVE, from, to);
    List<String> lines = new ArrayList<>();
    lines.add(String.format("%d일 픽 %d개: 승률 %.1f%% · 평균 초과 %+.2f%%p (±%.2f) · 후보군 대비 %+.2f%%p",
        properties.getHorizonDays(), live.picks(), pct(live.hitRate()), pct(live.meanExcess()), pct(live.seExcess()), pct(live.valueAdd())));
    if (regime.calls() > 0) {
      lines.add(String.format("국면 적중 %.0f%% (n=%d) · Brier skill %.2f", pct(regime.hitRate()), regime.calls(), nz(regime.brierSkill())));
    }
    List<RecentPick> recent = recentPicks(from, to, 3);
    if (!recent.isEmpty()) {
      StringBuilder sb = new StringBuilder("최근: ");
      for (RecentPick r : recent) {
        sb.append(String.format("%s %s %+.1f%%  ", r.baseDate().getMonthValue() + "/" + r.baseDate().getDayOfMonth(),
            r.stockName() == null ? r.ticker() : r.stockName(), pct(r.excess())));
      }
      lines.add(sb.toString().trim());
    }
    return lines;
  }

  /**
   * DAILY·결정 호라이즌 파라미터 (추세·아침 점검·대응 비교처럼 DAILY 전용 집계).
   */
  private Map<String, Object> params(LocalDate from, LocalDate to) {
    return params(from, to, AdviceKind.DAILY, properties.getHorizonDays());
  }

  private Map<String, Object> params(LocalDate from, LocalDate to, AdviceKind kind, int horizonDays) {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("from", from);
    p.put("to", to);
    p.put("h", horizonDays);
    p.put("kind", kind.getCode());
    return p;
  }

  private static Double d(Object value) {
    return value == null ? null : ((Number) value).doubleValue();
  }

  private static Double round(Double v) {
    return v == null ? null : Math.round(v * 1e4) / 1e4;
  }

  private static double pct(Double v) {
    return v == null ? 0.0 : v * 100;
  }

  private static double nz(Double v) {
    return v == null ? 0.0 : v;
  }
}
