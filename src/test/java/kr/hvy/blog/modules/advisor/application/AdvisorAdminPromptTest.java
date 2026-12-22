package kr.hvy.blog.modules.advisor.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 관리자 프롬프트 조회(GET /advices/{id}/prompt): 판단 run 의 LLM 변형 스냅샷을 변형 코드 키로 싣는다 — LLM_NONEWS·LLM_TOOLS(2026-12-21)·LLM_AA·LLM_V12(2026-12-22) 포함, 없는 변형은 키가 없다.
 */
@ExtendWith(MockitoExtension.class)
class AdvisorAdminPromptTest {

  @Mock
  private AdviceWriter adviceWriter;
  @Mock
  private PromptInputWriter promptInputs;
  @InjectMocks
  private AdvisorAdminController controller;

  @Test
  @DisplayName("LIVE·LLM_NOMEM·LLM_NONEWS·LLM_TOOLS·LLM_AA·LLM_V12 스냅샷을 변형 코드 키로 돌려주고, 스냅샷이 없는 변형은 키를 만들지 않는다")
  void promptIncludesAllLlmVariants() {
    when(adviceWriter.findById(842L)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(842L).runId(77L).build()));
    for (AdviceVariant variant : AdvisorAdminController.PROMPT_VARIANTS) {
      when(promptInputs.find(77L, variant)).thenReturn(Optional.of(row(variant)));
    }

    Map<String, PromptInputRow> result = controller.prompt(842L);

    assertThat(result).containsOnlyKeys("LIVE", "LLM_NOMEM", "LLM_NONEWS", "LLM_TOOLS", "LLM_AA", "LLM_V12");
    assertThat(result.get("LLM_TOOLS").variant()).isEqualTo(AdviceVariant.LLM_TOOLS);

    // 섀도가 돌지 않은 run(도구 섀도 꺼짐 등)은 기존처럼 있는 변형만 — 응답 키는 고정 목록이 아니다
    when(promptInputs.find(77L, AdviceVariant.LLM_NONEWS)).thenReturn(Optional.empty());
    when(promptInputs.find(77L, AdviceVariant.LLM_TOOLS)).thenReturn(Optional.empty());
    when(promptInputs.find(77L, AdviceVariant.LLM_AA)).thenReturn(Optional.empty());
    when(promptInputs.find(77L, AdviceVariant.LLM_V12)).thenReturn(Optional.empty());
    assertThat(controller.prompt(842L)).containsOnlyKeys("LIVE", "LLM_NOMEM");
  }

  /** 변형별 최소 스냅샷 행 */
  private static PromptInputRow row(AdviceVariant variant) {
    return new PromptInputRow(77L, variant, "v", "sha", "{}", "{}", null);
  }
}
