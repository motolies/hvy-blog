package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.AdvisorSyntheticData;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 변형 간 날짜 대응 비교 KPI: 채점 값을 직접 넣어 선택 효과·전체 판단 효과(관망 = −벤치)·제외 집계·Jaccard·정량 상위 k·변형별 보정·시가 기준 국면을 손계산과 맞춘다.
 */
@Testcontainers
class AdvisorKpiComparisonPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  static final LocalDate D1 = LocalDate.of(2026, 10, 1);
  static final Offset<Double> EPS = within(1e-9);
  /** 모든 판단의 후보 A·B·C·D — quant_rank 1~4, 비용 차감 초과수익, 벤치 수익률 2% */
  static final List<String> TICKERS = List.of("A", "B", "C", "D");
  static final Map<String, Double> COST_ADJ = Map.of("A", 0.01, "B", 0.03, "C", -0.02, "D", 0.05);
  static final double BENCH = 0.02;

  private JdbcTemplate jdbc;
  private AdvisorKpiService kpi;
  private long runId;

  @BeforeAll
  static void install() throws Exception {
    AdvisorSyntheticData.install(POSTGRES);
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    kpi = new AdvisorKpiService(new NamedParameterJdbcTemplate(ds), new AdvisorProperties(new MockEnvironment()));
    jdbc.update("TRUNCATE tb_advisor_advice CASCADE");
    jdbc.update("TRUNCATE tb_advisor_run CASCADE");
    runId = jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES ('ADVISE', 'API', 'SUCCESS', NOW(), NOW()) RETURNING run_id", Long.class);
  }

  @Test
  @DisplayName("선택 효과는 양쪽 픽이 있는 날만, 전체 판단 효과는 관망일을 −벤치로 포함하고, 한쪽만 있는 날·품질 저하·미채점 날은 빠지며 수를 센다")
  void variantVsVariant() {
    pairDay(0, List.of("A", "B"), List.of("B", "C"));  // a 0.02, b 0.005, Jaccard 1/3
    pairDay(1, List.of("D"), List.of());               // a 0.05, b 관망 → −0.02, Jaccard 0
    pairDay(2, List.of(), List.of());                  // 둘 다 관망 → 차이 0, Jaccard 1
    advice(3, AdviceVariant.LLM_V12, "OK", List.of("A"), true);                                   // a 만
    advice(4, AdviceVariant.LLM_AA, "OK", List.of("A"), true);                                    // b 만
    advice(5, AdviceVariant.LLM_AA, "OK", List.of("A"), true);                                    // a 는 품질 저하 → b 만
    advice(5, AdviceVariant.LLM_V12, "DEGRADED", List.of("A"), true);
    advice(6, AdviceVariant.LLM_V12, "OK", List.of("A"), false);                                  // 짝은 있으나 미채점, Jaccard 1
    advice(6, AdviceVariant.LLM_AA, "OK", List.of("A"), false);

    AdvisorKpiService.VariantComparison c = kpi.variantVsVariant(AdviceVariant.LLM_V12, AdviceVariant.LLM_AA, D1, D1.plusDays(30));

    assertThat(c.pairedDays()).isEqualTo(4);
    assertThat(c.aOnly()).isEqualTo(1);
    assertThat(c.bOnly()).isEqualTo(2);
    assertThat(c.selection().diff().n()).isEqualTo(1);
    assertThat(c.selection().diff().meanDiff()).isCloseTo(0.015, EPS);
    assertThat(c.selection().sd()).isNull();
    assertThat(c.overall().diff().n()).isEqualTo(3);
    assertThat(c.overall().diff().meanDiff()).isCloseTo((0.015 + 0.07 + 0) / 3, EPS);
    assertThat(c.overall().sd()).isCloseTo(c.overall().diff().seDiff() * Math.sqrt(3), EPS);
    assertThat(c.overall().tailMean()).as("하위 10% 올림 = 최저 1일").isCloseTo(0.0, EPS);
    assertThat(c.overall().ciLow()).as("3일 < 블록 5 × 2").isNull();
    assertThat(c.overallExcluded()).isEqualTo(1);
    assertThat(c.meanJaccard()).isCloseTo((1.0 / 3 + 0 + 1 + 1) / 4, EPS);
    assertThat(c.aAbstainRate()).isCloseTo(0.25, EPS);
    assertThat(c.bAbstainRate()).isCloseTo(0.5, EPS);

    AdvisorKpiService.VariantPair abstain = c.pairs().get(1);
    assertThat(abstain.bPicks()).isZero();
    assertThat(abstain.bMean()).isNull();
    assertThat(abstain.bPortfolio()).as("관망 = 현금 0 의 초과수익").isCloseTo(-BENCH, EPS);
    assertThat(abstain.aPortfolio()).isCloseTo(0.05, EPS);
    assertThat(c.pairs().get(3).aPortfolio()).as("픽이 있는데 미채점이면 관망으로 보지 않는다").isNull();
  }

  @Test
  @DisplayName("10일 이상 짝지으면 블록 부트스트랩 구간이 생기고, 짝이 없으면 전부 빈 값이다. 응답 블록은 짝이 없는 쌍을 날 수만으로 줄인다")
  void bootstrapAndBlocks() {
    for (int i = 0; i < 12; i++) {
      pairDay(i, i % 2 == 0 ? List.of("A", "B") : List.of("C"), List.of("A"));  // +0.01, −0.03 번갈아
    }
    AdvisorKpiService.DiffStats s = kpi.variantVsVariant(AdviceVariant.LLM_V12, AdviceVariant.LLM_AA, D1, D1.plusDays(30)).selection();
    assertThat(s.diff().meanDiff()).isCloseTo(-0.01, EPS);
    assertThat(s.ciLow()).isLessThanOrEqualTo(-0.01);
    assertThat(s.ciHigh()).isGreaterThanOrEqualTo(-0.01);
    assertThat(s.tailMean()).as("12일의 하위 10% = 2일").isCloseTo(-0.03, EPS);

    AdvisorKpiService.VariantComparison none = kpi.variantVsVariant(AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM, D1, D1.plusDays(30));
    assertThat(none.pairedDays()).isZero();
    assertThat(none.selection()).isEqualTo(new AdvisorKpiService.DiffStats(new AdvisorKpiService.PairedDiff(0, null, null, null), null, null, null, null));
    assertThat(none.meanJaccard()).isNull();

    List<Map<String, Object>> block = kpi.pairBlock(D1, D1.plusDays(30), AdviceKind.DAILY, 5);
    assertThat(block).extracting(r -> r.get("pair")).containsExactly("LLM_V12-LLM_AA", "LLM_AA-LIVE", "LIVE-LLM_NOMEM");
    assertThat(block.getFirst()).containsEntry("pairedDays", 12).containsKeys("selection", "overall", "meanJaccard").doesNotContainKey("pairs");
    assertThat(block.get(2)).isEqualTo(Map.of("pair", "LIVE-LLM_NOMEM", "pairedDays", 0, "aOnly", 0, "bOnly", 0));
    assertThat(kpi.quantSameKBlock(D1, D1.plusDays(30), AdviceKind.DAILY, 5)).extracting(r -> r.get("variant")).containsExactly("LIVE", "LLM_AA", "LLM_V12");
  }

  @Test
  @DisplayName("정량 상위 k 대조: 그날 고른 수만큼 quant_rank 순으로 비교하고, 관망·미채점 날은 빼고 세며, 상위 k 의 결측은 다음 순위로 채우지 않는다")
  void vsQuantSameK() {
    advice(0, AdviceVariant.LLM_V12, "OK", List.of("B", "D"), true);   // 0.04 − 상위2(A,B) 0.02
    advice(1, AdviceVariant.LLM_V12, "OK", List.of("C"), true);        // −0.02 − 상위1(A) 0.01
    advice(2, AdviceVariant.LLM_V12, "OK", List.of(), true);
    advice(3, AdviceVariant.LLM_V12, "OK", List.of("A"), false);
    long missingTop = advice(4, AdviceVariant.LLM_V12, "OK", List.of("C", "D"), true);  // 0.015 − A 결측 → B 만 0.03
    jdbc.update("UPDATE tb_advisor_candidate_score SET status = 'MISSING', excess_ret = NULL, cost_adj_excess = NULL WHERE advice_id = ? AND ticker = 'A'", missingTop);

    AdvisorKpiService.QuantSameK q = kpi.vsQuantSameK(AdviceVariant.LLM_V12, D1, D1.plusDays(30));
    assertThat(q.stats().diff().n()).isEqualTo(3);
    assertThat(q.stats().diff().meanDiff()).isCloseTo((0.02 - 0.03 - 0.015) / 3, EPS);
    assertThat(q.abstainDays()).isEqualTo(1);
    assertThat(q.unscoredDays()).isEqualTo(1);
  }

  @Test
  @DisplayName("보정 표는 변형별로 나뉘고 0.45·0.50 버킷이 그대로 나온다. 인자 없는 버전은 LIVE 다")
  void calibrationByVariant() {
    long v12 = advice(0, AdviceVariant.LLM_V12, "OK", List.of("A", "C"), true);
    jdbc.update("UPDATE tb_advisor_pick SET conviction = CASE ticker WHEN 'A' THEN 0.45 ELSE 0.50 END WHERE advice_id = ?", v12);
    advice(0, AdviceVariant.LIVE, "OK", List.of("B"), true);

    assertThat(kpi.calibration(D1, D1, AdviceKind.DAILY, 5, AdviceVariant.LLM_V12)).extracting(AdvisorKpiService.CalibrationRow::conviction)
        .containsExactly(0.45, 0.50);
    assertThat(kpi.calibration(D1, D1)).isEqualTo(kpi.calibration(D1, D1, AdviceKind.DAILY, 5, AdviceVariant.LIVE)).singleElement()
        .satisfies(r -> assertThat(r.conviction()).isEqualTo(0.70));
  }

  @Test
  @DisplayName("국면 요약: INDEX_OPEN 은 openBasis 로만 집계되고 기존 INDEX 집계·추세·아침 요약에 섞이지 않는다")
  void regimeOpenBasis() {
    long id = advice(0, AdviceVariant.LIVE, "OK", List.of("A"), true);
    call(id, "INDEX", "0001", "SCORED", true, 0.16);
    call(id, "INDEX", "1001", "SCORED", true, 0.16);
    AdvisorKpiService.RegimeSummary before = kpi.regimeSummary(AdviceVariant.LIVE, D1, D1);
    assertThat(before.openBasis()).isEqualTo(new AdvisorKpiService.OpenBasis(0, null, null, null, 0));

    call(id, "INDEX_OPEN", "0001", "SCORED", false, 0.36);
    call(id, "INDEX_OPEN", "1001", "MISSING", null, null);

    AdvisorKpiService.RegimeSummary after = kpi.regimeSummary(AdviceVariant.LIVE, D1, D1);
    assertThat(after.calls()).isEqualTo(2);
    assertThat(after.hitRate()).isEqualTo(before.hitRate());
    assertThat(after.meanBrier()).isEqualTo(before.meanBrier());
    assertThat(after.brierSkill()).isEqualTo(before.brierSkill());
    assertThat(after.openBasis().calls()).isEqualTo(1);
    assertThat(after.openBasis().hitRate()).isCloseTo(0.0, EPS);
    assertThat(after.openBasis().meanBrier()).isCloseTo(0.36, EPS);
    assertThat(after.openBasis().brierSkill()).isCloseTo(1 - 0.36 / 0.25, EPS);
    assertThat(after.openBasis().missing()).isEqualTo(1);
    assertThat(kpi.trendSummary(AdviceVariant.LIVE, D1, D1).calls()).isZero();
    assertThat(kpi.morningSummary(AdviceVariant.LIVE, D1, D1).calls()).isZero();
  }

  /** 같은 날 LLM_V12(a)·LLM_AA(b) 채점된 판단 1쌍 */
  private void pairDay(int day, List<String> a, List<String> b) {
    advice(day, AdviceVariant.LLM_V12, "OK", a, true);
    advice(day, AdviceVariant.LLM_AA, "OK", b, true);
  }

  /** D1+day 의 DAILY 판단 1건: 후보 4개 전부와 LONG 픽(확신 0.70), scored 면 h=5 채점 행까지 넣는다 */
  private long advice(int day, AdviceVariant variant, String quality, List<String> picks, boolean scored) {
    long id = jdbc.queryForObject("INSERT INTO tb_advisor_advice (run_id, base_date, advice_kind, variant, data_quality) VALUES (?, ?, 'DAILY', ?, ?) RETURNING advice_id",
        Long.class, runId, D1.plusDays(day), variant.getCode(), quality);
    for (int i = 0; i < TICKERS.size(); i++) {
      String t = TICKERS.get(i);
      jdbc.update("INSERT INTO tb_advisor_candidate (advice_id, ticker, quant_rank, quant_score, market_type, bench_index_code, signal_json) "
          + "VALUES (?, ?, ?, 0.5, 'KOSPI', '0001', '{}'::jsonb)", id, t, i + 1);
      if (scored) {
        jdbc.update("INSERT INTO tb_advisor_candidate_score (advice_id, ticker, horizon_days, stage, status, bench_ret, excess_ret, cost_adj_excess) "
            + "VALUES (?, ?, 5, 'PROVISIONAL', 'SCORED', ?, ?, ?)", id, t, BENCH, COST_ADJ.get(t) + 0.003, COST_ADJ.get(t));
      }
    }
    for (int i = 0; i < picks.size(); i++) {
      jdbc.update("INSERT INTO tb_advisor_pick (advice_id, ticker, pick_rank, direction, conviction) VALUES (?, ?, ?, 'LONG', 0.70)", id, picks.get(i), i + 1);
    }
    return id;
  }

  private void call(long adviceId, String subject, String code, String status, Boolean hit, Double brier) {
    jdbc.update("INSERT INTO tb_advisor_call_score (advice_id, subject_type, subject_code, horizon_days, stage, status, predicted, hit, brier) "
        + "VALUES (?, ?, ?, 5, 'PROVISIONAL', ?, 'UP', ?, ?)", adviceId, subject, code, status, hit, brier);
  }
}
