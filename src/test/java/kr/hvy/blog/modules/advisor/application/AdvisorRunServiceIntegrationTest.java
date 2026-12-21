package kr.hvy.blog.modules.advisor.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import kr.hvy.blog.common.AbstractTestContainers;
import kr.hvy.blog.modules.advisor.application.service.AdvisorGateService;
import kr.hvy.blog.modules.advisor.application.service.AdvisorRunService;
import kr.hvy.blog.modules.advisor.client.openai.OpenAiResponsesClient;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.repository.AdvisorRunRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * run 상태 전이의 조건부 UPDATE(2026-12-21)를 실제 JPA·DB(H2)로 고정한다: 종료·취소는 RUNNING 일 때만, 메타·사용량 갱신은 상태 컬럼을 건드리지 않는다.
 * <p>
 * 예전에는 엔티티를 읽어 고치는 dirty-check 라 전 컬럼 UPDATE 가 그 사이 커밋된 CANCELED 를 RUNNING 으로 되돌릴 수 있었다. 메타 컬럼은 JSON 이라
 * JPQL 파라미터가 JSON 타입으로 바인딩되는지도 여기서 본다(문자열로 바인딩되면 읽을 때 Map 으로 돌아오지 않는다).
 * 컨텍스트는 AdvisorAdminGateIntegrationTest 와 같은 구성으로 띄워 캐시를 재사용한다.
 */
@SpringBootTest(properties = {"advisor.enabled=true", "spring.ai.openai.api-key=test-key"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdvisorRunServiceIntegrationTest extends AbstractTestContainers {

  @Autowired
  private AdvisorRunService runService;

  @Autowired
  private AdvisorRunRepository repository;

  /** OpenAI 는 호출하지 않는다 — AdvisorAdminGateIntegrationTest 와 같은 목 구성(컨텍스트 캐시 공유) */
  @MockitoBean
  private OpenAiResponsesClient responsesClient;

  @MockitoBean
  private AdvisorGateService gate;

  @BeforeEach
  void setUp() {
    repository.deleteAllInBatch();
  }

  @Test
  @DisplayName("finish 는 RUNNING 일 때만 닫는다 — 이미 CANCELED 인 run 은 종료로 덮지 않고 false")
  void finishOnlyClosesRunning() {
    Long running = runService.start(AdvisorJobType.ADVISE, AdvisorTriggerType.API, LocalDate.of(2026, 12, 18), Map.of("baseDate", "2026-12-18")).getRunId();
    assertThat(runService.finish(running, AdvisorStatus.SUCCESS, "x".repeat(5000))).isTrue();
    AdvisorRun closed = repository.findById(running).orElseThrow();
    assertThat(closed.getStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(closed.getFinishedAt()).isNotNull();
    assertThat(closed.getDurationMs()).isNotNull().isGreaterThanOrEqualTo(0L);
    assertThat(closed.getErrorMessage()).as("컬럼 상한으로 자른다").hasSize(4000);
    assertThat(runService.finish(running, AdvisorStatus.FAILED, "두 번째")).as("이미 종료").isFalse();
    assertThat(repository.findById(running).orElseThrow().getStatus()).isEqualTo(AdvisorStatus.SUCCESS);

    Long canceled = runService.start(AdvisorJobType.ADVISE, AdvisorTriggerType.API, LocalDate.of(2026, 12, 18), Map.of()).getRunId();
    assertThat(runService.requestCancel(canceled)).isTrue();
    assertThat(runService.finish(canceled, AdvisorStatus.SUCCESS, null)).as("취소가 먼저 닫았다").isFalse();
    assertThat(repository.findById(canceled).orElseThrow().getStatus()).isEqualTo(AdvisorStatus.CANCELED);
    assertThat(runService.requestCancel(canceled)).as("이미 종료된 run 은 다시 취소하지 않는다").isFalse();
  }

  @Test
  @DisplayName("회귀: 메타·사용량 저장은 상태를 건드리지 않아 CANCELED 를 RUNNING 으로 되돌리지 않는다 — 취소된 run 도 본문이 남기는 메타·사용량은 받는다")
  void progressWritesNeverReviveCanceledRun() {
    Long runId = runService.start(AdvisorJobType.WEEKLY_REVIEW, AdvisorTriggerType.API, LocalDate.of(2026, 12, 20), Map.of("baseDate", "2026-12-20")).getRunId();
    runService.updateMetadata(runId, Map.of("baseDate", "2026-12-20", "steps", java.util.List.of(Map.of("step", "SCORE", "status", "OK"))));
    assertThat(repository.findById(runId).orElseThrow().getMetadataJson()).as("JSON 파라미터가 Map 으로 되읽힌다")
        .containsEntry("baseDate", "2026-12-20").containsKey("steps");

    assertThat(runService.requestCancel(runId)).isTrue();
    runService.updateMetadata(runId, Map.of("baseDate", "2026-12-20", "canceledAt", "IC"));
    runService.recordUsage(runId, "claude-x", "advice-v11", 2, 1000, 200, 50, 10, new BigDecimal("0.123456"));

    AdvisorRun after = repository.findById(runId).orElseThrow();
    assertThat(after.getStatus()).as("진행 저장이 취소를 되돌리지 않는다").isEqualTo(AdvisorStatus.CANCELED);
    assertThat(after.getMetadataJson()).containsEntry("canceledAt", "IC");
    assertThat(after.getModel()).isEqualTo("claude-x");
    assertThat(after.getLlmCalls()).isEqualTo(2);
    assertThat(after.getCostUsd()).isEqualByComparingTo("0.123456");
    assertThat(runService.findRunningId(AdvisorJobType.WEEKLY_REVIEW)).as("RUNNING 없음 — 같은 잡을 다시 시작할 수 있다").isEmpty();
  }

  @Test
  @DisplayName("종료된(SUCCESS) run 의 메타·사용량은 덮지 않는다")
  void closedRunIgnoresProgressWrites() {
    Long runId = runService.start(AdvisorJobType.INTRADAY, AdvisorTriggerType.SCHEDULER, LocalDate.of(2026, 12, 18), Map.of("baseDate", "2026-12-18"))
        .getRunId();
    runService.finish(runId, AdvisorStatus.SUCCESS, null);
    runService.updateMetadata(runId, Map.of("late", true));
    runService.recordUsage(runId, "late-model", "v", 9, 9, 9, 9, 9, BigDecimal.ONE);

    AdvisorRun after = repository.findById(runId).orElseThrow();
    assertThat(after.getMetadataJson()).doesNotContainKey("late");
    assertThat(after.getModel()).isNull();
    assertThat(after.getLlmCalls()).isZero();
  }
}
