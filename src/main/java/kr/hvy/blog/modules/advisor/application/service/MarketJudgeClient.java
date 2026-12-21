package kr.hvy.blog.modules.advisor.application.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.client.llm.AdviceResponse;
import kr.hvy.blog.modules.advisor.client.llm.LlmChatOptions;
import kr.hvy.blog.modules.advisor.client.llm.LlmJsonSchema;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.client.llm.LlmResponses;
import kr.hvy.blog.modules.advisor.client.llm.LlmTokenUsage;
import kr.hvy.blog.modules.advisor.domain.model.PromptPayload;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;

/**
 * 판단 모델 호출. 시스템 프롬프트는 정적 리소스, 사용자 메시지는 완성된 JSON 문자열, 출력은 strict JSON 스키마(후보 enum) 로 강제한다 —
 * 스키마는 공급자 중립 {@link LlmJsonSchema} 로 넘기고 응답하는 공급자 모델이 자기 요청 형식으로 옮긴다(OpenAI {@code text.format}, Claude {@code output_config.format}).
 * 스키마 이름은 응답 레코드 클래스명이다.
 * <p>
 * <b>공급자 구현 패키지({@code client.openai}·{@code client.claude})에 의존하지 않는다</b>(2026-11-11). 옵션은 {@link LlmChatOptions}, 종료 사유·공급자 표시는
 * {@link LlmResponses}, 추론·캐시 토큰은 {@link LlmTokenUsage} 로만 읽는다 — ChatClient 가 폴백 래퍼(Claude 1순위 → OpenAI) 위에 올라가도 이 클래스는 그대로다.
 * <p>
 * ChatClient 를 받아 만드는 얇은 래퍼라 테스트에서 가짜 HTTP 클라이언트 위의 진짜 공급자 모델로 대체할 수 있다. 운영에서는 AdvisorAiConfig 가
 * judge/assist 두 빈(+ 도구 판단용 judgeTools, 2026-12-21)으로 등록하고 잡 생성자가 @Qualifier 로 받는다(잡에 생성자를 둘 두던 방식은 기동 실패, 2026-09-13).
 * 요청의 {@code .options(...)} 는 ChatClient 의 기본 옵션이 아니라 <b>ChatModel 의 기본 옵션</b> 위에 병합되므로 여기서는 스키마만 넘기고
 * model·출력 토큰 상한은 역할별 공급자 모델 빈이 정한다(AdvisorAiConfig 참고). 재시도·폴백은 공급자 클라이언트와 폴백 래퍼가 담당하고, 여기서 예외가 나면 그날 판단을 건너뛴다(부분 추천 금지).
 */
@Slf4j
public class MarketJudgeClient {

  /** AdvisorAiConfig 가 등록하는 빈 이름 — 판단용(judge 모델) / 보조용(assist 모델). 잡 생성자의 @Qualifier 와 같은 상수를 쓴다 */
  public static final String JUDGE_BEAN = "judgeClient";
  public static final String ASSIST_BEAN = "assistClient";
  /** 도구 판단용(judge 모델 + 도구 루프 상한·강제 마무리, 2026-12-21 LLM_TOOLS 섀도) — {@link #callWithTools} 를 부르는 쪽이 받는다 */
  public static final String JUDGE_TOOLS_BEAN = "judgeToolsClient";

  /**
   * 호출 1건의 결과: 파싱된 응답 + 원문 + 사용량. provider 는 이 응답을 만든 공급자 — 공급자 표시가 없는 응답(테스트 스텁)이면 null.
   * 잡은 이 값으로 비용 단가를 고르고, LIVE 와 섀도·재현성 재실행이 같은 공급자였는지 가린다.
   */
  public record JudgeResult(AdviceResponse response, String rawText, Usage usage, int reasoningTokens, int cachedTokens, String model,
                            String responseId, Map<String, Object> options, LlmProvider provider) {
  }

  private final ChatClient chatClient;
  private final String modelHint;

  public MarketJudgeClient(ChatClient chatClient, String modelHint) {
    this.chatClient = chatClient;
    this.modelHint = modelHint;
  }

  /** 임의 구조화 출력 호출 1건의 결과. provider 는 {@link JudgeResult} 와 같다(공급자 표시가 없으면 null) */
  public record CallResult<T>(T value, String rawText, Usage usage, int reasoningTokens, int cachedTokens, String model, String responseId,
                              Map<String, Object> options, LlmProvider provider) {
  }

  /**
   * 판단을 요청한다. schemaJson 은 그날 후보 티커가 enum 으로 박힌 스키마다.
   */
  public JudgeResult judge(String systemPrompt, PromptPayload payload, String schemaJson) {
    CallResult<AdviceResponse> r = call(systemPrompt, payload.json(), schemaJson, AdviceResponse.class);
    return new JudgeResult(r.value(), r.rawText(), r.usage(), r.reasoningTokens(), r.cachedTokens(), r.model(), r.responseId(), r.options(),
        r.provider());
  }

  /**
   * strict JSON 스키마로 구조화 출력을 받는 범용 호출 (교훈 제안·재현성 측정도 이 경로). JSON 파싱 전에 finishReason 을 먼저 본다 —
   * 출력 상한 절단(LENGTH)·기타 미완(INCOMPLETE)·거부(REFUSAL)를 파싱 실패로 뭉개지 않고 원인 그대로 예외에 싣는다.
   * <p>
   * options 맵은 {@code tb_advisor_prompt_input.options_json} 으로 저장된다. 어느 공급자가 답했는지({@code provider})와 1순위 대신 폴백이 답한
   * 사유({@code fallbackReason})를 여기에 남겨야 사후에 판단 주체를 가를 수 있다 — 표시가 없는 응답이면 키 자체를 넣지 않는다.
   */
  public <T> CallResult<T> call(String systemPrompt, String userJson, String schemaJson, Class<T> type) {
    LlmJsonSchema schema = new LlmJsonSchema(type.getSimpleName(), AdvisorJson.MAPPER.readTree(schemaJson));
    long started = System.currentTimeMillis();
    ChatResponse response = chatClient.prompt()
        .system(systemPrompt)
        .user(userJson)
        .options(LlmChatOptions.builder().jsonSchema(schema))
        .call()
        .chatResponse();
    return toCallResult(response, type, schema, schemaJson, started, null);
  }

  /**
   * 도구 루프 호출 1건의 결과(2026-12-21, LLM_TOOLS 섀도). result 의 usage 는 Spring AI 가 라운드를 합산한 값(prompt·completion·cache)이고
   * reasoningTokens 는 라운드별 native usage 를 이 클래스가 직접 누적한 값이다({@link ToolRounds}).
   *
   * @param result    최종 라운드의 구조화 출력 + 누적 사용량. options 에 tools·toolRounds·toolCalls 가 더해진다
   * @param rounds    모델 호출(라운드) 수 — 도구 없이 바로 답하면 1
   * @param toolCalls 모델이 요청한 도구 호출 수(상한·마감으로 실행되지 않은 것 포함)
   */
  public record ToolsResult<T>(CallResult<T> result, int rounds, int toolCalls) {
  }

  /**
   * 도구를 주고 strict JSON 스키마로 최종 답을 받는다(2026-12-21, LLM_TOOLS 섀도). 도구 루프는 ChatClient 의 ToolCallingAdvisor 가 돌리고 —
   * 이 클라이언트가 올라간 ChatClient 빈(AdvisorAiConfig.judgeToolsChatClient)에 ToolCallingManager 상한·강제 마무리가 걸려 있다 —
   * 여기서는 라운드마다 마감을 검사하고 사용량을 모은다. 중간 라운드(tool_use)는 파싱하지 않고 마지막 라운드만 {@link #call} 과 같은 규칙으로 검증한다
   * (null·절단·미완·거부·빈 본문·파싱 실패 → IllegalStateException, 마지막 라운드가 도구 호출로 끝나도 예외).
   * <p>
   * 마감: deadline 이 지난 뒤 시작하는 라운드는 1번만 허용한다 — 그 라운드는 도구가 돌려준 마감 오류를 보고 답할 기회다. 그 뒤에도 도구를 부르면
   * 다음 라운드를 시작하지 않고 예외로 끊는다(판단용 Claude 타임아웃 300초·재시도 2회라 라운드 하나가 길다).
   *
   * @param tools       LLM 에 줄 도구 콜백(호출측이 허용 목록으로 거른 것)
   * @param toolContext 도구 메서드가 ToolContext 로 받는 요청 범위 값(모델에는 노출되지 않는다)
   * @param deadline    소프트 마감. null 이면 검사하지 않는다
   */
  public <T> ToolsResult<T> callWithTools(String systemPrompt, String userJson, String schemaJson, Class<T> type, List<ToolCallback> tools,
      Map<String, Object> toolContext, Instant deadline) {
    LlmJsonSchema schema = new LlmJsonSchema(type.getSimpleName(), AdvisorJson.MAPPER.readTree(schemaJson));
    ToolRounds rounds = new ToolRounds(deadline);
    long started = System.currentTimeMillis();
    ChatResponse response = chatClient.prompt()
        .system(systemPrompt)
        .user(userJson)
        .options(LlmChatOptions.builder().jsonSchema(schema))
        .tools(List.copyOf(tools))
        .toolContext(toolContext == null ? Map.of() : toolContext)
        .advisors(rounds)
        .call()
        .chatResponse();
    if (LlmResponses.FINISH_TOOL_CALLS.equals(LlmResponses.finishReason(response))) {
      throw new IllegalStateException("판단 모델이 도구 호출로 끝나 답이 없습니다 (rounds=" + rounds.rounds() + ")");
    }
    Map<String, Object> toolOptions = new LinkedHashMap<>();
    toolOptions.put("tools", tools.stream().map(t -> t.getToolDefinition().name()).sorted().toList());
    toolOptions.put("toolRounds", rounds.rounds());
    toolOptions.put("toolCalls", rounds.toolCalls());
    CallResult<T> result = toCallResult(response, type, schema, schemaJson, started, new ToolExtras(toolOptions, rounds.reasoningTokens()));
    return new ToolsResult<>(result, rounds.rounds(), rounds.toolCalls());
  }

  /** 도구 호출이 결과에 더하는 값 — options 추가 키와 라운드 누적 추론 토큰 */
  private record ToolExtras(Map<String, Object> options, int reasoningTokens) {
  }

  /**
   * 최종 응답 검증·파싱·옵션 기록. finishReason 을 JSON 파싱보다 먼저 본다 — 출력 상한 절단(LENGTH)·기타 미완(INCOMPLETE)·거부(REFUSAL)를
   * 파싱 실패로 뭉개지 않고 원인 그대로 예외에 싣는다. tools 가 null 이면 도구 없는 단발 호출({@link #call})이다.
   */
  private <T> CallResult<T> toCallResult(ChatResponse response, Class<T> type, LlmJsonSchema schema, String schemaJson, long started, ToolExtras tools) {
    if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
      throw new IllegalStateException("판단 모델이 빈 응답을 돌려줬습니다");
    }
    String text = response.getResult().getOutput().getText();
    LlmProvider provider = LlmResponses.provider(response);
    String finishReason = LlmResponses.finishReason(response);
    if (LlmResponses.FINISH_LENGTH.equals(finishReason)) {
      throw new IllegalStateException("판단 모델 출력이 출력 토큰 상한에서 잘렸습니다" + (provider == null ? "" : "(공급자 " + provider.name() + ")")
          + " — advisor.model.*-max-completion-tokens(OpenAI) / advisor.claude.*-max-tokens(Claude) 를 확인하세요");
    }
    if (LlmResponses.FINISH_INCOMPLETE.equals(finishReason)) {
      throw new IllegalStateException("판단 모델 응답이 미완입니다: " + LlmResponses.incompleteReason(response));
    }
    if (LlmResponses.FINISH_REFUSAL.equals(finishReason)) {
      throw new IllegalStateException("판단 모델이 응답을 거부했습니다: " + text);
    }
    if (text == null || text.isBlank()) {
      throw new IllegalStateException("판단 모델 응답 본문이 비어 있습니다");
    }
    T parsed = AdvisorJson.read(text, type);
    ChatResponseMetadata metadata = response.getMetadata();
    Usage usage = metadata == null ? null : metadata.getUsage();
    String model = metadata == null || metadata.getModel() == null || metadata.getModel().isBlank() ? modelHint : metadata.getModel();
    String fallbackReason = LlmResponses.fallbackReason(response);
    Map<String, Object> options = new LinkedHashMap<>();
    options.put("model", model);
    if (provider != null) {
      options.put("provider", provider.name());
    }
    if (fallbackReason != null) {
      options.put("fallbackReason", fallbackReason);
    }
    options.put("responseFormat", "json_schema/strict");
    options.put("schemaName", schema.name());
    options.put("schemaChars", schemaJson.length());
    if (tools != null) {
      options.putAll(tools.options());
    }
    options.put("latencyMs", System.currentTimeMillis() - started);
    int reasoning = tools == null ? reasoningTokens(usage) : tools.reasoningTokens();
    if (tools == null) {
      log.info("LLM 구조화 호출: type={}, provider={}, model={}, fallbackReason={}, in={}, out={}, {}ms", type.getSimpleName(), provider, model,
          fallbackReason, usage == null ? null : usage.getPromptTokens(), usage == null ? null : usage.getCompletionTokens(), options.get("latencyMs"));
    } else {
      log.info("LLM 도구 호출: type={}, provider={}, model={}, fallbackReason={}, rounds={}, toolCalls={}, in={}, out={}, reasoning={}, {}ms",
          type.getSimpleName(), provider, model, fallbackReason, options.get("toolRounds"), options.get("toolCalls"),
          usage == null ? null : usage.getPromptTokens(), usage == null ? null : usage.getCompletionTokens(), reasoning, options.get("latencyMs"));
    }
    return new CallResult<>(parsed, text, usage, reasoning, cachedTokens(usage), model,
        metadata == null ? null : metadata.getId(), options, provider);
  }

  /**
   * 도구 루프의 라운드(모델 호출 1회)마다 끼어드는 어드바이저 — 호출 1건마다 새로 만든다. ToolCallingAdvisor 보다 하류(order 가 큼)라
   * 그 어드바이저가 라운드마다 부르는 체인 사본 안에서 돈다.
   * <ul>
   *   <li>마감: deadline 뒤에 시작하는 라운드는 {@value #MAX_ROUNDS_AFTER_DEADLINE}번만 허용하고 그다음은 예외로 끊는다</li>
   *   <li>도구 호출 수: 라운드 응답의 toolCalls 합(모델이 요청한 수)</li>
   *   <li>추론 토큰: Spring AI 의 라운드 합산은 native usage({@link LlmTokenUsage})를 버리므로 여기서 모은다. 공급자 계약이 둘로 갈린다 —
   *       Claude 모델은 라운드 값을 싣고(합산), OpenAI 모델은 그 턴의 누적값을 싣는다(마지막 값). 그래서 공급자 표시로 나눠 더한다.
   *       턴 도중 폴백(STICKY)하면 Claude 앞 라운드 합 + OpenAI 누적이 된다</li>
   * </ul>
   */
  static final class ToolRounds implements CallAdvisor {

    /** 마감 뒤에 시작해도 되는 라운드 수 — 마감 오류를 본 모델이 답할 기회 1번 */
    static final int MAX_ROUNDS_AFTER_DEADLINE = 1;
    /** ToolCallingAdvisor(DEFAULT_ORDER) 하류, 모델 호출 어드바이저(LOWEST_PRECEDENCE) 상류 */
    static final int ORDER = ToolCallingAdvisor.DEFAULT_ORDER + 1000;

    private final Instant deadline;
    private int rounds;
    private int roundsAfterDeadline;
    private int toolCalls;
    private int summedReasoning;
    private int cumulativeReasoning;

    ToolRounds(Instant deadline) {
      this.deadline = deadline;
    }

    @Override
    public String getName() {
      return "advisorToolRounds";
    }

    @Override
    public int getOrder() {
      return ORDER;
    }

    /**
     * 라운드 1회: 마감 검사 → 모델 호출(체인 다음) → 도구 호출 수·추론 토큰 누적.
     *
     * @throws IllegalStateException 마감 뒤 라운드가 허용 수를 넘을 때
     */
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
      if (deadline != null && Instant.now().isAfter(deadline) && ++roundsAfterDeadline > MAX_ROUNDS_AFTER_DEADLINE) {
        throw new IllegalStateException("도구 판단 마감(" + deadline + ") 뒤에도 도구 호출이 이어져 중단합니다 (rounds=" + rounds + ", toolCalls=" + toolCalls + ")");
      }
      rounds++;
      ChatClientResponse response = chain.nextCall(request);
      record(response == null ? null : response.chatResponse());
      return response;
    }

    /**
     * 라운드 응답 1건의 도구 호출 수·추론 토큰을 더한다.
     */
    private void record(ChatResponse round) {
      if (round == null) {
        return;
      }
      for (Generation generation : round.getResults()) {
        if (generation != null && generation.getOutput() != null) {
          toolCalls += generation.getOutput().getToolCalls().size();
        }
      }
      Usage usage = round.getMetadata() == null ? null : round.getMetadata().getUsage();
      if (usage != null && usage.getNativeUsage() instanceof LlmTokenUsage details) {
        if (LlmResponses.provider(round) == LlmProvider.OPENAI) {
          cumulativeReasoning = details.reasoningTokens();
        } else {
          summedReasoning += details.reasoningTokens();
        }
      }
    }

    int rounds() {
      return rounds;
    }

    int toolCalls() {
      return toolCalls;
    }

    int reasoningTokens() {
      return summedReasoning + cumulativeReasoning;
    }
  }

  /**
   * 공급자 native usage({@link LlmTokenUsage})의 추론 토큰 (없으면 0). OpenAI·Claude 모델 모두 이 record 를 native usage 로 싣는다.
   */
  public static int reasoningTokens(Usage usage) {
    if (usage != null && usage.getNativeUsage() instanceof LlmTokenUsage details) {
      return details.reasoningTokens();
    }
    return 0;
  }

  /**
   * 공급자 native usage 의 캐시 적중 입력 토큰 (없으면 0). native 가 없으면 Spring AI 가 라운드 합산해 주는 cacheReadInputTokens 로 대신한다.
   */
  public static int cachedTokens(Usage usage) {
    if (usage == null) {
      return 0;
    }
    if (usage.getNativeUsage() instanceof LlmTokenUsage details) {
      return details.cachedTokens();
    }
    return usage.getCacheReadInputTokens() == null ? 0 : usage.getCacheReadInputTokens().intValue();
  }
}
