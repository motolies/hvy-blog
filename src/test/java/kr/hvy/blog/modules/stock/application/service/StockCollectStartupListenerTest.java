package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import kr.hvy.blog.modules.common.notify.domain.code.SlackChannel;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.common.infrastructure.notification.slack.Notify;
import kr.hvy.common.infrastructure.notification.slack.NotifyRequest;
import kr.hvy.common.observability.TraceBoundary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 기동 시 RUNNING run 정리: 정리 범위(단일/다중 인스턴스), 정리한 run 의 #hvy-error 알림(2026-12), 정리·알림 실패가 기동을 막지 않음.
 */
class StockCollectStartupListenerTest {

  private final CollectRunService runService = mock(CollectRunService.class);
  private final KisProperties properties = new KisProperties();
  /** 리스너 본문을 Observation 경계로 감싸는 것 외에 동작은 바뀌지 않으므로 실제 레지스트리로 충분하다. */
  private final TraceBoundary traceBoundary = new TraceBoundary(ObservationRegistry.create());
  private final Notify notify = mock(Notify.class);
  private final StockCollectStartupListener listener =
      new StockCollectStartupListener(runService, properties, traceBoundary, new CollectNotifier(Optional.of(notify)));

  @Test
  @DisplayName("단일 인스턴스(기본값)는 기동 시 RUNNING run 을 나이와 무관하게 전부 정리하고, 정리한 것이 없으면 알리지 않는다")
  void reconcilesAllByDefault() {
    when(runService.reconcileStaleRuns(Duration.ZERO)).thenReturn(List.of());

    listener.reconcileStaleRuns();

    verify(runService).reconcileStaleRuns(Duration.ZERO);
    verify(notify, never()).sendMessage(any(NotifyRequest.class));
  }

  @Test
  @DisplayName("정리한 run 이 있으면 #hvy-error 로 한 통 — 잡 유형·기준일·재실행 안내(DAILY 는 endDate 지정과 VALUATION 건너뜀)")
  void reconciledRunsAreNotified() {
    StockCollectRun daily = StockCollectRun.builder().runId(501L).jobType(CollectJobType.DAILY).triggerType(TriggerType.SCHEDULER)
        .targetDate(LocalDate.of(2026, 12, 18)).build();
    StockCollectRun backfill = StockCollectRun.builder().runId(502L).jobType(CollectJobType.PRICE_BACKFILL).triggerType(TriggerType.API)
        .targetDate(LocalDate.of(2026, 12, 18)).build();
    when(runService.reconcileStaleRuns(Duration.ZERO)).thenReturn(List.of(daily, backfill));

    listener.reconcileStaleRuns();

    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    NotifyRequest request = captor.getValue();
    assertThat(request.getChannel()).isEqualTo(SlackChannel.ERROR.getChannel());
    assertThat(request.isNotify()).isTrue();
    assertThat(request.getMessage())
        .contains("2건")
        .contains("run=501 DAILY").contains("기준일 2026-12-18").contains("\"endDate\":\"2026-12-18\"").contains("VALUATION")
        .contains("run=502 PRICE_BACKFILL").contains("POST /api/stock/admin/collect/PRICE_BACKFILL").contains("체크포인트");
  }

  @Test
  @DisplayName("다중 인스턴스 설정이면 stale-after 를 넘긴 run 만 정리하고, 정리 실패는 기동을 막지 않으며 알리지도 않는다")
  void reconcilesStaleOnlyWhenConfigured() {
    properties.getRun().setReconcileAllOnStartup(false);
    properties.getRun().setStaleAfter(Duration.ofHours(2));
    when(runService.reconcileStaleRuns(Duration.ofHours(2))).thenReturn(List.of());
    listener.reconcileStaleRuns();
    verify(runService).reconcileStaleRuns(Duration.ofHours(2));

    when(runService.reconcileStaleRuns(any())).thenThrow(new IllegalStateException("db down"));
    listener.reconcileStaleRuns(); // 예외가 전파되지 않는다
    verify(notify, never()).sendMessage(any(NotifyRequest.class));
  }

  @Test
  @DisplayName("알림 전송이 실패해도 기동을 막지 않는다")
  void notifyFailureDoesNotBlockStartup() {
    StockCollectRun daily = StockCollectRun.builder().runId(501L).jobType(CollectJobType.DAILY).triggerType(TriggerType.SCHEDULER)
        .targetDate(LocalDate.of(2026, 12, 18)).build();
    when(runService.reconcileStaleRuns(Duration.ZERO)).thenReturn(List.of(daily));
    doThrow(new IllegalStateException("slack down")).when(notify).sendMessage(any(NotifyRequest.class));

    listener.reconcileStaleRuns(); // 예외가 전파되지 않는다

    verify(notify).sendMessage(any(NotifyRequest.class));
  }
}
