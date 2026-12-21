package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 오케스트레이터의 종료 보장(2026-12-21): 본문이 Error 를 던지거나 종료 기록이 한 번 실패해도 run 이 RUNNING 으로 남지 않는다.
 * 취소 직후 재실행은 옛 본문이 이 JVM 에서 끝날 때까지 거부한다(DB 의 RUNNING 유일성만으로는 못 막는다).
 */
class AdvisorOrchestratorTest {

  /** 과거 기준일 — 미래 날짜 거부에 걸리지 않게 오늘 기준으로 잡는다 */
  private static final LocalDate BASE = MarketClock.today().minusDays(3);

  private final AdvisorRunService runService = mock(AdvisorRunService.class);
  private final AdvisorNotifier notifier = mock(AdvisorNotifier.class);
  private final List<Runnable> queued = new ArrayList<>();
  private final AtomicLong runIds = new AtomicLong(100);
  private Consumer<AdvisorExecution> body = execution -> {
  };
  private Executor executor = queued::add;
  private AdvisorOrchestrator orchestrator;

  @BeforeEach
  void setUp() {
    AdvisorProperties properties = new AdvisorProperties(new MockEnvironment().withProperty("spring.ai.openai.api-key", "test-key"));
    properties.getModel().setJudge("judge");
    properties.getModel().setAssist("assist");
    AdvisorJob job = new AdvisorJob() {
      @Override
      public AdvisorJobType jobType() {
        return AdvisorJobType.ADVISE;
      }

      @Override
      public void execute(AdvisorExecution execution) {
        body.accept(execution);
      }
    };
    orchestrator = new AdvisorOrchestrator(List.of(job), runService, notifier, properties, runnable -> executor.execute(runnable));
    when(runService.start(any(), any(), any(), any())).thenAnswer(inv -> AdvisorRun.builder().runId(runIds.incrementAndGet())
        .jobType(inv.getArgument(0)).triggerType(inv.getArgument(1)).baseDate(inv.getArgument(2)).build());
    when(runService.get(anyLong())).thenAnswer(inv -> AdvisorRun.builder().runId(inv.getArgument(0)).jobType(AdvisorJobType.ADVISE)
        .triggerType(AdvisorTriggerType.SCHEDULER).build());
    when(runService.finish(anyLong(), any(), any())).thenReturn(true);
  }

  @Test
  @DisplayName("회귀: 본문이 Error 를 던져도 run 을 FAILED 로 닫고 #hvy-error 로 알린 뒤 Error 를 다시 던진다 — 예전 catch(Exception) 은 RUNNING 으로 남겼다")
  void errorInBodyStillClosesRun() {
    body = execution -> {
      throw new StackOverflowError("깊은 재귀");
    };

    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER))
        .isInstanceOf(StackOverflowError.class);

    verify(runService).finish(eq(101L), eq(AdvisorStatus.FAILED), contains("StackOverflowError"));
    verify(notifier).afterFailure(any(), any(), org.mockito.ArgumentMatchers.isA(StackOverflowError.class));
    verify(runService).updateMetadata(eq(101L), any());
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).as("실행 중 표시 해제").isNull();
  }

  @Test
  @DisplayName("finally 의 메타 저장이 Error 로 죽어도 종료 기록과 실행 중 해제는 실행되고, 그 Error 는 그대로 전파된다")
  void persistErrorStillFinishesAndReleases() {
    org.mockito.Mockito.doThrow(new OutOfMemoryError("메타 직렬화")).when(runService).updateMetadata(anyLong(), any());

    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER))
        .isInstanceOf(OutOfMemoryError.class).hasMessage("메타 직렬화");

    verify(runService).finish(eq(101L), eq(AdvisorStatus.SUCCESS), any());
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).as("실행 중 표시 해제 — 다음 실행이 막히지 않는다").isNull();
    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API);
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isEqualTo(102L);
  }

  @Test
  @DisplayName("종료 기록이 Error 로 죽어도 실행 중 표시는 풀린다(재시도는 RuntimeException 만) — Error 는 전파된다")
  void finishErrorStillReleases() {
    when(runService.finish(anyLong(), any(), any())).thenThrow(new StackOverflowError("finish"));

    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER))
        .isInstanceOf(StackOverflowError.class).hasMessage("finish");

    verify(runService).updateMetadata(eq(101L), any());
    verify(runService, times(1)).finish(eq(101L), any(), any());
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isNull();
  }

  @Test
  @DisplayName("회귀: 본문 예외 뒤 종료 기록이 한 번 실패해도 1회 재시도로 FAILED 를 남긴다 — 예전에는 catch 안의 finish 예외가 빠져나가 RUNNING 잔류")
  void finishRetriedOnceAfterBodyFailure() {
    body = execution -> {
      throw new IllegalStateException("판단 실패");
    };
    when(runService.finish(anyLong(), any(), any())).thenThrow(new IllegalStateException("DB 순단")).thenReturn(true);

    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER);

    verify(runService, times(2)).finish(eq(101L), eq(AdvisorStatus.FAILED), contains("판단 실패"));
    verify(notifier).afterFailure(any(), any(), any());
    verify(notifier, never()).alert(anyString(), anyBoolean());
  }

  @Test
  @DisplayName("종료 기록이 재시도까지 실패하면 예외를 던지지 않고 #hvy-error 로 'RUNNING 잔류' 를 알린다 — 정상 종료 알림도 그대로 보낸다")
  void finishFailingTwiceAlerts() {
    when(runService.finish(anyLong(), any(), any())).thenThrow(new IllegalStateException("DB 순단"));

    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER);

    verify(runService, times(AdvisorOrchestrator.FINISH_ATTEMPTS)).finish(eq(101L), eq(AdvisorStatus.SUCCESS), any());
    verify(notifier).alert(contains("종료 기록 실패"), eq(true));
    verify(notifier).afterRun(any(), any(), eq(AdvisorStatus.SUCCESS));
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isNull();
  }

  @Test
  @DisplayName("회귀: 취소된 run 의 본문이 아직 도는 동안 같은 잡 재실행은 409 로 거부하고, 옛 본문이 끝나면 다시 받는다")
  void rerunRejectedUntilCanceledBodyExits() {
    AdvisorOrchestrator.TriggerResult first = orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API);
    assertThat(first.async()).isTrue();
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isEqualTo(101L);

    // 관리자가 101 을 취소: DB 에는 RUNNING 이 없어 start 는 통과하겠지만, 옛 본문은 아직 실행기 안에 있다
    when(runService.isCancelRequested(101L)).thenReturn(true);
    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API))
        .isInstanceOf(AdvisorAlreadyRunningException.class).extracting("runningRunId").isEqualTo(101L);
    verify(runService, times(1)).start(any(), any(), any(), any());

    queued.removeFirst().run(); // 옛 본문이 단계 경계에서 취소를 감지하고 빠져나온다
    verify(runService, never()).finish(eq(101L), any(), any());
    verify(runService).updateMetadata(eq(101L), any());
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isNull();

    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API);
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isEqualTo(102L);
  }

  @Test
  @DisplayName("스케줄 트리거가 실행 중 표시로 거부되면 #hvy-error(트리거 거부) 알림을 보내고 다시 던진다")
  void scheduledRejectNotifies() {
    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API);

    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER))
        .isInstanceOf(AdvisorAlreadyRunningException.class);
    verify(notifier).afterTriggerRejected(eq(AdvisorJobType.ADVISE), any(AdvisorAlreadyRunningException.class));
  }

  @Test
  @DisplayName("취소 예외로 빠져나온 본문은 finish 를 부르지 않고(이미 CANCELED) 메타만 남긴다")
  void canceledBodyDoesNotFinish() {
    body = execution -> {
      throw new AdvisorCanceledException(execution.runId(), "JUDGE");
    };

    orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.SCHEDULER);

    verify(runService, never()).finish(anyLong(), any(), any());
    verify(runService).updateMetadata(eq(101L), any());
    verify(notifier, never()).afterFailure(any(), any(), any());
    verify(notifier, never()).afterRun(any(), any(), any());
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isNull();
  }

  @Test
  @DisplayName("실행기 큐 포화로 거부되면 run 을 FAILED 로 닫고 실행 중 표시를 푼다")
  void executorRejectionReleases() {
    executor = runnable -> {
      throw new RejectedExecutionException("full");
    };

    assertThatThrownBy(() -> orchestrator.trigger(AdvisorJobType.ADVISE, BASE, AdvisorTriggerType.API))
        .isInstanceOf(AdvisorRequestException.class);
    verify(runService).finish(eq(101L), eq(AdvisorStatus.FAILED), contains("큐 포화"));
    assertThat(orchestrator.inFlightRunId(AdvisorJobType.ADVISE)).isNull();
  }
}
