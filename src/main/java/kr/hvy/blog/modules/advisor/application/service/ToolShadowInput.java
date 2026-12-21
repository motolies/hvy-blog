package kr.hvy.blog.modules.advisor.application.service;

import java.time.LocalDate;
import java.util.List;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.PromptPayload;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;

/**
 * 도구 섀도(LLM_TOOLS, 2026-12-21) 입력 — 같은 run 의 LIVE 판단과 같은 기준일·입력·후보. {@link AdviseJob} 이 LIVE 저장·발행 뒤 만들어
 * {@link ToolShadowRunner#run} 에 넘긴다. 구현체는 이 값만으로 LLM_TOOLS 헤더·후보·픽을 저장할 수 있다(LLM 섀도 저장과 같은 재료).
 *
 * @param baseDate     판단 기준일. AdviseJob 은 오늘(KST)일 때만 부른다 — 도구가 돌려주는 KIS 시점값을 과거로 되돌릴 수 없어서다
 * @param kind         판단 종류(현재 DAILY 만 — 학습 루프 종류). 헤더 advice_kind, LIVE 프롬프트 버전 식별({@link AdviseJob#promptVersion})
 * @param horizonDays  결정 호라이즌(거래일) — 헤더 horizon_days
 * @param payload      LIVE 와 같은 사용자 메시지(JSON)와 스키마 재료(candidateTickers·sectorCodes·newsIds). 뉴스·메모리 블록도 LIVE 그대로다
 * @param included     LIVE 프롬프트에 실린 후보(입력 길이 절단 뒤, 점수 순, 교훈 태깅 포함) — 헤더의 후보 스냅샷이자 "남길/뺄" 판단 대상
 * @param market       시장 특징 — 추세(trend_kospi·trend_kosdaq·trend_json)·국면(regime_json, 정책 표는 LIVE 와 같은 사본)·데이터 기준일·적용 구간(entry·exit)
 * @param weightSet    LIVE 스크리닝 가중치 세트 — 헤더 weight_set_id
 * @param dataQuality  입력 품질(게이트 결정) — 헤더 data_quality. DEGRADED 면 KPI·학습에서 빠진다
 * @param liveProvider 이 run 의 LIVE 판단에 답한 공급자(표시가 없으면 null). 섀도 호출이 다른 공급자로 답하면 저장하지 않는다(기존 LLM 섀도 규칙)
 * @param liveAdviceId 같은 run 의 LIVE 헤더 advice_id — 비교·메타 기록용
 */
public record ToolShadowInput(
    LocalDate baseDate,
    AdviceKind kind,
    int horizonDays,
    PromptPayload payload,
    List<CandidateRow> included,
    MarketFeatures market,
    WeightSet weightSet,
    DataQuality dataQuality,
    LlmProvider liveProvider,
    long liveAdviceId) {

  /**
   * 후보 목록은 LIVE 쪽 리스트(subList 뷰)와 분리된 사본으로 고정한다.
   */
  public ToolShadowInput {
    included = List.copyOf(included);
  }
}
