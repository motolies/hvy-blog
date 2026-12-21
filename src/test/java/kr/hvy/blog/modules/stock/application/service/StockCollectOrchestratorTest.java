package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import kr.hvy.blog.modules.common.notify.domain.code.SlackChannel;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.CollectStatus;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.common.infrastructure.notification.slack.Notify;
import kr.hvy.common.infrastructure.notification.slack.NotifyRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * 오케스트레이터의 run 생명주기 규칙 (Spring 없이 Mockito 로).
 * notifier 는 실제 객체에 Notify 목을 꽂는다 — CollectNotifier 를 목으로 바꾸면 decideStatus 가 null 을 돌려줘 finish 검증이 깨진다.
 */
class StockCollectOrchestratorTest {

  private final CollectRunService runService = mock(CollectRunService.class);
  private final KisProperties properties = new KisProperties();
  private final Notify notify = mock(Notify.class);
  private final CollectNotifier notifier = new CollectNotifier(Optional.of(notify));
  private StockCollectRun run;

  @BeforeEach
  void setUp() {
    properties.setAppKey("key");
    properties.setAppSecret("secret");
    run = StockCollectRun.builder().runId(7L).jobType(CollectJobType.MASTER).triggerType(TriggerType.API).build();
    when(runService.start(any(), any(), any(), any(), any(), any())).thenReturn(run);
    when(runService.get(7L)).thenReturn(run);
  }

  private StockCollectOrchestrator orchestrator(CollectJob job, Executor executor) {
    return new StockCollectOrchestrator(List.of(job), runService, notifier, properties, executor);
  }

  private static CollectJob job(CollectJobType type, java.util.function.Consumer<CollectExecution> body) {
    return new CollectJob() {
      @Override
      public CollectJobType jobType() {
        return type;
      }

      @Override
      public void execute(CollectExecution execution) {
        body.accept(execution);
      }
    };
  }

  @Test
  @DisplayName("짧은 잡은 동기 실행되고 실패가 없으면 SUCCESS 로 종료된다")
  void syncJobSuccess() {
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      exec.addRows(10);
      exec.targetDone();
    });

    StockCollectOrchestrator.TriggerResult result = orchestrator(job, Runnable::run)
        .trigger(CollectJobType.MASTER, null, TriggerType.API);

    assertThat(result.async()).isFalse();
    verify(runService).close(eq(7L), eq(CollectStatus.SUCCESS), isNull(), anyMap());
    verify(runService, never()).finish(anyLong(), any(), any());
    verify(runService).addCounters(7L, 10L, 0L, 0L);
  }

  @Test
  @DisplayName("잡 본문이 성공했는데 최종 flush 만 실패하면 재시도 후 PARTIAL(STEP:FLUSH) 로 닫고 FAILED 로 만들지 않는다")
  void finalFlushFailureIsPartialNotFailed() {
    doThrow(new DataAccessResourceFailureException("db down"))
        .when(runService).addCounters(eq(7L), anyLong(), anyLong(), anyLong());
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      exec.addRows(10); // 반영할 값이 있어야 addCounters 가 호출된다
      exec.targetDone();
    });

    orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.API);

    verify(runService, times(2)).addCounters(7L, 10L, 0L, 0L); // 최종 flush + 즉시 재시도
    verify(runService).close(eq(7L), eq(CollectStatus.PARTIAL), contains("STEP:FLUSH"),
        argThat(metadata -> metadata.containsKey("flushFailures")));
    verify(runService, never()).close(eq(7L), eq(CollectStatus.FAILED), any(), any());
  }

  @Test
  @DisplayName("종목 단위 실패가 있으면 PARTIAL, 예외로 죽으면 FAILED 로 종료된다")
  void partialAndFailed() {
    CollectJob partial = job(CollectJobType.MASTER, exec -> {
      exec.targetDone();
      exec.recordFailure("005930", "EGW00201");
    });
    orchestrator(partial, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER);
    verify(runService).close(eq(7L), eq(CollectStatus.PARTIAL), any(String.class), anyMap());

    CollectJob failing = job(CollectJobType.MASTER, exec -> {
      throw new IllegalStateException("파일 손상");
    });
    orchestrator(failing, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER);
    verify(runService).close(eq(7L), eq(CollectStatus.FAILED), eq("java.lang.IllegalStateException: 파일 손상"), anyMap());
  }

  @Test
  @DisplayName("장시간 잡을 API 로 트리거하면 실행기에 제출하고 RUNNING 상태로 즉시 돌아온다")
  void longRunningIsAsync() {
    StockCollectRun backfill = StockCollectRun.builder().runId(8L).jobType(CollectJobType.PRICE_BACKFILL)
        .triggerType(TriggerType.API).build();
    when(runService.start(any(), any(), any(), any(), any(), any())).thenReturn(backfill);
    List<Runnable> submitted = new java.util.ArrayList<>();
    CollectJob job = job(CollectJobType.PRICE_BACKFILL, exec -> exec.targetDone());

    StockCollectOrchestrator.TriggerResult result = orchestrator(job, submitted::add)
        .trigger(CollectJobType.PRICE_BACKFILL, BackfillRequest.forTickers(List.of("005930")), TriggerType.API);

    assertThat(result.async()).isTrue();
    assertThat(result.run().getStatus()).isEqualTo(CollectStatus.RUNNING);
    assertThat(submitted).hasSize(1);
    verify(runService, never()).finish(anyLong(), any(), any());
    verify(runService, never()).close(anyLong(), any(), any(), any());
  }

  @Test
  @DisplayName("실행기 큐가 가득 차면 run 을 FAILED 로 닫고 400 계열 예외를 던진다")
  void rejectedExecutionClosesRun() {
    Executor rejecting = r -> {
      throw new RejectedExecutionException("full");
    };
    CollectJob job = job(CollectJobType.PRICE_BACKFILL, exec -> {
    });
    StockCollectRun backfill = StockCollectRun.builder().runId(9L).jobType(CollectJobType.PRICE_BACKFILL)
        .triggerType(TriggerType.API).build();
    when(runService.start(any(), any(), any(), any(), any(), any())).thenReturn(backfill);

    assertThatThrownBy(() -> orchestrator(job, rejecting).trigger(CollectJobType.PRICE_BACKFILL, null, TriggerType.API))
        .isInstanceOf(CollectRequestException.class);
    verify(runService).finish(eq(9L), eq(CollectStatus.FAILED), any(String.class));
  }

  @Test
  @DisplayName("종료된 잡(FINANCIAL_BACKFILL)은 빈이 등록돼 있어도 본문을 부르지 않고 run 없이 사유와 함께 거부한다")
  void rejectsRetiredJob() {
    java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean();
    CollectJob job = job(CollectJobType.FINANCIAL_BACKFILL, exec -> executed.set(true));

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.FINANCIAL_BACKFILL, null, TriggerType.API))
        .isInstanceOf(CollectRequestException.class).hasMessageContaining("2026-11-11");
    assertThat(executed).isFalse();
    verify(runService, never()).start(any(), any(), any(), any(), any(), any());
    verify(notify, never()).sendMessage(any(NotifyRequest.class));
  }

  @Test
  @DisplayName("미등록 잡·형식 오류·앱키 미설정은 run 을 만들지 않고 거부한다")
  void rejectsBeforeCreatingRun() {
    CollectJob job = job(CollectJobType.MASTER, exec -> {
    });
    StockCollectOrchestrator orchestrator = orchestrator(job, Runnable::run);

    assertThatThrownBy(() -> orchestrator.trigger(CollectJobType.WEEKLY, null, TriggerType.API))
        .isInstanceOf(CollectRequestException.class);
    assertThatThrownBy(() -> orchestrator.trigger(CollectJobType.MASTER,
        BackfillRequest.forTickers(List.of("bad")), TriggerType.API))
        .isInstanceOf(CollectRequestException.class).hasMessageContaining("종목코드");

    properties.setAppKey("");
    assertThatThrownBy(() -> orchestrator.trigger(CollectJobType.MASTER, null, TriggerType.API))
        .isInstanceOf(CollectRequestException.class).hasMessageContaining("KIS_APP_KEY");
    verify(runService, never()).start(any(), any(), any(), any(), any(), any());
    verify(notify, never()).sendMessage(any(NotifyRequest.class)); // API 거부는 400 응답으로 보이므로 Slack 무음
  }

  @Test
  @DisplayName("최상위 스케줄 트리거가 이미 실행 중으로 거부되면 run 없이 #hvy-error 로 알린 뒤 예외를 다시 던진다")
  void scheduledTriggerRejectedByRunningJobAlerts() {
    when(runService.start(any(), any(), any(), any(), any(), any()))
        .thenThrow(new CollectAlreadyRunningException(CollectJobType.DAILY, 63L));
    CollectJob job = job(CollectJobType.DAILY, exec -> {
    });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.DAILY, null, TriggerType.SCHEDULER))
        .isInstanceOf(CollectAlreadyRunningException.class);

    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    assertThat(captor.getValue().getChannel()).isEqualTo(SlackChannel.ERROR.getChannel());
    assertThat(captor.getValue().isNotify()).isTrue();
    assertThat(captor.getValue().getMessage()).contains("미실행").contains("DAILY").contains("runId=63");
    verify(runService, never()).finish(anyLong(), any(), any());
  }

  @Test
  @DisplayName("최상위 스케줄 트리거가 KIS 키 누락으로 거부되면 start 전에 #hvy-error 로 알린다")
  void scheduledTriggerRejectedByMissingKeyAlerts() {
    properties.setAppKey("");
    CollectJob job = job(CollectJobType.MASTER, exec -> {
    });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER))
        .isInstanceOf(CollectRequestException.class);

    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    assertThat(captor.getValue().getChannel()).isEqualTo(SlackChannel.ERROR.getChannel());
    assertThat(captor.getValue().getMessage()).contains("KIS_APP_KEY");
    verify(runService, never()).start(any(), any(), any(), any(), any(), any());
  }

  @Test
  @DisplayName("BACKFILL_ALL 하위 run(SCHEDULER + parentRunId)의 거부는 상위가 단계 실패로 기록하므로 Slack 무음이다")
  void childRunRejectionStaysQuiet() {
    when(runService.start(any(), any(), any(), any(), any(), any()))
        .thenThrow(new CollectAlreadyRunningException(CollectJobType.PRICE_BACKFILL, 63L));
    CollectJob job = job(CollectJobType.PRICE_BACKFILL, exec -> {
    });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.PRICE_BACKFILL, null, TriggerType.SCHEDULER, 99L))
        .isInstanceOf(CollectAlreadyRunningException.class);

    verify(notify, never()).sendMessage(any(NotifyRequest.class));
  }

  @Test
  @DisplayName("관리자가 취소한 run 은 CANCELED 로 기록을 요청하고(이미 CANCELED 라 CollectRunService 는 메타만 바꾼다) 결과 알림을 보내지 않는다")
  void canceledRunKeepsCanceledAndSavesMetadata() {
    when(runService.isCancelRequested(7L)).thenReturn(true);
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      assertThat(exec.isCancelRequested()).isTrue();
      exec.recordFailure("005930", "중단");
    });

    orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.API);

    verify(runService).close(eq(7L), eq(CollectStatus.CANCELED), eq("관리자 취소 요청"), anyMap());
    verify(runService, never()).finish(anyLong(), any(), any());
    verify(notify, never()).sendMessage(any(NotifyRequest.class));
  }

  @Test
  @DisplayName("상위 run 이 취소되면 하위 run 은 CANCELED 로 닫힌다 (자기 run 취소는 finish 생략)")
  void parentCancelClosesChildRun() {
    when(runService.isCancelRequested(7L)).thenReturn(false);
    when(runService.isCancelRequested(99L)).thenReturn(true);
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      assertThat(exec.isCancelRequested()).isTrue();
      assertThat(exec.isCanceledByParent()).isTrue();
    });

    StockCollectOrchestrator.TriggerResult result = orchestrator(job, Runnable::run)
        .trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER, 99L);

    assertThat(result.async()).isFalse();
    verify(runService).close(eq(7L), eq(CollectStatus.CANCELED), contains("상위 run 99"), anyMap());
  }

  @Test
  @DisplayName("사전 조회를 지나 INSERT 에서 부분 유니크 인덱스에 걸린 경합은 409(CollectAlreadyRunningException) 로 바뀐다")
  void constraintRaceBecomesAlreadyRunning() {
    when(runService.start(any(), any(), any(), any(), any(), any())).thenThrow(new DataIntegrityViolationException("uk_stock_collect_run_running"));
    when(runService.findRunningId(CollectJobType.DERIVED_REFRESH)).thenReturn(Optional.of(63L));
    CollectJob job = job(CollectJobType.DERIVED_REFRESH, execution -> { });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.DERIVED_REFRESH, null, TriggerType.API))
        .isInstanceOf(CollectAlreadyRunningException.class)
        .extracting("runningRunId").isEqualTo(63L);
  }

  @Test
  @DisplayName("본문이 Error 를 던져도 FAILED 로 기록·알린 뒤 Error 를 다시 던진다 — 2026-12 이전엔 Exception 만 잡아 RUNNING 으로 남았다")
  void errorIsRecordedThenRethrown() {
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      throw new StackOverflowError("깊은 재귀");
    });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER))
        .isInstanceOf(StackOverflowError.class);

    verify(runService).close(eq(7L), eq(CollectStatus.FAILED), contains("StackOverflowError"), anyMap());
    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    assertThat(captor.getValue().getMessage()).contains("[주식 수집 실패]").contains("StackOverflowError");
  }

  @Test
  @DisplayName("종료 기록(상태+메타)이 DB 순단으로 실패하면 메타 없이 상태만 1회 재시도하고, 그 뒤 메타를 한 번 더 시도한다")
  void closeFailureRetriesFinishOnce() {
    doThrow(new DataAccessResourceFailureException("db blip"))
        .when(runService).close(eq(7L), any(), any(), any());
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      throw new IllegalStateException("본문 실패");
    });

    orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER);

    verify(runService).close(eq(7L), eq(CollectStatus.FAILED), any(), anyMap());
    verify(runService, times(1)).finish(eq(7L), eq(CollectStatus.FAILED), eq("java.lang.IllegalStateException: 본문 실패"));
    verify(runService).updateMetadata(eq(7L), anyMap());
  }

  @Test
  @DisplayName("재시도까지 실패하면 예외를 던지지 않고 RUNNING 잔류를 #hvy-error 로 알린다(취소 API 안내 포함)")
  void finishRetryFailureAlertsWithoutThrowing() {
    doThrow(new DataAccessResourceFailureException("db down"))
        .when(runService).close(eq(7L), any(), any(), any());
    doThrow(new DataAccessResourceFailureException("db down"))
        .when(runService).finish(eq(7L), any(), any());
    when(runService.get(7L)).thenThrow(new DataAccessResourceFailureException("db down"));
    CollectJob job = job(CollectJobType.MASTER, exec -> exec.targetDone());

    orchestrator(job, Runnable::run).execute(job, new CollectExecution(run, BackfillRequest.empty(), runService));

    verify(runService, times(1)).finish(eq(7L), eq(CollectStatus.SUCCESS), isNull());
    verify(runService, never()).updateMetadata(anyLong(), any());
    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    assertThat(captor.getValue().getChannel()).isEqualTo(SlackChannel.ERROR.getChannel());
    assertThat(captor.getValue().getMessage()).contains("종료 기록 실패").contains("RUNNING").contains("runs/7/cancel");
  }

  @Test
  @DisplayName("종료 시점 취소 확인이 DB 오류로 실패해도 취소 아님으로 보고 정상 종료 기록을 한다")
  void cancelCheckFailureIsNotCancel() {
    when(runService.isCancelRequested(7L)).thenThrow(new DataAccessResourceFailureException("db blip"));
    CollectJob job = job(CollectJobType.MASTER, exec -> exec.targetDone());

    orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.API);

    verify(runService).close(eq(7L), eq(CollectStatus.SUCCESS), isNull(), anyMap());
  }

  @Test
  @DisplayName("run.target_date 는 잡이 정한 대상일을 쓴다(DAILY 는 요청 endDate 를 기준일로 재정의)")
  void targetDateComesFromJob() {
    java.time.LocalDate base = java.time.LocalDate.of(2026, 12, 18);
    CollectJob job = new CollectJob() {
      @Override
      public CollectJobType jobType() {
        return CollectJobType.DAILY;
      }

      @Override
      public void execute(CollectExecution execution) {
      }

      @Override
      public java.time.LocalDate targetDate(BackfillRequest request) {
        return request.endDate();
      }
    };
    BackfillRequest request = new BackfillRequest(null, base, null, null, null, null, null, null);

    orchestrator(job, Runnable::run).trigger(CollectJobType.DAILY, request, TriggerType.API);

    verify(runService).start(eq(CollectJobType.DAILY), eq(TriggerType.API), eq(base), isNull(), eq(base), anyMap());
  }

  @Test
  @DisplayName("종료 상태 판정(decideStatus)이 RuntimeException 을 던져도 FAILED 로 한 번 기록하고 실패 알림을 보내며 호출자에게 던지지 않는다")
  void statusDecisionFailureStillRecordsFailed() {
    CollectNotifier failingNotifier = org.mockito.Mockito.spy(new CollectNotifier(Optional.of(notify)));
    org.mockito.Mockito.doThrow(new IllegalStateException("판정 버그")).when(failingNotifier).decideStatus(any());
    CollectJob job = job(CollectJobType.MASTER, exec -> exec.targetDone());
    StockCollectOrchestrator orchestrator = new StockCollectOrchestrator(List.of(job), runService, failingNotifier, properties, Runnable::run);

    orchestrator.trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER);

    verify(runService, times(1)).close(eq(7L), eq(CollectStatus.FAILED), contains("종료 처리 실패: java.lang.IllegalStateException: 판정 버그"),
        anyMap());
    ArgumentCaptor<NotifyRequest> captor = ArgumentCaptor.forClass(NotifyRequest.class);
    verify(notify).sendMessage(captor.capture());
    assertThat(captor.getValue().getMessage()).contains("[주식 수집 실패]").contains("판정 버그");
  }

  @Test
  @DisplayName("최종 flush 가 Error 를 던져도 FAILED 로 한 번 기록한 뒤 그 Error 를 다시 던진다(RUNNING 잔류 없음)")
  void flushErrorStillRecordsFailedThenRethrows() {
    doThrow(new AssertionError("flush 중 Error")).when(runService).addCounters(eq(7L), anyLong(), anyLong(), anyLong());
    CollectJob job = job(CollectJobType.MASTER, exec -> {
      exec.addRows(3);   // 반영할 값이 있어야 최종 flush 가 addCounters 를 부른다
      exec.targetDone();
    });

    assertThatThrownBy(() -> orchestrator(job, Runnable::run).trigger(CollectJobType.MASTER, null, TriggerType.SCHEDULER))
        .isInstanceOf(AssertionError.class).hasMessage("flush 중 Error");

    verify(runService, times(1)).close(eq(7L), eq(CollectStatus.FAILED), contains("종료 처리 실패: java.lang.AssertionError: flush 중 Error"),
        anyMap());
    verify(runService, never()).close(eq(7L), eq(CollectStatus.SUCCESS), any(), any());
  }
}
