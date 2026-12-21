package kr.hvy.blog.modules.advisor.application.service;

import java.time.LocalDate;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * advisor 잡 실행의 단일 진입점. run 생성(중복 차단) → 잡 본문 → 사용량·메타 기록 → 종료 상태 → Slack.
 * <p>
 * 관리자 API 가 장시간 잡을 트리거하면 advisorExecutor 에 제출하고 즉시 돌아간다(202). 스케줄러는 호출 스레드에서 동기 실행한다(ShedLock 락 유지).
 * 잡 본문이 예외로 죽어도 run 은 반드시 종료 상태가 되고, 스케줄 트리거가 run 생성 전에 거부되면 #hvy-error 로 알린 뒤 다시 던진다
 * (AbstractScheduler 가 예외를 로그로만 삼키기 때문 — stock 모듈 2026-09-13 교훈).
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
public class AdvisorOrchestrator {

  /** 종료 기록(finish) 시도 횟수 — 첫 시도 + 1회 재시도. DB 순단 한 번으로 run 이 RUNNING 에 남아 이후 스케줄이 전부 거부되지 않게 */
  static final int FINISH_ATTEMPTS = 2;

  private final Map<AdvisorJobType, AdvisorJob> jobs = new EnumMap<>(AdvisorJobType.class);
  /**
   * 잡 유형별로 이 JVM 에서 본문이 아직 도는 run id. 취소(CANCELED)는 DB 상태만 먼저 닫고 본문은 다음 단계 경계에서야 빠져나오므로, DB 의 RUNNING 유일성만으로는
   * "취소 직후 재실행" 이 옛 본문과 겹치는 것을 막지 못한다(2026-12-21). run 생성 직후 등록하고 본문 종료(또는 실행기 거부) 때 해제한다.
   */
  private final Map<AdvisorJobType, Long> inFlight = new ConcurrentHashMap<>();
  private final AdvisorRunService runService;
  private final AdvisorNotifier notifier;
  private final AdvisorProperties properties;
  private final Executor executor;

  public AdvisorOrchestrator(List<AdvisorJob> jobList, AdvisorRunService runService, AdvisorNotifier notifier,
      AdvisorProperties properties, @Qualifier("advisorExecutor") Executor executor) {
    this.runService = runService;
    this.notifier = notifier;
    this.properties = properties;
    this.executor = executor;
    for (AdvisorJob job : jobList) {
      AdvisorJob previous = jobs.putIfAbsent(job.jobType(), job);
      if (previous != null) {
        throw new IllegalStateException("advisor 잡 유형 중복 등록: " + job.jobType());
      }
    }
    log.info("AI 판단 잡 등록: {}", jobs.keySet());
  }

  /**
   * 트리거 결과. async=true 면 run 은 RUNNING 상태로 돌아가고 백그라운드에서 진행된다.
   */
  public record TriggerResult(AdvisorRun run, boolean async) {
  }

  /**
   * 기동 시 RUNNING 잔여를 FAILED 로 정리한다 (단일 인스턴스).
   */
  @EventListener(ApplicationReadyEvent.class)
  public void reconcileOnStartup() {
    int reconciled = runService.reconcileStaleRuns();
    if (reconciled > 0) {
      log.warn("기동 시 RUNNING 상태 advisor run {}건을 FAILED 로 정리했습니다", reconciled);
    }
  }

  /**
   * 잡을 실행한다. baseDate 가 null 이면 KST 오늘. 이미 RUNNING 이거나 취소된 이전 본문이 아직 이 JVM 에서 도는 중이면
   * {@link AdvisorAlreadyRunningException}, 설정 누락·미등록 잡은 {@link AdvisorRequestException}.
   */
  public TriggerResult trigger(AdvisorJobType jobType, LocalDate baseDate, AdvisorTriggerType triggerType) {
    return trigger(jobType, baseDate, triggerType, Map.of());
  }

  /**
   * 부가 메타를 run 과 실행 컨텍스트 양쪽에 싣고 실행한다(채팅 요청자 등). 메타는 run 생성 시점부터 남아야 실패·취소된 run 에서도 요청 출처를 볼 수 있다.
   */
  public TriggerResult trigger(AdvisorJobType jobType, LocalDate baseDate, AdvisorTriggerType triggerType, Map<String, Object> extraMetadata) {
    LocalDate effectiveDate = baseDate == null ? MarketClock.today() : baseDate;
    boolean scheduled = triggerType == AdvisorTriggerType.SCHEDULER;
    AdvisorJob job;
    AdvisorRun run;
    try {
      job = jobs.get(jobType);
      if (job == null) {
        throw new AdvisorRequestException("실행 가능한 잡이 아닙니다: " + jobType);
      }
      if (!properties.isConfigured()) {
        throw new AdvisorRequestException("advisor LLM 공급자가 구성되지 않았습니다 — Claude(ANTHROPIC_API_KEY, ADVISOR_CLAUDE_JUDGE_MODEL, ADVISOR_CLAUDE_ASSIST_MODEL) "
            + "또는 OpenAI(OPENAI_API_KEY, ADVISOR_JUDGE_MODEL, ADVISOR_ASSIST_MODEL) 중 하나가 필요합니다");
      }
      if (effectiveDate.isAfter(MarketClock.today())) {
        throw new AdvisorRequestException("미래 날짜는 판단할 수 없습니다: " + effectiveDate);
      }
      // 취소된 run 의 본문이 아직 빠져나오는 중이면 새 run 을 만들지 않는다 — DB 에는 RUNNING 이 없어도 옛 본문이 같은 표를 쓰고 있다
      Long busy = inFlight.get(jobType);
      if (busy != null) {
        throw new AdvisorAlreadyRunningException(jobType, busy);
      }
      try {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("baseDate", effectiveDate.toString());
        metadata.put("requested", baseDate != null);
        metadata.putAll(extraMetadata);
        run = runService.start(jobType, triggerType, effectiveDate, metadata);
      } catch (DataIntegrityViolationException e) {
        // 사전 조회와 INSERT 사이에 끼어든 경합: 부분 유니크 인덱스가 막았다. 새 트랜잭션에서 id 를 찾아 409 로 돌린다
        throw new AdvisorAlreadyRunningException(jobType, runService.findRunningId(jobType).orElse(null));
      }
      claimInFlight(jobType, run);
    } catch (RuntimeException e) {
      if (scheduled) {
        notifier.afterTriggerRejected(jobType, e);
      }
      throw e;
    }
    AdvisorExecution execution;
    try {
      execution = new AdvisorExecution(run, effectiveDate, properties);
      execution.putMetadata("requested", baseDate != null); // 잡이 "요청된 날짜인지" 를 알 수 있게 (IC_BACKFILL 의 시작일 결정)
      extraMetadata.forEach(execution::putMetadata);
    } catch (RuntimeException e) {
      // run·실행 중 표시를 남긴 채 빠져나가면 같은 잡이 재기동 전까지 거부된다
      inFlight.remove(jobType, run.getRunId());
      finishWithRetry(run.getRunId(), jobType, AdvisorStatus.FAILED, e.toString());
      throw e;
    }

    // 스케줄러만 호출 스레드에서 동기 실행한다(ShedLock 락 유지). 관리자 API·채팅 요청은 호출자를 붙잡지 않도록 실행기에 넘긴다
    boolean async = triggerType != AdvisorTriggerType.SCHEDULER && jobType.isLongRunning();
    if (!async) {
      execute(job, execution);
      return new TriggerResult(runService.get(run.getRunId()), false);
    }
    try {
      executor.execute(() -> execute(job, execution));
    } catch (RejectedExecutionException e) {
      inFlight.remove(jobType, run.getRunId());
      finishWithRetry(run.getRunId(), jobType, AdvisorStatus.FAILED, "advisor 실행기 큐 포화로 거부됨");
      throw new AdvisorRequestException("advisor 실행기 큐가 가득 찼습니다. 실행 중인 잡이 끝난 뒤 다시 시도하세요");
    }
    return new TriggerResult(run, true);
  }

  /**
   * 새 run 을 잡 유형의 실행 중 본문으로 등록한다. 사전 확인(inFlight.get)과 run 생성 사이에 다른 본문이 등록됐으면(이론상 경합) 새 run 을 FAILED 로 닫고 거부한다.
   */
  private void claimInFlight(AdvisorJobType jobType, AdvisorRun run) {
    Long previous = inFlight.putIfAbsent(jobType, run.getRunId());
    if (previous != null) {
      finishWithRetry(run.getRunId(), jobType, AdvisorStatus.FAILED, "같은 잡의 이전 본문(run=" + previous + ")이 아직 실행 중이라 거부됨");
      throw new AdvisorAlreadyRunningException(jobType, previous);
    }
  }

  /**
   * 이 JVM 에서 본문이 아직 도는 run id (없으면 null). 테스트용.
   */
  Long inFlightRunId(AdvisorJobType jobType) {
    return inFlight.get(jobType);
  }

  /**
   * 등록된 잡인지.
   */
  public boolean supports(AdvisorJobType jobType) {
    return jobs.containsKey(jobType);
  }

  /**
   * 잡 본문 + 종료 처리. 어떤 경로로든(본문이 {@link Error} 를 던져도) run 은 종료 상태가 된다.
   * 실행 직전에 단계별 진행 저장(flush)과 취소 프로브를 붙인다. 취소는 run 이 이미 CANCELED 이므로 finish 없이 메타만 남기고 조용히 닫는다.
   * <p>
   * 2026-12-21: 예전에는 {@code catch (Exception)} 이라 Error 가 빠져나가거나 catch 안의 finish 가 다시 실패하면 run 이 RUNNING 으로 남아 같은 잡의
   * 이후 스케줄이 전부 거부됐다. 이제 Throwable 을 잡아 종료 상태를 정하고, 종료 기록은 finally 에서 1회 재시도로 보장한다. Error 는 기록·알림 뒤 다시 던진다.
   * finally 안의 메타 저장·종료 기록·실행 중 해제는 중첩 try/finally 라 하나가 Error 로 죽어도 나머지는 실행된다(이때 그 Error 가 전파되고 알림은 생략된다).
   * 알림은 종료 기록 뒤에 보낸다(알림 실패는 잡 결과를 바꾸지 않는다).
   */
  void execute(AdvisorJob job, AdvisorExecution execution) {
    Long runId = execution.runId();
    AdvisorJobType jobType = execution.run().getJobType();
    execution.bind(() -> persist(execution), () -> runService.isCancelRequested(runId));
    log.info("### AI 판단 시작: runId={}, job={}, base={} ###", runId, jobType, execution.baseDate());
    AdvisorStatus status = null;   // null = 취소(run 은 이미 CANCELED) 또는 아직 정해지지 않음
    String message = null;
    Throwable failure = null;
    boolean canceled = false;
    try {
      job.execute(execution);
      if (execution.isCancelRequested()) {
        // 취소가 단계 경계에서 감지되지 못한 채 본문이 정상 반환한 경우 — run 은 이미 CANCELED 라 finish 하지 않는다
        canceled = true;
        log.info("### AI 판단 취소 종료(본문 반환 후 감지): runId={}, job={} ###", runId, jobType);
      } else {
        status = execution.decideStatus();
        message = execution.isSkipped() ? execution.skipReason() : execution.summary();
      }
    } catch (AdvisorCanceledException e) {
      canceled = true;
      log.info("### AI 판단 취소 종료: runId={}, job={}, step={} ###", runId, jobType, e.getStep());
    } catch (Throwable e) {
      failure = e;
      status = AdvisorStatus.FAILED;
      message = e.toString();
      log.error("### AI 판단 실패: runId={}, job={} ###", runId, jobType, e);
    } finally {
      // 종료 기록: 메타·사용량 → 종료 상태(1회 재시도) → 실행 중 표시 해제. 셋은 중첩 try/finally 로 서로의 실패(Error 포함)와 무관하게 각각 실행한다 —
      // persist 는 RuntimeException 만 삼키므로 거기서 Error 가 나도 run 은 닫히고 같은 잡의 다음 실행이 막히지 않는다. 그 Error 는 해제 뒤 그대로 전파된다
      try {
        persist(execution);
      } finally {
        try {
          if (!canceled) {
            finishWithRetry(runId, jobType, status == null ? AdvisorStatus.FAILED : status, status == null ? "종료 상태를 정하기 전에 중단됨" : message);
          }
        } finally {
          inFlight.remove(jobType, runId);
        }
      }
    }
    if (canceled) {
      return;
    }
    if (failure != null) {
      notifier.afterFailure(currentRun(execution), execution, failure);
      if (failure instanceof Error error) {
        throw error;
      }
      return;
    }
    log.info("### AI 판단 종료: runId={}, job={}, status={}, llmCalls={}, tokens in/out={}/{}, warnings={} ###",
        runId, jobType, status, execution.llmCalls(), execution.promptTokens(), execution.completionTokens(),
        execution.warnings().size());
    notifier.afterRun(currentRun(execution), execution, status);
  }

  /**
   * 종료 상태 기록을 1회 재시도까지 한다. 끝내 실패하면 run 이 RUNNING 으로 남아 같은 잡의 다음 실행이 거부되므로 #hvy-error 로 알린다
   * (기동 시 정리 또는 취소 API 로 닫을 수 있다). 예외는 던지지 않는다 — 본문 결과는 이미 정해졌다.
   */
  private void finishWithRetry(Long runId, AdvisorJobType jobType, AdvisorStatus status, String message) {
    RuntimeException last = null;
    for (int attempt = 1; attempt <= FINISH_ATTEMPTS; attempt++) {
      try {
        runService.finish(runId, status, message);
        return;
      } catch (RuntimeException e) {
        last = e;
        log.warn("advisor run 종료 기록 실패({}/{}): runId={}, status={}", attempt, FINISH_ATTEMPTS, runId, status, e);
      }
    }
    log.error("advisor run 종료 기록을 끝내 못 했습니다 — RUNNING 으로 남아 다음 실행이 거부됩니다: runId={}, job={}, status={}", runId, jobType, status, last);
    notifier.alert(String.format("[AI 판단 종료 기록 실패] run=%d %s(%s) 를 %s 로 닫지 못했습니다 — RUNNING 으로 남아 같은 잡의 다음 실행이 거부됩니다.%n"
            + "원인: %s%n조치: DB 복구 후 POST /api/advisor/admin/runs/%d/cancel 또는 재기동(기동 시 RUNNING 정리)",
        runId, jobType, jobType.getDesc(), status, last, runId), true);
  }

  /**
   * 알림용 run — 최신 행을 읽되 조회가 실패하면 실행 컨텍스트의 run 으로 대신한다(알림은 run id·잡 유형만 쓴다).
   */
  private AdvisorRun currentRun(AdvisorExecution execution) {
    try {
      return runService.get(execution.runId());
    } catch (RuntimeException e) {
      log.warn("advisor run 조회 실패 — 알림은 실행 컨텍스트로 보냅니다: runId={}", execution.runId(), e);
      return execution.run();
    }
  }

  /**
   * 메타데이터·사용량을 run 에 반영한다 (실패해도 잡 결과를 바꾸지 않는다).
   */
  private void persist(AdvisorExecution execution) {
    try {
      runService.updateMetadata(execution.runId(), execution.metadataSnapshot());
      if (execution.llmCalls() > 0) {
        runService.recordUsage(execution.runId(), execution.model(), execution.promptVersion(), execution.llmCalls(),
            execution.promptTokens(), execution.completionTokens(), execution.reasoningTokens(), execution.cachedTokens(),
            execution.costUsd());
      }
    } catch (RuntimeException e) {
      log.error("advisor run 메타·사용량 기록 실패(무시): runId={}", execution.runId(), e);
    }
  }
}
