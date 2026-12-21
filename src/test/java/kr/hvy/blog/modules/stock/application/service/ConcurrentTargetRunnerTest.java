package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 종목 병렬 실행기: task 가 잡지 못하고 새어 나온 예외(Error 포함)도 그 종목의 실패로 집계한다(2026-12 이전엔 로그만 남았다).
 */
class ConcurrentTargetRunnerTest {

  private final ConcurrentTargetRunner runner = new ConcurrentTargetRunner(new KisProperties());

  @Test
  @DisplayName("task 밖으로 새어 나온 예외는 대상별 실패로 기록되고 나머지 대상은 계속 처리된다")
  void escapedExceptionIsCountedAsFailure() {
    StockCollectRun run = StockCollectRun.builder().runId(5L).jobType(CollectJobType.VALUATION).triggerType(TriggerType.API).build();
    CollectExecution execution = new CollectExecution(run, BackfillRequest.empty(), mock(CollectRunService.class));
    AtomicInteger done = new AtomicInteger();

    runner.run(execution, List.of("005930", "000660", "035420"), ticker -> {
      if ("000660".equals(ticker)) {
        throw new IllegalStateException("매핑 버그");
      }
      if ("035420".equals(ticker)) {
        throw new AssertionError("불변식 위반");
      }
      done.incrementAndGet();
    });

    assertThat(done.get()).isEqualTo(1);
    assertThat(execution.failures()).extracting(CollectExecution.CollectFailure::target)
        .containsExactlyInAnyOrder("000660", "035420");
    assertThat(execution.failures()).extracting(CollectExecution.CollectFailure::message)
        .anyMatch(m -> m.contains("매핑 버그")).anyMatch(m -> m.contains("불변식 위반"));
  }
}
