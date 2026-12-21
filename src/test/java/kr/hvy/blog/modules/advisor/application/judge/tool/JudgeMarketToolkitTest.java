package kr.hvy.blog.modules.advisor.application.judge.tool;

import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.BASE;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기업행사 응답 항목 — 단위·뜻이 확정된 유형만 이름 붙은 수치를 싣고, 감자·합병분할 비율과 주식배당률은 싣지 않는다(DB 없이 매핑만).
 */
class JudgeMarketToolkitTest {

  private static Map<String, Object> event(String type, String before, String after, String cash) {
    return JudgeMarketToolkit.event(new JudgeMarketToolkit.EventRow("005930", BASE.plusDays(5), type, before == null ? null : new BigDecimal(before),
        after == null ? null : new BigDecimal(after), cash == null ? null : new BigDecimal(cash), "KSD"), BASE);
  }

  @Test
  @DisplayName("유형별 수치: 유상(배정 주수·발행가)·무상(배정 주수)·액면(전후 액면가)·추가상장(주식수·발행가)·배당(주당 배당금), 감자·합병분할은 일정만")
  void 유형별_수치() {
    assertThat(event("RIGHTS_ISSUE", null, "0.25", "12000")).containsEntry("newSharesPerShare", 0.25).containsEntry("issuePrice", 12000L)
        .containsEntry("daysAhead", 5L).containsEntry("typeName", "유상증자");
    assertThat(event("BONUS_ISSUE", null, "1", null)).containsEntry("newSharesPerShare", 1.0).doesNotContainKey("issuePrice");
    assertThat(event("SPLIT", "5000", "100", null)).containsEntry("faceValueBefore", 5000L).containsEntry("faceValueAfter", 100L);
    assertThat(event("LISTING", null, "1500000", "8000")).containsEntry("listedShares", 1_500_000L).containsEntry("issuePrice", 8000L);
    assertThat(event("DIVIDEND", null, "0.02", "361")).containsEntry("cashPerShare", 361L).doesNotContainKeys("newSharesPerShare", "ratioAfter");
    assertThat(event("CAPITAL_REDUCTION", null, "50", null)).containsOnlyKeys("type", "typeName", "effectiveDate", "daysAhead", "source");
    assertThat(event("MERGER_SPLIT", null, "1.5", null)).containsOnlyKeys("type", "typeName", "effectiveDate", "daysAhead", "source");
  }
}
