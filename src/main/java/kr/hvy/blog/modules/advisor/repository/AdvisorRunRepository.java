package kr.hvy.blog.modules.advisor.repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * advisor run 저장소. 관리자 목록 필터는 StockCollectRunRepository 와 같은 이유로 {@link JpaSpecificationExecutor} 를 쓴다(2026-09-20).
 */
public interface AdvisorRunRepository extends JpaRepository<AdvisorRun, Long>, JpaSpecificationExecutor<AdvisorRun> {

  Optional<AdvisorRun> findFirstByJobTypeAndStatus(AdvisorJobType jobType, AdvisorStatus status);

  Optional<AdvisorRun> findFirstByJobTypeAndBaseDateAndStatusInOrderByStartedAtDesc(AdvisorJobType jobType, LocalDate baseDate,
      List<AdvisorStatus> statuses);

  /**
   * 지정 시각 이후 시작한 잡 run 수(제외 상태 뺌) — 채팅 수시 판단의 일 상한 판정용.
   */
  long countByJobTypeAndStatusNotAndStartedAtGreaterThanEqual(AdvisorJobType jobType, AdvisorStatus excluded, Instant since);

  /**
   * RUNNING 인 run 만 종료 상태로 바꾼다(조건부 UPDATE, 2026-12-21). 엔티티 dirty-check 는 전 컬럼을 다시 써서 그 사이에 커밋된 취소(CANCELED)나
   * 종료를 읽어 둔 RUNNING 으로 되돌릴 수 있다 — 상태 조건을 WHERE 에 두어 먼저 닫힌 쪽이 이긴다.
   *
   * @return 바뀐 행 수(0 이면 이미 종료 상태)
   */
  @Modifying(clearAutomatically = true)
  @Query("UPDATE AdvisorRun r "
      + "SET r.status = :terminal, r.finishedAt = :now, r.durationMs = :durationMs, r.errorMessage = :message, r.updated.at = :now "
      + "WHERE r.runId = :runId AND r.status = :running")
  int finishIfRunning(@Param("runId") Long runId, @Param("running") AdvisorStatus running, @Param("terminal") AdvisorStatus terminal,
      @Param("now") Instant now, @Param("durationMs") Long durationMs, @Param("message") String message);

  /**
   * 진행 메타만 갱신한다(상태 컬럼은 건드리지 않는다). 대상은 RUNNING 과 CANCELED — 취소된 run 도 본문이 빠져나오며 남기는 단계·사용량 메타는 받아야 한다
   * (취소 흐름의 기존 의도). 종료된 SUCCESS·PARTIAL·FAILED·SKIPPED run 은 덮지 않는다.
   *
   * @return 바뀐 행 수
   */
  @Modifying(clearAutomatically = true)
  @Query("UPDATE AdvisorRun r SET r.metadataJson = :metadata, r.updated.at = :now WHERE r.runId = :runId AND r.status IN :writable")
  int updateMetadataIfOpen(@Param("runId") Long runId, @Param("writable") List<AdvisorStatus> writable, @Param("metadata") Map<String, Object> metadata,
      @Param("now") Instant now);

  /**
   * LLM 사용량만 갱신한다(상태 컬럼은 건드리지 않는다). 대상은 {@link #updateMetadataIfOpen} 과 같다.
   *
   * @return 바뀐 행 수
   */
  @Modifying(clearAutomatically = true)
  @Query("UPDATE AdvisorRun r SET r.model = :model, r.promptVersion = :promptVersion, r.llmCalls = :llmCalls, r.promptTokens = :promptTokens, "
      + "r.completionTokens = :completionTokens, r.reasoningTokens = :reasoningTokens, r.cachedTokens = :cachedTokens, r.costUsd = :costUsd, "
      + "r.updated.at = :now WHERE r.runId = :runId AND r.status IN :writable")
  int recordUsageIfOpen(@Param("runId") Long runId, @Param("writable") List<AdvisorStatus> writable, @Param("model") String model,
      @Param("promptVersion") String promptVersion, @Param("llmCalls") int llmCalls, @Param("promptTokens") int promptTokens,
      @Param("completionTokens") int completionTokens, @Param("reasoningTokens") int reasoningTokens, @Param("cachedTokens") int cachedTokens,
      @Param("costUsd") BigDecimal costUsd, @Param("now") Instant now);

  /**
   * 오래 RUNNING 으로 남은 run 을 FAILED 로 일괄 정리한다 (프로세스 강제 종료 복구).
   */
  @Modifying
  @Query("UPDATE AdvisorRun r "
      + "SET r.status = :failed, r.finishedAt = :now, r.errorMessage = :message, r.updated.at = :now "
      + "WHERE r.status = :running AND r.startedAt < :before")
  int reconcileStale(@Param("running") AdvisorStatus running, @Param("failed") AdvisorStatus failed,
      @Param("before") Instant before, @Param("now") Instant now, @Param("message") String message);
}
