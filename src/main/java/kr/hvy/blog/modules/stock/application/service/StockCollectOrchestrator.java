package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.CollectStatus;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 수집 잡 실행의 단일 진입점. run 생성(중복 차단) → 잡 본문 → 카운터 flush → 종료 상태 → Slack 까지 감싼다.
 * <p>
 * 관리자 API 가 장시간 잡(백필)을 트리거하면 {@code kisBackfillExecutor} 에 제출하고 즉시 돌아간다(202).
 * 스케줄러와 짧은 잡은 호출 스레드에서 동기 실행한다. 잡 본문이 예외로 죽어도 run 은 반드시 종료 상태가 된다.
 */
@Slf4j
@Service
public class StockCollectOrchestrator {

  /**
   * 원천이 사라져 더는 실행할 수 없는 잡과 그 사유. 잡 빈은 등록돼 있어도 run 을 만들지 않고 400 으로 거부한다.
   * KIS 재무분석 API 7종은 2026-11-11 16:00 서비스 종료 — 호출하면 전 종목이 OPSQ0001 로 떨어진다(대체 원천 도입 전까지 유지).
   */
  static final Map<CollectJobType, String> RETIRED = Map.of(
      CollectJobType.FINANCIAL_BACKFILL, "KIS 재무분석 API 가 2026-11-11 종료되어 재무제표 수집을 실행할 수 없습니다");

  private final Map<CollectJobType, CollectJob> jobs = new EnumMap<>(CollectJobType.class);
  private final CollectRunService runService;
  private final CollectNotifier notifier;
  private final KisProperties properties;
  private final Executor backfillExecutor;

  public StockCollectOrchestrator(List<CollectJob> jobList, CollectRunService runService, CollectNotifier notifier,
      KisProperties properties, @Qualifier("kisBackfillExecutor") Executor backfillExecutor) {
    this.runService = runService;
    this.notifier = notifier;
    this.properties = properties;
    this.backfillExecutor = backfillExecutor;
    for (CollectJob job : jobList) {
      CollectJob previous = jobs.putIfAbsent(job.jobType(), job);
      if (previous != null) {
        throw new IllegalStateException("잡 유형 중복 등록: " + job.jobType());
      }
    }
    log.info("주식 수집 잡 등록: {}", jobs.keySet());
  }

  /**
   * 트리거 결과. async=true 면 run 은 RUNNING 상태로 돌아가고 백그라운드에서 진행된다.
   */
  public record TriggerResult(StockCollectRun run, boolean async) {
  }

  /**
   * 잡을 실행한다. 이미 RUNNING 이면 {@link CollectAlreadyRunningException}, 요청이 잘못되면 {@link CollectRequestException}.
   */
  public TriggerResult trigger(CollectJobType jobType, BackfillRequest request, TriggerType triggerType) {
    return trigger(jobType, request, triggerType, null);
  }

  /**
   * 상위 run 아래에서 하위 잡을 실행한다(BACKFILL_ALL). 상위가 취소되면 하위도 종목 경계에서 멈춘다.
   * 하위는 항상 호출 스레드에서 동기 실행된다.
   * <p>
   * run 생성 전 거부(잡 미등록·종료된 잡·키 누락·검증 실패·이미 실행 중·DB 오류)는 예외로 돌려주되, 최상위 스케줄 트리거만은 던지기 전에 Slack 으로 알린다.
   * API 트리거는 400/409 응답으로 사용자가 즉시 보고, BACKFILL_ALL 의 하위 run(SCHEDULER + parentRunId)은 FullBackfillJob 이 거부를 단계 실패로
   * 기록해 상위 run 의 비율 알림이 나가므로 제외한다. 스케줄러 쪽은 AbstractScheduler 가 예외를 로그로만 삼킨다(2026-09-13).
   */
  public TriggerResult trigger(CollectJobType jobType, BackfillRequest request, TriggerType triggerType, Long parentRunId) {
    BackfillRequest effective = request == null ? BackfillRequest.empty() : request;
    boolean scheduled = triggerType == TriggerType.SCHEDULER && parentRunId == null;
    CollectJob job;
    StockCollectRun run;
    try {
      job = jobs.get(jobType);
      if (job == null) {
        throw new CollectRequestException("실행 가능한 잡이 아닙니다: " + jobType);
      }
      String retiredReason = RETIRED.get(jobType);
      if (retiredReason != null) {
        throw new CollectRequestException(retiredReason);
      }
      if (!properties.isConfigured()) {
        throw new CollectRequestException("KIS 앱키가 설정되지 않았습니다 (KIS_APP_KEY/KIS_APP_SECRET)");
      }
      effective.validate();
      LocalDate targetDate = job.targetDate(effective);
      try {
        run = runService.start(jobType, triggerType, targetDate, effective.startDate(), effective.endDate(),
            effective.toMetadata());
      } catch (DataIntegrityViolationException e) {
        // 사전 조회와 INSERT 사이에 끼어든 경합: 부분 유니크 인덱스가 막았다. 롤백된 뒤 새 트랜잭션에서 id 를 찾아 409 로 돌린다
        throw new CollectAlreadyRunningException(jobType, runService.findRunningId(jobType).orElse(null));
      }
    } catch (RuntimeException e) {
      if (scheduled) {
        notifier.afterTriggerRejected(jobType, e);
      }
      throw e;
    }
    CollectExecution execution = new CollectExecution(run, effective, runService, parentRunId);

    boolean async = triggerType == TriggerType.API && jobType.isLongRunning() && parentRunId == null;
    if (!async) {
      execute(job, execution);
      return new TriggerResult(runService.get(run.getRunId()), false);
    }
    try {
      backfillExecutor.execute(() -> execute(job, execution));
    } catch (RejectedExecutionException e) {
      runService.finish(run.getRunId(), CollectStatus.FAILED, "백필 실행기 큐 포화로 거부됨");
      throw new CollectRequestException("백필 실행기 큐가 가득 찼습니다. 실행 중인 백필이 끝난 뒤 다시 시도하세요");
    }
    return new TriggerResult(run, true);
  }

  /**
   * 등록된 잡인지.
   */
  public boolean supports(CollectJobType jobType) {
    return jobs.containsKey(jobType);
  }

  /**
   * 잡 본문 + 종료 처리. 본문이 무엇을 던지든(Error 포함) 종료 기록은 finally 에서 시도하고, Error 는 기록 뒤 다시 던진다.
   * 2026-12 이전엔 Exception 만 잡고 실패 경로에서 메타데이터 저장이 종료 기록보다 먼저라, DB 순단·Error 때 run 이 RUNNING 으로 남아
   * 다음 기동 전까지 같은 잡이 전부 거부될 수 있었다.
   */
  void execute(CollectJob job, CollectExecution execution) {
    Long runId = execution.runId();
    CollectJobType jobType = execution.run().getJobType();
    log.info("### 주식 수집 시작: runId={}, job={} ###", runId, jobType);
    Throwable failure = null;
    try {
      job.execute(execution);
    } catch (Throwable e) {
      failure = e;
      log.error("### 주식 수집 실패: runId={}, job={} ###", runId, jobType, e);
    } finally {
      close(execution, failure);
    }
    if (failure instanceof Error error) {
      throw error;
    }
  }

  /** 종료 처리에서 정한 종료 상태와 사유 */
  private record Closing(CollectStatus status, String message) {
  }

  /**
   * 종료 처리: 종료 상태 결정({@link #decide}) → 상태·메타 기록({@link #record}) → 로그·Slack. 상태 결정(최종 flush·취소 확인·상태 판정)이
   * 무엇을 던지든 FAILED 로 정하고 원래 예외는 로그로 남겨, 어떤 경우에도 {@link #record} 를 한 번은 실행한다(RUNNING 잔류 방지).
   * RuntimeException 은 삼키고, 상태 결정 중 Error 는 기록·알림 뒤 다시 던진다.
   * 취소는 자기 run 이면 이미 CANCELED 라 메타만 남고(상태는 CollectRunService 가 덮어쓰지 않음), 상위 취소면 CANCELED 로 닫는다.
   */
  private void close(CollectExecution execution, Throwable failure) {
    Long runId = execution.runId();
    CollectJobType jobType = execution.run().getJobType();
    Closing decided;
    Throwable closeError = null;
    try {
      decided = decide(execution, failure);
    } catch (Throwable e) {
      closeError = e;
      log.error("### 주식 수집 종료 상태 결정 실패 — FAILED 로 닫습니다: runId={}, job={} ###", runId, jobType, e);
      decided = new Closing(CollectStatus.FAILED, (failure == null ? "" : describe(failure) + " / ") + "종료 처리 실패: " + describe(e));
    }
    Closing closing = decided;
    record(execution, closing.status(), closing.message());
    Throwable cause = failure != null ? failure : closeError;
    if (cause != null) {
      notifyQuietly(() -> notifier.afterFailure(currentRun(execution), execution, cause));
    } else if (closing.status() == CollectStatus.CANCELED) {
      log.info("### 주식 수집 취소 종료: runId={}, job={}, processed={}, byParent={} ###",
          runId, jobType, execution.processedCount(), execution.isCanceledByParent());
    } else {
      log.info("### 주식 수집 종료: runId={}, job={}, status={}, processed={}, rows={}, failures={}, flushFailures={} ###",
          runId, jobType, closing.status(), execution.processedCount(), execution.totalRows(), execution.failureCount(),
          execution.flushFailures());
      notifyQuietly(() -> notifier.afterRun(currentRun(execution), execution, closing.status()));
    }
    if (closeError instanceof Error error) {
      throw error;
    }
  }

  /**
   * 예외 설명(toString). 재정의된 toString 이 다시 던져도 종료 기록을 막지 않게 클래스 이름으로 대신한다.
   */
  private static String describe(Throwable throwable) {
    try {
      return String.valueOf(throwable);
    } catch (RuntimeException e) {
      return throwable.getClass().getName();
    }
  }

  /**
   * 종료 상태와 사유를 정한다: 최종 flush 후 본문 실패면 FAILED, 취소면 CANCELED(상위 취소 사유 구분), 아니면 실패 건수로 SUCCESS/PARTIAL.
   */
  private Closing decide(CollectExecution execution, Throwable failure) {
    flushOrRecord(execution);
    if (failure != null) {
      return new Closing(CollectStatus.FAILED, failure.toString());
    }
    if (execution.isCancelRequested()) {
      return new Closing(CollectStatus.CANCELED,
          execution.isCanceledByParent() ? "상위 run " + execution.parentRunId() + " 취소로 중단" : "관리자 취소 요청");
    }
    return new Closing(notifier.decideStatus(execution), execution.failureSummary());
  }

  /**
   * 종료 상태와 메타데이터를 한 트랜잭션으로 기록한다. 실패하면 메타 없이 상태만 1회 재시도하고(메타 직렬화 같은 결정적 실패도 RUNNING 으로
   * 남지 않게), 그 뒤 메타를 한 번 더 시도한다. 재시도까지 실패하면 run 은 RUNNING 으로 남으므로 #hvy-error 로 알리고,
   * 다음 기동 정리(또는 관리자 취소)가 닫는다.
   */
  private void record(CollectExecution execution, CollectStatus status, String message) {
    Long runId = execution.runId();
    Map<String, Object> metadata = null;
    try {
      metadata = execution.metadataSnapshot();
      runService.close(runId, status, message, metadata);
      return;
    } catch (RuntimeException first) {
      log.error("run 종료 기록 실패 — 메타데이터 없이 1회 재시도: runId={}, status={}", runId, status, first);
    }
    try {
      runService.finish(runId, status, message);
    } catch (RuntimeException second) {
      log.error("run 종료 기록 재시도 실패 — RUNNING 으로 남아 다음 기동 정리 전까지 같은 잡이 거부됩니다: runId={}, status={}",
          runId, status, second);
      // Slack 은 DB 와 무관하게 나갈 수 있다 — 같은 잡이 계속 거부되는 원인을 바로 알 수 있게 한다
      notifyQuietly(() -> notifier.notifyText(String.format(
          "[주식 수집 종료 기록 실패] run=%d %s 를 %s 로 닫지 못해 RUNNING 으로 남았습니다(원인: %s). DB 복구 후 "
              + "POST /api/stock/admin/collect/runs/%d/cancel 또는 재기동으로 정리하세요",
          runId, execution.run().getJobType(), status, second, runId), true));
      return;
    }
    if (metadata == null) {
      return;   // 메타 스냅샷 자체가 실패했다 — 상태만 남긴다
    }
    try {
      runService.updateMetadata(runId, metadata);
    } catch (RuntimeException e) {
      log.warn("run 메타데이터 저장 실패(상태는 기록됨): runId={}, cause={}", runId, e.toString());
    }
  }

  /**
   * 알림용 최신 run. DB 조회가 실패하면 실행 컨텍스트가 들고 있는 run 으로 대신한다(알림 본문은 id·잡 유형만 쓴다).
   */
  private StockCollectRun currentRun(CollectExecution execution) {
    try {
      return runService.get(execution.runId());
    } catch (RuntimeException e) {
      log.warn("알림용 run 조회 실패 — 실행 컨텍스트의 run 으로 대신: runId={}, cause={}", execution.runId(), e.toString());
      return execution.run();
    }
  }

  /**
   * 알림은 종료 기록 뒤의 부가 동작이라 실패해도 run 상태나 호출자에 영향을 주지 않는다.
   */
  private static void notifyQuietly(Runnable notification) {
    try {
      notification.run();
    } catch (RuntimeException e) {
      log.error("수집 결과 알림 실패(무시): {}", e.toString(), e);
    }
  }

  /**
   * 최종 flush. 실패하면 값이 보존돼 있으므로 즉시 한 번 더 시도하고(순간 끊김 흡수), 그래도 안 되면 단계 실패로 기록해
   * PARTIAL 판정과 알림에 드러나게 한다. 예외를 던지지 않으므로 잡 본문이 성공한 run 을 FAILED 로 만들지 않는다.
   */
  private void flushOrRecord(CollectExecution execution) {
    if (execution.flush() || execution.flush()) {
      return;
    }
    RuntimeException cause = execution.lastFlushError();
    execution.recordFailure("STEP:FLUSH", "run 카운터 반영 실패: " + cause);
    log.error("run 카운터 최종 flush 실패: runId={}, flushFailures={}", execution.runId(), execution.flushFailures(), cause);
  }
}
