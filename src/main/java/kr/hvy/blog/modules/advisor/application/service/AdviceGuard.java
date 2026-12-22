package kr.hvy.blog.modules.advisor.application.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.client.llm.AdviceResponse;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.InvalidationType;
import kr.hvy.blog.modules.advisor.domain.code.MarketRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.code.TrendHorizon;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.CitedFeature;
import kr.hvy.blog.modules.advisor.domain.model.MarketRegime;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.NewsBlock;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SectorCall;
import kr.hvy.blog.modules.advisor.domain.model.TrendOutlook;
import org.apache.commons.lang3.StringUtils;

/**
 * 판단 출력 검증(환각·범위·개수·인젝션). 스키마 enum 이 1차 방어, 여기가 2차 방어다.
 * <ul>
 *   <li>후보 밖 티커·중복은 제거</li>
 *   <li>매수 전용(advice-v9, 2026-09-27): 스키마에 direction 이 없어 모든 픽은 LONG 이다. 스키마 밖 응답이 AVOID(avoidRemoved)·모르는 값(badDirection)을
 *       실어 오면 픽을 제거하고 제거율에 넣는다. 픽 하한은 없다 — 0픽(관망)도 정상 결과다</li>
 *   <li>확신값은 허용 목록 밖이면 가장 가까운 허용값으로, 국면 확신도 동일</li>
 *   <li>citedFeatures 의 값이 입력 특징과 허용오차(상대 2% 또는 절대 1e-4) 밖이면 픽 제거(근거 위조)</li>
 *   <li>픽 > max 는 확신 내림차순 상위만</li>
 *   <li>텍스트에서 <!channel>·<!here>·제어문자 제거, 길이 절단</li>
 *   <li>advice-v6: secCons=0 후보·overheated 섹터의 LONG 픽은 확신을 advisor.advise.non-consistent-conviction-cap 으로 클램프(제거 아님, stats
 *       capNonConsistent/capOverheated). 주도 섹터 콜에는 입력 sectors 의 consistent 를 채운다</li>
 *   <li>advice-v8(M6)·regime-policy-v2: 합성 국면의 사전 등록 정책 표(RegimePolicy) — LONG 확신 상한 클램프, LONG 개수 상한(확신 낮은 LONG 부터 제거).
 *       정책이 없으면(국면 미계산·추세 없음) 기존 규칙과 같다. 정책 적용 내역은 stats.policy 에 남고 픽 제거율(removed)에는 넣지 않는다 — 정책은 모델 이탈이 아니라
 *       사전에 정한 한도라 PARTIAL 경보를 울릴 이유가 없다</li>
 *   <li>advice-v12 섀도: 픽 확신도 격자를 Options 로 받는다(0.45·0.50 추가). 스냅 뒤 0.50 미만 픽은 제거(belowEven) — 기본 격자는 최솟값이 0.55 라 해당 없음</li>
 *   <li>인용 판정 기록(2026-12-22, 기록만): 픽마다 인용을 입력과 대조한 판정 건수와 근거 그룹 수를 stats.cited 에 남긴다(CitedAudit). 픽 결과는 바꾸지 않는다</li>
 * </ul>
 * 제거율(제거 픽 / 원본 픽)이 30% 를 넘으면 모델·프롬프트가 어긋난 신호로 보고 run 을 PARTIAL 로 둔다.
 */
public final class AdviceGuard {

  /**
   * 가드가 보는 섹터 맥락(advice-v6). names 는 주도 섹터 검증·표기용 코드 → 이름(top·bottom 표 ∪ 후보 섹터), consistent 는 세 구간 모두 시장을 이긴 섹터,
   * overheated 는 과열 섹터. consistent/overheated 는 시장 특징(top·bottom)에서, 후보에만 있는 섹터의 consistent 는 후보의 secCons 로 보충한다.
   */
  public record SectorContext(Map<String, String> names, Set<String> consistent, Set<String> overheated) {

    /**
     * 시장 특징과 후보로 맥락을 만든다 (AdviseJob 의 LIVE·섀도가 같은 맥락을 쓴다).
     * <p>
     * 범위 한정: overheated 는 프롬프트 sectors 표에 실린 top 8·bottom 3 에서만 온다 — LLM 이 본 것과 같은 정보로만 클램프해야 "규칙 11 을 안 지켰다" 는
     * 관측(capOverheated)이 성립하고, 표 밖 섹터의 5일 수익률은 프롬프트에도 없다. 따라서 중간 순위(9~n−4위) 과열 섹터의 후보는 클램프되지 않는다(의도).
     * consistent 는 후보 행의 secCons(1) 로 보충할 수 있어 표 밖 섹터도 채워진다 — 후보 행에 실린 값이라 역시 LLM 이 본 정보다.
     */
    public static SectorContext of(MarketFeatures market, List<CandidateRow> candidates) {
      Map<String, String> names = new LinkedHashMap<>();
      Set<String> consistent = new HashSet<>();
      Set<String> overheated = new HashSet<>();
      List<MarketFeatures.SectorFeature> features = new ArrayList<>();
      if (market.topSectors() != null) {
        features.addAll(market.topSectors());
      }
      if (market.bottomSectors() != null) {
        features.addAll(market.bottomSectors());
      }
      for (MarketFeatures.SectorFeature s : features) {
        names.put(s.code(), s.name());
        if (Boolean.TRUE.equals(s.consistent())) {
          consistent.add(s.code());
        }
        if (Boolean.TRUE.equals(s.overheated())) {
          overheated.add(s.code());
        }
      }
      for (CandidateRow c : candidates) {
        if (c.sectorCode() == null) {
          continue;
        }
        names.putIfAbsent(c.sectorCode(), c.sectorName());
        if (Integer.valueOf(1).equals(AdvicePromptBuilder.secCons(c.features()))) {
          consistent.add(c.sectorCode());
        }
      }
      return new SectorContext(names, consistent, overheated);
    }

    /**
     * 이름만 있는 맥락 (consistent·overheated 없음 — 테스트·구버전 호출용).
     */
    public static SectorContext ofNames(Map<String, String> names) {
      return new SectorContext(names, Set.of(), Set.of());
    }
  }

  public static final double REMOVAL_ALERT_RATIO = 0.30;
  static final int THESIS_LIMIT = 400;
  static final int RISK_LIMIT = 300;
  static final int RATIONALE_LIMIT = 900;
  static final int SUMMARY_LIMIT = 900;
  static final double CITED_REL_TOLERANCE = 0.02;
  static final double CITED_ABS_TOLERANCE = 1e-4;
  /** 픽으로 남길 최소 확신(확률 0.50) — 이보다 낮으면 지수를 이길 확률이 절반 미만이라 매수 추천이 아니다 */
  static final double MIN_PICK_CONVICTION = 0.50;

  /**
   * 프롬프트 버전별 검증 옵션.
   *
   * @param pickConvictions 픽 확신도 스냅 격자(응답 스키마의 enum 과 같은 값). pUp·추세 전망 confidence 는 항상 AdviceSchemaFactory.CONVICTIONS
   * @param citeIndex       실제 전송 페이로드에서 만든 시장·업종·테마 인용 조회표(이름 → 값, AdvicePromptBuilder.citeIndex). null 이면 대조하지 않는다(unverified).
   *                        값 NaN 은 "열은 입력에 있는데 값이 null" 이라는 표시다
   */
  public record Options(List<String> pickConvictions, Map<String, Double> citeIndex) {

    /** 발행본(advice-v11)과 같은 검증 — 기존 격자, 시장·업종·테마 인용 대조 없음 */
    static final Options DEFAULT = new Options(AdviceSchemaFactory.CONVICTIONS, null);
  }

  /** 검증 결과. outlooks 는 지수별 추세 지속 전망(0001·1001 순, 폴백 포함 항상 2개) */
  public record Result(MarketRegimeCode regime, DirectionCall kospiDir, DirectionCall kosdaqDir, double pUp, String rationale,
                       List<SectorCall> sectors, List<PickRow> picks, String summary, Map<String, Object> stats, int originalPicks, int removed,
                       List<TrendOutlook> outlooks) {

    /** 가드 뒤 매수 픽이 없다(관망) — 실패가 아니라 정상 결과다 */
    public boolean abstained() {
      return picks.isEmpty();
    }

    public double removalRatio() {
      return originalPicks == 0 ? 0 : (double) removed / originalPicks;
    }
  }

  private final AdvisorProperties properties;

  public AdviceGuard(AdvisorProperties properties) {
    this.properties = properties;
  }

  /**
   * @param sectors 섹터 맥락(이름·consistent·overheated)
   * @param trends  지수 코드 → 규칙 추세 (무효화 조건의 방향 일관성 검사용, 없으면 빈 맵)
   */
  public Result validate(AdviceResponse response, List<CandidateRow> candidates, SectorContext sectors, Map<String, MarketTrendCode> trends) {
    return validate(response, candidates, sectors, trends, null);
  }

  /**
   * @param news 프롬프트에 실린 뉴스 블록(없으면 null). citedNews 는 실린 id 만 남기고(unknownNews), 종목 픽이 다른 종목에만 태깅된 기사를 인용하면
   *             제거(newsMismatch) — 숫자 위조와 달리 픽은 버리지 않는다(시장 헤드라인을 종목 근거로 드는 건 정당하다).
   */
  public Result validate(AdviceResponse response, List<CandidateRow> candidates, SectorContext sectors, Map<String, MarketTrendCode> trends,
      NewsBlock news) {
    return validate(response, candidates, sectors, trends, news, null);
  }

  /**
   * @param policy 합성 국면의 정책 표 한도(M6). null 이면 기존 규칙(LONG 상한 = pick-max, 확신 상한 없음)
   */
  public Result validate(AdviceResponse response, List<CandidateRow> candidates, SectorContext sectors, Map<String, MarketTrendCode> trends,
      NewsBlock news, MarketRegime.Policy policy) {
    return validate(response, candidates, sectors, trends, news, policy, PickBounds.of(properties));
  }

  /**
   * 판단 종류별 픽 개수 범위(M7). DAILY·ADHOC 은 advisor.pick-min/max, H20 은 advisor.h20.pick-min/max. 가드는 max(전체 상한)만 쓴다 — min 은 매수 전용
   * 판단(2026-09-27)부터 "스크리닝 후보 수 최소"(AdviseJob) 의미뿐이다.
   */
  public record PickBounds(int min, int max) {

    /** DAILY 범위 (advisor.pick-min, advisor.pick-max) */
    public static PickBounds of(AdvisorProperties properties) {
      return new PickBounds(properties.getPickMin(), properties.getPickMax());
    }
  }

  /**
   * @param bounds 픽 개수 범위 — 전체 상한 절단에 쓴다(정책 LONG 상한은 policy 가 이미 같은 상한으로 계산돼 있어야 한다)
   */
  public Result validate(AdviceResponse response, List<CandidateRow> candidates, SectorContext sectors, Map<String, MarketTrendCode> trends,
      NewsBlock news, MarketRegime.Policy policy, PickBounds bounds) {
    return validate(response, candidates, sectors, trends, news, policy, bounds, Options.DEFAULT);
  }

  /**
   * @param options 픽 확신도 격자·인용 조회표. citeIndex 는 인용 판정 기록(stats.cited)에만 쓰고 픽 결과에는 영향이 없다
   */
  public Result validate(AdviceResponse response, List<CandidateRow> candidates, SectorContext sectors, Map<String, MarketTrendCode> trends,
      NewsBlock news, MarketRegime.Policy policy, PickBounds bounds, Options options) {
    Map<String, Object> stats = new LinkedHashMap<>();
    PolicyCounter policyCounter = new PolicyCounter(policy);
    CitedAudit citedAudit = new CitedAudit(options.citeIndex());
    Map<String, Set<String>> newsTickers = news == null ? Map.of() : news.tickersById();
    Map<String, String> sectorNames = sectors == null ? Map.of() : sectors.names();
    Set<String> consistentSectors = sectors == null ? Set.of() : sectors.consistent();
    Set<String> overheatedSectors = sectors == null ? Set.of() : sectors.overheated();
    Map<String, CandidateRow> byTicker = new LinkedHashMap<>();
    candidates.forEach(c -> byTicker.put(c.ticker(), c));

    // ----- 국면 -----
    AdviceResponse.Regime r = response.regime();
    MarketRegimeCode regime = enumOr(MarketRegimeCode.class, r == null ? null : r.code(), MarketRegimeCode.NEUTRAL, stats, "badRegime");
    DirectionCall kospi = enumOr(DirectionCall.class, r == null ? null : r.kospiDir(), DirectionCall.NEUTRAL, stats, "badKospiDir");
    DirectionCall kosdaq = enumOr(DirectionCall.class, r == null ? null : r.kosdaqDir(), DirectionCall.NEUTRAL, stats, "badKosdaqDir");
    double pUp = conviction(r == null ? null : r.pUp(), stats, "clampedPUp");
    String rationale = sanitize(r == null ? null : r.rationale(), RATIONALE_LIMIT, stats);

    // ----- 추세 지속 전망 (오류는 폴백·기록만, 픽 제거율에 넣지 않는다) -----
    AdviceResponse.TrendOutlookView tv = response.trendOutlook();
    List<TrendOutlook> outlooks = List.of(
        outlook("0001", tv == null ? null : tv.kospi(), trends == null ? null : trends.get("0001"), stats),
        outlook("1001", tv == null ? null : tv.kosdaq(), trends == null ? null : trends.get("1001"), stats));

    // ----- 섹터 (consistent 는 LLM 출력이 아니라 입력 맥락에서 채운다) -----
    List<SectorCall> sectorCalls = new ArrayList<>();
    Set<String> seenSectors = new HashSet<>();
    if (response.sectors() != null) {
      for (AdviceResponse.SectorView s : response.sectors()) {
        if (s == null || s.code() == null || !sectorNames.containsKey(s.code())) {
          increment(stats, "unknownSector");
          continue;
        }
        if (!seenSectors.add(s.code())) {
          increment(stats, "duplicateSector");
          continue;
        }
        sectorCalls.add(new SectorCall(s.code(), sectorNames.get(s.code()), sanitize(s.reason(), RISK_LIMIT, stats), consistentSectors.contains(s.code())));
        if (sectorCalls.size() == 4) {
          break;
        }
      }
    }

    // ----- 픽 -----
    List<PickRow> picks = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int original = response.picks() == null ? 0 : response.picks().size();
    int removed = 0;
    if (response.picks() != null) {
      for (AdviceResponse.Pick p : response.picks()) {
        if (p == null || p.ticker() == null || !byTicker.containsKey(p.ticker())) {
          increment(stats, "unknownTicker");
          removed++;
          continue;
        }
        if (!seen.add(p.ticker())) {
          increment(stats, "duplicate");
          removed++;
          continue;
        }
        if (!longOnly(p.direction(), stats)) {
          removed++;
          continue;
        }
        CandidateRow candidate = byTicker.get(p.ticker());
        Map<String, Double> known = p.citedFeatures() == null || p.citedFeatures().isEmpty() ? Map.of() : knownFeatures(candidate);
        citedAudit.record(p.citedFeatures(), known);
        List<CitedFeature> cited = checkCited(p.citedFeatures(), known, stats);
        if (cited == null) {
          removed++;
          continue;
        }
        double conviction = conviction(p.conviction(), stats, "clampedConviction", options.pickConvictions());
        if (conviction < MIN_PICK_CONVICTION - RegimePolicy.EPS) {
          increment(stats, "belowEven");
          removed++;
          continue;
        }
        conviction = capBySector(conviction, candidate, overheatedSectors, stats);
        conviction = policyCounter.capConviction(conviction);
        picks.add(PickRow.builder()
            .ticker(p.ticker())
            .direction(PickDirection.LONG)
            .conviction(conviction)
            .thesis(sanitize(p.thesis(), THESIS_LIMIT, stats))
            .riskNote(sanitize(p.risk(), RISK_LIMIT, stats))
            .cited(cited)
            .citedNews(checkCitedNews(p.citedNews(), p.ticker(), newsTickers, stats))
            .build());
      }
    }
    // 확신 내림차순, 정책 LONG 상한(확신 낮은 LONG 부터 제거), 전체 상한
    picks.sort((a, b) -> Double.compare(b.conviction(), a.conviction()));
    picks = policyCounter.limitLongs(picks);
    if (picks.size() > bounds.max()) {
      stats.put("truncated", picks.size() - bounds.max());
      picks = new ArrayList<>(picks.subList(0, bounds.max()));
    }
    List<PickRow> ranked = new ArrayList<>();
    for (int i = 0; i < picks.size(); i++) {
      ranked.add(picks.get(i).toBuilder().pickRank(i + 1).build());
    }
    if (ranked.isEmpty()) {
      stats.put("abstain", true);
    }
    stats.put("originalPicks", original);
    stats.put("removed", removed);
    stats.put(CitedAudit.KEY, citedAudit.summary());
    if (policy != null) {
      stats.put("policy", policyCounter.summary());
    }
    return new Result(regime, kospi, kosdaq, pUp, rationale, sectorCalls, ranked, sanitize(response.summary(), SUMMARY_LIMIT, stats), stats,
        original, removed, outlooks);
  }

  /**
   * 정책 표 적용기(M6): 확신 클램프·LONG 개수 상한을 적용하며 실제로 건드린 수를 센다. 정책이 null 이면 아무것도 바꾸지 않는다.
   */
  static final class PolicyCounter {

    private final MarketRegime.Policy policy;
    private int cappedConviction;
    private int truncatedLong;

    PolicyCounter(MarketRegime.Policy policy) {
      this.policy = policy;
    }

    /** LONG 확신을 정책 상한으로 내린다(상한은 RegimePolicy 가 이미 허용 이산값으로 맞춰 둔다) */
    double capConviction(double conviction) {
      if (policy == null || policy.convictionCap() == null || conviction <= policy.convictionCap() + RegimePolicy.EPS) {
        return conviction;
      }
      cappedConviction++;
      return policy.convictionCap();
    }

    /** 확신 내림차순으로 정렬된 픽에서 LONG 을 정책 상한까지만 남긴다 */
    List<PickRow> limitLongs(List<PickRow> sorted) {
      if (policy == null) {
        return sorted;
      }
      List<PickRow> kept = new ArrayList<>();
      int longs = 0;
      for (PickRow p : sorted) {
        if (p.direction() == PickDirection.LONG && ++longs > policy.longMax()) {
          truncatedLong++;
          continue;
        }
        kept.add(p);
      }
      return kept;
    }

    /** guard_json.policy: 적용한 한도와 실제 개입 수 */
    Map<String, Object> summary() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("version", policy.version());
      m.put("longMax", policy.longMax());
      m.put("convictionCap", policy.convictionCap());
      m.put("cappedConviction", cappedConviction);
      m.put("truncatedLong", truncatedLong);
      return m;
    }
  }

  /**
   * advice-v6 섹터 규칙의 기계 클램프: 후보의 secCons 가 0(소속 업종 지수가 1주·1개월·3개월 중 하나라도 시장에 미달) 이거나 소속 섹터가 overheated 면
   * LONG 확신을 advisor.advise.non-consistent-conviction-cap 으로 내린다 — 제거가 아니라 클램프라 픽 제거율에 넣지 않는다. 실제로 내려간 경우만
   * capNonConsistent·capOverheated 를 세어 프롬프트 규칙 11 의 준수율을 관찰한다. secCons null(업종 지수 없음·창 부족)은 클램프하지 않는다.
   */
  private double capBySector(double conviction, CandidateRow candidate, Set<String> overheatedSectors, Map<String, Object> stats) {
    double cap = properties.getAdvise().getNonConsistentConvictionCap();
    if (candidate == null || conviction <= cap) {
      return conviction;
    }
    boolean nonConsistent = Integer.valueOf(0).equals(AdvicePromptBuilder.secCons(candidate.features()));
    boolean overheated = candidate.sectorCode() != null && overheatedSectors.contains(candidate.sectorCode());
    if (!nonConsistent && !overheated) {
      return conviction;
    }
    if (nonConsistent) {
      increment(stats, "capNonConsistent");
    }
    if (overheated) {
      increment(stats, "capOverheated");
    }
    return cap;
  }

  /**
   * 지수 1개의 추세 전망 검증: enum 밖은 ABOUT_20D / NONE 폴백, 추세 방향과 모순되는 무효화(강세인데 상향 돌파 등)는 NONE 으로 강등. 블록 자체가 없으면
   * (구버전 응답) missingOutlook 만 세고 기본값을 돌려준다.
   */
  static TrendOutlook outlook(String indexCode, AdviceResponse.Outlook o, MarketTrendCode trend, Map<String, Object> stats) {
    if (o == null) {
      increment(stats, "missingOutlook");
      return new TrendOutlook(indexCode, TrendHorizon.ABOUT_20D, 0.55, InvalidationType.NONE);
    }
    TrendHorizon persist = enumOr(TrendHorizon.class, o.persist(), TrendHorizon.ABOUT_20D, stats, "badPersist");
    double confidence = conviction(o.confidence(), stats, "clampedOutlookConfidence");
    InvalidationType invalidation = enumOr(InvalidationType.class, o.invalidation(), InvalidationType.NONE, stats, "badInvalidation");
    if (!invalidation.consistentWith(trend)) {
      increment(stats, "inconsistentInvalidation");
      invalidation = InvalidationType.NONE;
    }
    return new TrendOutlook(indexCode, persist, confidence, invalidation);
  }

  /**
   * 인용 특징을 후보의 특징·시그널 원값과 대조한다. 값이 허용오차 밖이면 null(픽 폐기). 인용이 없으면 빈 목록(허용), 후보 특징이 아닌 이름은 여기서 거르지 않는다
   * (판정 기록은 CitedAudit).
   */
  private static List<CitedFeature> checkCited(List<AdviceResponse.Cited> cited, Map<String, Double> known, Map<String, Object> stats) {
    if (cited == null || cited.isEmpty()) {
      return List.of();
    }
    List<CitedFeature> result = new ArrayList<>();
    for (AdviceResponse.Cited c : cited) {
      if (c == null || c.name() == null) {
        continue;
      }
      Double actual = known.get(c.name());
      if (actual != null && outOfTolerance(actual, c.value())) {
        increment(stats, "citedMismatch");
        return null;
      }
      result.add(new CitedFeature(c.name(), c.value()));
    }
    return result;
  }

  /**
   * 후보의 숫자 특징·시그널 원값·점수를 이름 → 값으로 모은다. 프롬프트 표 열 이름은 특징 키의 별칭으로 넣는다. 값이 null 인 열은 키가 없거나 값이 null 이다.
   */
  static Map<String, Double> knownFeatures(CandidateRow candidate) {
    Map<String, Double> known = new LinkedHashMap<>();
    candidate.features().forEach((k, v) -> {
      if (v instanceof Number n) {
        known.put(k, n.doubleValue());
      }
    });
    known.put("score", candidate.quantScore());
    candidate.signals().forEach((k, v) -> {
      if (v.raw() != null) {
        known.put(k, v.raw());
      }
    });
    // 프롬프트 표 열 이름 ↔ 특징 키 별칭
    known.putIfAbsent("distHigh", known.get("distHigh52w"));
    known.putIfAbsent("frgnFlow", known.get("FOREIGN_FLOW"));
    known.putIfAbsent("instFlow", known.get("INST_FLOW"));
    // rsIdx 는 2026-10-16 부터 feature rsIdx20d 에서 온다(RS_INDEX 점수 제외). 그 전 후보는 RS_INDEX 시그널 원값으로 메운다
    known.putIfAbsent("rsIdx", known.get("rsIdx20d"));
    known.putIfAbsent("rsIdx", known.get("RS_INDEX"));
    known.putIfAbsent("vol20", known.get(CandidateScreeningService.FEATURE_VOL20D));
    // advice-v6: secCons 는 파생 열(1/0)이라 특징 맵에 없다 — 인용되면 같은 정의로 대조한다
    Integer secCons = AdvicePromptBuilder.secCons(candidate.features());
    if (secCons != null) {
      known.putIfAbsent("secCons", secCons.doubleValue());
    }
    return known;
  }

  /** 인용값이 실제 값의 허용오차(상대 2% 또는 절대 1e-4 중 큰 쪽) 밖인지 */
  private static boolean outOfTolerance(double actual, double value) {
    return Math.abs(actual - value) > Math.max(CITED_ABS_TOLERANCE, Math.abs(actual) * CITED_REL_TOLERANCE);
  }

  /**
   * 인용 1건의 판정. key 는 stats.cited 의 키다.
   * <p>
   * 판정 순서(먼저 맞는 것 하나):
   * <ol>
   *   <li>후보 특징(별칭 포함)에 값이 있는 이름 → MATCH / MISMATCH_CANDIDATE</li>
   *   <li>후보 표의 숫자 열·별칭인데 이 후보의 값이 null → NULL_FEATURE</li>
   *   <li>citeIndex 가 null → UNVERIFIED</li>
   *   <li>citeIndex 에 있는 이름 → MATCH / MISMATCH_CONTEXT, 값이 NaN(null 표시)이면 NULL_FEATURE</li>
   *   <li>접두사 market.·sectors.·theme. 로 시작 → 행 식별값이나 열이 빠져 조각 수가 모자라면(sectors.rs20) AMBIGUOUS, 조각 수가 맞으면 UNKNOWN
   *       (없는 코드·없는 열·문자 열)</li>
   *   <li>시장·업종·테마를 가리키지만 규칙을 따르지 않은 이름 → AMBIGUOUS. 이름이 비었거나, 맥락 낱말(CONTEXT_WORDS)을 포함하거나(kospiR5),
   *       점으로 나눈 조각이 citeIndex 의 코드·열 이름과 같은 경우다(rs20, SPX.r5)</li>
   *   <li>나머지 → UNKNOWN (roe 처럼 입력 어디에도 없는 특징명)</li>
   * </ol>
   */
  enum CitedVerdict {
    MATCH("match"),
    /** 후보 특징 불일치 — 픽도 폐기된다(citedMismatch) */
    MISMATCH_CANDIDATE("mismatchCandidate"),
    /** 시장·업종·테마 값 불일치 — 기록만 하고 픽은 유지한다 */
    MISMATCH_CONTEXT("mismatchContext"),
    NULL_FEATURE("nullFeature"),
    UNKNOWN("unknown"),
    AMBIGUOUS("ambiguous"),
    UNVERIFIED("unverified");

    private final String key;

    CitedVerdict(String key) {
      this.key = key;
    }

    String key() {
      return key;
    }
  }

  /**
   * 근거 그룹. 같은 성격의 숫자를 여러 개 인용해도 근거는 하나로 센다. score 는 구성 특징과 중복이라 그룹이 없다.
   */
  enum CitedGroup {
    PRICE, FLOW, ACTIVITY, SECTOR_THEME, VOLATILITY, VALUATION, MARKET
  }

  /**
   * 인용 판정 기록기: 픽 결과는 건드리지 않고 판정별 건수와 근거 그룹 수만 센다(stats.cited). 인용 건수 기준이라 한 픽에 불일치가 둘이면
   * mismatchCandidate 는 2, 픽 기준인 citedMismatch 는 1 이다.
   */
  static final class CitedAudit {

    static final String KEY = "cited";
    private static final List<String> CONTEXT_PREFIXES = List.of("market.", "sectors.", "theme.");
    /** 이름 규칙이 요구하는 조각 수가 기본(sectors·theme 3, market 4)과 다른 market 블록 */
    private static final Map<String, Integer> MARKET_SEGMENTS = Map.of("sigma5d", 3, "link", 5);
    /** 시장·업종·테마를 가리키는 낱말(소문자 비교) */
    private static final List<String> CONTEXT_WORDS = List.of("market", "sector", "theme", "kospi", "kosdaq", "regime",
        "시장", "업종", "섹터", "테마", "코스피", "코스닥");
    /** 후보 표의 숫자 열과 별칭 → 근거 그룹. 여기 있는 이름은 "입력에 있는 후보 열" 이다. 그룹이 없는 score 는 따로 본다 */
    private static final Map<String, CitedGroup> CANDIDATE_GROUPS = Map.ofEntries(
        Map.entry("r20", CitedGroup.PRICE), Map.entry("r60", CitedGroup.PRICE),
        Map.entry("rsIdx", CitedGroup.PRICE), Map.entry("rsIdx20d", CitedGroup.PRICE), Map.entry("RS_INDEX", CitedGroup.PRICE),
        Map.entry("distHigh", CitedGroup.PRICE), Map.entry("distHigh52w", CitedGroup.PRICE),
        Map.entry("frgnFlow", CitedGroup.FLOW), Map.entry("FOREIGN_FLOW", CitedGroup.FLOW),
        Map.entry("instFlow", CitedGroup.FLOW), Map.entry("INST_FLOW", CitedGroup.FLOW),
        Map.entry("tvRatio", CitedGroup.ACTIVITY),
        Map.entry("secRs60", CitedGroup.SECTOR_THEME), Map.entry("secCons", CitedGroup.SECTOR_THEME),
        Map.entry("vol20", CitedGroup.VOLATILITY), Map.entry(CandidateScreeningService.FEATURE_VOL20D, CitedGroup.VOLATILITY),
        Map.entry("per", CitedGroup.VALUATION), Map.entry("pbr", CitedGroup.VALUATION));

    private final Map<String, Double> citeIndex;
    private final Set<String> contextSegments;
    private final Map<CitedVerdict, Integer> verdicts = new EnumMap<>(CitedVerdict.class);
    private final Map<String, Integer> groups = new TreeMap<>();
    private int picks;
    private int emptyPicks;
    private int total;

    CitedAudit(Map<String, Double> citeIndex) {
      this.citeIndex = citeIndex;
      this.contextSegments = contextSegments(citeIndex);
    }

    /** 픽 1개의 인용을 전부 센다(폐기될 픽 포함). known 은 knownFeatures 결과 */
    void record(List<AdviceResponse.Cited> cited, Map<String, Double> known) {
      List<AdviceResponse.Cited> items = cited == null ? List.of() : cited.stream().filter(Objects::nonNull).toList();
      picks++;
      if (items.isEmpty()) {
        emptyPicks++;
      }
      for (AdviceResponse.Cited c : items) {
        total++;
        verdicts.merge(classify(c, known, citeIndex, contextSegments), 1, Integer::sum);
      }
      groups.merge(String.valueOf(groupsOf(items).size()), 1, Integer::sum);
    }

    /** guard_json.cited: 판정 키는 0 이어도 남긴다. 판정 건수의 합 = total, groups 값의 합 = picks */
    Map<String, Object> summary() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("picks", picks);
      m.put("emptyPicks", emptyPicks);
      m.put("total", total);
      for (CitedVerdict v : CitedVerdict.values()) {
        m.put(v.key(), verdicts.getOrDefault(v, 0));
      }
      m.put("groups", new LinkedHashMap<>(groups));
      return m;
    }

    /** 인용 1건을 판정한다. 순서와 경계는 CitedVerdict 참고 */
    static CitedVerdict classify(AdviceResponse.Cited cited, Map<String, Double> known, Map<String, Double> citeIndex, Set<String> contextSegments) {
      String name = cited.name() == null ? "" : cited.name();
      Double actual = known.get(name);
      if (actual != null && Double.isFinite(actual)) {
        return outOfTolerance(actual, cited.value()) ? CitedVerdict.MISMATCH_CANDIDATE : CitedVerdict.MATCH;
      }
      if (actual != null || CANDIDATE_GROUPS.containsKey(name)) {
        return CitedVerdict.NULL_FEATURE;
      }
      if (citeIndex == null) {
        return CitedVerdict.UNVERIFIED;
      }
      Double context = citeIndex.get(name);
      if (context != null) {
        if (context.isNaN()) {
          return CitedVerdict.NULL_FEATURE;
        }
        return outOfTolerance(context, cited.value()) ? CitedVerdict.MISMATCH_CONTEXT : CitedVerdict.MATCH;
      }
      if (CONTEXT_PREFIXES.stream().anyMatch(name::startsWith)) {
        return hasRowAndColumn(name) ? CitedVerdict.UNKNOWN : CitedVerdict.AMBIGUOUS;
      }
      return looksLikeContext(name, contextSegments) ? CitedVerdict.AMBIGUOUS : CitedVerdict.UNKNOWN;
    }

    /** 인용 이름들의 근거 그룹 집합. 값 일치 여부와 무관하게 이름으로만 정하고, 규칙 밖 이름은 그룹이 없다 */
    static Set<CitedGroup> groupsOf(List<AdviceResponse.Cited> cited) {
      Set<CitedGroup> result = EnumSet.noneOf(CitedGroup.class);
      for (AdviceResponse.Cited c : cited) {
        String name = c.name() == null ? "" : c.name();
        CitedGroup group = CANDIDATE_GROUPS.get(name);
        if (group != null) {
          result.add(group);
        } else if (name.startsWith("market.")) {
          result.add(CitedGroup.MARKET);
        } else if (name.startsWith("sectors.") || name.startsWith("theme.")) {
          result.add(CitedGroup.SECTOR_THEME);
        }
      }
      return result;
    }

    /** citeIndex 이름을 점으로 나눈 조각(코드·열 이름) 전체 */
    static Set<String> contextSegments(Map<String, Double> citeIndex) {
      Set<String> segments = new HashSet<>();
      if (citeIndex != null) {
        citeIndex.keySet().forEach(k -> segments.addAll(List.of(k.split("\\."))));
      }
      return segments;
    }

    /** 접두사가 맞는 이름에 행 식별값과 열이 다 있는지 — 빈 조각을 뺀 조각 수로 본다 */
    private static boolean hasRowAndColumn(String name) {
      List<String> parts = Arrays.stream(name.split("\\.")).filter(StringUtils::isNotBlank).toList();
      int required = !name.startsWith("market.") ? 3 : parts.size() < 2 ? 4 : MARKET_SEGMENTS.getOrDefault(parts.get(1), 4);
      return parts.size() >= required;
    }

    /** 규칙 밖 이름이 시장·업종·테마를 가리키는지 */
    private static boolean looksLikeContext(String name, Set<String> contextSegments) {
      String lower = name.toLowerCase(Locale.ROOT);
      return name.isBlank() || CONTEXT_WORDS.stream().anyMatch(lower::contains)
          || Arrays.stream(name.split("\\.")).anyMatch(contextSegments::contains);
    }
  }

  /**
   * 인용 헤드라인 검증: 입력에 없던 id 는 제거(unknownNews), 시장 헤드라인이 아니면서 이 종목에 태깅되지 않은 기사도 제거(newsMismatch). 중복 제거.
   */
  static List<String> checkCitedNews(List<String> cited, String ticker, Map<String, Set<String>> newsTickers, Map<String, Object> stats) {
    if (cited == null || cited.isEmpty()) {
      return List.of();
    }
    List<String> kept = new ArrayList<>();
    for (String id : cited) {
      if (id == null) {
        continue;
      }
      String key = id.trim();
      Set<String> tickers = newsTickers.get(key);
      if (tickers == null) {
        increment(stats, "unknownNews");
        continue;
      }
      if (!tickers.isEmpty() && !tickers.contains(ticker)) {
        increment(stats, "newsMismatch");
        continue;
      }
      if (!kept.contains(key)) {
        kept.add(key);
      }
    }
    return kept;
  }

  /**
   * 매수 전용 판정(advice-v9·morning-v2 공용): direction 이 없거나(스키마 정상) LONG 이면 true. AVOID 는 avoidRemoved, 그 밖 값은 badDirection 으로
   * 세고 false — 호출자가 픽을 버린다. AVOID 를 LONG 으로 바꿔 살리지 않는 이유: 모델이 "피하라" 고 한 종목을 매수로 저장하면 뜻이 뒤집힌다.
   */
  static boolean longOnly(String direction, Map<String, Object> stats) {
    if (direction == null || direction.isBlank()) {
      return true;
    }
    String code = direction.trim().toUpperCase();
    if (PickDirection.LONG.getCode().equals(code)) {
      return true;
    }
    increment(stats, PickDirection.AVOID.getCode().equals(code) ? "avoidRemoved" : "badDirection");
    return false;
  }

  /**
   * 기존 격자(CONVICTIONS)로 스냅한다 — pUp·추세 전망 confidence·아침 재판정용.
   */
  static double conviction(String value, Map<String, Object> stats, String key) {
    return conviction(value, stats, key, AdviceSchemaFactory.CONVICTIONS);
  }

  /**
   * 허용 이산값(grid) 중 가장 가까운 값. null·파싱 실패는 격자와 무관하게 0.55.
   */
  static double conviction(String value, Map<String, Object> stats, String key, List<String> grid) {
    double parsed;
    try {
      parsed = value == null ? Double.NaN : Double.parseDouble(value.trim());
    } catch (NumberFormatException e) {
      parsed = Double.NaN;
    }
    if (Double.isNaN(parsed)) {
      increment(stats, key);
      return 0.55;
    }
    double best = 0.55;
    double bestDiff = Double.MAX_VALUE;
    for (String allowed : grid) {
      double a = Double.parseDouble(allowed);
      if (Math.abs(a - parsed) < bestDiff) {
        bestDiff = Math.abs(a - parsed);
        best = a;
      }
    }
    if (bestDiff > 1e-9) {
      increment(stats, key);
    }
    return best;
  }

  private static <E extends Enum<E>> E enumOr(Class<E> type, String value, E fallback, Map<String, Object> stats, String key) {
    if (value != null) {
      try {
        return Enum.valueOf(type, value.trim().toUpperCase());
      } catch (IllegalArgumentException ignored) {
        // 아래에서 기록
      }
    }
    increment(stats, key);
    return fallback;
  }

  /**
   * Slack 멘션·제어문자를 제거하고 길이를 자른다 (프롬프트 인젝션·채널 소음 방어).
   */
  static String sanitize(String text, int limit, Map<String, Object> stats) {
    if (text == null) {
      return null;
    }
    String cleaned = text.replace("<!channel>", "").replace("<!here>", "").replace("<!everyone>", "")
        .replaceAll("[\\p{Cntrl}&&[^\n\t]]", "").trim();
    if (!cleaned.equals(text.trim())) {
      increment(stats, "sanitized");
    }
    if (cleaned.length() > limit) {
      increment(stats, "truncatedText");
      cleaned = StringUtils.abbreviate(cleaned, limit);
    }
    return cleaned;
  }

  private static void increment(Map<String, Object> stats, String key) {
    stats.merge(key, 1, (a, b) -> ((Integer) a) + ((Integer) b));
  }
}
