package kr.hvy.blog.modules.stock.repository.jdbc;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 파생 MV(db/stock-derived.sql) 갱신·조회. MV 는 Flyway 없이 psql 로 만들므로 존재 여부를 먼저 확인한다.
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class DerivedViewRefresher {

  public static final String MV_ADJUST_FACTOR = "mv_stock_adjust_factor";
  public static final String VW_PRICE_ADJ = "vw_stock_daily_price_adj";
  public static final String TB_DAILY_METRIC = "tb_stock_daily_metric";
  /** work_mem 값 형식 (SET 문에 그대로 들어가므로 숫자+단위만 허용) */
  private static final Pattern WORK_MEM = Pattern.compile("^[1-9][0-9]*(kB|MB|GB)$");
  /** "전체" 를 뜻하는 하한 */
  private static final LocalDate EPOCH = LocalDate.of(1900, 1, 1);
  /** 파생 갱신 직렬화용 세션 advisory lock 키(고정값, ASCII "STKDRV") — {@link #withRefreshLock} */
  static final long REFRESH_LOCK_KEY = 0x53544B445256L;

  /**
   * 종목 일별 지표 계산식의 단일 출처. 입력 하한(?1)부터 읽어 기록 하한(?2) 이후 행만 쓰고, 값이 같은 행은 IS DISTINCT FROM 으로 UPDATE 를 건너뛴다.
   * <p>
   * 2026-09-09 운영 실행 계획 실측으로 창 함수 형태를 바꿨다(값은 옛 정의와 1e-14 이내 동일, 합성 99만 행 대조).
   * <ul>
   *   <li>double precision 의 AVG/SUM 은 역전이 함수(moving-aggregate)가 없어 {@code ROWS n PRECEDING} 프레임을 행마다 다시 훑는다
   *       (120행 이동평균이 행당 120번 덧셈 → 99만 행에 33초). 그래서 누적합(UNBOUNDED PRECEDING, 덧셈 1회)을 만든 뒤
   *       {@code cum - LAG(cum, n)} 으로 구간 합을 얻는다. 파티션 앞부분은 LAG 가 NULL 이라 0 으로 두고 행 수는 {@code LEAST(rn, n)} 으로
   *       맞춰 프레임이 잘린 AVG 와 같은 값이 된다.</li>
   *   <li>MAX 는 어떤 타입도 역전이가 없다. 52주 고점(252행)은 21행 블록 최고가를 만들고 그 블록 12개(0·21·…·231행 전)를 GREATEST 로
   *       모은다 — 21×12 = 252 라 프레임과 정확히 같고 행당 연산이 252 → 33 이다. GREATEST 는 NULL(파티션 앞부분)을 무시한다.</li>
   *   <li>numeric 으로 바꾸면 역전이는 생기지만 double↔numeric 변환이 문자열 왕복이라 더 느렸다(실측). 정수 스케일 bigint 는 1e-4 절삭이 생겨 버렸다.</li>
   *   <li>외인·기관 5일 합은 투자자 행이 하나도 없으면 NULL 이어야 하므로(SUM 이 NULL 을 무시하던 의미) COUNT 누적으로 구분한다.</li>
   * </ul>
   */
  static final String DAILY_METRIC_UPSERT_SQL = """
      INSERT INTO tb_stock_daily_metric (ticker, trade_date, adj_close, ret_1d, ret_5d, ret_20d, ret_60d, ret_120d, ma_5, ma_20, ma_60, ma_120, dist_ma20, dist_ma60, high_52w, dist_high_52w, tv_avg_5d, tv_avg_60d, tv_ratio_5_60, vol_avg_20d, foreign_net_5d, institution_net_5d, computed_at)
      SELECT ticker, trade_date, adj_close, ret_1d, ret_5d, ret_20d, ret_60d, ret_120d, ma_5, ma_20, ma_60, ma_120,
             adj_close / NULLIF(ma_20, 0) - 1      AS dist_ma20,
             adj_close / NULLIF(ma_60, 0) - 1      AS dist_ma60,
             high_52w,
             adj_close / NULLIF(high_52w, 0) - 1   AS dist_high_52w,
             tv_avg_5d, tv_avg_60d,
             tv_avg_5d / NULLIF(tv_avg_60d, 0)     AS tv_ratio_5_60,
             vol_avg_20d, foreign_net_5d, institution_net_5d, NOW()
      FROM (
        SELECT ticker, trade_date, adj_close,
               adj_close / NULLIF(LAG(adj_close, 1) OVER w, 0) - 1                          AS ret_1d,
               adj_close / NULLIF(LAG(adj_close, 5) OVER w, 0) - 1                          AS ret_5d,
               adj_close / NULLIF(LAG(adj_close, 20) OVER w, 0) - 1                         AS ret_20d,
               adj_close / NULLIF(LAG(adj_close, 60) OVER w, 0) - 1                         AS ret_60d,
               adj_close / NULLIF(LAG(adj_close, 120) OVER w, 0) - 1                        AS ret_120d,
               (cum_close - COALESCE(LAG(cum_close, 5) OVER w, 0)) / LEAST(rn, 5)           AS ma_5,
               (cum_close - COALESCE(LAG(cum_close, 20) OVER w, 0)) / LEAST(rn, 20)         AS ma_20,
               (cum_close - COALESCE(LAG(cum_close, 60) OVER w, 0)) / LEAST(rn, 60)         AS ma_60,
               (cum_close - COALESCE(LAG(cum_close, 120) OVER w, 0)) / LEAST(rn, 120)       AS ma_120,
               GREATEST(high_21, LAG(high_21, 21) OVER w, LAG(high_21, 42) OVER w, LAG(high_21, 63) OVER w,
                        LAG(high_21, 84) OVER w, LAG(high_21, 105) OVER w, LAG(high_21, 126) OVER w, LAG(high_21, 147) OVER w,
                        LAG(high_21, 168) OVER w, LAG(high_21, 189) OVER w, LAG(high_21, 210) OVER w, LAG(high_21, 231) OVER w) AS high_52w,
               (cum_tv - COALESCE(LAG(cum_tv, 5) OVER w, 0)) / LEAST(rn, 5)                 AS tv_avg_5d,
               (cum_tv - COALESCE(LAG(cum_tv, 60) OVER w, 0)) / LEAST(rn, 60)               AS tv_avg_60d,
               (cum_vol - COALESCE(LAG(cum_vol, 20) OVER w, 0)) / LEAST(rn, 20)             AS vol_avg_20d,
               CASE WHEN cnt_frgn - COALESCE(LAG(cnt_frgn, 5) OVER w, 0) > 0
                    THEN cum_frgn - COALESCE(LAG(cum_frgn, 5) OVER w, 0) END                AS foreign_net_5d,
               CASE WHEN cnt_inst - COALESCE(LAG(cnt_inst, 5) OVER w, 0) > 0
                    THEN cum_inst - COALESCE(LAG(cum_inst, 5) OVER w, 0) END                AS institution_net_5d
        FROM (
          SELECT ticker, trade_date, adj_close,
                 ROW_NUMBER() OVER (c ROWS UNBOUNDED PRECEDING)                        AS rn,
                 SUM(adj_close) OVER (c ROWS UNBOUNDED PRECEDING)                      AS cum_close,
                 SUM(trading_value) OVER (c ROWS UNBOUNDED PRECEDING)                  AS cum_tv,
                 SUM(adj_volume) OVER (c ROWS UNBOUNDED PRECEDING)                     AS cum_vol,
                 SUM(foreign_net_amt) OVER (c ROWS UNBOUNDED PRECEDING)                AS cum_frgn,
                 COUNT(foreign_net_amt) OVER (c ROWS UNBOUNDED PRECEDING)              AS cnt_frgn,
                 SUM(institution_net_amt) OVER (c ROWS UNBOUNDED PRECEDING)            AS cum_inst,
                 COUNT(institution_net_amt) OVER (c ROWS UNBOUNDED PRECEDING)          AS cnt_inst,
                 MAX(adj_high) OVER (c ROWS BETWEEN 20 PRECEDING AND CURRENT ROW)      AS high_21
          FROM (
            SELECT a.ticker, a.trade_date, a.adj_close, a.adj_high, a.adj_volume,
                   a.trading_value::double precision       AS trading_value,
                   i.foreign_net_amt::double precision     AS foreign_net_amt,
                   i.institution_net_amt::double precision AS institution_net_amt
            FROM vw_stock_daily_price_adj a
                     LEFT JOIN tb_stock_investor_daily i ON i.ticker = a.ticker AND i.trade_date = a.trade_date
            WHERE a.trade_date >= ?
          ) base
          WINDOW c AS (PARTITION BY ticker ORDER BY trade_date)
        ) cum
        WINDOW w AS (PARTITION BY ticker ORDER BY trade_date)
      ) m
      WHERE m.trade_date >= ?
      ON CONFLICT (ticker, trade_date) DO UPDATE SET
          adj_close          = EXCLUDED.adj_close,
          ret_1d             = EXCLUDED.ret_1d,
          ret_5d             = EXCLUDED.ret_5d,
          ret_20d            = EXCLUDED.ret_20d,
          ret_60d            = EXCLUDED.ret_60d,
          ret_120d           = EXCLUDED.ret_120d,
          ma_5               = EXCLUDED.ma_5,
          ma_20              = EXCLUDED.ma_20,
          ma_60              = EXCLUDED.ma_60,
          ma_120             = EXCLUDED.ma_120,
          dist_ma20          = EXCLUDED.dist_ma20,
          dist_ma60          = EXCLUDED.dist_ma60,
          high_52w           = EXCLUDED.high_52w,
          dist_high_52w      = EXCLUDED.dist_high_52w,
          tv_avg_5d          = EXCLUDED.tv_avg_5d,
          tv_avg_60d         = EXCLUDED.tv_avg_60d,
          tv_ratio_5_60      = EXCLUDED.tv_ratio_5_60,
          vol_avg_20d        = EXCLUDED.vol_avg_20d,
          foreign_net_5d     = EXCLUDED.foreign_net_5d,
          institution_net_5d = EXCLUDED.institution_net_5d,
          computed_at        = NOW()
      WHERE (tb_stock_daily_metric.adj_close, tb_stock_daily_metric.ret_1d, tb_stock_daily_metric.ret_5d, tb_stock_daily_metric.ret_20d, tb_stock_daily_metric.ret_60d, tb_stock_daily_metric.ret_120d, tb_stock_daily_metric.ma_5, tb_stock_daily_metric.ma_20, tb_stock_daily_metric.ma_60, tb_stock_daily_metric.ma_120, tb_stock_daily_metric.dist_ma20, tb_stock_daily_metric.dist_ma60, tb_stock_daily_metric.high_52w, tb_stock_daily_metric.dist_high_52w, tb_stock_daily_metric.tv_avg_5d, tb_stock_daily_metric.tv_avg_60d, tb_stock_daily_metric.tv_ratio_5_60, tb_stock_daily_metric.vol_avg_20d, tb_stock_daily_metric.foreign_net_5d, tb_stock_daily_metric.institution_net_5d)
            IS DISTINCT FROM (EXCLUDED.adj_close, EXCLUDED.ret_1d, EXCLUDED.ret_5d, EXCLUDED.ret_20d, EXCLUDED.ret_60d, EXCLUDED.ret_120d, EXCLUDED.ma_5, EXCLUDED.ma_20, EXCLUDED.ma_60, EXCLUDED.ma_120, EXCLUDED.dist_ma20, EXCLUDED.dist_ma60, EXCLUDED.high_52w, EXCLUDED.dist_high_52w, EXCLUDED.tv_avg_5d, EXCLUDED.tv_avg_60d, EXCLUDED.tv_ratio_5_60, EXCLUDED.vol_avg_20d, EXCLUDED.foreign_net_5d, EXCLUDED.institution_net_5d)
      """;

  private final JdbcTemplate jdbcTemplate;

  /** 수정주가 뷰 1행 */
  public record AdjustedClose(LocalDate tradeDate, BigDecimal adjClose, BigDecimal adjVolume, BigDecimal rawClose) {
  }

  /** 입력 정정 범위: since 이후 갱신된 원주가·투자자 행 중 가장 이른 거래일과 행 수 (없으면 earliest null, rows 0) */
  public record CorrectionRange(LocalDate earliest, int rows) {
  }

  /**
   * since 이후 갱신된(upsert 의 IS DISTINCT FROM 을 통과해 collected_at 이 찍힌) 원주가·투자자 행 중 가장 이른 거래일과 행 수.
   * [from, to] 로 한정해 trade_date 인덱스를 탄다 — DAILY 가 지표 증분 창(30일)보다 앞의 종가·수급을 정정했는지 묻는 용도.
   */
  public CorrectionRange corrections(Instant since, LocalDate from, LocalDate to) {
    return jdbcTemplate.queryForObject(
        "SELECT MIN(d), COUNT(*) FROM ("
            + "SELECT trade_date AS d FROM tb_stock_daily_price WHERE trade_date BETWEEN ? AND ? AND collected_at >= ? "
            + "UNION ALL SELECT trade_date FROM tb_stock_investor_daily WHERE trade_date BETWEEN ? AND ? AND collected_at >= ?) x",
        (rs, i) -> new CorrectionRange(rs.getObject(1, LocalDate.class), rs.getInt(2)),
        from, to, java.sql.Timestamp.from(since), from, to, java.sql.Timestamp.from(since));
  }

  /**
   * MV 존재 여부 (relkind m).
   */
  public boolean materializedViewExists(String name) {
    return relationExists(name, "m");
  }

  /**
   * 현재 스키마에 이름·종류가 맞는 관계가 있는지 pg_class 로 본다. information_schema 뷰는 권한 검사 때문에 운영에서 0.5초씩 걸렸다
   * (2026-09-09 느린 쿼리 로그, run 마다 3회). 카탈로그 직접 조회는 인덱스 한 번이다.
   *
   * @param relkinds 'r'/'p' 테이블, 'm' MV, 'v' 뷰
   */
  private boolean relationExists(String name, String... relkinds) {
    Integer count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE n.nspname = current_schema() AND c.relname = ? AND c.relkind::text = ANY(?)",
        Integer.class, name, relkinds);
    return count != null && count > 0;
  }

  /**
   * MV 를 세션 기본 work_mem 으로 갱신한다 (테스트·소형 MV 용).
   *
   * @return 소요 ms
   */
  public long refresh(String name, boolean concurrently) {
    return refresh(name, concurrently, null, null);
  }

  /**
   * MV 를 갱신한다. CONCURRENTLY 는 유니크 인덱스가 있고 한 번 채워진 MV 에만 가능하다.
   * workMem 이 있으면 같은 커넥션에서 SET work_mem 후 REFRESH 하고 끝나면 RESET 한다 — CONCURRENTLY 는 트랜잭션 블록 안에서
   * 못 돌므로 SET LOCAL 대신 세션 SET 을 쓰고, 풀에 반환되기 전에 반드시 되돌린다.
   *
   * @return 소요 ms
   */
  public long refresh(String name, boolean concurrently, String workMem) {
    return refresh(name, concurrently, workMem, null);
  }

  /**
   * 세션 설정을 지정해 MV 를 갱신한다. maxParallelWorkers=0 이면 병렬 해시 조인이 /dev/shm 공유 메모리를 잡지 않아
   * Docker 기본 shm(64MB) 에서도 안전하다. 설정은 같은 커넥션에서 SET → REFRESH → RESET 한다.
   */
  public long refresh(String name, boolean concurrently, String workMem, Integer maxParallelWorkers) {
    String sql = "REFRESH MATERIALIZED VIEW " + (concurrently ? "CONCURRENTLY " : "") + name;
    long started = System.currentTimeMillis();
    withSession(workMem, maxParallelWorkers, statement -> {
      statement.execute(sql);
      return null;
    });
    long elapsed = System.currentTimeMillis() - started;
    log.info("MV 갱신: {} concurrently={} workMem={} parallel={} {}ms", name, concurrently, workMem, maxParallelWorkers, elapsed);
    return elapsed;
  }

  /**
   * 종목 일별 지표 테이블을 다시 계산해 upsert 한다. from 이 null 이면 전체, 아니면 trade_date >= from 행만 쓴다.
   * 창 함수 프레임(최대 252행)이 잘리지 않도록 입력은 lookbackStart(from 보다 충분히 앞) 부터 읽는다.
   *
   * @return 삽입·변경된 행 수
   */
  public int recomputeDailyMetric(LocalDate from, LocalDate lookbackStart, String workMem, Integer maxParallelWorkers) {
    LocalDate inputFrom = lookbackStart == null ? EPOCH : lookbackStart;
    LocalDate writeFrom = from == null ? EPOCH : from;
    long started = System.currentTimeMillis();
    int rows = withSession(workMem, maxParallelWorkers, statement -> {
      try (PreparedStatement ps = statement.getConnection().prepareStatement(DAILY_METRIC_UPSERT_SQL)) {
        ps.setObject(1, inputFrom);
        ps.setObject(2, writeFrom);
        return ps.executeUpdate();
      }
    });
    log.info("종목 일별 지표 재계산: from={}, lookback={}, rows={}, {}ms", from, lookbackStart, rows, System.currentTimeMillis() - started);
    return rows;
  }

  /**
   * 테이블 존재 여부 (relkind r/p).
   */
  public boolean tableExists(String name) {
    return relationExists(name, "r", "p");
  }

  /**
   * 같은 커넥션에서 세션 설정(work_mem·병렬 워커)을 SET 하고 작업을 실행한 뒤 RESET 한다.
   * CONCURRENTLY REFRESH 는 트랜잭션 블록 안에서 못 돌므로 SET LOCAL 대신 세션 SET 을 쓰고, 풀에 반환되기 전에 반드시 되돌린다.
   */
  private <T> T withSession(String workMem, Integer maxParallelWorkers, SessionWork<T> work) {
    if (workMem != null && !WORK_MEM.matcher(workMem).matches()) {
      throw new IllegalArgumentException("work_mem 형식 오류: " + workMem + " (예: 512MB)");
    }
    if (maxParallelWorkers != null && (maxParallelWorkers < 0 || maxParallelWorkers > 64)) {
      throw new IllegalArgumentException("max_parallel_workers_per_gather 범위 오류: " + maxParallelWorkers);
    }
    return jdbcTemplate.execute((java.sql.Connection connection) -> {
      try (Statement statement = connection.createStatement()) {
        if (workMem != null) {
          statement.execute("SET work_mem TO '" + workMem + "'");
        }
        if (maxParallelWorkers != null) {
          statement.execute("SET max_parallel_workers_per_gather TO " + maxParallelWorkers);
        }
        try {
          return work.run(statement);
        } finally {
          if (workMem != null) {
            statement.execute("RESET work_mem");
          }
          if (maxParallelWorkers != null) {
            statement.execute("RESET max_parallel_workers_per_gather");
          }
        }
      }
    });
  }

  /** 세션 설정이 적용된 Statement 로 실행할 작업 */
  @FunctionalInterface
  private interface SessionWork<T> {
    T run(Statement statement) throws SQLException;
  }

  /**
   * 파생 갱신(수정계수 MV·지표 테이블·지표 MV)을 DB 전역으로 직렬화한다. DERIVED_REFRESH 와 DAILY·WEEKLY 의 파생 단계는 잡 유형이 달라
   * run 배제가 서로를 막지 못한다 — 겹치면 같은 지표 행을 다른 순서로 UPSERT 해 교착이 나거나 같은 MV 를 이중 갱신할 수 있다(2026-12 정적 분석).
   * <p>
   * 갱신은 한 트랜잭션이 아니므로(REFRESH … CONCURRENTLY 는 트랜잭션 블록 안에서 못 돌고 객체마다 자동 커밋) pg_advisory_xact_lock 은 못 쓴다.
   * 세션 락은 풀 커넥션에 남기 쉬우므로 락 전용 커넥션 하나를 이 메서드 동안 붙잡아 같은 커넥션에서 획득·해제한다(작업은 다른 풀 커넥션에서 돈다).
   * 다른 갱신이 잡고 있으면 끝날 때까지 기다린다. 중첩 호출하면 다른 커넥션끼리라 스스로 교착하므로 진입점(잡 단계)에서만 부른다.
   */
  public <T> T withRefreshLock(Supplier<T> work) {
    return jdbcTemplate.execute((Connection connection) -> {
      acquireRefreshLock(connection);
      try {
        return work.get();
      } finally {
        releaseRefreshLock(connection);
      }
    });
  }

  /**
   * 락 커넥션에서 파생 갱신 락을 얻는다. 바로 못 얻으면 대기 사실을 남기고 블로킹 획득한다.
   */
  private static void acquireRefreshLock(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      if (queryBoolean(statement, "SELECT pg_try_advisory_lock(" + REFRESH_LOCK_KEY + ")")) {
        return;
      }
      long started = System.currentTimeMillis();
      log.info("다른 파생 갱신이 진행 중 — 끝날 때까지 대기(advisory lock {})", REFRESH_LOCK_KEY);
      statement.execute("SELECT pg_advisory_lock(" + REFRESH_LOCK_KEY + ")");
      log.info("파생 갱신 락 획득: {}ms 대기", System.currentTimeMillis() - started);
    }
  }

  /**
   * 같은 커넥션에서 락을 놓는다. 해제 문이 실패하면(커넥션 이상) 커넥션을 끊어 세션 종료로 락이 풀리게 한다 — 풀에 락 든 세션이 돌아가지 않게.
   */
  private static void releaseRefreshLock(Connection connection) {
    try (Statement statement = connection.createStatement()) {
      if (!queryBoolean(statement, "SELECT pg_advisory_unlock(" + REFRESH_LOCK_KEY + ")")) {
        log.warn("파생 갱신 락 해제 결과 false — 이 세션이 락을 갖고 있지 않았습니다");
      }
    } catch (SQLException e) {
      log.error("파생 갱신 락 해제 실패 — 커넥션을 끊어 세션 종료로 락을 놓습니다", e);
      try {
        connection.abort(Runnable::run);
      } catch (SQLException | RuntimeException abortError) {
        log.error("락 커넥션 끊기 실패", abortError);
      }
    }
  }

  private static boolean queryBoolean(Statement statement, String sql) throws SQLException {
    try (ResultSet rs = statement.executeQuery(sql)) {
      return rs.next() && rs.getBoolean(1);
    }
  }

  /**
   * 수정주가 뷰에서 종목의 [from, to] 구간을 읽는다.
   */
  public List<AdjustedClose> adjustedCloses(String ticker, LocalDate from, LocalDate to) {
    return jdbcTemplate.query(
        "SELECT trade_date, adj_close, adj_volume, raw_close FROM " + VW_PRICE_ADJ
            + " WHERE ticker = ? AND trade_date BETWEEN ? AND ? ORDER BY trade_date",
        (rs, i) -> new AdjustedClose(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2), rs.getBigDecimal(3),
            rs.getBigDecimal(4)), ticker, from, to);
  }

  /**
   * 뷰(일반 뷰) 존재 여부 (relkind v).
   */
  public boolean viewExists(String name) {
    return relationExists(name, "v");
  }
}
