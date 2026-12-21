package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 정합성 검증의 행 수 비교 — 활성 종목 수와 당일 일봉 수는 같은 모집단(거래정지 제외)에서 세야 한다.
 */
class CollectValidationServiceTest {

  private static final LocalDate DATE = LocalDate.of(2026, 11, 18);

  private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
  private final CollectNotifier notifier = mock(CollectNotifier.class);
  private final CollectValidationService service = new CollectValidationService(jdbcTemplate, new KisProperties(), notifier);

  @Test
  @DisplayName("일봉 수도 거래정지를 빼고 세므로 정지 종목 수만큼 매일 어긋나지 않는다 — 2026-11 오탐(활성 2615 / 일봉 2722) 회귀")
  void priceCountExcludesSuspendedLikeActiveCount() {
    // 거래정지를 뺀 쿼리에만 값을 준다 — 필터가 빠지면 0 이 돌아와 차이가 100% 가 된다
    when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.contains("FROM tb_stock_master WHERE is_active = TRUE AND is_suspended = FALSE")) {
        return 2615;
      }
      if (sql.contains("p.trade_date = ? AND m.is_active = TRUE AND m.is_suspended = FALSE")) {
        return 2614;
      }
      return 0;
    });

    CollectValidationService.ValidationReport report = service.inspect(DATE);

    assertThat(report.activeCount()).isEqualTo(2615);
    assertThat(report.priceCount()).isEqualTo(2614);
    assertThat(report.rowCountWarning()).isFalse();
  }

  @Test
  @DisplayName("활성 종목이 있는데 당일 일봉이 0건이면 #hvy-error(error=true)로 알린다 — 2026-12 이전엔 priceCount>0 조건 때문에 이 경우만 빠졌다")
  void zeroPricesIsError() {
    when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      return sql.contains("FROM tb_stock_master WHERE is_active = TRUE") ? 2615 : 0;
    });
    StockCollectRun run = StockCollectRun.builder().runId(1L).jobType(CollectJobType.DAILY).triggerType(TriggerType.SCHEDULER).build();
    CollectExecution execution = new CollectExecution(run, BackfillRequest.empty(), mock(CollectRunService.class));

    CollectValidationService.ValidationReport report = service.validate(execution, DATE);

    assertThat(report.noPrices()).isTrue();
    verify(notifier).notifyText(contains("한 건도 없습니다"), eq(true));
  }

  @Test
  @DisplayName("결측 쿼리도 행 수 비교와 같은 증권그룹 모집단(ST)으로 센다")
  @SuppressWarnings("unchecked")
  void missingQueryUsesSameSecurityGroups() {
    service.inspect(DATE);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate, atLeastOnce()).query(sql.capture(), any(RowMapper.class), any(Object[].class));
    assertThat(sql.getAllValues()).filteredOn(q -> q.contains("NOT EXISTS (SELECT 1 FROM tb_stock_daily_price q"))
        .singleElement().asString().contains("m.security_group IN ('ST')");
  }
}
