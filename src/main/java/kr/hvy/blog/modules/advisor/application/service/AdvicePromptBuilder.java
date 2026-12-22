package kr.hvy.blog.modules.advisor.application.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.GlobalLink;
import kr.hvy.blog.modules.advisor.domain.model.LessonRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.MarketRegime;
import kr.hvy.blog.modules.advisor.domain.model.MarketTrend;
import kr.hvy.blog.modules.advisor.domain.model.NewsBlock;
import kr.hvy.blog.modules.advisor.domain.model.PromptPayload;
import kr.hvy.blog.modules.advisor.domain.model.ScreeningResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 판단 모델 입력 JSON 조립. 키는 짧게, null 은 생략, 실수는 4자리 반올림, 후보는 columns/rows 표 형태로 넣어 토큰을 아낀다(30×16 ≈ 2,700 토큰).
 * <p>
 * 길이 상한(advisor.prompt.max-input-chars ≈ 8k 토큰)을 넘으면 후보를 뒤에서(점수 낮은 순) 잘라내고 truncated 를 표시한다.
 * 완성된 JSON 문자열을 ChatClient.user(String) 에 그대로 넘긴다 — 템플릿 변수로 넘기면 JSON 의 {} 가 변수로 해석돼 조용히 깨진다.
 * <p>
 * 표 컬럼(SECTOR_COLUMNS·CANDIDATE_COLUMNS)은 위치 배열이라 재현성 측정(동결 페이로드 재실행)·테스트가 위치로 읽는다 — 새 열은 맨 뒤에만 붙인다.
 * advice-v6: sectors 에 업종 지수 rs5/rs20/rs60·mom·consistent·overheated, candidates 에 소속 섹터의 secRs60·secCons(LLM 이 두 표를 조인하지 않게).
 * advice-v8(M6): 루트에 regime(합성 국면·정책 표 한도, dataQuality 뒤)·theme(KOSPI200 섹터 대분류 강약, sectors 뒤) 블록, candidates 맨 뒤에 theme 열.
 * advice-v10(2026-10-16): market.flow 의 frgn/inst/indi 1·5 와 sectors.frgn5 는 억원 정수(AdvisorMath.eok) — 입력 키·열 위치는 v9 와 같다.
 * advice-v11(2026-10-16, 2차 점검): theme 블록 맨 뒤에 rsEq20·rsEq60 열(동일가중 벤치 대비) — strength 가 이 두 값으로 정해진다. 후보 rsIdx 열은
 * feature rsIdx20d 에서 읽는다(RS_INDEX 시그널 점수 제외, 값은 같다). weights 의 0 은 최근 IC 가 음이라 점수에서 빠진 시그널이다.
 */
@Component
@RequiredArgsConstructor
public class AdvicePromptBuilder {

  static final List<String> CANDIDATE_COLUMNS = List.of("tkr", "name", "sec", "score", "r20", "r60", "distHigh", "tvRatio", "frgnFlow",
      "instFlow", "rsIdx", "per", "pbr", "vol20", "secRs60", "secCons", "theme");
  static final List<String> SECTOR_COLUMNS = List.of("code", "name", "cw5", "rising", "nearHigh", "frgn5", "members",
      "rs5", "rs20", "rs60", "mom", "consistent", "overheated");
  static final List<String> THEME_COLUMNS = List.of("code", "members", "rs5", "rs20", "rs60", "breadth", "strength", "leaders", "rsEq20", "rsEq60");
  /** 인용 조회표(citeIndex)가 아는 market 객체 블록의 숫자 열. 객체 블록은 null 키가 JSON 에서 빠지므로, 이 목록으로 "열은 있는데 값이 null" 을 표시한다 */
  static final List<String> CITE_INDEX_COLUMNS = List.of("close", "r1", "r5", "r20", "r60", "distMa20", "distMa60");
  static final List<String> CITE_FLOW_COLUMNS = List.of("frgn1", "inst1", "indi1", "frgn5", "inst5", "indi5");
  static final List<String> CITE_GLOBAL_COLUMNS = List.of("close", "r1", "r5", "r20", "r60");
  static final List<String> CITE_LINK_COLUMNS = List.of("beta", "corr", "n");
  static final List<String> CITE_TREND_COLUMNS = List.of("score", "days", "close", "ma20", "ma60", "ma120", "breadth", "base.episodes", "base.medianDays",
      "base.fwd5.n", "base.fwd5.pUp", "base.fwd5.mean", "base.fwd20.n", "base.fwd20.pUp", "base.fwd20.mean");

  private final AdvisorProperties properties;

  /**
   * @param scoreboard 실적 블록(없으면 null) — 픽 n 게이트를 넘긴 뒤에만 주입
   * @param lessons    활성 교훈(없으면 빈 목록)
   * @param weights    적용 가중치 (code → weight)
   * @param quality    게이트가 판정한 데이터 품질 (DEGRADED 면 프롬프트가 확신을 낮추게 한다, null 은 OK)
   */
  public PromptPayload build(MarketFeatures market, ScreeningResult screening, Map<String, Object> scoreboard, List<LessonRow> lessons,
      Map<String, Double> weights, DataQuality quality) {
    return build(market, screening, scoreboard, lessons, weights, quality, null);
  }

  /**
   * @param news 뉴스 블록(없으면 null). news 전용 자 상한(advisor.news.max-chars)을 넘으면 후보별 → 시장 순으로 먼저 줄이고, 그 뒤에야 후보 행을 자른다
   *             — 뉴스가 후보를 밀어내지 않게.
   */
  public PromptPayload build(MarketFeatures market, ScreeningResult screening, Map<String, Object> scoreboard, List<LessonRow> lessons,
      Map<String, Double> weights, DataQuality quality, NewsBlock news) {
    return build(market, screening, scoreboard, lessons, weights, quality, news, null);
  }

  /**
   * @param recentOutcomes 12:00 노트의 T+5 확정 빈도표(note-v1, 없으면 null) — RecentOutcomesService 가 만든 결정론 표만. 루트 키는 scoreboard 뒤·lessons 앞
   */
  public PromptPayload build(MarketFeatures market, ScreeningResult screening, Map<String, Object> scoreboard, List<LessonRow> lessons,
      Map<String, Double> weights, DataQuality quality, NewsBlock news, Map<String, Object> recentOutcomes) {
    return build(market, screening, scoreboard, lessons, weights, quality, news, recentOutcomes, properties.getHorizonDays());
  }

  /**
   * @param horizonDays 판단 호라이즌(거래일) — 루트 horizonDays 와 window.exitRule 에 쓴다(M7: H20 은 20). 적용 구간 날짜 자체는 market.entryDate/exitDate 가 이미 이 값으로 계산돼 있다
   */
  public PromptPayload build(MarketFeatures market, ScreeningResult screening, Map<String, Object> scoreboard, List<LessonRow> lessons,
      Map<String, Double> weights, DataQuality quality, NewsBlock news, Map<String, Object> recentOutcomes, int horizonDays) {
    NewsBlock fitted = fitNews(news);
    int limit = screening.candidates().size();
    while (true) {
      List<CandidateRow> included = screening.candidates().subList(0, limit);
      String json = AdvisorJson.write(payload(market, screening, included, scoreboard, lessons, weights, quality, fitted, recentOutcomes, horizonDays));
      if (json.length() <= properties.getPrompt().getMaxInputChars() || limit <= Math.max(properties.getPickMin(), 5)) {
        List<String> tickers = included.stream().map(CandidateRow::ticker).toList();
        // 주도 섹터 enum 은 후보가 있는 섹터만(advice-v6) — top·bottom 표는 맥락으로 남지만 후보 없는 섹터(특히 bottom)를 고를 수 없게 스키마에서 막는다
        LinkedHashSet<String> sectors = new LinkedHashSet<>();
        included.stream().map(CandidateRow::sectorCode).filter(c -> c != null).forEach(sectors::add);
        return new PromptPayload(json, tickers, new ArrayList<>(sectors), included.size(), limit < screening.candidates().size(),
            json.length() / 3, fitted == null ? List.of() : fitted.ids());
      }
      limit -= 5;
    }
  }

  /**
   * 실제 전송 JSON(payload.json())에서 시장·업종·테마 인용의 이름 → 값 조회표를 만든다. 가드가 종목 특징이 아닌 인용을 대조할 때 쓴다(AdviceGuard.Options.citeIndex).
   * <p>
   * 이름 규칙(코드·열 이름은 전송 JSON 그대로, 대소문자 구분):
   * <ul>
   *   <li>market.index.&lt;code&gt;.&lt;col&gt; (market.index.0001.r5), market.flow.&lt;mkt&gt;.&lt;col&gt; (market.flow.KOSPI.frgn5, 억원),
   *       market.global.&lt;sym&gt;.&lt;col&gt;, market.link.&lt;kr&gt;.&lt;us&gt;.&lt;col&gt;, market.sigma5d.&lt;code&gt;</li>
   *   <li>market.trend.&lt;code&gt;.&lt;col&gt; — 중첩 값은 점으로 잇는다(market.trend.0001.components.ma20, market.trend.0001.base.fwd5.pUp)</li>
   *   <li>sectors.&lt;code&gt;.&lt;col&gt; (top·bottom 공통), theme.&lt;code&gt;.&lt;col&gt;</li>
   * </ul>
   * 값 규약: 숫자면 그 값, 불리언(sectors 의 consistent·overheated)은 1.0/0.0, 열은 입력에 있는데 값이 null 이면 {@code Double.NaN}, 문자·목록 값(라벨·leaders)과 입력에 없는 이름은 키 자체가 없다.
   * 블록이 없으면 그 접두사의 키도 없다. 후보 행은 넣지 않는다(가드가 후보 특징과 따로 대조한다).
   *
   * @return 수정 불가 맵(전송 JSON 순서)
   */
  public Map<String, Double> citeIndex(PromptPayload payload) {
    if (payload == null) {
      return Map.of();
    }
    Map<String, Double> index = new LinkedHashMap<>();
    Map<String, Object> root = AdvisorJson.readMap(payload.json());
    if (root.get("market") instanceof Map<?, ?> market) {
      citeRows(index, "market.index", market.get("index"), List.of("code"), CITE_INDEX_COLUMNS);
      citeRows(index, "market.flow", market.get("flow"), List.of("mkt"), CITE_FLOW_COLUMNS);
      citeRows(index, "market.global", market.get("global"), List.of("sym"), CITE_GLOBAL_COLUMNS);
      citeRows(index, "market.link", market.get("link"), List.of("kr", "us"), CITE_LINK_COLUMNS);
      citeValue(index, "market.sigma5d", market.get("sigma5d"));
      citeRows(index, "market.trend", market.get("trend"), List.of("index"), CITE_TREND_COLUMNS);
    }
    if (root.get("sectors") instanceof Map<?, ?> sectors) {
      citeTable(index, "sectors", sectors.get("columns"), sectors.get("top"));
      citeTable(index, "sectors", sectors.get("columns"), sectors.get("bottom"));
    }
    if (root.get("theme") instanceof Map<?, ?> theme) {
      citeTable(index, "theme", theme.get("columns"), theme.get("rows"));
    }
    return Collections.unmodifiableMap(index);
  }

  /**
   * 객체 목록 블록(market.index 등)을 조회표에 넣는다. 행 이름은 keys 값을 점으로 이은 것이고, columns 중 JSON 에 없는 열은 null 이라 생략된 것이므로 NaN 으로 채운다.
   */
  private static void citeRows(Map<String, Double> index, String prefix, Object rows, List<String> keys, List<String> columns) {
    if (!(rows instanceof List<?> list)) {
      return;
    }
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> row) || keys.stream().anyMatch(k -> row.get(k) == null)) {
        continue;
      }
      String name = prefix + "." + String.join(".", keys.stream().map(k -> String.valueOf(row.get(k))).toList());
      citeValue(index, name, row);
      columns.forEach(c -> index.putIfAbsent(name + "." + c, Double.NaN));
    }
  }

  /**
   * columns/rows 표(sectors·theme)를 조회표에 넣는다. 첫 열이 행 코드이고, 표의 null 은 위치 보존을 위해 JSON 에 남아 있어 그대로 NaN 이 된다.
   */
  private static void citeTable(Map<String, Double> index, String prefix, Object columns, Object rows) {
    if (!(columns instanceof List<?> cols) || !(rows instanceof List<?> list)) {
      return;
    }
    for (Object item : list) {
      if (!(item instanceof List<?> row) || row.isEmpty() || row.getFirst() == null) {
        continue;
      }
      for (int i = 1; i < Math.min(cols.size(), row.size()); i++) {
        citeValue(index, prefix + "." + row.getFirst() + "." + cols.get(i), row.get(i));
      }
    }
  }

  /**
   * 값 하나를 넣는다: 숫자는 그대로, 불리언은 1.0/0.0(후보 secCons 와 같은 표기), null 은 NaN, 객체는 점 경로로 재귀, 그 밖(문자열·목록)은 넣지 않는다.
   */
  private static void citeValue(Map<String, Double> index, String name, Object value) {
    if (value == null) {
      index.put(name, Double.NaN);
    } else if (value instanceof Number n) {
      index.put(name, n.doubleValue());
    } else if (value instanceof Boolean flag) {
      index.put(name, flag ? 1.0 : 0.0);
    } else if (value instanceof Map<?, ?> nested) {
      nested.forEach((k, v) -> citeValue(index, name + "." + k, v));
    }
  }

  /**
   * news 블록을 자 상한 안으로: (후보별 3, 시장 12) → (2, 12) → (1, 12) → (1, 6) → (0, 6) → 없음.
   */
  NewsBlock fitNews(NewsBlock news) {
    if (news == null) {
      return null;
    }
    int max = properties.getNews().getMaxChars();
    int perTicker = properties.getNews().getPerTickerLimit();
    int market = properties.getNews().getMarketLimit();
    NewsBlock current = news;
    while (current != null && AdvisorJson.write(newsBlock(current)).length() > max) {
      if (perTicker > 1) {
        perTicker--;
      } else if (market > 6) {
        market = 6;
      } else if (perTicker == 1) {
        perTicker = 0;
      } else {
        return null;
      }
      current = news.trimmed(perTicker, market);
    }
    return current;
  }

  /**
   * news 블록 JSON: [id, "MM-dd HH:mm", 제목] 표 형태로 토큰을 아낀다.
   */
  static Map<String, Object> newsBlock(NewsBlock news) {
    Map<String, Object> n = new LinkedHashMap<>();
    n.put("asOf", news.asOf().toString());
    n.put("windowHours", news.windowHours());
    n.put("columns", List.of("id", "time", "title"));
    n.put("market", news.market().stream().map(h -> List.of(h.id(), h.time(), h.title())).toList());
    Map<String, Object> byTicker = new LinkedHashMap<>();
    news.byTicker().forEach((t, list) -> byTicker.put(t, list.stream().map(h -> List.of(h.id(), h.time(), h.title())).toList()));
    n.put("byTicker", byTicker);
    return n;
  }

  Map<String, Object> payload(MarketFeatures market, ScreeningResult screening, List<CandidateRow> candidates, Map<String, Object> scoreboard,
      List<LessonRow> lessons, Map<String, Double> weights, DataQuality quality) {
    return payload(market, screening, candidates, scoreboard, lessons, weights, quality, null);
  }

  Map<String, Object> payload(MarketFeatures market, ScreeningResult screening, List<CandidateRow> candidates, Map<String, Object> scoreboard,
      List<LessonRow> lessons, Map<String, Double> weights, DataQuality quality, NewsBlock news) {
    return payload(market, screening, candidates, scoreboard, lessons, weights, quality, news, null);
  }

  Map<String, Object> payload(MarketFeatures market, ScreeningResult screening, List<CandidateRow> candidates, Map<String, Object> scoreboard,
      List<LessonRow> lessons, Map<String, Double> weights, DataQuality quality, NewsBlock news, Map<String, Object> recentOutcomes) {
    return payload(market, screening, candidates, scoreboard, lessons, weights, quality, news, recentOutcomes, properties.getHorizonDays());
  }

  Map<String, Object> payload(MarketFeatures market, ScreeningResult screening, List<CandidateRow> candidates, Map<String, Object> scoreboard,
      List<LessonRow> lessons, Map<String, Double> weights, DataQuality quality, NewsBlock news, Map<String, Object> recentOutcomes, int horizonDays) {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("asOf", screening.baseDate().toString());
    root.put("horizonDays", horizonDays);
    root.put("pickUniverse", properties.getPickUniverse().getCode());

    Map<String, Object> m = new LinkedHashMap<>();
    List<Map<String, Object>> indices = new ArrayList<>();
    for (MarketFeatures.IndexFeature i : market.indices()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("code", i.code());
      row.put("name", i.name());
      row.put("close", round(i.close(), 2));
      row.put("r1", round(i.r1()));
      row.put("r5", round(i.r5()));
      row.put("r20", round(i.r20()));
      row.put("r60", round(i.r60()));
      row.put("distMa20", round(i.distMa20()));
      row.put("distMa60", round(i.distMa60()));
      indices.add(row);
    }
    m.put("index", indices);
    List<Map<String, Object>> flows = new ArrayList<>();
    for (MarketFeatures.FlowFeature f : market.flows()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("mkt", f.market());
      // advice-v10: 원 → 억원 정수. 원 그대로 넣으면 근거 문장에 단위 없는 13자리 숫자가 섞인다(10/13 판단 "-13048931")
      row.put("frgn1", AdvisorMath.eok(f.frgn1()));
      row.put("inst1", AdvisorMath.eok(f.inst1()));
      row.put("indi1", AdvisorMath.eok(f.indi1()));
      row.put("frgn5", AdvisorMath.eok(f.frgn5()));
      row.put("inst5", AdvisorMath.eok(f.inst5()));
      row.put("indi5", AdvisorMath.eok(f.indi5()));
      flows.add(row);
    }
    m.put("flow", flows);
    List<Map<String, Object>> global = new ArrayList<>();
    for (MarketFeatures.GlobalFeature g : market.global()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("sym", g.symbol());
      row.put("date", g.date().toString());
      row.put("close", round(g.close(), 2));
      row.put("r1", round(g.r1()));
      row.put("r5", round(g.r5()));
      row.put("r20", round(g.r20()));
      row.put("r60", round(g.r60()));
      global.add(row);
    }
    m.put("global", global);
    if (market.links() != null && !market.links().isEmpty()) {
      List<Map<String, Object>> links = new ArrayList<>();
      for (GlobalLink l : market.links()) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kr", l.krIndex());
        row.put("us", l.usSymbol());
        row.put("beta", round(l.beta(), 3));
        row.put("corr", round(l.corr(), 3));
        row.put("n", l.n());
        links.add(row);
      }
      m.put("link", links);
    }
    Map<String, Object> sigma = new LinkedHashMap<>();
    market.sigma5d().forEach((k, v) -> sigma.put(k, round(v)));
    m.put("sigma5d", sigma);
    if (market.trends() != null && !market.trends().isEmpty()) {
      m.put("trend", market.trends().stream().map(AdvicePromptBuilder::trendRow).toList());
    }
    root.put("market", m);

    // 관측 기준일·적용 구간·품질 — 새 루트 키는 market 뒤에 둔다 (asOf·horizonDays·market 순서에 기대는 소비자가 있다)
    root.put("dataAsOf", market.dataAsOf());
    if (market.entryDate() != null && market.exitDate() != null) {
      Map<String, Object> window = new LinkedHashMap<>();
      window.put("entry", market.entryDate().toString());
      window.put("exit", market.exitDate().toString());
      window.put("entryRule", "다음 영업일 시가");
      window.put("exitRule", horizonDays + "번째 영업일 종가");
      root.put("window", window);
    }
    root.put("dataQuality", (quality == null ? DataQuality.OK : quality).getCode());
    // advice-v8: 합성 국면·정책 표 — 규칙이 확정한 사실이고 한도는 가드가 강제한다(프롬프트 규칙 R1~R4)
    if (market.regime() != null) {
      root.put("regime", regimeBlock(market.regime()));
    }

    Map<String, Object> sectors = new LinkedHashMap<>();
    sectors.put("columns", SECTOR_COLUMNS);
    sectors.put("top", market.topSectors().stream().map(AdvicePromptBuilder::sectorRow).toList());
    sectors.put("bottom", market.bottomSectors().stream().map(AdvicePromptBuilder::sectorRow).toList());
    root.put("sectors", sectors);
    // advice-v8: 테마(KOSPI200 섹터 대분류) 강약 — sectors(KRX 업종) 옆. 후보 행의 theme 열이 code 와 조인된다
    if (market.regime() != null && market.regime().themes() != null && !market.regime().themes().isEmpty()) {
      Map<String, Object> theme = new LinkedHashMap<>();
      theme.put("columns", THEME_COLUMNS);
      theme.put("rows", market.regime().themes().stream().map(AdvicePromptBuilder::themeRow).toList());
      root.put("theme", theme);
    }

    Map<String, Object> cand = new LinkedHashMap<>();
    cand.put("columns", CANDIDATE_COLUMNS);
    cand.put("rows", candidates.stream().map(AdvicePromptBuilder::candidateRow).toList());
    root.put("candidates", cand);

    if (news != null && news.size() > 0) {
      root.put("news", newsBlock(news));
    }
    if (scoreboard != null && !scoreboard.isEmpty()) {
      root.put("scoreboard", scoreboard);
    }
    // note-v1: 확정 빈도표는 scoreboard(느린 층 실적) 뒤·lessons(규칙) 앞 — 둘 사이의 "관찰 표" 자리
    if (recentOutcomes != null && !recentOutcomes.isEmpty()) {
      root.put("recentOutcomes", recentOutcomes);
    }
    if (lessons != null && !lessons.isEmpty()) {
      List<Map<String, Object>> list = new ArrayList<>();
      for (LessonRow l : lessons) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", l.lessonId());
        row.put("condition", l.condition());
        row.put("text", l.lessonText());
        list.add(row);
      }
      root.put("lessons", list);
    }
    Map<String, Object> w = new LinkedHashMap<>();
    weights.forEach((k, v) -> w.put(k, round(v)));
    root.put("weights", w);
    return root;
  }

  /**
   * regime 블록(advice-v8): 추세·변동성 국면·백분위·σ20·합성 라벨과 정책 표 한도. 정책이 없으면(추세 없음) policy 키를 뺀다.
   */
  static Map<String, Object> regimeBlock(MarketRegime r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("index", r.indexCode());
    m.put("label", r.labelText());
    m.put("trend", r.trend() == null ? null : r.trend().getCode());
    m.put("trendScore", r.trendScore());
    m.put("vol", r.vol() == null ? null : r.vol().getCode());
    m.put("volPct", round(r.volPct(), 3));
    m.put("sigma20", round(r.sigma20()));
    m.put("volHistoryDays", r.volHistoryDays());
    if (r.policy() != null) {
      Map<String, Object> p = new LinkedHashMap<>();
      p.put("version", r.policy().version());
      p.put("longMax", r.policy().longMax());
      p.put("convictionCap", r.policy().convictionCap());
      p.put("enforced", true);
      m.put("policy", p);
    }
    return m;
  }

  /**
   * 테마 1행(THEME_COLUMNS 순). rs·rsEq·breadth 는 소수, leaders 는 대표 종목명 목록. 장기 판단(LongTermAdviseJob)도 같은 행을 쓴다.
   */
  static List<Object> themeRow(MarketRegime.Theme t) {
    List<Object> row = new ArrayList<>();
    row.add(t.code());
    row.add(t.members());
    row.add(round(t.rs5()));
    row.add(round(t.rs20()));
    row.add(round(t.rs60()));
    row.add(round(t.breadth(), 3));
    row.add(t.strength() == null ? null : t.strength().getCode());
    row.add(t.leaders() == null ? List.of() : t.leaders());
    row.add(round(t.rsEq20()));
    row.add(round(t.rsEq60()));
    return row;
  }

  /**
   * 규칙 추세 1행: 라벨·점수·성분·지속·이동평균·breadth·기저율. 라벨은 확정 사실이라 LLM 이 바꿀 수 없음을 프롬프트가 명시한다.
   */
  private static Map<String, Object> trendRow(MarketTrend t) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("index", t.indexCode());
    row.put("code", t.code().getCode());
    row.put("score", t.score());
    row.put("components", t.components());
    row.put("since", str(t.since()));
    row.put("days", t.days());
    row.put("close", round(t.close(), 2));
    row.put("ma20", round(t.ma20(), 2));
    row.put("ma60", round(t.ma60(), 2));
    row.put("ma120", round(t.ma120(), 2));
    row.put("breadth", round(t.breadth()));
    if (t.base() != null) {
      Map<String, Object> base = new LinkedHashMap<>();
      base.put("episodes", t.base().episodes());
      base.put("medianDays", round(t.base().medianDays(), 1));
      base.put("fwd5", forward(t.base().fwd5()));
      base.put("fwd20", forward(t.base().fwd20()));
      row.put("base", base);
    }
    return row;
  }

  private static Map<String, Object> forward(MarketTrend.Forward f) {
    Map<String, Object> m = new LinkedHashMap<>();
    if (f == null) {
      return m;
    }
    m.put("n", f.n());
    m.put("pUp", round(f.pUp()));
    m.put("mean", round(f.mean()));
    return m;
  }

  private static String str(java.time.LocalDate date) {
    return date == null ? null : date.toString();
  }

  /**
   * 섹터 1행(SECTOR_COLUMNS 순). cw5 는 %p, rs·mom 은 소수. consistent/overheated 는 불리언 그대로(null 이면 위치 보존을 위해 null).
   */
  private static List<Object> sectorRow(MarketFeatures.SectorFeature s) {
    List<Object> row = new ArrayList<>();
    row.add(s.code());
    row.add(s.name());
    row.add(round(s.cw5d()));
    row.add(round(s.rising()));
    row.add(round(s.nearHigh()));
    row.add(AdvisorMath.eok(s.frgn5()));
    row.add(s.members());
    row.add(round(s.rs5()));
    row.add(round(s.rs20()));
    row.add(round(s.rs60()));
    row.add(round(s.mom()));
    row.add(s.consistent());
    row.add(s.overheated());
    return row;
  }

  /**
   * 후보 1행(CANDIDATE_COLUMNS 순). secRs60·secCons(advice-v6) 는 후보 features 의 secRs5/20/60(스크리닝 feat CTE) 에서 온다.
   */
  private static List<Object> candidateRow(CandidateRow c) {
    Map<String, Object> f = c.features();
    List<Object> row = new ArrayList<>();
    row.add(c.ticker());
    row.add(c.stockName());
    row.add(c.sectorCode());
    row.add(round(c.quantScore()));
    row.add(round(num(f.get("r20"))));
    row.add(round(num(f.get("r60"))));
    row.add(round(num(f.get("distHigh52w"))));
    row.add(round(num(f.get("tvRatio"))));
    row.add(round(c.signals().containsKey("FOREIGN_FLOW") ? c.signals().get("FOREIGN_FLOW").raw() : null));
    row.add(round(c.signals().containsKey("INST_FLOW") ? c.signals().get("INST_FLOW").raw() : null));
    row.add(round(num(f.get("rsIdx20d"))));   // 2026-10-16: RS_INDEX 시그널 제외 뒤에도 같은 식(종목 − 지수 20일)을 feature 에서 읽는다
    row.add(round(num(f.get("per")), 2));
    row.add(round(num(f.get("pbr")), 2));
    row.add(round(num(f.get("vol20d"))));
    row.add(round(num(f.get("secRs60"))));
    row.add(secCons(f));
    row.add(f.get("theme") instanceof String theme ? theme : null);
    return row;
  }

  /**
   * 후보 소속 섹터의 세 구간 연속 초과(advice-v6): secRs5·secRs20·secRs60 이 모두 있고 전부 > 0 이면 1, 모두 있지만 하나라도 ≤ 0 이면 0,
   * 하나라도 없으면(업종 지수 없음·창 부족) null. 가드의 확신 클램프(AdviceGuard)도 같은 정의를 쓴다.
   */
  static Integer secCons(Map<String, Object> features) {
    if (features == null) {
      return null;
    }
    Double rs5 = num(features.get("secRs5"));
    Double rs20 = num(features.get("secRs20"));
    Double rs60 = num(features.get("secRs60"));
    if (rs5 == null || rs20 == null || rs60 == null) {
      return null;
    }
    return rs5 > 0 && rs20 > 0 && rs60 > 0 ? 1 : 0;
  }

  private static Double num(Object value) {
    return value instanceof Number n ? n.doubleValue() : null;
  }

  static Double round(Double value) {
    return round(value, 4);
  }

  static Double round(Double value, int digits) {
    return AdvisorMath.round(value, digits);
  }
}
