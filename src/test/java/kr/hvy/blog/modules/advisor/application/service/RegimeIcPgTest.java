package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import kr.hvy.blog.modules.advisor.AdvisorSyntheticData;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.model.MarketTrend;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 국면별 IC(RegimeIcService)의 PG 검증: 일괄 라벨 CTE 가 기준일 단건 서비스(MarketTrendService·MarketRegimeService)와 같은 라벨을 내는지,
 * 칸별 통계가 기대값·SignalWeightMath.aggregate 정의와 맞는지, 기준일 뒤 행이 라벨에 들어오지 않는지.
 * <p>
 * KOSPI(0001) 합성 지수 560영업일(2023-01-02~): 추세 drift 는 +0.3%/일(0~199) → −0.3%(200~379) → 0(380~449) → +0.3%(450~),
 * 위에 ±a 교대 진동을 얹는다. a 는 0.2→0.8%(0~279) → 0.8→0.1%(280~379) → 0.1→1.2%(380~479) → 0.5%(480~) 라 σ20 백분위가
 * HIGH → LOW → HIGH 를 지나고, 분포 표본이 250 미만인 앞부분(t &lt; 270)은 UNKNOWN 이다. 라벨의 정답은 날짜마다 단건 서비스로 구한다(oracle).
 * <p>
 * IC(h=5)는 t=250~540 이 조회 기간, 그 앞뒤(230~249·541~550)와 h=20 행은 0.9 로 넣어 섞이면 드러나게 한다.
 * MOM_20D = 추세 기본값 + 변동성 가산(칸 안에서 상수 → 칸 평균이 정확히 기대값), VOL_20D = −추세 기본값 + 0.02·sin(t)(잡음 → aggregate 정의 대조).
 */
@Testcontainers
class RegimeIcPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  static final List<LocalDate> DAYS = AdvisorSyntheticData.businessDays(LocalDate.of(2023, 1, 2), 560);
  static final int FROM_T = 250;
  static final int TO_T = 540;
  static final LocalDate FROM = DAYS.get(FROM_T);
  static final LocalDate TO = DAYS.get(TO_T);
  /** 2진 유한소수(1/16 등)라 같은 값 n개의 평균이 정확히 그 값이 된다 — 칸 분산이 정확히 0(se 0, t 0) */
  static final Map<String, Double> TREND_BASE = Map.of("BULL", 0.0625, "SIDEWAYS", 0.015625, "BEAR", -0.03125, "UNKNOWN", 0.0);
  static final Map<String, Double> VOL_OFFSET = Map.of("LOW", 0.0, "NORMAL", 0.001953125, "HIGH", 0.00390625, "UNKNOWN", 0.0009765625);

  /** 조회 기간 기준일의 정답 라벨 [trend, vol] (단건 서비스) */
  static final Map<LocalDate, String[]> ORACLE = new LinkedHashMap<>();

  private JdbcTemplate jdbc;
  private AdvisorProperties properties;
  private RegimeIcService service;

  @BeforeAll
  static void schemaAndData() throws Exception {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-derived.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-schema.sql"));
    }
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    JdbcTemplate jdbc = new JdbcTemplate(ds);
    jdbc.update("INSERT INTO tb_stock_index_master (index_code, index_name) VALUES ('0001', 'KOSPI')");
    double level = 1000;
    for (int t = 0; t < DAYS.size(); t++) {
      if (t > 0) {
        level *= 1 + drift(t);
      }
      insertIndex(jdbc, DAYS.get(t), level * (1 + amplitude(t) * (t % 2 == 0 ? 1 : -1)));
    }
    jdbc.execute("REFRESH MATERIALIZED VIEW mv_stock_index_metric");

    NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(ds);
    AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
    MarketTrendService trends = new MarketTrendService(named, properties);
    MarketRegimeService regimes = new MarketRegimeService(named, properties, new ThemeStrengthService(named, properties));
    for (int t = FROM_T; t <= TO_T; t++) {
      LocalDate d = DAYS.get(t);
      MarketTrend trend = trends.trends(d).stream().filter(x -> x.indexCode().equals("0001")).findFirst().orElseThrow();
      assertThat(trend.tradeDate()).isEqualTo(d);
      String vol = MarketRegimeService.classify(regimes.vol(d), properties.getRegime()).getCode();
      ORACLE.put(d, new String[] {trend.code().getCode(), vol});
    }
    for (int t = 230; t <= 550; t++) {
      LocalDate d = DAYS.get(t);
      String[] label = ORACLE.get(d);
      double mom = label == null ? 0.9 : TREND_BASE.get(label[0]) + VOL_OFFSET.get(label[1]);
      double vol = label == null ? 0.9 : -TREND_BASE.get(label[0]) + 0.02 * Math.sin(t);
      insertIc(jdbc, "MOM_20D", d, 5, mom);
      insertIc(jdbc, "VOL_20D", d, 5, vol);
      insertIc(jdbc, "MOM_20D", d, 20, 0.9);
    }
  }

  /** 추세 drift (일 수익률) */
  static double drift(int t) {
    return t < 200 ? 0.003 : t < 380 ? -0.003 : t < 450 ? 0.0 : 0.003;
  }

  /** 교대 진동 폭 a(t) — σ20 ≈ 2a */
  static double amplitude(int t) {
    if (t < 280) {
      return 0.002 + 0.006 * t / 280.0;
    }
    if (t < 380) {
      return 0.008 - 0.007 * (t - 280) / 100.0;
    }
    return t < 480 ? 0.001 + 0.011 * (t - 380) / 100.0 : 0.005;
  }

  private static void insertIndex(JdbcTemplate jdbc, LocalDate d, double close) {
    BigDecimal c = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
    jdbc.update("INSERT INTO tb_stock_index_daily (index_code, trade_date, open_price, high_price, low_price, close_price) VALUES ('0001', ?, ?, ?, ?, ?)",
        d, c, c, c, c);
  }

  private static void insertIc(JdbcTemplate jdbc, String code, LocalDate d, int h, double ic) {
    jdbc.update("INSERT INTO tb_advisor_signal_ic_daily (signal_code, trade_date, horizon_days, rank_ic, n, computed_at) VALUES (?, ?, ?, ?, 300, NOW())",
        code, d, h, ic);
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    properties = new AdvisorProperties(new MockEnvironment());
    service = new RegimeIcService(new NamedParameterJdbcTemplate(ds), properties);
  }

  @Test
  @DisplayName("일괄 라벨은 기준일 단건 서비스(MarketTrendService·MarketRegimeService)와 날짜마다 같다 — 추세 3종·변동성 UNKNOWN/LOW/NORMAL/HIGH 가 모두 나온다")
  void batchLabelsMatchPerDateServices() {
    List<RegimeIcService.LabeledIc> rows = service.labeled(5, FROM, TO);
    assertThat(rows).hasSize(2 * ORACLE.size()).allMatch(r -> r.ic().horizonDays() == 5);
    for (RegimeIcService.LabeledIc r : rows) {
      String[] expected = ORACLE.get(r.ic().tradeDate());
      assertThat(expected).as("기간 밖 IC 행이 섞였다: %s", r.ic().tradeDate()).isNotNull();
      assertThat(new String[] {r.trend(), r.vol()}).as(r.ic().tradeDate().toString()).containsExactly(expected);
    }
    Set<String> trends = ORACLE.values().stream().map(l -> l[0]).collect(Collectors.toSet());
    Set<String> vols = ORACLE.values().stream().map(l -> l[1]).collect(Collectors.toSet());
    assertThat(trends).as("합성 경로가 추세를 모두 지나야 검증이 의미 있다").containsExactlyInAnyOrder("BULL", "SIDEWAYS", "BEAR");
    assertThat(vols).containsExactlyInAnyOrder("UNKNOWN", "LOW", "NORMAL", "HIGH");
    assertThat(ORACLE.get(DAYS.get(269))[1]).as("분포 표본 249 < 250").isEqualTo("UNKNOWN");
    assertThat(ORACLE.get(DAYS.get(270))[1]).as("분포 표본 250").isNotEqualTo("UNKNOWN");
  }

  @Test
  @DisplayName("칸별 통계: 칸 안에서 상수인 MOM_20D 는 평균이 기대값(추세 기본값 + 변동성 가산)·se 0, 잡음 있는 VOL_20D 는 SignalWeightMath.aggregate 와 같고, 기간 밖·h=20 행은 섞이지 않는다")
  void groupStatisticsMatchExpectation() {
    RegimeIcService.RegimeIcReport report = service.report(5, FROM, TO);
    assertThat(report.horizonDays()).isEqualTo(5);
    assertThat(report.indexCode()).isEqualTo("0001");
    assertThat(report.minNEff()).isEqualTo(24);

    // 추세 × 변동성
    Map<List<String>, List<SignalIcRow>> cells = oracleGroups(l -> List.of(l[0], l[1]));
    List<RegimeIcService.RegimeStat> byRegime = report.byRegime();
    assertThat(byRegime).hasSize(2 * cells.size());
    for (RegimeIcService.RegimeStat s : byRegime) {
      List<SignalIcRow> expectedRows = cells.get(List.of(s.trend(), s.vol())).stream().filter(r -> r.signalCode().equals(s.signalCode())).toList();
      assertMatchesAggregate(s, expectedRows);
      if (s.signalCode().equals("MOM_20D")) {
        assertThat(s.mean()).as("%s·%s", s.trend(), s.vol()).isCloseTo(TREND_BASE.get(s.trend()) + VOL_OFFSET.get(s.vol()), within(1e-6));
        assertThat(s.se()).isCloseTo(0.0, within(1e-6));
        assertThat(s.tStat()).isZero();
      }
    }
    assertThat(byRegime.getFirst().trend()).as("칸 순서: BULL → SIDEWAYS → BEAR").isEqualTo("BULL");
    assertThat(byRegime.getFirst().signalCode()).as("칸 안은 시그널 코드 순").isEqualTo("MOM_20D");

    // 추세만
    Map<List<String>, List<SignalIcRow>> trendCells = oracleGroups(l -> List.of(l[0], RegimeIcService.ALL));
    assertThat(report.byTrend()).hasSize(2 * trendCells.size()).allMatch(s -> s.vol().equals(RegimeIcService.ALL));
    for (RegimeIcService.RegimeStat s : report.byTrend()) {
      assertMatchesAggregate(s, trendCells.get(List.of(s.trend(), s.vol())).stream().filter(r -> r.signalCode().equals(s.signalCode())).toList());
    }
    assertThat(report.byTrend()).extracting(RegimeIcService.RegimeStat::trend).containsSubsequence("BULL", "SIDEWAYS", "BEAR");

    // 전체 = 같은 기간 h=5 전체 IC 통계 (0.9 행이 섞이면 평균이 크게 어긋난다)
    List<SignalIcRow> all = cells.values().stream().flatMap(List::stream).toList();
    Map<String, SignalWeightMath.IcStat> overall = SignalWeightMath.aggregate(all, 5);
    assertThat(report.overall()).hasSize(2).allMatch(s -> s.trend().equals(RegimeIcService.ALL) && s.vol().equals(RegimeIcService.ALL));
    for (RegimeIcService.RegimeStat s : report.overall()) {
      assertThat(s.nDays()).isEqualTo(ORACLE.size());
      SignalWeightMath.IcStat e = overall.get(s.signalCode());
      assertThat(s.mean()).isCloseTo(e.mean(), within(1e-6));
      assertThat(s.se()).isCloseTo(e.se(), within(1e-6));
      assertThat(s.tStat()).isCloseTo(e.tStat(), within(1e-6));
    }

    // 칸별 기준일 수·에피소드 수
    Map<List<String>, int[]> expectedDays = oracleDays(l -> List.of(l[0], l[1]));
    assertThat(report.regimeDays()).hasSize(expectedDays.size());
    for (RegimeIcService.RegimeDays d : report.regimeDays()) {
      int[] e = expectedDays.get(List.of(d.trend(), d.vol()));
      assertThat(new int[] {d.days(), d.episodes()}).as("%s·%s", d.trend(), d.vol()).containsExactly(e);
    }
    Map<List<String>, int[]> expectedTrendDays = oracleDays(l -> List.of(l[0], RegimeIcService.ALL));
    for (RegimeIcService.RegimeDays d : report.trendDays()) {
      assertThat(new int[] {d.days(), d.episodes()}).as(d.trend()).containsExactly(expectedTrendDays.get(List.of(d.trend(), d.vol())));
    }
    assertThat(report.trendDays().stream().mapToInt(RegimeIcService.RegimeDays::days).sum()).isEqualTo(ORACLE.size());
  }

  @Test
  @DisplayName("룩어헤드 없음: 기간 끝 뒤에 극단 변동 행을 넣고 상한(to)을 늘려도 기간 안 라벨·통계가 그대로다 — 대조로 새 행 구간의 라벨은 HIGH 로 보인다")
  void labelsIgnoreFutureRows() {
    List<RegimeIcService.LabeledIc> before = service.labeled(5, FROM, TO);
    RegimeIcService.RegimeIcReport reportBefore = service.report(5, FROM, TO);
    assertThat(service.labeled(5, FROM, DAYS.getLast()).stream().filter(r -> !r.ic().tradeDate().isAfter(TO)).toList())
        .as("이미 있는 뒤 행(541~559)을 CTE 에 넣어도 같다").isEqualTo(before);

    List<LocalDate> future = AdvisorSyntheticData.businessDays(DAYS.getLast().plusDays(1), 60);
    try {
      double close = 1000;
      for (int j = 0; j < future.size(); j++) {
        close *= j % 2 == 0 ? 1.10 : 0.85;
        insertIndex(jdbc, future.get(j), close);
      }
      insertIc(jdbc, "MOM_20D", future.getLast(), 5, 0.01);
      jdbc.execute("REFRESH MATERIALIZED VIEW mv_stock_index_metric");

      List<RegimeIcService.LabeledIc> after = service.labeled(5, FROM, future.getLast());
      assertThat(after.stream().filter(r -> !r.ic().tradeDate().isAfter(TO)).toList()).isEqualTo(before);
      assertThat(service.report(5, FROM, TO)).isEqualTo(reportBefore);
      RegimeIcService.LabeledIc last = after.getLast();
      assertThat(last.ic().tradeDate()).isEqualTo(future.getLast());
      assertThat(last.vol()).as("대조: 새 행 구간은 σ 가 분포 최댓값").isEqualTo("HIGH");
      assertThat(last.trend()).as("대조: 새 구간은 폭락 — 라벨이 실제로 새 행을 본다").isEqualTo("BEAR");
    } finally {
      jdbc.update("DELETE FROM tb_advisor_signal_ic_daily WHERE trade_date > ?", DAYS.getLast());
      jdbc.update("DELETE FROM tb_stock_index_daily WHERE trade_date > ?", DAYS.getLast());
      jdbc.execute("REFRESH MATERIALIZED VIEW mv_stock_index_metric");
    }
  }

  @Test
  @DisplayName("windowStart 는 to 이하 IC 기준일 최근 N개의 첫날(호라이즌별), IC 가 없으면 empty. 빈 기간은 빈 목록")
  void windowStartAndEmptyRange() {
    assertThat(service.windowStart(5, TO, 10)).contains(DAYS.get(TO_T - 9));
    assertThat(service.windowStart(5, DAYS.get(229), 10)).isEmpty();
    assertThat(service.windowStart(60, TO, 10)).isEmpty();
    RegimeIcService.RegimeIcReport empty = service.report(5, DAYS.get(100), DAYS.get(200));
    assertThat(empty.byRegime()).isEmpty();
    assertThat(empty.overall()).isEmpty();
    assertThat(empty.regimeDays()).isEmpty();
  }

  /** 정답 라벨로 h=5 기간 IC 행을 다시 읽어 칸별로 묶는다 */
  private Map<List<String>, List<SignalIcRow>> oracleGroups(Function<String[], List<String>> key) {
    Map<List<String>, List<SignalIcRow>> groups = new LinkedHashMap<>();
    jdbc.query("SELECT signal_code, trade_date, rank_ic, n FROM tb_advisor_signal_ic_daily WHERE horizon_days = 5 AND trade_date BETWEEN ? AND ? "
        + "ORDER BY trade_date, signal_code", rs -> {
      LocalDate d = rs.getObject("trade_date", LocalDate.class);
      groups.computeIfAbsent(key.apply(ORACLE.get(d)), k -> new ArrayList<>())
          .add(new SignalIcRow(rs.getString("signal_code"), d, 5, rs.getDouble("rank_ic"), rs.getInt("n")));
    }, FROM, TO);
    return groups;
  }

  /** 정답 라벨의 칸별 [기준일 수, 에피소드 수] */
  private static Map<List<String>, int[]> oracleDays(Function<String[], List<String>> key) {
    Map<List<String>, int[]> counts = new LinkedHashMap<>();
    List<String> previous = null;
    for (String[] label : ORACLE.values()) {
      List<String> k = key.apply(label);
      int[] c = counts.computeIfAbsent(k, x -> new int[2]);
      c[0]++;
      if (!k.equals(previous)) {
        c[1]++;
      }
      previous = k;
    }
    return counts;
  }

  /** 칸 통계가 같은 행의 SignalWeightMath.aggregate(h=5) 와 같은지 (소수 6자리 반올림 허용) */
  private static void assertMatchesAggregate(RegimeIcService.RegimeStat s, List<SignalIcRow> rows) {
    SignalWeightMath.IcStat e = SignalWeightMath.aggregate(rows, 5).get(s.signalCode());
    assertThat(s.nDays()).as("%s·%s·%s", s.trend(), s.vol(), s.signalCode()).isEqualTo(e.nDays());
    assertThat(s.nEff()).isCloseTo(e.nDays() / 5.0, within(1e-6));
    assertThat(s.mean()).isCloseTo(e.mean(), within(1e-6));
    assertThat(s.se()).isCloseTo(e.se(), within(1e-6));
    assertThat(s.tStat()).isCloseTo(e.tStat(), within(1e-5));
  }
}
