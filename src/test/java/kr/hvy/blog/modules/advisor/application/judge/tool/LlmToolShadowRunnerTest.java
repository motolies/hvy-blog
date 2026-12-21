package kr.hvy.blog.modules.advisor.application.judge.tool;

import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.BASE;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.candidates;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.input;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.ticker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.application.service.AdviseJob;
import kr.hvy.blog.modules.advisor.application.service.AdvisorExecution;
import kr.hvy.blog.modules.advisor.application.service.MarketJudgeClient;
import kr.hvy.blog.modules.advisor.application.service.PromptResources;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse.Veto;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 도구 섀도 러너의 계약(ToolShadowRunner javadoc) — MarketJudgeClient 는 목이다(도구 루프·응답 검증은 MarketJudgeClientTest·공급자 모델 테스트가 본다).
 * 저장 내용(헤더·후보·픽 = 후보 − 유효 제외·diff_json.drop), 무효 제외, 공급자 불일치 미저장, 이미 있으면 생략, 전부 제외 0픽, 도구 목록(허용 이름·KIS 설정).
 */
class LlmToolShadowRunnerTest {

  private static final String REASON = "공매도 비중 5일 평균 8.2%로 급증해 하락 압력이 크다";

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final KisProperties kisProperties = new KisProperties();
  private final MarketJudgeClient judge = mock(MarketJudgeClient.class);
  private final AdviceWriter adviceWriter = mock(AdviceWriter.class);
  private final PromptInputWriter promptInputs = mock(PromptInputWriter.class);
  private final ToolCallWriter toolCalls = mock(ToolCallWriter.class);
  private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
  private final List<CandidateRow> included = candidates(5);
  private LlmToolShadowRunner runner;
  private AdvisorExecution execution;
  /** 모델 응답이 오기 전에 "도구가 조회한" (도구, 종목) — 세션에 근거를 남긴다 */
  private Map<String, List<String>> coverage = Map.of("marketStats", List.of(ticker(1), ticker(2)));
  private LlmProvider shadowProvider = LlmProvider.CLAUDE;
  private ToolVetoResponse reply;
  /** judge 가 받은 도구 이름 */
  private List<String> givenTools;

  @BeforeEach
  void setUp() {
    kisProperties.setAppKey("k");
    kisProperties.setAppSecret("s");
    JudgeToolSupport support = mock(JudgeToolSupport.class);
    runner = new LlmToolShadowRunner(properties, kisProperties, judge, new PromptResources(), adviceWriter, promptInputs, toolCalls,
        new JudgeMarketToolkit(support, mock(NamedParameterJdbcTemplate.class)), new JudgeKisToolkit(support, mock(KisMarketDataPort.class)), txManager);
    execution = new AdvisorExecution(AdvisorRun.builder().runId(42L).jobType(AdvisorJobType.ADVISE).triggerType(AdvisorTriggerType.SCHEDULER).build(),
        BASE, properties);
    when(adviceWriter.find(any(), any(), any())).thenReturn(Optional.empty());
    when(adviceWriter.insertHeader(any())).thenReturn(901L);
    when(toolCalls.maxSeq(anyLong(), any())).thenReturn(0);
    reply = new ToolVetoResponse(List.of(new Veto(ticker(2), REASON, List.of("marketStats"))), "공매도 급증 1종목을 뺐다");
    when(judge.callWithTools(any(), any(), any(), eq(ToolVetoResponse.class), any(), any(), any())).thenAnswer(invocation -> {
      List<ToolCallback> tools = invocation.getArgument(4);
      givenTools = tools.stream().map(t -> t.getToolDefinition().name()).toList();
      JudgeToolSession session = JudgeToolSession.from(new ToolContext(invocation.getArgument(5))).orElseThrow();
      coverage.forEach(session::cover);
      MarketJudgeClient.CallResult<ToolVetoResponse> call = new MarketJudgeClient.CallResult<>(reply, "{\"raw\":true}", new DefaultUsage(1000, 200), 50, 300,
          "claude-judge-x", "msg_9", Map.of("model", "claude-judge-x", "provider", shadowProvider.name()), shadowProvider);
      return new MarketJudgeClient.ToolsResult<>(call, 3, 4);
    });
  }

  private AdviceHeader savedHeader() {
    ArgumentCaptor<AdviceHeader> captor = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter).insertHeader(captor.capture());
    return captor.getValue();
  }

  @SuppressWarnings("unchecked")
  private List<PickRow> savedPicks() {
    ArgumentCaptor<List<PickRow>> captor = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(901L), captor.capture());
    return captor.getValue();
  }

  @Test
  @DisplayName("저장: LLM_TOOLS 헤더(입력값 그대로·방향 콜 null·diff_json.drop·liveAdviceId) + 후보 전부 + 픽 = 남긴 후보(LONG·0.55·후보 순) + 입력 스냅샷, 한 트랜잭션")
  void 저장내용() {
    runner.run(execution, input(included, LlmProvider.CLAUDE));

    AdviceHeader h = savedHeader();
    assertThat(h.runId()).isEqualTo(42L);
    assertThat(h.baseDate()).isEqualTo(BASE);
    assertThat(h.adviceKind()).isEqualTo(AdviceKind.DAILY);
    assertThat(h.variant()).isEqualTo(AdviceVariant.LLM_TOOLS);
    assertThat(h.horizonDays()).isEqualTo(5);
    assertThat(h.regimeCode()).isNull();
    assertThat(h.kospiDir()).isNull();
    assertThat(h.kosdaqDir()).isNull();
    assertThat(h.pUp()).isNull();
    assertThat(h.leadingSectors()).isNull();
    assertThat(h.trendKospi()).isEqualTo(MarketTrendCode.BULL);
    assertThat(h.trendKosdaq()).isEqualTo(MarketTrendCode.SIDEWAYS);
    assertThat(h.entryDate()).isEqualTo(BASE.plusDays(3));
    assertThat(h.exitDate()).isEqualTo(BASE.plusDays(7));
    assertThat(h.dataAsOf()).containsEntry("domestic", "2026-12-18");
    assertThat(h.newsIds()).containsExactly("N1");
    assertThat(h.dataQuality()).isEqualTo(DataQuality.OK);
    assertThat(h.summary()).isEqualTo("공매도 급증 1종목을 뺐다");
    assertThat(h.promptVersion()).isEqualTo(PromptResources.TOOLS_VERSION);
    assertThat(h.model()).isEqualTo("claude-judge-x");
    assertThat(h.systemFingerprint()).isEqualTo("msg_9");
    assertThat(h.diffJson()).containsEntry("liveAdviceId", 77L);
    assertThat(h.diffJson().get("drop")).isEqualTo(List.of(Map.of("ticker", ticker(2), "reason", REASON, "evidence", List.of("marketStats"))));
    assertThat(h.guard()).containsEntry("vetoes", 1).containsEntry("applied", 1).containsEntry("invalid", 0).containsEntry("kept", 4)
        .containsEntry("rounds", 3).containsEntry("modelToolCalls", 4).containsKeys("toolCalls", "refused", "toolErrors", "tickerErrors", "byTool");

    verify(adviceWriter).insertCandidates(901L, included);
    List<PickRow> picks = savedPicks();
    assertThat(picks).extracting(PickRow::ticker).containsExactly(ticker(1), ticker(3), ticker(4), ticker(5));
    assertThat(picks).extracting(PickRow::pickRank).containsExactly(1, 2, 3, 4);
    assertThat(picks).allSatisfy(p -> {
      assertThat(p.direction()).isEqualTo(PickDirection.LONG);
      assertThat(p.conviction()).isEqualTo(0.55);
      assertThat(p.thesis()).isNull();
    });
    ArgumentCaptor<PromptInputRow> prompt = ArgumentCaptor.forClass(PromptInputRow.class);
    verify(promptInputs).upsert(prompt.capture());
    assertThat(prompt.getValue().variant()).isEqualTo(AdviceVariant.LLM_TOOLS);
    assertThat(prompt.getValue().promptVersion()).isEqualTo("advice-tools-v1");
    assertThat(prompt.getValue().rawOutput()).isEqualTo("{\"raw\":true}");
    assertThat(prompt.getValue().userPayload()).contains("\"asOf\":\"2026-12-18\"");
    verify(txManager, times(1)).getTransaction(any());
    verify(txManager, times(1)).commit(any());

    assertThat(execution.metadata(LlmToolShadowRunner.ADVICE_ID_KEY)).isEqualTo(901L);
    assertThat(execution.promptTokens()).isEqualTo(1000);
    assertThat(execution.completionTokens()).isEqualTo(200);
    assertThat(givenTools).as("이름순, 기본 설정은 4종 전부").containsExactly("corporateEvents", "investOpinions", "loanTransactions", "marketStats");
  }

  @Test
  @DisplayName("근거 없는 제외(조회하지 않은 도구 인용·사유 짧음)는 무효 — 그 종목은 픽으로 남고 guard_json 에 집계된다")
  void 무효제외() {
    reply = new ToolVetoResponse(List.of(
        new Veto(ticker(3), REASON, List.of("investOpinions")),    // investOpinions 는 아무것도 조회하지 않았다
        new Veto(ticker(1), "짧음", List.of("marketStats"))), "요약입니다");

    runner.run(execution, input(included, null));

    assertThat(savedPicks()).hasSize(5);
    AdviceHeader h = savedHeader();
    assertThat((List<?>) h.diffJson().get("drop")).isEmpty();
    assertThat(h.guard()).containsEntry("invalid", 2).containsEntry("applied", 0);
  }

  @Test
  @DisplayName("섀도가 LIVE 와 다른 공급자로 답하면 저장하지 않고 shadowProviderMismatch.LLM_TOOLS 메타만 남긴다 — 사용량은 기록")
  void 공급자불일치() {
    shadowProvider = LlmProvider.OPENAI;

    runner.run(execution, input(included, LlmProvider.CLAUDE));

    verify(adviceWriter, never()).insertHeader(any());
    verifyNoInteractions(promptInputs, txManager);
    assertThat(execution.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_TOOLS")).isEqualTo(Map.of("live", "CLAUDE", "shadow", "OPENAI"));
    assertThat(execution.promptTokens()).isEqualTo(1000);
  }

  @Test
  @DisplayName("같은 기준일·종류의 LLM_TOOLS 가 이미 있으면 LLM 을 부르지 않는다")
  void 이미있음() {
    when(adviceWriter.find(BASE, AdviceKind.DAILY, AdviceVariant.LLM_TOOLS)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(5L).build()));

    runner.run(execution, input(included, null));

    verifyNoInteractions(judge, promptInputs, txManager);
    verify(adviceWriter, never()).insertHeader(any());
  }

  @Test
  @DisplayName("전부 제외하면 0픽 헤더로 저장한다(정상)")
  void 전부제외() {
    coverage = Map.of("marketStats", included.stream().map(CandidateRow::ticker).toList());
    reply = new ToolVetoResponse(included.stream().map(c -> new Veto(c.ticker(), REASON, List.of("marketStats"))).toList(), "전부 위험");

    runner.run(execution, input(included, null));

    assertThat(savedPicks()).isEmpty();
    assertThat((List<?>) savedHeader().diffJson().get("drop")).hasSize(5);
  }

  @Test
  @DisplayName("도구 목록: names 에서 뺀 도구와 KIS 미설정 시 KIS 도구는 주지 않고, 줄 도구가 없으면 LLM 없이 skip 메타")
  void 도구목록() {
    properties.getShadow().getTools().setNames(List.of("marketStats", "investOpinions"));
    runner.run(execution, input(included, null));
    assertThat(givenTools).containsExactly("investOpinions", "marketStats");

    kisProperties.setAppKey("");
    assertThat(runner.tools()).extracting(t -> t.getToolDefinition().name()).containsExactly("marketStats");
    assertThat(runner.tools()).allSatisfy(t -> assertThat(t).isInstanceOf(JudgeToolCallback.class));

    properties.getShadow().getTools().setNames(List.of("investOpinions"));
    AdvisorExecution next = new AdvisorExecution(AdvisorRun.builder().runId(43L).jobType(AdvisorJobType.ADVISE).triggerType(AdvisorTriggerType.SCHEDULER)
        .build(), BASE, properties);
    runner.run(next, input(included, null));
    assertThat(next.metadata(LlmToolShadowRunner.SKIP_KEY)).isNotNull();
    verify(judge, times(1)).callWithTools(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  @DisplayName("@Tool 이름은 계약 목록(AdvisorProperties.Tools.KNOWN_NAMES)과 같고, 입력 스키마는 tickers(문자열 배열, 필수) + 선택 정수 하나 — ToolContext 는 모델에 노출되지 않는다")
  @SuppressWarnings("unchecked")
  void 도구정의_계약() {
    List<ToolCallback> tools = runner.tools();

    assertThat(tools).extracting(t -> t.getToolDefinition().name()).containsExactlyInAnyOrderElementsOf(AdvisorProperties.Tools.KNOWN_NAMES);
    for (ToolCallback tool : tools) {
      Map<String, Object> schema = kr.hvy.blog.modules.advisor.application.service.AdvisorJson.readMap(tool.getToolDefinition().inputSchema());
      Map<String, Object> props = (Map<String, Object>) schema.get("properties");
      assertThat(props).as(tool.getToolDefinition().name()).hasSize(2).containsKey("tickers");
      assertThat((Map<String, Object>) props.get("tickers")).containsEntry("type", "array");
      assertThat((Map<String, Object>) ((Map<String, Object>) props.get("tickers")).get("items")).containsEntry("type", "string");
      assertThat((List<String>) schema.get("required")).as(tool.getToolDefinition().name()).containsExactly("tickers");
    }
  }

  @Test
  @DisplayName("마감은 섀도 시작 + deadline-seconds 이고, LLM 호출이 실패하면 예외를 그대로 던지고 아무 행도 남기지 않는다")
  void 마감과_실패() {
    properties.getShadow().getTools().setDeadlineSeconds(100);
    Instant before = Instant.now();
    runner.run(execution, input(included, null));
    ArgumentCaptor<Instant> deadline = ArgumentCaptor.forClass(Instant.class);
    verify(judge).callWithTools(any(), any(), any(), any(), any(), any(), deadline.capture());
    assertThat(deadline.getValue()).isBetween(before.plusSeconds(100), Instant.now().plusSeconds(100));

    MarketJudgeClient failing = mock(MarketJudgeClient.class);
    when(failing.callWithTools(any(), any(), any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("판단 모델 출력이 잘렸습니다"));
    AdviceWriter writer = mock(AdviceWriter.class);
    when(writer.find(any(), any(), any())).thenReturn(Optional.empty());
    JudgeToolSupport support = mock(JudgeToolSupport.class);
    LlmToolShadowRunner failingRunner = new LlmToolShadowRunner(properties, kisProperties, failing, new PromptResources(), writer, promptInputs, toolCalls,
        new JudgeMarketToolkit(support, mock(NamedParameterJdbcTemplate.class)), new JudgeKisToolkit(support, mock(KisMarketDataPort.class)),
        mock(PlatformTransactionManager.class));
    assertThatThrownBy(() -> failingRunner.run(execution, input(included, null))).isInstanceOf(IllegalStateException.class).hasMessageContaining("잘렸");
    verify(writer, never()).insertHeader(any());
  }
}
