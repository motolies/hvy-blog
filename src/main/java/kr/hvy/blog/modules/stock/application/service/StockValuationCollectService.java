package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.dto.KisPriceResponse;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.domain.model.ValuationRow;
import kr.hvy.blog.modules.stock.repository.jdbc.StockValuationWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 밸류에이션 일별 스냅샷(VALUATION 잡 + 일일 증분). 현재가 API 는 "지금" 값만 주므로 소급이 불가능하고,
 * 장 마감 후 하루 1회 찍어 쌓는다. 그래서 기준일이 오늘(KST)이고 오늘이 개장일이며 정규장 마감 뒤일 때만 적재한다
 * ({@link #snapshotSkipReason}) — 2026-12 이전엔 자정을 넘긴 보충·휴장일 강제 실행이 직전 개장일 값을 다음 날짜로 저장했다.
 * 잘못된 날짜로 저장하는 것보다 그날 결손이 낫다는 판단이다.
 * <p>
 * 종목별 재시도 예산(KisApiClient)을 넘긴 실패는 단계 끝에서 {@link #RETRY_DELAY_MS} 뒤 한 번 더 시도한다 — 당일에만 받을 수 있는 값이라 놓치면 영구 결손이다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockValuationCollectService implements CollectJob {

  /** 정규장 마감 시각(KST). 이 시각 전 현재가는 장중 미확정 값이다 */
  static final LocalTime MARKET_CLOSE = LocalTime.of(15, 30);
  /** 실패 종목 재시도 전 대기(ms). KIS 일시 장애(EGW00201 버스트·게이트웨이 오류)가 가라앉을 시간 */
  static final long RETRY_DELAY_MS = 30_000L;
  /**
   * 1차 실패가 대상의 이 비율을 넘으면 체계적 장애(KIS 전면 장애 — 운영 2026-12-04 연결 타임아웃 407건 같은 날)로 보고 재시도를 생략한다.
   * 그런 날 재시도하면 종목마다 재시도 백오프(≈7.5초)를 다시 써서 단계 시간만 두 배가 되고 회복은 거의 없다.
   */
  static final double RETRY_SKIP_RATIO = 0.20;
  /** 재시도 대기 중 취소 확인 간격(ms) */
  private static final long CANCEL_POLL_MS = 1_000L;

  private final KisMarketDataPort marketDataPort;
  private final StockValuationWriter valuationWriter;
  private final TargetResolver targetResolver;
  private final ConcurrentTargetRunner runner;
  private final MarketCalendarService calendarService;

  @Override
  public CollectJobType jobType() {
    return CollectJobType.VALUATION;
  }

  /**
   * VALUATION 단독 실행. 기준일(endDate, 없으면 오늘)이 스냅샷 적재 조건을 못 맞추면 사유를 남기고 아무것도 저장하지 않는다.
   */
  @Override
  public void execute(CollectExecution execution) {
    List<String> tickers = targetResolver.resolveTickers(execution.request());
    LocalDate tradeDate = Optional.ofNullable(execution.request().endDate()).orElse(MarketClock.today());
    execution.putMetadata("targets", tickers.size());
    execution.putMetadata("tradeDate", tradeDate.toString());
    Optional<String> skipReason = snapshotSkipReason(tradeDate);
    if (skipReason.isPresent()) {
      log.warn("밸류에이션 스냅샷 건너뜀: {}", skipReason.get());
      execution.putMetadata("skipped", skipReason.get());
      return;
    }
    collectSnapshot(execution, tickers, tradeDate);
  }

  /**
   * 현재가 스냅샷을 tradeDate 로 적재하면 안 되는 사유. 적재해도 되면 empty.
   */
  public Optional<String> snapshotSkipReason(LocalDate tradeDate) {
    return Optional.ofNullable(snapshotSkipReason(tradeDate, MarketClock.now(), calendarService::isTradingDay));
  }

  /**
   * 판정 본체(시각·개장일 판정을 주입받아 시험 가능). 기준일 ≠ 오늘 → 그날 값이 아님, 오늘이 휴장 → 직전 개장일 값,
   * 마감 전 → 장중 미확정 값. 셋 다 아니면 null.
   */
  static String snapshotSkipReason(LocalDate tradeDate, ZonedDateTime nowKst, Predicate<LocalDate> tradingDay) {
    LocalDate today = nowKst.toLocalDate();
    if (!tradeDate.equals(today)) {
      return "기준일 " + tradeDate + " 이 오늘(" + today + ")이 아니라 현재가로 그날 스냅샷을 만들 수 없음";
    }
    if (!tradingDay.test(today)) {
      return "오늘(" + today + ")은 휴장일이라 현재가가 직전 개장일 값임";
    }
    if (nowKst.toLocalTime().isBefore(MARKET_CLOSE)) {
      return "정규장 마감(" + MARKET_CLOSE + ") 전이라 현재가가 미확정 값임";
    }
    return null;
  }

  /**
   * 종목마다 현재가 1회 호출 → 스냅샷 upsert. 실패한 종목은 단계 끝에서 대기 후 한 번 더 시도한다.
   */
  public void collectSnapshot(CollectExecution execution, List<String> tickers, LocalDate tradeDate) {
    collectSnapshot(execution, tickers, tradeDate, RETRY_DELAY_MS);
  }

  /**
   * 1차 수집 → 실패 종목만 retryDelayMs 대기 후 2차 수집. 실패는 마지막에 종목당 한 번만 기록한다(2차에서 회복되면 기록하지 않음).
   * 1차 실패가 대상의 {@link #RETRY_SKIP_RATIO} 를 넘으면 재시도하지 않고 1차 실패를 그대로 기록한다(메타 valuationRetrySkipped + WARN).
   * 대기 중 취소되면 재시도 없이 1차 실패를 기록하고, 2차 도중 취소돼 시도하지 못한 종목도 1차 실패로 남긴다.
   */
  void collectSnapshot(CollectExecution execution, List<String> tickers, LocalDate tradeDate, long retryDelayMs) {
    Map<String, String> firstFailures = new ConcurrentHashMap<>();
    runner.run(execution, tickers, ticker -> fetchOne(execution, ticker, tradeDate, firstFailures));
    execution.flush();
    if (firstFailures.isEmpty()) {
      return;
    }
    Map<String, String> finalFailures = new ConcurrentHashMap<>(firstFailures);
    if (firstFailures.size() > tickers.size() * RETRY_SKIP_RATIO) {
      String reason = String.format("1차 실패 %d / %d 가 %.0f%% 를 넘어 체계적 장애로 보고 재시도 생략", firstFailures.size(), tickers.size(),
          RETRY_SKIP_RATIO * 100);
      log.warn("밸류에이션 재시도 생략: {}", reason);
      execution.putMetadata("valuationRetrySkipped", reason);
    } else if (awaitRetry(execution, retryDelayMs)) {
      List<String> retryTargets = List.copyOf(new TreeSet<>(firstFailures.keySet()));
      log.info("밸류에이션 실패 종목 재시도: {}건 ({}ms 대기 후)", retryTargets.size(), retryDelayMs);
      Set<String> attempted = ConcurrentHashMap.newKeySet();
      Map<String, String> retryFailures = new ConcurrentHashMap<>();
      runner.run(execution, retryTargets, ticker -> {
        attempted.add(ticker);
        fetchOne(execution, ticker, tradeDate, retryFailures);
      });
      execution.flush();
      // 2차에서 시도한 종목은 2차 결과로 바꾸고(회복되면 빠짐), 시도하지 못한 종목은 1차 실패를 유지한다
      attempted.forEach(finalFailures::remove);
      finalFailures.putAll(retryFailures);
      execution.putMetadata("valuationRetried", attempted.size());
      execution.putMetadata("valuationRecovered", attempted.size() - retryFailures.size());
    }
    new TreeSet<>(finalFailures.keySet()).forEach(ticker -> execution.recordFailure(ticker, finalFailures.get(ticker)));
  }

  /**
   * 종목 1개 처리. 성공하면 완료로 세고, 실패는 바로 기록하지 않고 sink 에 모은다(재시도 뒤 최종 실패만 기록하기 위해).
   */
  private void fetchOne(CollectExecution execution, String ticker, LocalDate tradeDate, Map<String, String> failureSink) {
    try {
      KisPriceResponse.Output output = marketDataPort.fetchPrice(ticker, execution.context(ticker));
      ValuationRow row = StockRowMapper.toValuationRow(ticker, tradeDate, output);
      if (row != null) {
        execution.addRows(valuationWriter.upsert(List.of(row)));
      }
      execution.targetDone();
    } catch (RuntimeException e) {
      failureSink.put(ticker, String.valueOf(e.getMessage()));
    }
  }

  /**
   * 재시도 전 대기. {@link #CANCEL_POLL_MS} 마다 취소를 확인해 취소되면(또는 인터럽트) false, 끝까지 기다렸으면 true.
   */
  private static boolean awaitRetry(CollectExecution execution, long delayMs) {
    long deadline = System.currentTimeMillis() + delayMs;
    while (true) {
      if (execution.isCancelRequested()) {
        log.info("밸류에이션 재시도 대기 중 취소 요청 — 재시도 생략");
        return false;
      }
      long remaining = deadline - System.currentTimeMillis();
      if (remaining <= 0) {
        return true;
      }
      try {
        Thread.sleep(Math.min(remaining, CANCEL_POLL_MS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }
}
