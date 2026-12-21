package kr.hvy.blog.modules.advisor.application.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import org.apache.commons.lang3.StringUtils;

/**
 * 도구 섀도(LLM_TOOLS, advice-tools-v1) 응답 가드 — "근거 없는 제외 금지" 를 코드로 강제한다(순수 함수). 무효인 제외는 버리고 그 종목은 남긴다.
 * <ul>
 *   <li>후보 밖 ticker({@value #UNKNOWN_TICKER}), 같은 ticker 의 두 번째 이후 제외({@value #DUPLICATE})</li>
 *   <li>reason 이 비었거나 정리 뒤 {@value #MIN_REASON_CHARS}자 미만({@value #SHORT_REASON})</li>
 *   <li>evidence 가 비었거나({@value #NO_EVIDENCE}), 적힌 도구가 하나도 그 종목을 실제로 조회하지 않았다({@value #UNCALLED_EVIDENCE}) —
 *       호출되지 않은 도구, 그 종목을 넣지 않은 호출, 그 종목에서 오류가 난 호출은 근거가 아니다</li>
 * </ul>
 * 텍스트는 {@link AdviceGuard#sanitize} 로 정리한다(Slack 멘션·제어문자 제거, 길이 절단). 유효한 제외의 evidence 는 실제로 그 종목을 조회한 도구만 남긴다.
 */
public final class ToolVetoGuard {

  static final int MIN_REASON_CHARS = 10;
  static final int REASON_LIMIT = 150;
  static final int SUMMARY_LIMIT = 300;
  static final String UNKNOWN_TICKER = "unknownTicker";
  static final String DUPLICATE = "duplicate";
  static final String SHORT_REASON = "shortReason";
  static final String NO_EVIDENCE = "noEvidence";
  static final String UNCALLED_EVIDENCE = "uncalledEvidence";

  private ToolVetoGuard() {
  }

  /**
   * 유효한 제외 1건.
   *
   * @param evidence 실제로 그 종목을 조회한 도구만(모델이 적은 순서)
   */
  public record Drop(String ticker, String reason, List<String> evidence) {

    /** diff_json.drop 항목 */
    public Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("ticker", ticker);
      m.put("reason", reason);
      m.put("evidence", evidence);
      return m;
    }
  }

  /**
   * 가드 결과.
   *
   * @param drops   유효한 제외(응답 순서)
   * @param kept    남긴 후보(후보 순서) — 픽이 된다
   * @param summary 정리한 총평(없으면 null)
   * @param stats   {vetoes, applied, invalid, invalidReasons, invalidVetoes, kept, candidates, sanitized?, truncatedText?}
   */
  public record Result(List<Drop> drops, List<CandidateRow> kept, String summary, Map<String, Object> stats) {
  }

  /**
   * 응답을 검증해 남길 후보와 유효한 제외를 가른다.
   *
   * @param response 모델 응답(null·vetoes null 이면 제외 없음)
   * @param included 판단 대상 후보(순서 = 픽 순위)
   * @param covered  (도구 이름, 종목) → 그 도구가 그 종목을 실제로 조회했는가
   */
  public static Result apply(ToolVetoResponse response, List<CandidateRow> included, BiPredicate<String, String> covered) {
    Map<String, Object> stats = new LinkedHashMap<>();
    Set<String> candidates = new LinkedHashSet<>();
    included.forEach(c -> candidates.add(c.ticker()));
    List<ToolVetoResponse.Veto> vetoes = response == null || response.vetoes() == null ? List.of() : response.vetoes();
    Set<String> seen = new LinkedHashSet<>();
    List<Drop> drops = new ArrayList<>();
    Map<String, Integer> invalidReasons = new TreeMap<>();
    List<Map<String, Object>> invalidVetoes = new ArrayList<>();
    for (ToolVetoResponse.Veto veto : vetoes) {
      if (veto == null) {
        continue;
      }
      String ticker = StringUtils.trimToEmpty(veto.ticker());
      String invalid = null;
      Drop drop = null;
      if (!candidates.contains(ticker)) {
        invalid = UNKNOWN_TICKER;
      } else if (!seen.add(ticker)) {
        invalid = DUPLICATE;
      } else {
        String reason = AdviceGuard.sanitize(veto.reason(), REASON_LIMIT, stats);
        List<String> cited = veto.evidence() == null ? List.of()
            : veto.evidence().stream().map(StringUtils::trimToNull).filter(Objects::nonNull).distinct().toList();
        List<String> supported = cited.stream().filter(tool -> covered.test(tool, ticker)).toList();
        if (reason == null || reason.length() < MIN_REASON_CHARS) {
          invalid = SHORT_REASON;
        } else if (cited.isEmpty()) {
          invalid = NO_EVIDENCE;
        } else if (supported.isEmpty()) {
          invalid = UNCALLED_EVIDENCE;
        } else {
          drop = new Drop(ticker, reason, supported);
        }
      }
      if (drop != null) {
        drops.add(drop);
      } else {
        invalidReasons.merge(invalid, 1, Integer::sum);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("ticker", ticker);
        detail.put("code", invalid);
        invalidVetoes.add(detail);
      }
    }
    Set<String> dropped = new LinkedHashSet<>();
    drops.forEach(d -> dropped.add(d.ticker()));
    List<CandidateRow> kept = included.stream().filter(c -> !dropped.contains(c.ticker())).toList();
    String summary = AdviceGuard.sanitize(response == null ? null : response.summary(), SUMMARY_LIMIT, stats);

    Map<String, Object> ordered = new LinkedHashMap<>();
    ordered.put("vetoes", vetoes.size());
    ordered.put("applied", drops.size());
    ordered.put("invalid", invalidVetoes.size());
    if (!invalidReasons.isEmpty()) {
      ordered.put("invalidReasons", invalidReasons);
      ordered.put("invalidVetoes", invalidVetoes);
    }
    ordered.put("kept", kept.size());
    ordered.put("candidates", included.size());
    ordered.putAll(stats);
    return new Result(List.copyOf(drops), kept, summary, ordered);
  }
}
