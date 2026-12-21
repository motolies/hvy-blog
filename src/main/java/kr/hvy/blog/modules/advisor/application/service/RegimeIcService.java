package kr.hvy.blog.modules.advisor.application.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.VolRegimeCode;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 국면별 시그널 IC 측정(2026-12-21, 측정 전용 — 점수·가중치에 반영하지 않는다). 일별 rank-IC(tb_advisor_signal_ic_daily)를 기준일 d 의
 * 국면(국면 기준 지수 advisor.regime.index-code, 기본 KOSPI 0001 의 규칙 추세 × 변동성)으로 묶어 평균·표준오차·t·일수를 낸다.
 * 국면 라벨은 저장하지 않고 조회마다 계산한다. 원본 SQL 은 claudedocs/advisor-m0-measurements.md 의 M0-3(a·d)이다.
 * <ul>
 *   <li>추세: {@link TrendSql#labelCtes()} 를 그대로 쓴다(yml advisor.trend.* 파라미터). LAG·누적 창만 쓰는 인과 계산이라 d 의 라벨은 d 이하 행으로 정해진다.</li>
 *   <li>변동성: {@link MarketRegimeService} 의 VOL_SQL·classify 규칙을 날짜별로 펼친 CTE 다 — σ_w(직전 w 거래일 ret_1d 표본 표준편차, 창이 꽉 찬 날만)를
 *       d 이전 lookback 년(기본 5년) σ_w 분포의 백분위로 나눠 LOW·NORMAL·HIGH, 분포 표본이 vol-min-history-days(250) 미만이면 UNKNOWN.
 *       σ 창은 행 기준(ROWS) 프레임이고 분포는 d 보다 앞선 날짜만 세므로 d 뒤 행이 라벨에 들어오지 않는다.</li>
 * </ul>
 * <b>근사(M0-3d 문서의 한계 그대로)</b>: 경계일 처리(5년 창 시작점)가 서비스와 하루 차이 날 수 있는 근사다. 서비스는 기준일 d 로 창 시작(d − 5년)을 잡고 d 이하
 * 마지막 σ 행을 쓰지만, 일괄 계산은 σ 행의 날짜로 창을 잡는다 — d 에 꽉 찬 σ 행이 없으면 서비스는 직전 σ 로 판정하고 여기서는 UNKNOWN 이다.
 * 지수 행이 없는 날의 추세도 UNKNOWN 이다(그래서 시그널별 전체 일수는 같은 기간 IC 일수와 같다).
 * <p>
 * 통계는 {@link SignalWeightMath#aggregate} 와 같은 정의다: var = Σ(IC − ĪC)²/(n − 1), n_eff = n_days / h, se = √(var / n_eff), t = ĪC / se.
 * 그래서 전체(overall) 칸은 같은 기간의 전체 IC 통계와 같다. 국면 9칸은 칸당 표본이 작아(n_eff 가 가중치 게이트 ic.min-n-eff 보다 작은 칸이 흔하다)
 * 추세 3구분 요약(byTrend)과 라벨 에피소드 수(같은 라벨이 연속된 구간 수 — 날짜가 많아도 에피소드가 적으면 독립 표본이 적다)를 함께 준다.
 */
@Service
@RequiredArgsConstructor
public class RegimeIcService {

  /** 요약 칸에서 나누지 않은 축의 값 */
  public static final String ALL = "ALL";

  /** 라벨을 계산할 수 없는 날(지수 행·꽉 찬 σ 창 없음, 분포 표본 부족) */
  public static final String UNKNOWN = "UNKNOWN";

  /** 추세 축 정렬 순서 */
  static final List<String> TREND_ORDER = Stream.concat(Arrays.stream(MarketTrendCode.values()).map(MarketTrendCode::getCode),
      Stream.of(UNKNOWN, ALL)).toList();

  /** 변동성 축 정렬 순서 (VolRegimeCode 에 UNKNOWN 이 있다) */
  static final List<String> VOL_ORDER = Stream.concat(Arrays.stream(VolRegimeCode.values()).map(VolRegimeCode::getCode), Stream.of(ALL)).toList();

  /**
   * 변동성 라벨 CTE(M0-3d). %d 는 σ 창 프레임 오프셋(창 폭 − 1). σ 는 [from − lookback − 60일, to] 행으로 계산한다 — 60일 여유는 VOL_SQL 과 같이
   * 분포 첫 σ 도 꽉 찬 창이 되게 한다. 분포는 σ 행 날짜 c 기준 (c − lookback, c) 의 꽉 찬 σ 다.
   */
  static final String VOL_CTES = """
      vs AS (
          SELECT trade_date,
                 STDDEV_SAMP(ret_1d) OVER w AS sigma,
                 COUNT(ret_1d) OVER w       AS n
          FROM mv_stock_index_metric
          WHERE index_code = :code AND trade_date <= :to
            AND trade_date > CAST(:from AS date) - (:years * INTERVAL '1 year') - INTERVAL '60 days'
          WINDOW w AS (ORDER BY trade_date ROWS BETWEEN %d PRECEDING AND CURRENT ROW)
      ),
      vv AS (SELECT trade_date, sigma FROM vs WHERE n = :win),
      vp AS (
          SELECT c.trade_date,
                 COUNT(p.trade_date)                                AS hist,
                 COUNT(p.trade_date) FILTER (WHERE p.sigma < c.sigma) AS below
          FROM vv c
                   LEFT JOIN vv p ON p.trade_date < c.trade_date AND p.trade_date > c.trade_date - (:years * INTERVAL '1 year')
          WHERE c.trade_date BETWEEN :from AND :to
          GROUP BY c.trade_date
      ),
      vr AS (
          SELECT trade_date,
                 CASE WHEN hist = 0 OR hist < :minHist THEN 'UNKNOWN'
                      WHEN below::float8 / hist >= :highPct THEN 'HIGH'
                      WHEN below::float8 / hist < :lowPct THEN 'LOW'
                      ELSE 'NORMAL' END AS vol_code
          FROM vp
      )
      """;

  /** IC 행 × 기준일 라벨. 라벨이 없는 날은 UNKNOWN */
  static final String SELECT_SQL = """
      SELECT i.signal_code, i.trade_date, i.horizon_days, i.rank_ic, i.n,
             COALESCE(l.trend_code, 'UNKNOWN') AS trend_code,
             COALESCE(v.vol_code, 'UNKNOWN')   AS vol_code
      FROM tb_advisor_signal_ic_daily i
               LEFT JOIN lbl l ON l.index_code = :code AND l.trade_date = i.trade_date
               LEFT JOIN vr v ON v.trade_date = i.trade_date
      WHERE i.horizon_days = :h AND i.trade_date BETWEEN :from AND :to
      ORDER BY i.trade_date, i.signal_code
      """;

  /**
   * 칸 하나의 시그널 IC 통계 ({@link SignalWeightMath.IcStat} 와 같은 정의, 소수 6자리 반올림). 나누지 않은 축은 {@value #ALL}.
   */
  public record RegimeStat(String trend, String vol, String signalCode, int nDays, double nEff, double mean, double se, double tStat) {
  }

  /**
   * 칸 하나의 IC 기준일 수와 에피소드 수(기간 안에서 같은 라벨이 연속된 구간 수) — 시그널과 무관하다.
   */
  public record RegimeDays(String trend, String vol, int days, int episodes) {
  }

  /**
   * 국면별 IC 결과. minNEff 는 가중치 게이트(ic.min-n-eff) — 칸의 nEff 가 이보다 작으면 표본이 작다는 뜻이다.
   * regimeDays·byRegime 은 추세 × 변동성, trendDays·byTrend 는 추세만(vol = ALL), overall 은 기간 전체(trend = vol = ALL).
   */
  public record RegimeIcReport(int horizonDays, LocalDate from, LocalDate to, String indexCode, int minNEff,
      List<RegimeDays> regimeDays, List<RegimeDays> trendDays, List<RegimeStat> byRegime, List<RegimeStat> byTrend, List<RegimeStat> overall) {
  }

  /** IC 1행과 그 기준일의 국면 라벨 */
  record LabeledIc(SignalIcRow ic, String trend, String vol) {
  }

  /** 묶음 키 */
  private record Cell(String trend, String vol) {
  }

  private static final Comparator<Cell> CELL_ORDER = Comparator.<Cell>comparingInt(c -> order(TREND_ORDER, c.trend()))
      .thenComparingInt(c -> order(VOL_ORDER, c.vol()));

  private final NamedParameterJdbcTemplate jdbc;
  private final AdvisorProperties properties;

  /**
   * 호라이즌 h, 기준일 [from, to] 의 국면별 IC 통계. IC 행이 없으면 빈 목록들.
   */
  public RegimeIcReport report(int horizonDays, LocalDate from, LocalDate to) {
    List<LabeledIc> rows = labeled(horizonDays, from, to);
    Map<LocalDate, LabeledIc> byDate = new LinkedHashMap<>();
    rows.forEach(r -> byDate.putIfAbsent(r.ic().tradeDate(), r));
    List<LabeledIc> dates = new ArrayList<>(byDate.values());
    return new RegimeIcReport(horizonDays, from, to, properties.getRegime().getIndexCode(), properties.getIc().getMinNEff(),
        days(dates, LabeledIc::vol), days(dates, r -> ALL),
        stats(rows, horizonDays, LabeledIc::trend, LabeledIc::vol),
        stats(rows, horizonDays, LabeledIc::trend, r -> ALL),
        stats(rows, horizonDays, r -> ALL, r -> ALL));
  }

  /**
   * 호라이즌 h 에서 to 이하 IC 기준일 중 최근 windowDays 개의 첫날 (MCP signalIc 의 window 를 기간으로 바꿀 때). IC 행이 없으면 empty.
   */
  public Optional<LocalDate> windowStart(int horizonDays, LocalDate to, int windowDays) {
    LocalDate start = jdbc.queryForObject("SELECT MIN(trade_date) FROM (SELECT DISTINCT trade_date FROM tb_advisor_signal_ic_daily "
            + "WHERE horizon_days = :h AND trade_date <= :to ORDER BY trade_date DESC LIMIT :w) x",
        Map.of("h", horizonDays, "to", to, "w", windowDays), LocalDate.class);
    return Optional.ofNullable(start);
  }

  /**
   * [from, to] 의 IC 행마다 기준일 국면 라벨을 붙인다 (기준일·시그널 순). 라벨 계산은 국면 기준 지수 한 개만 본다.
   */
  List<LabeledIc> labeled(int horizonDays, LocalDate from, LocalDate to) {
    AdvisorProperties.Regime cfg = properties.getRegime();
    String sql = "WITH " + TrendSql.labelCtes() + ",\n" + String.format(VOL_CTES, cfg.getVolWindowDays() - 1) + SELECT_SQL;
    Map<String, Object> p = TrendSql.params(properties.getTrend(), List.of(cfg.getIndexCode()), to);
    p.put("code", cfg.getIndexCode());
    p.put("from", from);
    p.put("h", horizonDays);
    p.put("years", cfg.getVolLookbackYears());
    p.put("win", cfg.getVolWindowDays());
    p.put("minHist", cfg.getVolMinHistoryDays());
    p.put("lowPct", cfg.getVolLowPct());
    p.put("highPct", cfg.getVolHighPct());
    return jdbc.query(sql, p, (rs, i) -> new LabeledIc(
        new SignalIcRow(rs.getString("signal_code"), rs.getObject("trade_date", LocalDate.class), rs.getInt("horizon_days"),
            rs.getDouble("rank_ic"), rs.getInt("n")),
        rs.getString("trend_code"), rs.getString("vol_code")));
  }

  /**
   * 칸(추세 × 변동성 키)별로 IC 행을 모아 시그널별 통계를 낸다. 칸은 축 순서, 칸 안은 시그널 코드 순.
   */
  private static List<RegimeStat> stats(List<LabeledIc> rows, int horizonDays, Function<LabeledIc, String> trendOf,
      Function<LabeledIc, String> volOf) {
    Map<Cell, List<SignalIcRow>> groups = new LinkedHashMap<>();
    rows.forEach(r -> groups.computeIfAbsent(new Cell(trendOf.apply(r), volOf.apply(r)), k -> new ArrayList<>()).add(r.ic()));
    List<RegimeStat> result = new ArrayList<>();
    groups.entrySet().stream().sorted(Map.Entry.comparingByKey(CELL_ORDER)).forEach(e ->
        SignalWeightMath.aggregate(e.getValue(), horizonDays).values().stream()
            .sorted(Comparator.comparing(SignalWeightMath.IcStat::signalCode))
            .forEach(s -> result.add(new RegimeStat(e.getKey().trend(), e.getKey().vol(), s.signalCode(), s.nDays(),
                round6(s.nEff()), round6(s.mean()), round6(s.se()), round6(s.tStat())))));
    return result;
  }

  /**
   * 소수 6자리 반올림. 유한하지 않거나 |v| ≥ 1e12 인 값(분산이 0 에 가까운 칸의 t 등)은 그대로 둔다 — Math.round 의 long 포화로 값이 바뀌지 않게.
   */
  static double round6(double v) {
    return Double.isFinite(v) && Math.abs(v) < 1e12 ? Math.round(v * 1e6) / 1e6 : v;
  }

  /**
   * 기준일(날짜 순 1행씩)을 칸별로 세고, 날짜 순으로 라벨이 바뀔 때마다 그 칸의 에피소드를 하나 센다.
   */
  private static List<RegimeDays> days(List<LabeledIc> byDate, Function<LabeledIc, String> volOf) {
    Map<Cell, int[]> counts = new LinkedHashMap<>();
    Cell previous = null;
    for (LabeledIc r : byDate) {
      Cell cell = new Cell(r.trend(), volOf.apply(r));
      int[] c = counts.computeIfAbsent(cell, k -> new int[2]);
      c[0]++;
      if (!cell.equals(previous)) {
        c[1]++;
      }
      previous = cell;
    }
    return counts.entrySet().stream().sorted(Map.Entry.comparingByKey(CELL_ORDER))
        .map(e -> new RegimeDays(e.getKey().trend(), e.getKey().vol(), e.getValue()[0], e.getValue()[1])).toList();
  }

  /** 축 값의 정렬 순번 (목록에 없으면 맨 뒤) */
  private static int order(List<String> axis, String value) {
    int i = axis.indexOf(value);
    return i < 0 ? axis.size() : i;
  }
}
