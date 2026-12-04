package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import kr.hvy.blog.modules.stock.client.KisProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 정합성 검증의 행 수 비교 — 활성 종목 수와 당일 일봉 수는 같은 모집단(거래정지 제외)에서 세야 한다.
 */
class CollectValidationServiceTest {

  private static final LocalDate DATE = LocalDate.of(2026, 11, 18);

  private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
  private final CollectValidationService service = new CollectValidationService(jdbcTemplate, new KisProperties(),
      mock(CollectNotifier.class));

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
}
