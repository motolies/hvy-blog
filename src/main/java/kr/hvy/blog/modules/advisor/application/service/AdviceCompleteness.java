package kr.hvy.blog.modules.advisor.application.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;

/**
 * 빈 판단 판정(2026-12-21). 가드를 통과한 판단에서 사람이 읽을 문장(요약·국면 근거·픽 논거·리스크)이 비었거나 사실상 비었는지 본다.
 * <p>
 * Claude 는 JSON 스키마의 minLength 를 400 으로 거부하므로(LlmJsonSchema) 길이 하한은 스키마가 아니라 여기서 판정한다. 정상 응답인데 summary·rationale·
 * thesis 가 빈 문자열(또는 "x")로 온 판단이 그대로 발행되던 증상을 막는 장치다 — 원인은 아직 모르고, 판정 결과는 재요청·관망 전환과 원인 분석 기록에 쓴다.
 * 스프링 빈이 아닌 순수 함수 모음이다.
 */
public final class AdviceCompleteness {

  /** 요약 최소 길이(앞뒤 공백 제거 후 글자 수) */
  static final int SUMMARY_MIN = 20;
  /** 국면 근거 최소 길이 */
  static final int RATIONALE_MIN = 20;
  /** 픽 논거 최소 길이 */
  static final int THESIS_MIN = 20;
  /** 픽 리스크 최소 길이 */
  static final int RISK_MIN = 10;
  /** 두 번 모두 빈 판단이라 관망으로 바꿀 때 summary 를 대신하는 고정 문구 */
  public static final String ABSTAIN_SUMMARY = "모델 응답이 불완전해(요약·근거 누락) 오늘은 관망으로 처리합니다.";

  private AdviceCompleteness() {
  }

  /**
   * 불완전 사유 목록을 돌려준다(비면 완전). summary·rationale 는 항상, 픽이 있으면 픽마다 thesis·risk 를 본다 — 0픽 관망 응답은 summary·rationale 만 검사한다.
   * 사유 형식: "summary", "rationale", "thesis:{ticker}", "risk:{ticker}". null 은 0자로 본다.
   */
  public static List<String> reasons(AdviceGuard.Result result) {
    return reasons(result.summary(), result.rationale(), result.picks());
  }

  /** 저녁 저장 전과 다음 날 조회 후에 같은 기준을 적용한다. */
  static List<String> reasons(String summary, String rationale, List<PickRow> picks) {
    List<String> reasons = new ArrayList<>();
    if (length(summary) < SUMMARY_MIN) {
      reasons.add("summary");
    }
    if (length(rationale) < RATIONALE_MIN) {
      reasons.add("rationale");
    }
    checkPicks(picks, reasons);
    return reasons;
  }

  /** 결정 누락을 보완한 임시 KEEP도 발행 대상에서 차단한다. */
  static List<String> morningReasons(MorningAdviceGuard.Result result) {
    List<String> reasons = new ArrayList<>();
    if (length(result.summary()) < SUMMARY_MIN) {
      reasons.add("summary");
    }
    for (String key : List.of("missingDecision", "duplicateDecision", "unknownDecision", "badAction")) {
      if (result.stats().containsKey(key)) {
        reasons.add(key);
      }
    }
    checkPicks(result.added(), reasons);
    for (PickRow pick : result.picks()) {
      checkReason(pick.ticker(), pick.actionReason(), reasons);
    }
    for (MorningAdviceGuard.Drop drop : result.drops()) {
      checkReason(drop.evening().ticker(), drop.reason(), reasons);
    }
    return reasons;
  }

  /** 조치 사유의 최소 길이를 검사한다. */
  private static void checkReason(String ticker, String reason, List<String> reasons) {
    if (length(reason) < 10) {
      reasons.add("reason:" + ticker);
    }
  }

  /** 저녁 추천과 아침 추가에 공통으로 적용한다. */
  private static void checkPicks(List<PickRow> picks, List<String> reasons) {
    for (PickRow pick : picks) {
      if (length(pick.thesis()) < THESIS_MIN) {
        reasons.add("thesis:" + pick.ticker());
      }
      if (length(pick.riskNote()) < RISK_MIN) {
        reasons.add("risk:" + pick.ticker());
      }
    }
  }

  /**
   * 재요청까지 빈 판단이면 저장·발행할 관망 결과로 바꾼다: 픽을 비우고 summary 를 고정 문구로 교체한다.
   * 지수 방향 콜(kospiDir·kosdaqDir)은 null 로 비워 국면 콜 채점(AdviceScoringService.indexScores)이 이 판단을 건너뛰게 한다 — 빈 판단의 방향 값이
   * 적중률·Brier 에 섞이지 않게. 국면 코드·pUp·근거·섹터·추세 전망은 그대로 둔다. stats 에는 incomplete {attempts, reasons}·abstain=true 를 더한다(guard_json·run 메타).
   *
   * @param reasons  마지막 시도의 불완전 사유
   * @param attempts LLM 호출 시도 횟수
   */
  public static AdviceGuard.Result abstain(AdviceGuard.Result result, List<String> reasons, int attempts) {
    Map<String, Object> incomplete = new LinkedHashMap<>();
    incomplete.put("attempts", attempts);
    incomplete.put("reasons", List.copyOf(reasons));
    Map<String, Object> stats = new LinkedHashMap<>(result.stats());
    stats.put("incomplete", incomplete);
    stats.put("abstain", true);
    return new AdviceGuard.Result(result.regime(), null, null, result.pUp(), result.rationale(), result.sectors(), List.of(), ABSTAIN_SUMMARY,
        stats, result.originalPicks(), result.removed(), result.outlooks());
  }

  /** 앞뒤 공백(유니코드 공백 포함)을 뺀 글자 수. null 은 0 */
  private static int length(String text) {
    return text == null ? 0 : text.strip().length();
  }
}
