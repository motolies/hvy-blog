package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.jdbc.StockValuationWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 밸류에이션 스냅샷 규칙(2026-12): 현재가는 "지금" 값이라 기준일이 오늘·개장일·장 마감 후일 때만 적재하고,
 * 실패 종목은 단계 끝에서 한 번 더 시도하되 실패는 종목당 한 번만 센다.
 */
class StockValuationCollectServiceTest {

  private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 18);

  private final KisMarketDataPort port = mock(KisMarketDataPort.class);
  private final StockValuationWriter writer = mock(StockValuationWriter.class);
  private final TargetResolver resolver = mock(TargetResolver.class);
  private final MarketCalendarService calendar = mock(MarketCalendarService.class);
  private final CollectRunService runService = mock(CollectRunService.class);
  private final StockValuationCollectService service = new StockValuationCollectService(port, writer, resolver,
      new ConcurrentTargetRunner(new KisProperties()), calendar);

  private static ZonedDateTime at(LocalDate date, int hour, int minute) {
    return date.atTime(LocalTime.of(hour, minute)).atZone(MarketClock.KST);
  }

  /** 000660 을 포함한 종목 n개 (000660 이 첫 번째) */
  private static List<String> tickers(int n) {
    List<String> list = new java.util.ArrayList<>(List.of("000660"));
    for (int i = 1; i < n; i++) {
      list.add(String.format("9%05d", i));
    }
    return list;
  }

  private CollectExecution execution(BackfillRequest request) {
    StockCollectRun run = StockCollectRun.builder().runId(3L).jobType(CollectJobType.VALUATION).triggerType(TriggerType.API).build();
    return new CollectExecution(run, request, runService);
  }

  @Test
  @DisplayName("기준일이 오늘·개장일이고 장 마감(15:30) 뒤면 적재, 마감 전·다른 날짜(자정 넘긴 보충)·휴장일(강제 실행)은 사유와 함께 거부")
  void snapshotRule() {
    assertThat(StockValuationCollectService.snapshotSkipReason(FRIDAY, at(FRIDAY, 18, 30), d -> true)).isNull();
    assertThat(StockValuationCollectService.snapshotSkipReason(FRIDAY, at(FRIDAY, 15, 30), d -> true)).isNull();
    assertThat(StockValuationCollectService.snapshotSkipReason(FRIDAY, at(FRIDAY, 15, 29), d -> true)).contains("마감");
    assertThat(StockValuationCollectService.snapshotSkipReason(FRIDAY, at(FRIDAY.plusDays(1), 0, 30), d -> true))
        .as("금요일 DAILY 를 토요일 00:30 에 보충").contains("오늘(2026-12-19)이 아니라");
    assertThat(StockValuationCollectService.snapshotSkipReason(FRIDAY.plusDays(1), at(FRIDAY.plusDays(1), 19, 0), d -> false))
        .as("토요일 강제 실행 — 현재가는 금요일 종가").contains("휴장일");
  }

  @Test
  @DisplayName("단독 VALUATION 도 같은 규칙: 지난 날짜(endDate)면 호출·저장 없이 skipped 를 남긴다")
  void standaloneJobSkipsPastDate() {
    when(resolver.resolveTickers(any())).thenReturn(List.of("005930"));
    CollectExecution execution = execution(new BackfillRequest(null, MarketClock.today().minusDays(1), null, null, null, null, null, null));

    service.execute(execution);

    assertThat(execution.metadataSnapshot()).containsKey("skipped");
    verify(port, never()).fetchPrice(any(), any());
  }

  @Test
  @DisplayName("1차 실패 종목은 대기 후 한 번 더 시도하고, 회복되면 실패로 세지 않는다")
  void failedTickerIsRetriedOnceAndRecovered() {
    when(port.fetchPrice(eq("000660"), any())).thenThrow(new IllegalStateException("EGW00201")).thenReturn(null);
    CollectExecution execution = execution(BackfillRequest.empty());

    service.collectSnapshot(execution, tickers(10), FRIDAY, 0L);

    verify(port, times(2)).fetchPrice(eq("000660"), any());
    verify(port, times(1)).fetchPrice(eq("900001"), any());
    assertThat(execution.failureCount()).isZero();
    assertThat(execution.processedCount()).isEqualTo(10);
    assertThat(execution.metadataSnapshot()).containsEntry("valuationRetried", 1).containsEntry("valuationRecovered", 1);
  }

  @Test
  @DisplayName("재시도에서도 실패하면 그 종목을 한 번만 실패로 기록한다(1차·2차 이중 집계 없음)")
  void stillFailingTickerIsRecordedOnce() {
    when(port.fetchPrice(eq("000660"), any())).thenThrow(new IllegalStateException("1차")).thenThrow(new IllegalStateException("2차"));
    CollectExecution execution = execution(BackfillRequest.empty());

    service.collectSnapshot(execution, tickers(10), FRIDAY, 0L);

    assertThat(execution.failureCount()).isEqualTo(1);
    assertThat(execution.failures().getFirst().target()).isEqualTo("000660");
    assertThat(execution.failures().getFirst().message()).isEqualTo("2차");
    assertThat(execution.processedCount()).isEqualTo(9);
    assertThat(execution.metadataSnapshot()).containsEntry("valuationRecovered", 0);
  }

  @Test
  @DisplayName("재시도 대기 중 취소되면 재시도하지 않고 1차 실패를 기록한다")
  void cancelDuringRetryWaitSkipsRetry() {
    when(port.fetchPrice(eq("000660"), any())).thenThrow(new IllegalStateException("1차"));
    // 1차 루프의 종목 경계 확인은 통과시키고(false), 대기 중 확인에서 취소(true)
    when(runService.isCancelRequested(3L)).thenReturn(false, true);
    CollectExecution execution = execution(BackfillRequest.empty());

    service.collectSnapshot(execution, tickers(10), FRIDAY, 60_000L);

    verify(port, times(1)).fetchPrice(eq("000660"), any());
    assertThat(execution.failureCount()).isEqualTo(1);
    assertThat(execution.failures().getFirst().message()).isEqualTo("1차");
    assertThat(execution.metadataSnapshot()).doesNotContainKey("valuationRetried").doesNotContainKey("valuationRetrySkipped");
  }

  @Test
  @DisplayName("1차 실패가 대상의 20% 이하(2/10)면 재시도하고, 초과(3/10)면 체계적 장애로 보고 재시도 없이 1차 실패를 기록·메타·WARN 에 남긴다")
  void retryIsSkippedAboveFailureRatio() {
    List<String> targets = tickers(10);
    when(port.fetchPrice(eq(targets.get(0)), any())).thenThrow(new IllegalStateException("timeout"));
    when(port.fetchPrice(eq(targets.get(1)), any())).thenThrow(new IllegalStateException("timeout"));
    CollectExecution atLimit = execution(BackfillRequest.empty());

    service.collectSnapshot(atLimit, targets, FRIDAY, 0L);

    verify(port, times(2)).fetchPrice(eq(targets.get(0)), any());
    assertThat(atLimit.metadataSnapshot()).containsEntry("valuationRetried", 2).doesNotContainKey("valuationRetrySkipped");
    assertThat(atLimit.failureCount()).isEqualTo(2);

    org.mockito.Mockito.clearInvocations(port);
    when(port.fetchPrice(eq(targets.get(2)), any())).thenThrow(new IllegalStateException("timeout"));
    CollectExecution overLimit = execution(BackfillRequest.empty());
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StockValuationCollectService.class);
    ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender = new ch.qos.logback.core.read.ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      service.collectSnapshot(overLimit, targets, FRIDAY, 0L);
    } finally {
      logger.detachAppender(appender);
    }

    verify(port, times(1)).fetchPrice(eq(targets.get(0)), any());
    verify(port, times(1)).fetchPrice(eq(targets.get(2)), any());
    assertThat(overLimit.metadataSnapshot()).doesNotContainKey("valuationRetried")
        .hasEntrySatisfying("valuationRetrySkipped", v -> assertThat(v).asString().contains("3 / 10").contains("20%"));
    assertThat(overLimit.failures()).extracting(CollectExecution.CollectFailure::target)
        .containsExactly(targets.get(0), targets.get(1), targets.get(2));
    assertThat(appender.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
        .singleElement().satisfies(e -> assertThat(e.getFormattedMessage()).contains("재시도 생략"));
  }
}
