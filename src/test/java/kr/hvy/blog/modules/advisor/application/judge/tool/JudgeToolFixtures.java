package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.service.ToolShadowInput;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.MarketTrend;
import kr.hvy.blog.modules.advisor.domain.model.PromptPayload;

/**
 * 도구 판단 테스트 공용 입력 — 후보·시장 특징·ToolShadowInput.
 */
final class JudgeToolFixtures {

  /** 판단 기준일(금요일) */
  static final LocalDate BASE = LocalDate.of(2026, 12, 18);

  private JudgeToolFixtures() {
  }

  /** 6자리 종목코드 000001 … */
  static String ticker(int i) {
    return String.format("%06d", i);
  }

  /** 후보 n개(000001 부터, 점수 내림차순, 기준일 원 종가 10,000원) */
  static List<CandidateRow> candidates(int n) {
    List<CandidateRow> rows = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      rows.add(CandidateRow.builder().ticker(ticker(i)).quantRank(i).quantScore(1.0 - i * 0.01).stockName("종목" + i).marketType("KOSPI")
          .benchIndexCode("0001").sectorCode("G25").sectorName("반도체").signals(Map.of()).features(Map.of("r20", 0.01))
          .refRawClose(new BigDecimal("10000")).refAdjClose(10000.0).build());
    }
    return rows;
  }

  /** 추세(KOSPI BULL·KOSDAQ SIDEWAYS)·적용 구간이 있는 최소 시장 특징 */
  static MarketFeatures market() {
    List<MarketTrend> trends = List.of(
        MarketTrend.builder().indexCode("0001").tradeDate(BASE).code(MarketTrendCode.BULL).rawCode(MarketTrendCode.BULL).score(4).build(),
        MarketTrend.builder().indexCode("1001").tradeDate(BASE).code(MarketTrendCode.SIDEWAYS).rawCode(MarketTrendCode.SIDEWAYS).score(0).build());
    return new MarketFeatures(BASE, List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), BASE.minusDays(1), 1, BASE, BASE,
        BASE.plusDays(3), BASE.plusDays(7), trends, List.of(), BASE);
  }

  /** LIVE 와 같은 입력(후보 n개) */
  static ToolShadowInput input(List<CandidateRow> included, LlmProvider liveProvider) {
    PromptPayload payload = new PromptPayload("{\"asOf\":\"2026-12-18\",\"candidates\":[]}", included.stream().map(CandidateRow::ticker).toList(),
        List.of("G25"), included.size(), false, 1000, List.of("N1"));
    return new ToolShadowInput(BASE, AdviceKind.DAILY, 5, payload, included, market(), null, DataQuality.OK, liveProvider, 77L);
  }
}
