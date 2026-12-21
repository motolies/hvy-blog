package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.repository.jdbc.SignalIcWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

/**
 * IC 월 청크 분할 규칙(순수). IC_BACKFILL 과 증분이 같은 헬퍼를 쓰므로 경계가 여기서 고정된다.
 * 청크 실패 시 그 지점에서 멈추는 규칙(뒤 청크 미실행 — 증분이 실패 구간부터 다시 시작하도록)도 여기서 고정한다.
 */
class SignalIcChunkTest {

  @Test
  @DisplayName("월 중간 시작: 다음 달 같은 날 전날까지가 한 청크, 마지막은 to 로 절단")
  void midMonthStart() {
    List<LocalDate[]> chunks = SignalIcService.monthlyChunks(LocalDate.of(2026, 1, 15), LocalDate.of(2026, 3, 20));
    assertThat(chunks).hasSize(3);
    assertThat(chunks.get(0)).containsExactly(LocalDate.of(2026, 1, 15), LocalDate.of(2026, 2, 14));
    assertThat(chunks.get(1)).containsExactly(LocalDate.of(2026, 2, 15), LocalDate.of(2026, 3, 14));
    assertThat(chunks.get(2)).containsExactly(LocalDate.of(2026, 3, 15), LocalDate.of(2026, 3, 20));
  }

  @Test
  @DisplayName("월말 시작: java.time 의 plusMonths 절단 규칙을 따른다 (1/31 → 2/27 까지)")
  void monthEndStartFollowsJavaTimeClamp() {
    List<LocalDate[]> chunks = SignalIcService.monthlyChunks(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 3, 5));
    assertThat(chunks.get(0)).containsExactly(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 27));
    assertThat(chunks.get(1)).containsExactly(LocalDate.of(2026, 2, 28), LocalDate.of(2026, 3, 5));
    assertThat(chunks).hasSize(2);
  }

  @Test
  @DisplayName("하루짜리 범위는 청크 1개, from > to 는 빈 목록")
  void singleDayAndEmpty() {
    LocalDate d = LocalDate.of(2026, 9, 4);
    assertThat(SignalIcService.monthlyChunks(d, d)).hasSize(1);
    assertThat(SignalIcService.monthlyChunks(d, d).getFirst()).containsExactly(d, d);
    assertThat(SignalIcService.monthlyChunks(d.plusDays(1), d)).isEmpty();
  }

  @Test
  @DisplayName("청크 단계 이름은 시작일의 연-월")
  void chunkLabel() {
    assertThat(SignalIcService.chunkLabel(LocalDate.of(2026, 8, 30))).isEqualTo("IC:2026-08");
    assertThat(SignalIcService.chunkLabel(LocalDate.of(2020, 1, 1))).isEqualTo("IC:2020-01");
  }

  @Test
  @DisplayName("청크가 실패하면(AdvisorSteps 격리 → false) 그 지점에서 멈추고 뒤 청크는 실행하지 않는다 — 실패 청크 시작일을 돌려주고 run 은 PARTIAL")
  @SuppressWarnings("unchecked")
  void stopsAtFailedChunk() {
    LocalDate failFrom = LocalDate.of(2026, 2, 15);
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    when(jdbc.query(anyString(), ArgumentMatchers.<Map<String, ?>>argThat(p -> p != null && failFrom.equals(p.get("from"))), any(RowMapper.class)))
        .thenThrow(new IllegalStateException("IC SQL boom"));
    AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
    SignalIcService service = new SignalIcService(jdbc, mock(SignalIcWriter.class), mock(WeightSetRepository.class), properties);
    AdvisorExecution execution = new AdvisorExecution(AdvisorRun.builder().runId(9L).jobType(AdvisorJobType.IC_BACKFILL)
        .triggerType(AdvisorTriggerType.API).build(), LocalDate.of(2026, 4, 20), properties);

    SignalIcService.ChunkedResult result = service.computeChunked(5, LocalDate.of(2026, 1, 15), LocalDate.of(2026, 4, 20),
        new AdvisorSteps(execution)::run);

    assertThat(execution.steps()).extracting(AdvisorExecution.StepResult::name, AdvisorExecution.StepResult::status).containsExactly(
        org.assertj.core.groups.Tuple.tuple("IC:2026-01", "OK"), org.assertj.core.groups.Tuple.tuple("IC:2026-02", "FAILED"));
    assertThat(result.failed()).isTrue();
    assertThat(result.failedFrom()).isEqualTo(failFrom);
    assertThat(result.chunks()).as("실패 청크까지 2개만 실행 (3·4월 청크 미실행)").isEqualTo(2);
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);

    // 증분 결과는 실패 구간을 경고·메타로 남긴다
    SignalIcService.IncrementalResult incremental = new SignalIcService.IncrementalResult(LocalDate.of(2026, 1, 15), LocalDate.of(2026, 4, 20), null,
        result.rows(), result.chunks(), 5, result.failedFrom());
    incremental.record(execution);
    assertThat(execution.metadata("icFailedFrom")).isEqualTo("2026-02-15");
    assertThat(execution.warnings()).anyMatch(w -> w.contains("IC 청크 실패") && w.contains("2026-02-15"));

    // 실패가 없으면 끝까지 돌고 failedFrom 은 없다
    SignalIcService.ChunkedResult ok = service.computeChunked(5, LocalDate.of(2026, 3, 15), LocalDate.of(2026, 4, 20), (name, body) -> {
      body.run();
      return true;
    });
    assertThat(ok.failed()).isFalse();
    assertThat(ok.chunks()).isEqualTo(2);
    assertThat(new SignalIcService.IncrementalResult(null, null, null, 0, 0, 5).incomplete()).as("기존 6인자 생성은 실패 없음").isFalse();
  }
}
