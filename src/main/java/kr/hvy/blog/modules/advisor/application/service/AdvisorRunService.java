package kr.hvy.blog.modules.advisor.application.service;

import jakarta.persistence.criteria.Predicate;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.repository.AdvisorRunRepository;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * advisor run 생명주기. 종료 처리는 {@code REQUIRES_NEW} 로 분리해 본 작업이 롤백되어도 "시도했다"는 기록이 남게 한다 (CollectRunService 와 같은 구조).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdvisorRunService {

  /** 진행 메타·사용량을 받을 수 있는 상태 — 실행 중과, 본문이 아직 빠져나오는 중인 취소 */
  static final List<AdvisorStatus> OPEN_STATUSES = List.of(AdvisorStatus.RUNNING, AdvisorStatus.CANCELED);

  private final AdvisorRunRepository repository;

  /**
   * run 을 RUNNING 으로 생성한다. 같은 잡이 이미 RUNNING 이면 먼저 조회해 {@link AdvisorAlreadyRunningException} 을 던지고,
   * 그 사이에 끼어든 경합은 부분 유니크 인덱스가 막는다(그때의 DataIntegrityViolationException 은 호출자가 변환한다).
   * 제약 위반을 이 안에서 잡고 재조회하면 안 된다 — 실패한 엔티티가 영속성 컨텍스트에 남아 auto-flush 에서 죽는다(stock 모듈 2026-09-08 교훈).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public AdvisorRun start(AdvisorJobType jobType, AdvisorTriggerType triggerType, LocalDate baseDate, Map<String, Object> metadata) {
    repository.findFirstByJobTypeAndStatus(jobType, AdvisorStatus.RUNNING).ifPresent(running -> {
      throw new AdvisorAlreadyRunningException(jobType, running.getRunId());
    });
    AdvisorRun run = AdvisorRun.builder()
        .jobType(jobType)
        .triggerType(triggerType)
        .baseDate(baseDate)
        .metadataJson(metadata)
        .build();
    return repository.saveAndFlush(run);
  }

  /**
   * 잡의 RUNNING run id (경합 409 응답용, 새 트랜잭션).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<Long> findRunningId(AdvisorJobType jobType) {
    return repository.findFirstByJobTypeAndStatus(jobType, AdvisorStatus.RUNNING).map(AdvisorRun::getRunId);
  }

  /**
   * since 이후 시작한 잡 run 수. SKIPPED(게이트로 본문을 돌리지 않은 run)는 비용이 없으므로 세지 않는다 — 채팅 수시 판단 일 상한용.
   */
  @Transactional(readOnly = true)
  public long countStartedSince(AdvisorJobType jobType, Instant since) {
    return repository.countByJobTypeAndStatusNotAndStartedAtGreaterThanEqual(jobType, AdvisorStatus.SKIPPED, since);
  }

  /**
   * 종료 상태로 전환한다. 이미 종료 상태면 덮어쓰지 않는다 — 판정과 갱신을 {@code status='RUNNING'} 조건부 UPDATE 한 문장으로 해서, 읽은 뒤 커밋된
   * 취소(CANCELED)를 종료 상태로 덮지 않는다(2026-12-21).
   *
   * @return 이 호출이 run 을 닫았는가(false = 이미 종료 상태)
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean finish(Long runId, AdvisorStatus terminalStatus, String errorMessage) {
    return closeIfRunning(runId, terminalStatus, errorMessage);
  }

  /**
   * 협조적 취소를 요청한다. RUNNING 이면 CANCELED 로 닫고 true. 잡은 단계·IC 청크 경계마다 {@link #isCancelRequested} 를 폴링해 스스로 빠져나온다
   * (실행 중인 SQL 은 끊지 못한다 — 그건 pg_cancel_backend). CollectRunService.requestCancel 과 같은 구조.
   * 종료와 같은 조건부 UPDATE 라 막 끝난 run 을 CANCELED 로 덮지 않는다.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean requestCancel(Long runId) {
    return closeIfRunning(runId, AdvisorStatus.CANCELED, "관리자 취소 요청");
  }

  /**
   * RUNNING 인 run 만 종료 상태로 바꾼다. 소요 시간 계산에 쓰는 시작 시각은 바뀌지 않는 값이라 먼저 읽어도 안전하다.
   * 상태 판정은 읽은 값이 아니라 UPDATE 의 WHERE 가 한다 — 0행이면 그 사이 다른 쪽(취소·종료)이 먼저 닫았다.
   */
  private boolean closeIfRunning(Long runId, AdvisorStatus terminalStatus, String errorMessage) {
    AdvisorRun run = repository.findById(runId).orElseThrow(() -> notFound(runId));
    Instant now = Instant.now();
    int updated = repository.finishIfRunning(runId, AdvisorStatus.RUNNING, terminalStatus, now,
        Duration.between(run.getStartedAt(), now).toMillis(), AdvisorRun.clipErrorMessage(errorMessage));
    if (updated == 0) {
      log.info("advisor run 이 이미 종료 상태라 {} 전환을 건너뜁니다: runId={}, status={}", terminalStatus, runId, run.getStatus());
      return false;
    }
    return true;
  }

  /**
   * 취소가 요청되었는지 (새 트랜잭션으로 최신 값을 읽는다).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public boolean isCancelRequested(Long runId) {
    return repository.findById(runId).map(run -> run.getStatus() == AdvisorStatus.CANCELED).orElse(false);
  }

  /**
   * 부가 정보를 갱신한다 (단계 경계마다 + 종료 시). 메타 컬럼만 쓰는 조건부 UPDATE 라 상태를 건드리지 않는다 — 엔티티를 읽어 고치면 전 컬럼 UPDATE 가
   * 그 사이 커밋된 CANCELED 를 RUNNING 으로 되돌릴 수 있었다(2026-12-21). RUNNING·CANCELED run 만 받는다(취소된 run 도 본문이 빠져나오며 남기는 메타는 받는다).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void updateMetadata(Long runId, Map<String, Object> metadata) {
    repository.updateMetadataIfOpen(runId, OPEN_STATUSES, metadata, Instant.now());
  }

  /**
   * LLM 사용량을 기록한다 (단계 경계·종료 시). {@link #updateMetadata} 와 같은 이유로 사용량 컬럼만 쓰는 조건부 UPDATE 다.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordUsage(Long runId, String model, String promptVersion, int llmCalls, int promptTokens, int completionTokens,
      int reasoningTokens, int cachedTokens, BigDecimal costUsd) {
    repository.recordUsageIfOpen(runId, OPEN_STATUSES, model, promptVersion, llmCalls, promptTokens, completionTokens, reasoningTokens, cachedTokens,
        costUsd == null ? BigDecimal.ZERO : costUsd, Instant.now());
  }

  /**
   * 기동 시 RUNNING run 을 전부 FAILED 로 정리한다 (단일 인스턴스 전제, 프로세스 강제 종료 복구).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int reconcileStaleRuns() {
    Instant now = Instant.now();
    return repository.reconcileStale(AdvisorStatus.RUNNING, AdvisorStatus.FAILED, now.plusSeconds(1), now,
        "재기동으로 중단된 실행 (기동 시 RUNNING 전부 정리)");
  }

  /**
   * 관리자 화면 run 목록 검색 (CollectRunService.search 와 같은 구조). null 조건은 Predicate 를 만들지 않고,
   * 기간은 {@code startedAt} 기준 KST 날짜 경계 {@code [from 00:00, to+1일 00:00)}, 최신순 {@code limit} 건.
   * 같은 시각에 시작한 run 은 runId 내림차순으로 순서를 고정한다.
   */
  @Transactional(readOnly = true)
  public List<AdvisorRun> search(AdvisorJobType jobType, AdvisorStatus status, LocalDate from, LocalDate to, int limit) {
    Specification<AdvisorRun> spec = (root, query, cb) -> {
      List<Predicate> predicates = new ArrayList<>();
      if (jobType != null) {
        predicates.add(cb.equal(root.get("jobType"), jobType));
      }
      if (status != null) {
        predicates.add(cb.equal(root.get("status"), status));
      }
      if (from != null) {
        predicates.add(cb.greaterThanOrEqualTo(root.<Instant>get("startedAt"), startOfDayKst(from)));
      }
      if (to != null) {
        predicates.add(cb.lessThan(root.<Instant>get("startedAt"), startOfDayKst(to.plusDays(1))));
      }
      return predicates.isEmpty() ? cb.conjunction() : cb.and(predicates.toArray(Predicate[]::new));
    };
    return repository.findAll(spec, PageRequest.of(0, limit, Sort.by(Sort.Direction.DESC, "startedAt", "runId"))).getContent();
  }

  /**
   * KST 날짜의 00:00 을 Instant 로 바꾼다.
   */
  private static Instant startOfDayKst(LocalDate date) {
    return date.atStartOfDay(MarketClock.KST).toInstant();
  }

  @Transactional(readOnly = true)
  public AdvisorRun get(Long runId) {
    return repository.findById(runId).orElseThrow(() -> notFound(runId));
  }

  private NoSuchElementException notFound(Long runId) {
    return new NoSuchElementException("advisor run 을 찾을 수 없습니다: runId=" + runId);
  }
}
