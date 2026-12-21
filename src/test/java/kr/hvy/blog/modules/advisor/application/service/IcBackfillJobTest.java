package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * IC_BACKFILL: 청크가 실패해 IC 창에 구멍이 나면 그 호라이즌의 가중치 세트를 만들지도 활성화하지도 않는다.
 */
class IcBackfillJobTest {

  private static final LocalDate END = LocalDate.of(2026, 9, 4);

  private final SignalIcService icService = mock(SignalIcService.class);
  private final WeightSetRepository weightSets = mock(WeightSetRepository.class);
  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final IcBackfillJob job = new IcBackfillJob(icService, weightSets, properties);

  @Test
  @DisplayName("청크 실패가 있으면 가중치 세트 생성·활성화를 생략하고 재실행 안내를 경고로 남긴다")
  void skipsWeightSetWhenChunkFailed() {
    when(icService.latestScorableDate(anyInt())).thenReturn(Optional.of(END));
    when(icService.computeChunked(eq(5), any(), eq(END), any())).thenReturn(new SignalIcService.ChunkedResult(120, 3, LocalDate.of(2026, 3, 1)));
    AdvisorExecution execution = execution();

    job.execute(execution);

    verify(icService, never()).proposeWeightSet(anyInt(), any(), any(), any());
    verify(weightSets, never()).insert(any(), anyBoolean());
    assertThat(execution.metadata("icFailedFrom")).isEqualTo("2026-03-01");
    assertThat(execution.metadata("weightSetId")).isNull();
    assertThat(execution.warnings()).anyMatch(w -> w.contains("가중치 세트 생성·활성화 생략") && w.contains("baseDate=2026-03-01&horizon=5"));
    assertThat(execution.isSkipped()).isFalse();
  }

  @Test
  @DisplayName("청크가 모두 성공하면 지금처럼 BACKFILL 세트를 만들어 활성화한다")
  void activatesWeightSetWhenAllChunksSucceed() {
    when(icService.latestScorableDate(anyInt())).thenReturn(Optional.of(END));
    when(icService.computeChunked(eq(5), any(), eq(END), any())).thenReturn(new SignalIcService.ChunkedResult(120, 3, null));
    WeightSet proposed = WeightSet.builder().asOf(END).horizonDays(5).weights(List.of()).source(WeightSetSource.BACKFILL).build();
    when(icService.proposeWeightSet(eq(5), eq(END), eq(WeightSetSource.BACKFILL), any())).thenReturn(Optional.of(proposed));
    when(weightSets.insert(proposed, true)).thenReturn(77L);
    AdvisorExecution execution = execution();

    job.execute(execution);

    verify(weightSets).insert(proposed, true);
    assertThat(execution.metadata("weightSetId")).isEqualTo(77L);
    assertThat(execution.metadata("icFailedFrom")).isNull();
  }

  /** horizon=5 하나만 백필하는 실행 컨텍스트 */
  private AdvisorExecution execution() {
    AdvisorRun run = AdvisorRun.builder().runId(11L).jobType(AdvisorJobType.IC_BACKFILL).triggerType(AdvisorTriggerType.API).baseDate(END).build();
    AdvisorExecution execution = new AdvisorExecution(run, END, properties);
    execution.putMetadata(IcBackfillJob.HORIZON_METADATA, 5);
    return execution;
  }
}
