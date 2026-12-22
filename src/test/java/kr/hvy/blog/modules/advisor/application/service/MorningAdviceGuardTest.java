package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.client.llm.MorningAdviceResponse;
import kr.hvy.blog.modules.advisor.domain.code.PickAction;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketRegime;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 아침 재판정 가드: KEEP/DROP 은 저녁 픽에만, ADD 는 저녁 후보 안·저녁 픽 밖만(매수 전용 — AVOID ADD 는 제거), 결정 누락은 KEEP 보충, 하한 없음(전부 DROP 허용),
 * 상한 초과는 ADD 부터 제거, 저녁 관망(0픽)이어도 ADD 가능.
 */
class MorningAdviceGuardTest {

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final MorningAdviceGuard guard = new MorningAdviceGuard(properties);

  private final List<PickRow> evening = List.of(
      pick("000001", 1, PickDirection.LONG, 0.80),
      pick("000002", 2, PickDirection.LONG, 0.70),
      pick("000003", 3, PickDirection.LONG, 0.65),
      pick("000004", 4, PickDirection.AVOID, 0.60));
  private final List<CandidateRow> candidates = List.of(cand("000001"), cand("000002"), cand("000003"), cand("000004"), cand("000005"), cand("000006"));

  @Test
  @DisplayName("후보 밖 ADD·저녁 픽과 겹치는 ADD 는 제거되고, 저녁 픽에 없는 종목의 DROP 은 무시된다 — 위반은 stats·violations 에 남는다")
  void rangeViolationsRemoved() {
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "KEEP", "유지 사유"), decision("000002", "DROP", "SOXX z=-3 로 thesis 붕괴"), decision("000003", "KEEP", "r"),
            decision("000004", "KEEP", "r"), decision("999999", "DROP", "저녁 픽 아님"), decision("000005", "DROP", "후보지만 픽 아님")),
        List.of(addition("000005", "LONG", "0.60", "추가 사유"), addition("777777", "LONG", "0.70", "후보 밖"), addition("000001", "LONG", "0.70", "이미 픽")),
        "요약");

    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates);

    assertThat(r.kept()).extracting(PickRow::ticker).containsExactlyInAnyOrder("000001", "000003", "000004");
    assertThat(r.added()).extracting(PickRow::ticker).containsExactly("000005");
    assertThat(r.drops()).extracting(d -> d.evening().ticker()).containsExactly("000002");
    assertThat(r.drops().getFirst().reason()).isEqualTo("SOXX z=-3 로 thesis 붕괴");
    assertThat(r.picks()).extracting(PickRow::ticker).doesNotContain("777777", "999999", "000002");
    assertThat(r.stats()).containsEntry("unknownDecision", 2).containsEntry("addOutsideCandidates", 1).containsEntry("addAlreadyPicked", 1)
        .containsEntry("keep", 3).containsEntry("add", 1).containsEntry("drop", 1);
    assertThat(r.violations()).contains(Map.of("ticker", "777777", "rule", "addOutsideCandidates"), Map.of("ticker", "999999", "rule", "unknownDecision"));
  }

  @Test
  @DisplayName("KEEP 은 저녁 픽의 방향·확신·근거를 잇고 action·사유를 채운다, ADD 확신은 이산값으로 스냅되고 순위는 확신 내림차순으로 다시 매긴다")
  void keepCarriesEveningPick() {
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "KEEP", "a"), decision("000002", "KEEP", "b"), decision("000003", "KEEP", "c"), decision("000004", "KEEP", "d")),
        List.of(addition("000006", "LONG", "0.77", "e")), null);

    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates);

    PickRow kept = r.picks().stream().filter(p -> p.ticker().equals("000001")).findFirst().orElseThrow();
    assertThat(kept.action()).isEqualTo(PickAction.KEEP);
    assertThat(kept.actionReason()).isEqualTo("a");
    assertThat(kept.thesis()).isEqualTo("thesis-000001");
    assertThat(kept.conviction()).isEqualTo(0.80);
    PickRow added = r.added().getFirst();
    assertThat(added.action()).isEqualTo(PickAction.ADD);
    assertThat(added.conviction()).isEqualTo(0.75);
    assertThat(r.picks()).extracting(PickRow::pickRank).containsExactly(1, 2, 3, 4, 5);
    assertThat(r.picks()).extracting(PickRow::ticker).containsExactly("000001", "000006", "000002", "000003", "000004");
  }

  @Test
  @DisplayName("결정이 빠진 저녁 픽은 KEEP 으로 보충되고, 하한이 없어 DROP 을 되돌리지 않는다(morning-v2)")
  void missingDecisionAndNoMinimum() {
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "DROP", "x"), decision("000002", "DROP", "y"), decision("000003", "DROP", "z")), List.of(), "s");

    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates);

    assertThat(r.stats()).containsEntry("missingDecision", 1).doesNotContainKey("dropReverted");
    assertThat(r.kept()).extracting(PickRow::ticker).containsExactly("000004");
    assertThat(r.kept().getFirst().actionReason()).isEqualTo(MorningAdviceGuard.MISSING_DECISION_REASON);
    assertThat(r.drops()).extracting(d -> d.evening().ticker()).containsExactly("000001", "000002", "000003");
  }

  @Test
  @DisplayName("전부 DROP 이면 최종 0픽(관망)도 그대로 통과한다")
  void allDropIsAbstain() {
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "DROP", "a"), decision("000002", "DROP", "b"), decision("000003", "DROP", "c"), decision("000004", "DROP", "d")),
        List.of(), "밤사이 SOX −4% 로 전부 제외");

    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates);

    assertThat(r.picks()).isEmpty();
    assertThat(r.drops()).hasSize(4);
    assertThat(r.violations()).isEmpty();
    assertThat(r.stats()).containsEntry("keep", 0).containsEntry("add", 0).containsEntry("drop", 4);
  }

  @Test
  @DisplayName("저녁이 관망(0픽)이어도 저녁 후보 안에서 ADD 할 수 있다 — 추가는 LONG 으로 저장된다")
  void eveningAbstainAllowsAdd() {
    MorningAdviceResponse response = new MorningAdviceResponse(List.of(), List.of(addition("000005", null, "0.60", "SOX +3%")), "s");

    MorningAdviceGuard.Result r = guard.validate(response, List.of(), candidates);

    assertThat(r.added()).extracting(PickRow::ticker).containsExactly("000005");
    assertThat(r.added().getFirst().direction()).isEqualTo(PickDirection.LONG);
    assertThat(r.added().getFirst().pickRank()).isEqualTo(1);
    assertThat(r.kept()).isEmpty();
    assertThat(r.drops()).isEmpty();
  }

  @Test
  @DisplayName("매수 전용: AVOID ADD 는 제거·avoidRemoved 위반으로 남고, 전체는 pick-max 까지 — 넘치면 확신 낮은 ADD 부터 뺀다")
  void removesAvoidAddsAndTrimsAddsFirst() {
    properties.setPickMax(5);
    MorningAdviceResponse response = new MorningAdviceResponse(List.of(),
        List.of(addition("000005", "AVOID", "0.60", "a1"), addition("000006", "LONG", "0.55", "a2")), "s");
    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates);

    assertThat(r.stats()).containsEntry("avoidRemoved", 1).doesNotContainKey("truncatedAvoid");
    assertThat(r.violations()).contains(Map.of("ticker", "000005", "rule", "avoidRemoved"));
    assertThat(r.added()).extracting(PickRow::ticker).containsExactly("000006");
    assertThat(r.picks()).hasSize(5);

    properties.setPickMax(4);
    MorningAdviceGuard.Result capped = guard.validate(new MorningAdviceResponse(List.of(), List.of(addition("000005", "LONG", "0.90", "a")), "s"),
        evening, candidates);
    assertThat(capped.stats()).containsEntry("truncated", 1);
    assertThat(capped.picks()).extracting(PickRow::ticker).doesNotContain("000005").hasSize(4);
  }

  @Test
  @DisplayName("응답이 null 이면 전부 KEEP (모델 누락을 조용한 제외로 바꾸지 않는다)")
  void nullResponseKeepsAll() {
    MorningAdviceGuard.Result r = guard.validate(null, evening, candidates);
    assertThat(r.kept()).hasSize(4);
    assertThat(r.drops()).isEmpty();
    assertThat(r.stats()).containsEntry("missingDecision", 4);
  }

  @Test
  @DisplayName("M6: 저녁 정책 한도를 그대로 적용 — ADD LONG 확신은 상한으로 내리고, LONG 상한 초과는 확신 낮은 ADD 부터 제거, KEEP 은 건드리지 않는다")
  void appliesEveningPolicy() {
    MarketRegime.Policy policy = new MarketRegime.Policy("regime-policy-v2", 4, 0.65);
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "KEEP", "a"), decision("000002", "KEEP", "b"), decision("000003", "KEEP", "c"), decision("000004", "KEEP", "d")),
        List.of(addition("000005", "LONG", "0.80", "e"), addition("000006", "LONG", "0.60", "f")), null);

    MorningAdviceGuard.Result r = guard.validate(response, evening, candidates, policy);

    assertThat(r.added()).extracting(PickRow::ticker).containsExactly("000005");
    assertThat(r.added().getFirst().conviction()).isEqualTo(0.65);
    assertThat(r.kept()).filteredOn(p -> p.ticker().equals("000001")).extracting(PickRow::conviction).as("저녁이 이미 통과시킨 KEEP").containsExactly(0.80);
    assertThat(r.picks().stream().filter(p -> p.direction() == PickDirection.LONG).count()).isEqualTo(4);
    assertThat(r.stats()).containsEntry("policyCappedConviction", 1).containsEntry("policyTruncatedLong", 1).containsEntry("policyVersion", "regime-policy-v2");
    assertThat(r.violations()).contains(Map.of("ticker", "000006", "rule", "policyTruncatedLong"));

    MorningAdviceGuard.Result legacy = guard.validate(response, evening, candidates);
    assertThat(legacy.added()).as("정책 없는 저녁(M6 이전)은 기존 규칙").extracting(PickRow::ticker).containsExactlyInAnyOrder("000005", "000006");
    assertThat(legacy.stats()).doesNotContainKeys("policyCappedConviction", "policyTruncatedLong", "policyVersion");
  }

  @Test
  @DisplayName("결정 중복과 잘못된 조치, 짧은 사유와 ADD 근거는 모두 재요청 대상이다")
  void incompleteActions() {
    MorningAdviceResponse response = new MorningAdviceResponse(
        List.of(decision("000001", "BAD", ""), decision("000001", "KEEP", "중복"), decision("000002", "DROP", "")),
        List.of(addition("000005", "LONG", "0.60", "")), "밤사이 시장 데이터와 저녁 선정 근거를 비교했습니다.");
    var result = guard.validate(response, evening.subList(0, 2), candidates);
    assertThat(AdviceCompleteness.morningReasons(result)).containsExactlyInAnyOrder(
        "duplicateDecision", "badAction", "reason:000001", "reason:000002", "reason:000005", "thesis:000005", "risk:000005");
  }

  private static PickRow pick(String ticker, int rank, PickDirection direction, double conviction) {
    return PickRow.builder().ticker(ticker).pickRank(rank).direction(direction).conviction(conviction).thesis("thesis-" + ticker).riskNote("risk")
        .cited(List.of()).citedNews(List.of()).build();
  }

  private static CandidateRow cand(String ticker) {
    return CandidateRow.builder().ticker(ticker).quantRank(1).quantScore(0.5).stockName("종목" + ticker).marketType("KOSPI").benchIndexCode("0001")
        .signals(Map.of()).features(Map.of()).build();
  }

  private static MorningAdviceResponse.Decision decision(String ticker, String action, String reason) {
    return new MorningAdviceResponse.Decision(ticker, action, reason);
  }

  private static MorningAdviceResponse.Addition addition(String ticker, String direction, String conviction, String reason) {
    return new MorningAdviceResponse.Addition(ticker, direction, conviction, "thesis", "risk", reason);
  }
}
