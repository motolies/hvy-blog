package kr.hvy.blog.modules.advisor.application.service;

/**
 * 도구 섀도(LLM_TOOLS, 2026-12-21) 실행기. {@link AdviseJob} 이 LIVE 발행 뒤 SHADOW_NOMEM·SHADOW_NONEWS 다음의 SHADOW_TOOLS 단계에서 부른다.
 * 빈이 없으면 그 단계를 건너뛴다(no-op 구현을 두지 않는다).
 * <p>
 * AdviseJob 이 부르기 전에 거르는 조건: 학습 루프가 아닌 종류(ADHOC·H20), {@code advisor.shadow.tools.enabled=false}, 기준일이 오늘(KST)이 아님.
 * <p>
 * 구현체 계약:
 * <ul>
 *   <li>판단 LLM 에 도구({@code advisor.shadow.tools.names} 에 있는 것만, 호출 상한·마감은 {@code advisor.shadow.tools.*})를 주고
 *       {@link ToolShadowInput#included()} 중 "뺄 종목" 만 받는다. 도구는 기준일 이하 데이터만 돌려준다(룩어헤드 금지)</li>
 *   <li>저장: variant {@code LLM_TOOLS} 헤더 1행 — 종류·호라이즌·가중치 세트·입력 품질·추세·국면·적용 구간은 입력값 그대로. 후보는 included 전부,
 *       픽은 남긴 후보 전부를 LONG·확신 0.55 로(후보 순서), 뺀 후보는 헤더 diff_json.drop [{ticker, reason}] 에 둔다 — KPI 부가가치(픽 − 후보군)가 곧 제외 효과가 된다</li>
 *   <li>같은 기준일·종류의 LLM_TOOLS 헤더가 이미 있으면 아무것도 하지 않는다(재실행 안전)</li>
 *   <li>LLM 호출마다 {@link AdvisorExecution#recordLlmUsage} 로 사용량·비용을 누적한다. 섀도가 {@link ToolShadowInput#liveProvider()} 와 다른 공급자로
 *       답했으면(둘 다 알려져 있고 다름) 저장하지 않고 {@link AdviseJob#SHADOW_PROVIDER_MISMATCH}{@code + ".LLM_TOOLS"} 메타만 남긴다</li>
 *   <li>도구 호출의 인자·응답 전문은 tb_advisor_tool_call(run_id, variant, seq) 에 남긴다(재현용)</li>
 *   <li>예외는 던져도 된다 — SHADOW_TOOLS 는 격리 단계라 run 이 PARTIAL 로 남을 뿐 LIVE 저장·발행에는 영향이 없다</li>
 * </ul>
 */
public interface ToolShadowRunner {

  /**
   * 도구 섀도 1회를 돌려 LLM_TOOLS 변형으로 저장한다(발행 없음).
   *
   * @param execution 같은 run 의 실행 컨텍스트(사용량·메타·취소 감지)
   * @param input     LIVE 와 같은 기준일·입력·후보
   */
  void run(AdvisorExecution execution, ToolShadowInput input);
}
