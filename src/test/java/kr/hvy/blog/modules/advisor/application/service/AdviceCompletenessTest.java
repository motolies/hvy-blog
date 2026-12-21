package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.InvalidationType;
import kr.hvy.blog.modules.advisor.domain.code.MarketRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.code.TrendHorizon;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SectorCall;
import kr.hvy.blog.modules.advisor.domain.model.TrendOutlook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 빈 판단 판정 규칙을 고정한다: summary·rationale 20자, thesis 20자, risk 10자(앞뒤 공백 제거·null=0자), 0픽 관망은 summary·rationale 만,
 * 관망 전환은 픽·방향 콜을 비우고 summary 를 고정 문구로 바꾸며 stats 에 incomplete 를 남긴다.
 */
class AdviceCompletenessTest {

  private static final String SUMMARY = "반도체 주도의 위험 선호 국면에서 모멘텀 상위 종목을 매수한다";
  private static final String RATIONALE = "외국인 순매수와 반도체 업종 강세가 이어져 위험 선호가 우세하다";
  private static final String THESIS = "20일 모멘텀이 상위권이고 소속 섹터가 세 구간 모두 시장을 이겼다";
  private static final String RISK = "단기 과열 뒤 차익 실현 매물";

  @Test
  @DisplayName("모든 문장 필드가 하한 이상이면 완전(사유 없음)")
  void completeHasNoReasons() {
    AdviceGuard.Result result = result(SUMMARY, RATIONALE, List.of(pick("T00", THESIS, RISK), pick("T01", THESIS, RISK)));
    assertThat(AdviceCompleteness.reasons(result)).isEmpty();
  }

  @Test
  @DisplayName("summary 가 공백뿐이면 'summary' — 앞뒤 공백을 뺀 길이로 본다")
  void blankSummary() {
    assertThat(AdviceCompleteness.reasons(result("   \n ", RATIONALE, List.of(pick("T00", THESIS, RISK))))).containsExactly("summary");
  }

  @Test
  @DisplayName("한 글자('x') summary 도 빈 판단이다 — 운영에서 관측된 형태")
  void singleCharSummary() {
    assertThat(AdviceCompleteness.reasons(result("x", RATIONALE, List.of(pick("T00", THESIS, RISK))))).containsExactly("summary");
  }

  @Test
  @DisplayName("픽의 thesis 가 비면 'thesis:{ticker}', risk 가 10자 미만이면 'risk:{ticker}' — 정상 픽은 사유 없음")
  void blankThesisAndShortRisk() {
    AdviceGuard.Result result = result(SUMMARY, RATIONALE, List.of(pick("T00", THESIS, RISK), pick("T01", "", RISK), pick("T02", THESIS, "짧음")));
    assertThat(AdviceCompleteness.reasons(result)).containsExactly("thesis:T01", "risk:T02");
  }

  @Test
  @DisplayName("0픽 관망 응답은 summary·rationale 만 검사한다 — 둘이 채워져 있으면 정상 관망")
  void abstainChecksOnlySummaryAndRationale() {
    assertThat(AdviceCompleteness.reasons(result(SUMMARY, RATIONALE, List.of()))).isEmpty();
    assertThat(AdviceCompleteness.reasons(result(SUMMARY, "", List.of()))).containsExactly("rationale");
  }

  @Test
  @DisplayName("null 필드는 0자로 본다")
  void nullFieldsAreEmpty() {
    AdviceGuard.Result result = result(null, null, List.of(pick("T00", null, null)));
    assertThat(AdviceCompleteness.reasons(result)).containsExactly("summary", "rationale", "thesis:T00", "risk:T00");
  }

  @Test
  @DisplayName("관망 전환: 픽·방향 콜을 비우고 summary 를 고정 문구로 바꾸며, 원래 stats 는 보존한 채 incomplete·abstain 을 더한다")
  void abstainConvertsToZeroPickResult() {
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("originalPicks", 1);
    stats.put("removed", 0);
    AdviceGuard.Result original = new AdviceGuard.Result(MarketRegimeCode.RISK_ON, DirectionCall.UP, DirectionCall.DOWN, 0.70, "", sectors(),
        List.of(pick("T00", "", "")), "x", stats, 1, 0, outlooks());
    List<String> reasons = AdviceCompleteness.reasons(original);

    AdviceGuard.Result abstained = AdviceCompleteness.abstain(original, reasons, 2);

    assertThat(abstained.abstained()).isTrue();
    assertThat(abstained.picks()).isEmpty();
    assertThat(abstained.summary()).isEqualTo(AdviceCompleteness.ABSTAIN_SUMMARY);
    assertThat(abstained.kospiDir()).isNull();
    assertThat(abstained.kosdaqDir()).isNull();
    assertThat(abstained.regime()).as("국면 코드·pUp·섹터·추세 전망은 그대로").isEqualTo(MarketRegimeCode.RISK_ON);
    assertThat(abstained.pUp()).isEqualTo(0.70);
    assertThat(abstained.sectors()).isEqualTo(original.sectors());
    assertThat(abstained.outlooks()).isEqualTo(original.outlooks());
    assertThat(abstained.originalPicks()).isEqualTo(1);
    assertThat(abstained.stats()).containsEntry("originalPicks", 1).containsEntry("abstain", true)
        .containsEntry("incomplete", Map.of("attempts", 2, "reasons", List.of("summary", "rationale", "thesis:T00", "risk:T00")));
    assertThat(stats).as("원래 stats 는 바꾸지 않는다").doesNotContainKeys("incomplete", "abstain");
    assertThat(AdviceCompleteness.reasons(abstained)).as("고정 문구 summary 는 하한을 넘는다 — rationale 만 남는다").containsExactly("rationale");
  }

  private static AdviceGuard.Result result(String summary, String rationale, List<PickRow> picks) {
    return new AdviceGuard.Result(MarketRegimeCode.RISK_ON, DirectionCall.UP, DirectionCall.NEUTRAL, 0.70, rationale, sectors(), picks, summary,
        new LinkedHashMap<>(), picks.size(), 0, outlooks());
  }

  private static PickRow pick(String ticker, String thesis, String risk) {
    return PickRow.builder().ticker(ticker).direction(PickDirection.LONG).conviction(0.65).thesis(thesis).riskNote(risk).build();
  }

  private static List<SectorCall> sectors() {
    return List.of(new SectorCall("G2510", "반도체", "", true));
  }

  private static List<TrendOutlook> outlooks() {
    return List.of(new TrendOutlook("0001", TrendHorizon.ABOUT_20D, 0.55, InvalidationType.NONE),
        new TrendOutlook("1001", TrendHorizon.ABOUT_20D, 0.55, InvalidationType.NONE));
  }
}
