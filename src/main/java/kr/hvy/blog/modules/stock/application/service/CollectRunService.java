package kr.hvy.blog.modules.stock.application.service;

import jakarta.persistence.criteria.Predicate;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.NoSuchElementException;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.CollectStatus;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.StockCollectRunRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 수집 run 생명주기. 카운터·종료 처리는 {@code REQUIRES_NEW} 로 분리해 본 작업이 롤백되어도 "시도했다"는 기록이 남게 한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectRunService {

  private final StockCollectRunRepository repository;

  /**
   * run 을 RUNNING 으로 생성한다. 같은 잡이 이미 RUNNING 이면 먼저 조회해 {@link CollectAlreadyRunningException} 을 던지고,
   * 그 사이에 끼어든 경합은 부분 유니크 인덱스가 막는다(그때의 DataIntegrityViolationException 은 호출자가 변환한다).
   * <p>
   * 제약 위반을 이 메서드 안에서 잡고 다시 조회하면 안 된다 — 실패한 엔티티가 영속성 컨텍스트에 남아 다음 쿼리의 auto-flush 에서
   * "null identifier" AssertionFailure 로 죽고, PG 트랜잭션도 이미 abort 상태다 (2026-09-08 DERIVED_REFRESH 중복 트리거 500).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public StockCollectRun start(CollectJobType jobType, TriggerType triggerType, LocalDate targetDate,
      LocalDate rangeStart, LocalDate rangeEnd, Map<String, Object> metadata) {
    repository.findFirstByJobTypeAndStatus(jobType, CollectStatus.RUNNING).ifPresent(running -> {
      throw new CollectAlreadyRunningException(jobType, running.getRunId());
    });
    StockCollectRun run = StockCollectRun.builder()
        .jobType(jobType)
        .triggerType(triggerType)
        .targetDate(targetDate)
        .rangeStart(rangeStart)
        .rangeEnd(rangeEnd)
        .metadataJson(metadata)
        .build();
    return repository.saveAndFlush(run);
  }

  /**
   * 잡의 RUNNING run id. 경합으로 제약 위반이 난 뒤 409 응답에 실을 id 를 새 트랜잭션에서 찾는다.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<Long> findRunningId(CollectJobType jobType) {
    return repository.findFirstByJobTypeAndStatus(jobType, CollectStatus.RUNNING).map(StockCollectRun::getRunId);
  }

  /**
   * 종료 상태로 전환한다. 이미 CANCELED 등 종료 상태면 덮어쓰지 않는다(취소 보호).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void finish(Long runId, CollectStatus terminalStatus, String errorMessage) {
    StockCollectRun run = repository.findById(runId).orElseThrow(() -> notFound(runId));
    if (!run.isRunning()) {
      log.info("run 이 이미 종료 상태라 finish 를 건너뜁니다: runId={}, status={}", runId, run.getStatus());
      return;
    }
    run.finish(terminalStatus, errorMessage);
  }

  /**
   * 종료 상태와 최종 메타데이터를 한 트랜잭션으로 기록한다. RUNNING 이면 terminalStatus 로 닫고, 이미 종료(관리자 취소 등)면 상태는 두고
   * 메타데이터만 바꾼다. 상태와 메타를 따로 커밋하면 그 사이에 읽는 쪽(advisor 게이트가 DAILY steps 를 본다)이 메타 없는 SUCCESS 를 보거나,
   * 메타 저장이 먼저 실패해 상태가 RUNNING 으로 남는다(2026-12 이전 순서). 실패 시 오케스트레이터가 메타 없이 {@link #finish} 로 재시도한다.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void close(Long runId, CollectStatus terminalStatus, String errorMessage, Map<String, Object> metadata) {
    StockCollectRun run = repository.findById(runId).orElseThrow(() -> notFound(runId));
    if (run.isRunning()) {
      run.finish(terminalStatus, errorMessage);
    } else {
      log.info("run 이 이미 종료 상태라 메타데이터만 갱신합니다: runId={}, status={}", runId, run.getStatus());
    }
    run.updateMetadata(metadata);
  }

  /**
   * 카운터를 누적한다. 백필 루프가 종목마다 호출하므로 원자적 UPDATE 로 처리한다.
   * <p>{@link CollectExecution#flush()} 가 프록시를 거쳐 직접 부르는 유일한 진입점이다. drain/restore 는 호출자가
   * 트랜잭션 밖에서 책임지고, 여기는 {@code @Modifying} 벌크 UPDATE 에 필요한 트랜잭션 경계만 제공한다.
   * 0 단락은 방어용이다 (실제 단락은 flush 쪽에서 트랜잭션을 열기 전에 한다).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void addCounters(Long runId, long rows, long apiCalls, long apiFails) {
    if (rows == 0 && apiCalls == 0 && apiFails == 0) {
      return;
    }
    repository.addCounters(runId, rows, apiCalls, apiFails, Instant.now());
  }

  /**
   * 부가 정보를 갱신한다.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void updateMetadata(Long runId, Map<String, Object> metadata) {
    repository.findById(runId).ifPresent(run -> run.updateMetadata(metadata));
  }

  /**
   * 협조적 취소를 요청한다. 잡 루프가 종목 경계마다 {@link #isCancelRequested} 를 폴링해 스스로 빠져나온다.
   *
   * @return RUNNING 이어서 CANCELED 로 바꿨으면 true
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean requestCancel(Long runId) {
    StockCollectRun run = repository.findById(runId).orElseThrow(() -> notFound(runId));
    if (!run.isRunning()) {
      return false;
    }
    run.finish(CollectStatus.CANCELED, "관리자 취소 요청");
    return true;
  }

  /**
   * 취소가 요청되었는지 확인한다 (새 트랜잭션으로 최신 값을 읽는다).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public boolean isCancelRequested(Long runId) {
    return repository.findById(runId)
        .map(run -> run.getStatus() == CollectStatus.CANCELED)
        .orElse(false);
  }

  /**
   * 기동 시 RUNNING run 을 FAILED 로 정리하고 정리한 run 목록을 돌려준다 (프로세스 강제 종료 복구). olderThan 이 0 이면 전부 정리한다.
   * 목록은 호출자가 잡 유형·기준일을 알림에 싣는 데 쓴다(2026-12 이전엔 건수만 돌려줘 무엇이 끊겼는지 로그로도 알 수 없었다).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<StockCollectRun> reconcileStaleRuns(Duration olderThan) {
    String message = olderThan.isZero()
        ? "재기동으로 중단된 실행 (기동 시 RUNNING 전부 정리, 체크포인트로 재개 가능)"
        : "기동 시 stale RUNNING 정리 (" + olderThan + " 초과)";
    // olderThan=0 이면 started_at < now 로 전부 잡힌다 (시계 오차 대비 1초 여유)
    Instant before = Instant.now().minus(olderThan).plusSeconds(olderThan.isZero() ? 1 : 0);
    List<StockCollectRun> stale = repository.findAllByStatusAndStartedAtBeforeOrderByRunId(CollectStatus.RUNNING, before);
    stale.forEach(run -> run.finish(CollectStatus.FAILED, message));
    return stale;
  }

  /**
   * 관리자 화면 run 목록 검색. 조건은 전부 선택이며 null 인 조건은 Predicate 를 만들지 않는다
   * (JPQL {@code :p IS NULL OR …} 은 {@code @Convert} enum 컬럼에서 PG 만 바인딩 타입을 거부해 H2 테스트가 못 잡는 결함이 된다).
   * 기간은 {@code startedAt} 기준 KST 날짜 경계 {@code [from 00:00, to+1일 00:00)} 이고, 최신순 {@code limit} 건이다.
   * 같은 시각에 시작한 run 은 runId 내림차순으로 순서를 고정한다(페이지 어댑터가 결정적이어야 한다).
   */
  @Transactional(readOnly = true)
  public List<StockCollectRun> search(CollectJobType jobType, CollectStatus status, LocalDate from, LocalDate to, int limit) {
    Specification<StockCollectRun> spec = (root, query, cb) -> {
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
   * KST 날짜의 00:00 을 Instant 로 바꾼다 (DB·JVM 은 UTC 지만 운영자가 보는 날짜 경계는 KST).
   */
  private static Instant startOfDayKst(LocalDate date) {
    return date.atStartOfDay(MarketClock.KST).toInstant();
  }

  @Transactional(readOnly = true)
  public StockCollectRun get(Long runId) {
    return repository.findById(runId).orElseThrow(() -> notFound(runId));
  }

  private NoSuchElementException notFound(Long runId) {
    return new NoSuchElementException("수집 run 을 찾을 수 없습니다: runId=" + runId);
  }
}
