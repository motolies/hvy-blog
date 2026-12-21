package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse.Veto;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 도구 섀도 가드 — 근거 없는 제외를 무효로 돌리고 그 종목을 남긴다.
 */
class ToolVetoGuardTest {

  private static final List<CandidateRow> INCLUDED = List.of(row("A"), row("B"), row("C"), row("D"));
  private static final String REASON = "공매도 비중 5일 평균 8.2%로 급증해 하락 압력이 크다";
  /** marketStats 는 A·B·C 를, corporateEvents 는 A 만 조회했다 */
  private static final BiPredicate<String, String> COVERED = (tool, ticker) ->
      ("marketStats".equals(tool) && Set.of("A", "B", "C").contains(ticker)) || ("corporateEvents".equals(tool) && "A".equals(ticker));

  private static CandidateRow row(String ticker) {
    return CandidateRow.builder().ticker(ticker).quantRank(1).quantScore(0.5).marketType("KOSPI").benchIndexCode("0001").signals(Map.of()).build();
  }

  @Test
  @DisplayName("유효한 제외만 적용하고 evidence 는 그 종목을 실제로 조회한 도구만 남긴다. 남긴 후보는 후보 순서 그대로")
  void 유효제외() {
    ToolVetoResponse response = new ToolVetoResponse(List.of(new Veto("C", REASON, List.of("corporateEvents", "marketStats", "marketStats"))), "요약");

    ToolVetoGuard.Result r = ToolVetoGuard.apply(response, INCLUDED, COVERED);

    assertThat(r.drops()).containsExactly(new ToolVetoGuard.Drop("C", REASON, List.of("marketStats")));
    assertThat(r.kept()).extracting(CandidateRow::ticker).containsExactly("A", "B", "D");
    assertThat(r.summary()).isEqualTo("요약");
    assertThat(r.stats()).containsEntry("vetoes", 1).containsEntry("applied", 1).containsEntry("invalid", 0).containsEntry("kept", 3)
        .containsEntry("candidates", 4).doesNotContainKey("invalidReasons");
  }

  @Test
  @DisplayName("무효: 후보 밖·중복·사유 공백/10자 미만·evidence 없음·조회하지 않은 도구만 인용 — 그 종목은 남고 사유별로 집계된다")
  void 무효제외() {
    ToolVetoResponse response = new ToolVetoResponse(List.of(
        new Veto("Z", REASON, List.of("marketStats")),            // 후보 밖
        new Veto("A", REASON, List.of("corporateEvents")),        // 유효
        new Veto("A", REASON, List.of("marketStats")),            // 중복
        new Veto("B", "  짧다  ", List.of("marketStats")),        // 사유 10자 미만
        new Veto("C", REASON, List.of()),                         // 근거 없음
        new Veto("D", REASON, List.of("marketStats"))),           // marketStats 는 D 를 조회하지 않았다
        "요약");

    ToolVetoGuard.Result r = ToolVetoGuard.apply(response, INCLUDED, COVERED);

    assertThat(r.drops()).extracting(ToolVetoGuard.Drop::ticker).containsExactly("A");
    assertThat(r.kept()).extracting(CandidateRow::ticker).containsExactly("B", "C", "D");
    assertThat(r.stats()).containsEntry("vetoes", 6).containsEntry("applied", 1).containsEntry("invalid", 5)
        .containsEntry("invalidReasons", new java.util.TreeMap<>(Map.of("unknownTicker", 1, "duplicate", 1, "shortReason", 1, "noEvidence", 1,
            "uncalledEvidence", 1)));
    assertThat((List<?>) r.stats().get("invalidVetoes")).hasSize(5);
  }

  @Test
  @DisplayName("전부 제외·빈 응답·null 응답 — 전부 빼면 남는 후보 0(정상), 비었으면 그대로. 텍스트는 Slack 멘션 제거·길이 절단")
  void 경계() {
    List<Veto> all = INCLUDED.stream().map(c -> new Veto(c.ticker(), REASON, List.of("marketStats", "corporateEvents"))).toList();
    ToolVetoGuard.Result covered = ToolVetoGuard.apply(new ToolVetoResponse(all, "s"), INCLUDED.subList(0, 3), COVERED);
    assertThat(covered.kept()).isEmpty();
    assertThat(covered.drops()).hasSize(3);

    assertThat(ToolVetoGuard.apply(new ToolVetoResponse(List.of(), "없음"), INCLUDED, COVERED).kept()).hasSize(4);
    ToolVetoGuard.Result empty = ToolVetoGuard.apply(null, INCLUDED, COVERED);
    assertThat(empty.kept()).hasSize(4);
    assertThat(empty.summary()).isNull();

    String longReason = "<!channel> " + "가".repeat(200);
    ToolVetoGuard.Result cleaned = ToolVetoGuard.apply(new ToolVetoResponse(List.of(new Veto("A", longReason, List.of("marketStats"))), "x".repeat(400)),
        INCLUDED, COVERED);
    assertThat(cleaned.drops().get(0).reason()).doesNotContain("<!channel>").hasSizeLessThanOrEqualTo(ToolVetoGuard.REASON_LIMIT);
    assertThat(cleaned.summary()).hasSizeLessThanOrEqualTo(ToolVetoGuard.SUMMARY_LIMIT);
    assertThat(cleaned.stats()).containsKeys("sanitized", "truncatedText");
  }
}
