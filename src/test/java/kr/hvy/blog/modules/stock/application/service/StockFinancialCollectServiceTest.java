package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.FinancialKind;
import kr.hvy.blog.modules.stock.client.KisApiException;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.blog.modules.stock.domain.model.FinancialRow;
import kr.hvy.blog.modules.stock.repository.jdbc.StockFinancialWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 재무 수집 1종목: 마스터 결산월이 연간 행 필터로 전달된다(KIS 연간 응답 끝의 진행 중 회계연도 중간기간 제외, 2026-10-16).
 */
class StockFinancialCollectServiceTest {

  private final KisMarketDataPort port = mock(KisMarketDataPort.class);
  private final StockFinancialWriter writer = mock(StockFinancialWriter.class);
  private final StockFinancialCollectService service = new StockFinancialCollectService(port, writer,
      mock(TargetResolver.class), mock(ConcurrentTargetRunner.class), mock(CollectCheckpointService.class));

  @Test
  @DisplayName("연간은 결산월(12) 행만 저장하고 분기는 202606 을 그대로 저장한다")
  @SuppressWarnings("unchecked")
  void collectOnePassesSettleMonth() {
    List<Map<String, String>> periods = List.of(
        Map.of("stac_yymm", "202512", "sale_account", "3336059"),
        Map.of("stac_yymm", "202606", "sale_account", "3053729"));
    when(port.fetchFinancial(any(FinancialKind.class), anyString(), anyBoolean(), any())).thenReturn(List.of());
    when(port.fetchFinancial(eq(FinancialKind.values()[0]), eq("005930"), anyBoolean(), any())).thenReturn(periods);

    service.collectOne(mock(CollectExecution.class), "005930", "12");

    ArgumentCaptor<List<FinancialRow>> rows = ArgumentCaptor.forClass(List.class);
    verify(writer, times(2)).apply(eq("005930"), rows.capture());
    assertThat(rows.getAllValues().get(0)).extracting(FinancialRow::fiscalPeriod, FinancialRow::periodType)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("202512", FinancialRow.PERIOD_ANNUAL));
    assertThat(rows.getAllValues().get(1)).extracting(FinancialRow::fiscalPeriod)
        .containsExactly("202512", "202606");
  }

  @Test
  @DisplayName("주간 재조회: KIS 가 전 종목을 같은 업무 오류로 거절하면 끝까지 두드리지 않고 단계를 중단한다 — 2026-11-29 run=430 재현")
  void collectAllAbortsWhenApiRejectsEveryTicker() {
    StockFinancialCollectService real = new StockFinancialCollectService(port, writer, mock(TargetResolver.class),
        new ConcurrentTargetRunner(new KisProperties()), mock(CollectCheckpointService.class));
    when(port.fetchFinancial(any(FinancialKind.class), anyString(), anyBoolean(), any()))
        .thenThrow(new KisApiException("FHKST66430200", 200, "1", "OPSQ0001", false, "KIS 업무 오류: OPSQ0001 호출 전처리 오류 입니다.", null));
    List<String> tickers = IntStream.range(0, 500).mapToObj(i -> String.format("%06d", i)).toList();
    CollectExecution execution = execution();

    assertThatThrownBy(() -> real.collectAll(execution, tickers))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("OPSQ0001")
        .hasMessageContaining("미처리");

    // 임계(20) + 그 순간 진행 중이던 동시 실행분까지만 호출된다
    assertThat(execution.failureCount()).isGreaterThanOrEqualTo(SystemicFailureGuard.DEFAULT_THRESHOLD).isLessThan(100);
    assertThat(execution.processedCount()).isZero();
    verify(writer, never()).apply(anyString(), any());
  }

  @Test
  @DisplayName("주간 재조회: 일부 종목만 실패하면 중단하지 않고 전 종목을 처리한다")
  void collectAllKeepsGoingOnPerTickerFailures() {
    StockFinancialCollectService real = new StockFinancialCollectService(port, writer, mock(TargetResolver.class),
        new ConcurrentTargetRunner(new KisProperties()), mock(CollectCheckpointService.class));
    when(port.fetchFinancial(any(FinancialKind.class), anyString(), anyBoolean(), any())).thenReturn(List.of());
    when(port.fetchFinancial(any(FinancialKind.class), eq("000007"), anyBoolean(), any()))
        .thenThrow(new KisApiException("FHKST66430200", 200, "1", "OPSQ0001", false, "KIS 업무 오류", null));
    List<String> tickers = IntStream.range(0, 100).mapToObj(i -> String.format("%06d", i)).toList();
    CollectExecution execution = execution();

    real.collectAll(execution, tickers);

    assertThat(execution.failureCount()).isEqualTo(1);
    assertThat(execution.processedCount()).isEqualTo(99);
  }

  private static CollectExecution execution() {
    StockCollectRun run = StockCollectRun.builder().runId(430L).jobType(CollectJobType.WEEKLY)
        .triggerType(TriggerType.SCHEDULER).build();
    return new CollectExecution(run, BackfillRequest.empty(), mock(CollectRunService.class));
  }
}
