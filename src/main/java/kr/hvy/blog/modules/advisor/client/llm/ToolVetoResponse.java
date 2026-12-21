package kr.hvy.blog.modules.advisor.client.llm;

import java.util.List;

/**
 * 도구 섀도(LLM_TOOLS, advice-tools-v1, 2026-12-21) 판단 모델의 구조화 출력. 정량 스크리닝 후보 중 향후 보유에 부적합한 종목만 근거와 함께 뺀다.
 * 뺄 것이 없으면 vetoes 는 빈 배열이 정상 답이다. 저장 전 가드(ToolVetoGuard)가 후보 밖·중복·근거 없는 제외를 무효로 돌린다.
 *
 * @param vetoes  제외할 후보 (ticker 는 후보 enum)
 * @param summary 판단 총평 (300자 이내)
 */
public record ToolVetoResponse(List<Veto> vetoes, String summary) {

  /**
   * 제외 1건.
   *
   * @param ticker   제외할 후보 종목코드
   * @param reason   제외 사유 (도구 응답의 수치 인용, 150자 이내)
   * @param evidence 사유의 근거로 쓴 도구 이름 (허용된 도구 enum)
   */
  public record Veto(String ticker, String reason, List<String> evidence) {
  }
}
