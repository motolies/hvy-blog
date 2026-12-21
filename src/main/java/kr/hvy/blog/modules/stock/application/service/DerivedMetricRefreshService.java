package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.jdbc.DerivedViewRefresher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 파생 계층 갱신(DERIVED_REFRESH 잡 + DAILY 마지막 단계 + WEEKLY 전체 재계산). 순서가 의존성이다:
 * 수정계수 MV → 종목 일별 지표 테이블(증분 재계산) → 지수 지표 MV → 섹터 일별 MV.
 * 없는 객체는 건너뛰고 경고만 남긴다(psql 미적용 상태 허용). 총 소요가 임계(증분 10분·전체 45분)를 넘으면 경고를 남긴다.
 * <p>
 * 종목 일별 지표는 2026-09-08 MV 에서 테이블로 바꿨다. 전체 재계산이 22분(2026-09-09 실측)이라 DAILY 는 최근 metric-recompute-days 만
 * 다시 계산하고, WEEKLY 가 전체를 다시 계산해 수정계수 변경 같은 과거 구간 변화를 흡수한다. MV 3개는 매번 전체 REFRESH 라
 * 증분이어도 약 5분의 고정 비용이 있다.
 * <p>
 * 2026-10-16: DAILY 증분은 이 run 이 시작된 뒤 정정된(collected_at 갱신) 원주가·투자자 행이 증분 창보다 앞에 있으면 그 날짜까지 창을 넓힌다 —
 * 가격 재수집 창(backfill.window-days 140일) 안의 종가 정정이 다음 WEEKLY 까지 지표에 안 묻히던 구간(plan/mcp.md P0-5).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DerivedMetricRefreshService implements CollectJob {

  static final List<String> REFRESH_ORDER = List.of(
      DerivedViewRefresher.MV_ADJUST_FACTOR,
      DerivedViewRefresher.TB_DAILY_METRIC,
      "mv_stock_index_metric",
      "mv_stock_sector_daily",
      "mv_stock_market_breadth_daily");
  /** 증분 갱신 경고 임계. MV 고정 비용 ≈5분에 지표 증분을 더한 값이 이를 넘으면 무언가 느려진 것이다. */
  static final long WARN_INCREMENTAL_MS = 10 * 60_000L;
  /** 전체 재계산 경고 임계. 실측 22분 기준 여유를 두었고 WEEKLY 락(2시간) 안이어야 한다. */
  static final long WARN_FULL_MS = 45 * 60_000L;

  private final DerivedViewRefresher viewRefresher;
  private final KisProperties properties;

  @Override
  public CollectJobType jobType() {
    return CollectJobType.DERIVED_REFRESH;
  }

  /**
   * API 트리거. 요청 해석: {@code force:true} 면 전체 재계산, {@code startDate} 가 있으면 그 날짜부터, 둘 다 없으면 DAILY 와 같은 증분.
   * (2026-09-09 이전엔 본문 없는 호출이 전체로 돌아 22분이 걸렸다 — 증분 실측이 목적이었는데 결과가 같아 발견.)
   */
  @Override
  public void execute(CollectExecution execution) {
    if (execution.request().isForce()) {
      refreshAllFull(execution);
    } else if (execution.request().startDate() != null) {
      refreshAll(execution, execution.request().startDate());
    } else {
      refreshAll(execution);
    }
  }

  /**
   * 증분 갱신(DAILY): 지표는 오늘 − metric-recompute-days 부터 다시 계산한다. 이 run 이 시작된 뒤 그보다 앞(최대 backfill.window-days)의
   * 원주가·투자자 행이 정정됐으면 가장 이른 정정일까지 창을 넓히고 correctedFrom·correctedRows 를 메타데이터에 남긴다.
   * API DERIVED_REFRESH(본문 없음)는 run 시작이 곧 지금이라 정정 0 → 기존 30일 그대로다.
   */
  public int refreshAll(CollectExecution execution) {
    LocalDate today = MarketClock.today();
    LocalDate from = today.minusDays(properties.getDerived().getMetricRecomputeDays());
    LocalDate windowStart = today.minusDays(properties.getBackfill().getWindowDays());
    DerivedViewRefresher.CorrectionRange corrections = windowStart.isBefore(from)
        ? viewRefresher.corrections(execution.run().getStartedAt(), windowStart, from.minusDays(1)) : null;
    int correctedRows = corrections == null ? 0 : corrections.rows();
    execution.putMetadata("correctedRows", correctedRows);
    if (corrections != null && corrections.earliest() != null && corrections.earliest().isBefore(from)) {
      log.info("파생 증분 창 확장: {} → {} (run 중 정정된 가격·투자자 {}행)", from, corrections.earliest(), correctedRows);
      execution.putMetadata("correctedFrom", corrections.earliest().toString());
      from = corrections.earliest();
    }
    return refreshAll(execution, from);
  }

  /**
   * 전체 갱신(WEEKLY): 지표 테이블 전체를 다시 계산한다.
   */
  public int refreshAllFull(CollectExecution execution) {
    return refreshAll(execution, null);
  }

  /**
   * 순서대로 갱신하고 소요 시간을 메타데이터에 남긴다. 전체를 파생 갱신 락({@link DerivedViewRefresher#withRefreshLock}) 안에서 돌려
   * 다른 잡 유형의 파생 갱신(DERIVED_REFRESH·DAILY·WEEKLY·ADJUST_FACTOR)과 겹치지 않게 한다.
   *
   * @param metricFrom 지표 재계산 하한 (null 이면 전체)
   * @return 갱신한 객체 수
   */
  int refreshAll(CollectExecution execution, LocalDate metricFrom) {
    return viewRefresher.withRefreshLock(() -> refreshAllLocked(execution, metricFrom));
  }

  /**
   * 락을 잡은 상태에서의 갱신 본체.
   */
  private int refreshAllLocked(CollectExecution execution, LocalDate metricFrom) {
    KisProperties.Derived derived = properties.getDerived();
    Map<String, Object> timings = new LinkedHashMap<>();
    long total = 0;
    int refreshed = 0;
    execution.putMetadata("metricFrom", metricFrom == null ? "ALL" : metricFrom.toString());
    for (String name : REFRESH_ORDER) {
      if (execution.isCancelRequested()) {
        break;
      }
      boolean table = DerivedViewRefresher.TB_DAILY_METRIC.equals(name);
      if (table ? !viewRefresher.tableExists(name) : !viewRefresher.materializedViewExists(name)) {
        timings.put(name, "MISSING");
        continue;
      }
      long started = System.currentTimeMillis();
      try {
        if (table) {
          LocalDate lookback = metricFrom == null ? null : metricFrom.minusDays(derived.getMetricLookbackDays());
          int rows = viewRefresher.recomputeDailyMetric(metricFrom, lookback, derived.getWorkMem(), derived.getMaxParallelWorkers());
          execution.addRows(rows);
          timings.put(name, System.currentTimeMillis() - started);
        } else {
          timings.put(name, viewRefresher.refresh(name, derived.isConcurrently(), derived.getWorkMem(), derived.getMaxParallelWorkers()));
        }
        total += System.currentTimeMillis() - started;
        refreshed++;
        execution.targetDone();
      } catch (RuntimeException e) {
        timings.put(name, "FAILED: " + e.getMessage());
        execution.recordFailure(name, e.getMessage());
      }
    }
    execution.putMetadata("refreshMs", timings);
    execution.putMetadata("refreshTotalMs", total);
    long threshold = metricFrom == null ? WARN_FULL_MS : WARN_INCREMENTAL_MS;
    if (total > threshold) {
      long minutes = threshold / 60_000L;
      log.warn("파생 갱신이 {}분을 넘었습니다({}ms, metricFrom={})", minutes, total, metricFrom);
      execution.putMetadata("warning", "파생 갱신 " + minutes + "분 초과");
    }
    return refreshed;
  }
}
