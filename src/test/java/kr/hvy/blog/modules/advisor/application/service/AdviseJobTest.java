package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.client.llm.LlmResponses;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.PickUniverse;
import kr.hvy.blog.modules.advisor.domain.code.VolRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.MarketRegime;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.LessonRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.common.infrastructure.notification.slack.message.SlackMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

/**
 * 일일 잡 흐름을 고정한다: 게이트 SKIPPED(마감 후 경보), 정상 경로(섀도·LIVE 저장·발행·사용량), 가드 전멸 FAILED(미발행), 채점 실패 격리.
 */
class AdviseJobTest {

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final AdvisorGateService gate = mock(AdvisorGateService.class);
  private final SignalIcService icService = mock(SignalIcService.class);
  private final MarketFeatureService marketFeatures = mock(MarketFeatureService.class);
  private final CandidateScreeningService screening = mock(CandidateScreeningService.class);
  private final WeightSetRepository weightSets = mock(WeightSetRepository.class);
  private final AdviceWriter adviceWriter = mock(AdviceWriter.class);
  private final PromptInputWriter promptInputs = mock(PromptInputWriter.class);
  private final LessonRepository lessons = mock(LessonRepository.class);
  private final AdvisorNotifier notifier = mock(AdvisorNotifier.class);
  @SuppressWarnings("unchecked")
  private final ObjectProvider<AdviseJob.ScoreHook> hookProvider = mock(ObjectProvider.class);
  @SuppressWarnings("unchecked")
  private final ObjectProvider<NewsFeatureService> newsProvider = mock(ObjectProvider.class);
  private final NewsFeatureService newsFeatures = mock(NewsFeatureService.class);
  private final RecentOutcomesService recentOutcomes = mock(RecentOutcomesService.class);
  @SuppressWarnings("unchecked")
  private final ObjectProvider<ToolShadowRunner> toolProvider = mock(ObjectProvider.class);
  private final ToolShadowRunner toolRunner = mock(ToolShadowRunner.class);
  private final RecordingTransactionManager tx = new RecordingTransactionManager();
  private final LocalDate base = LocalDate.of(2026, 9, 11);
  private final AtomicInteger llmCalls = new AtomicInteger();
  /**
   * 후보 T00~T02 를 고르고 T00 은 입력 특징(r20=0.012345)을 허용오차 안에서 인용. 매수 전용(advice-v9) 스키마라 direction 이 없다.
   * 문장 필드는 빈 판단 하한(AdviceCompleteness: summary·rationale·thesis 20자, risk 10자)을 넘는다
   */
  static final String REPLY = """
      {"regime":{"code":"RISK_ON","kospiDir":"UP","kosdaqDir":"NEUTRAL","pUp":"0.70","rationale":"외국인 순매수와 반도체 업종 강세가 이어져 위험 선호가 우세하다"},
       "trendOutlook":{"kospi":{"persist":"BEYOND_20D","confidence":"0.70","invalidation":"BELOW_MA20"},
                       "kosdaq":{"persist":"WITHIN_5D","confidence":"0.60","invalidation":"NONE"}},
       "sectors":[{"code":"G2510","reason":"반도체"}],
       "picks":[{"ticker":"T00","conviction":"0.80","thesis":"20일 모멘텀이 상위권이고 소속 섹터가 세 구간 모두 시장을 이겼다","risk":"단기 과열 뒤 차익 실현 매물","citedFeatures":[{"name":"r20","value":0.0123}]},
                {"ticker":"T01","conviction":"0.65","thesis":"외국인 수급이 5일 연속 순매수로 돌아서며 추세가 살아났다","risk":"수급 반전 시 되돌림 가능","citedFeatures":[]},
                {"ticker":"T02","conviction":"0.60","thesis":"52주 고점 근처에서 거래량이 늘며 돌파를 시도하고 있다","risk":"돌파 실패 시 고점 매물 부담","citedFeatures":[]}],
       "summary":"반도체 주도의 위험 선호 국면에서 모멘텀 상위 3종목을 매수한다"}
      """;
  /** 운영에서 관측된 빈 판단(2026-12): 정상 JSON 이지만 요약·근거·논거·리스크가 비었고("x" 포함) 픽 1개 */
  static final String EMPTY_REPLY = """
      {"regime":{"code":"RISK_ON","kospiDir":"UP","kosdaqDir":"NEUTRAL","pUp":"0.70","rationale":""},
       "trendOutlook":{"kospi":{"persist":"BEYOND_20D","confidence":"0.70","invalidation":"BELOW_MA20"},
                       "kosdaq":{"persist":"WITHIN_5D","confidence":"0.60","invalidation":"NONE"}},
       "sectors":[{"code":"G2510","reason":""}],
       "picks":[{"ticker":"T00","conviction":"0.80","thesis":"","risk":"","citedFeatures":[]}],
       "summary":"x"}
      """;
  private String llmReply = REPLY;
  /** n번째(1부터) LLM 호출의 응답 본문 — 기본은 모든 호출이 llmReply. 재요청(빈 판단 차단)처럼 호출마다 다른 응답이 필요한 테스트가 바꾼다 */
  private IntFunction<String> replyOfCall = n -> llmReply;
  /** 스텁이 받은 프롬프트(호출 순) — 재요청의 시스템 프롬프트·payload 검증용 */
  private final List<Prompt> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();
  /** 판단 호출에 넘어간 응답 스키마 JSON(호출 순) — 픽 확신도 격자 검증용 */
  private final List<String> schemas = new java.util.concurrent.CopyOnWriteArrayList<>();
  /** 인용 조회표를 만든 payload(호출 순) — LIVE·섀도가 자기 payload 로 만드는지 검증용 */
  private final List<kr.hvy.blog.modules.advisor.domain.model.PromptPayload> citePayloads = new java.util.concurrent.CopyOnWriteArrayList<>();
  /** 인용 조회표 생성 실패 흉내 */
  private boolean citeIndexFails;
  /** n번째(1부터) LLM 호출에 답한 공급자 — 기본은 공급자 표시 없음(null). 폴백 래퍼가 호출마다 다른 공급자로 답하는 상황을 흉내 낸다 */
  private IntFunction<LlmProvider> providerOfCall = n -> null;
  /** OpenAI 가 답한 호출에 실을 폴백 사유(래퍼가 싣는 llm.fallbackReason) */
  private String fallbackReason;

  private AdviseJob job;

  @BeforeEach
  void setUp() {
    ChatModel stub = prompt -> {
      int call = llmCalls.incrementAndGet();
      prompts.add(prompt);
      LlmProvider provider = providerOfCall.apply(call);
      ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().id("resp").model("judge-x").usage(new DefaultUsage(6000, 1900));
      if (provider != null) {
        metadata.keyValue(LlmResponses.PROVIDER_METADATA_KEY, provider.name());
      }
      if (provider == LlmProvider.OPENAI && fallbackReason != null) {
        metadata.keyValue(LlmResponses.FALLBACK_REASON_METADATA_KEY, fallbackReason);
      }
      return new ChatResponse(List.of(new Generation(new AssistantMessage(replyOfCall.apply(call)))), metadata.build());
    };
    AdvicePromptBuilder promptBuilder = new AdvicePromptBuilder(properties) {
      @Override
      public Map<String, Double> citeIndex(kr.hvy.blog.modules.advisor.domain.model.PromptPayload payload) {
        citePayloads.add(payload);
        if (citeIndexFails) {
          throw new IllegalStateException("cite boom");
        }
        return super.citeIndex(payload);
      }
    };
    MarketJudgeClient judge = new MarketJudgeClient(ChatClient.create(stub), "judge-x") {
      @Override
      public JudgeResult judge(String systemPrompt, kr.hvy.blog.modules.advisor.domain.model.PromptPayload payload, String schemaJson) {
        schemas.add(schemaJson);
        return super.judge(systemPrompt, payload, schemaJson);
      }
    };
    job = new AdviseJob(properties, gate, icService, marketFeatures, screening, weightSets, promptBuilder, new PromptResources(),
        judge, adviceWriter, promptInputs, lessons, notifier, hookProvider, newsProvider,
        recentOutcomes, toolProvider, tx);
    // 기존 흐름 단언(헤더 수·advice id 순서)은 BROAD 섀도 없이 본다 — 기본값 KOSPI200 의 BROAD 섀도는 kospi200AddsBroadShadow 가 따로 본다
    properties.setPickUniverse(PickUniverse.ALL);
    when(hookProvider.getIfAvailable()).thenReturn(null);
    when(newsProvider.getIfAvailable()).thenReturn(newsFeatures);
    when(toolProvider.getIfAvailable()).thenReturn(toolRunner);
    when(recentOutcomes.block(any())).thenReturn(Optional.empty());
    when(adviceWriter.firstNewsAdviceDate(AdviceKind.DAILY)).thenReturn(Optional.empty());
    when(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).thenReturn(Optional.empty());
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(true, false, true, false, DataQuality.OK, "DAILY 완료"));
    when(icService.computeIncremental(any())).thenReturn(List.of());
    when(marketFeatures.features(base)).thenReturn(AdvicePromptBuilderTest.market());
    when(screening.screen(base)).thenReturn(AdvicePromptBuilderTest.screening(8));
    when(weightSets.find(1L)).thenReturn(Optional.of(WeightSet.builder().weightSetId(1L).source(WeightSetSource.SEED).active(true)
        .weights(List.of(SignalWeightRow.builder().signalCode("MOM_20D").baseWeight(0.12).multiplier(1).weight(0.12).enabled(true).build())).build()));
    when(adviceWriter.find(any(), any(), any())).thenReturn(Optional.empty());
    when(adviceWriter.findLatest(any(), any(), any())).thenReturn(Optional.empty());
    when(adviceWriter.countLivePicks(AdviceKind.DAILY)).thenReturn(0);
    when(adviceWriter.insertHeader(any())).thenReturn(842L, 843L, 844L);
    when(notifier.publish(any())).thenReturn(true);
  }

  @Test
  @DisplayName("게이트 미충족이면 SKIPPED 로 끝나고, 마감 후에는 #hvy-error 경보를 보낸다")
  void gateSkipsAndAlertsAfterDeadline() {
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(true, false, false, true, DataQuality.OK, "DAILY 미완료"));
    AdvisorExecution execution = execution();
    job.execute(execution);
    assertThat(execution.isSkipped()).isTrue();
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SKIPPED);
    verify(notifier).alert(org.mockito.ArgumentMatchers.contains("미실행"), eq(true));
    verify(screening, never()).screen(any());
    assertThat(llmCalls.get()).isZero();
  }

  @Test
  @DisplayName("정상 경로: 정량 섀도 + LIVE 저장 + 입력 스냅샷 + 발행 + 사용량, 메모리 미활성이라 LLM 1회")
  void happyPath() {
    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.isSkipped()).isFalse();
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).isEqualTo(1);
    assertThat(execution.llmCalls()).isEqualTo(1);
    assertThat(execution.promptTokens()).isEqualTo(6000);
    assertThat(execution.model()).isEqualTo("judge-x");

    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE);
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.model()).isEqualTo("judge-x");
    assertThat(live.weightSetId()).isEqualTo(1L);
    assertThat(live.leadingSectors()).hasSize(1);
    assertThat(live.leadingSectors().getFirst().consistent()).as("advice-v6: 섹터 맥락(SectorContext)의 consistent 가 주도 섹터 콜에 실린다").isTrue();
    assertThat(live.promptVersion()).isEqualTo(PromptResources.ADVICE_VERSION).isEqualTo("advice-v11");
    assertThat(live.guard()).as("T00 은 secCons=1·비과열이라 클램프 없음").doesNotContainKeys("capNonConsistent", "capOverheated");
    assertThat(live.trendKospi()).as("규칙 추세는 시장 특징에서").isEqualTo(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BULL);
    assertThat(live.trendKosdaq()).as("KOSDAQ 추세 없음(픽스처)").isNull();
    assertThat(live.outlooks()).hasSize(2);
    assertThat(live.outlookOf("0001").persist()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.TrendHorizon.BEYOND_20D);
    assertThat(live.outlookOf("0001").invalidation()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.InvalidationType.BELOW_MA20);
    assertThat(live.entryDate()).isEqualTo(LocalDate.of(2026, 9, 14));
    assertThat(live.exitDate()).isEqualTo(LocalDate.of(2026, 9, 18));
    assertThat(live.dataAsOf()).containsEntry("global", "2026-09-10");
    AdviceHeader quant = headers.getAllValues().get(0);
    assertThat(quant.trendKospi()).as("정량 섀도도 추세 상태를 남긴다(KPI 절단용)").isEqualTo(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BULL);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(0)).as("정량 섀도 top-N").hasSize(properties.getShadow().getQuantTopN());
    assertThat(picks.getAllValues().get(1)).extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    verify(notifier).publish(any(SlackMessage.class));
    verify(adviceWriter).markPublished(eq(843L), any());
    assertThat(execution.metadata("adviceId")).isEqualTo(843L);
    assertThat(execution.steps()).extracting(AdvisorExecution.StepResult::name)
        .contains("IC", "FEATURES", "SCREEN", "SHADOW_QUANT", "NOTES", "JUDGE", "SAVE", "PUBLISH", "SHADOW_NOMEM");
    // note-v1: 확정 노트 게이트 미달(empty) → 블록 없음·memory_json null·NOMEM 은 "메모리 미주입" 으로 건너뛴다
    assertThat(inputs.getValue().userPayload()).doesNotContain("recentOutcomes");
    assertThat(live.memoryJson()).isNull();
    assertThat(execution.metadata("skip.NOTES")).isEqualTo("확정 노트 < " + properties.getNote().getMinFinalized());
    assertThat(execution.metadata("skip.SHADOW_NOMEM")).isEqualTo("메모리 미주입");
    assertThat(execution.metadata("memory")).isNull();
  }

  @Test
  @DisplayName("발행 실패(Slack 거부·예외): 판단은 저장된 채 run 이 PARTIAL 이 된다(→ #hvy-notify) — published_at 은 찍지 않는다")
  void publishFailureMarksPartial() {
    when(notifier.publish(any())).thenReturn(false);
    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.warnings()).anyMatch(w -> w.contains("Slack 발행 실패") && w.contains("843"));
    assertThat(execution.steps()).filteredOn(s -> s.name().equals("PUBLISH")).extracting(AdvisorExecution.StepResult::status).containsExactly("OK");
    verify(adviceWriter, never()).markPublished(anyLong(), any());
  }

  @Test
  @DisplayName("SAVE: LIVE 헤더·후보·픽·입력 스냅샷이 한 트랜잭션 안에서 쓰이고 커밋된다 — 정량 섀도·발행은 그 밖이다")
  void saveRunsInOneTransaction() {
    List<Boolean> headerInTx = new java.util.ArrayList<>();
    AtomicInteger headerIds = new AtomicInteger(842);
    when(adviceWriter.insertHeader(any())).thenAnswer(inv -> {
      headerInTx.add(tx.active);
      return (long) headerIds.getAndIncrement();
    });
    List<Boolean> publishInTx = new java.util.ArrayList<>();
    when(notifier.publish(any())).thenAnswer(inv -> publishInTx.add(tx.active));

    job.execute(execution());

    assertThat(headerInTx).as("QUANT_TOPN 섀도는 밖, LIVE 는 안").containsExactly(false, true);
    assertThat(publishInTx).as("Slack 발행은 커밋 뒤").containsExactly(false);
    assertThat(tx.begun).isEqualTo(1);
    assertThat(tx.committed).isEqualTo(1);
    assertThat(tx.rolledBack).isZero();
  }

  @Test
  @DisplayName("회귀: SAVE 도중 픽 저장이 실패하면 트랜잭션을 롤백하고(헤더만 남지 않는다) 잡이 FAILED 로 끝나며 발행하지 않는다")
  void saveFailureRollsBackWholeSave() {
    when(adviceWriter.insertPicks(eq(843L), any())).thenThrow(new IllegalStateException("픽 저장 실패"));
    AdvisorExecution execution = execution();

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> job.execute(execution)).isInstanceOf(IllegalStateException.class).hasMessage("픽 저장 실패");

    assertThat(tx.begun).isEqualTo(1);
    assertThat(tx.rolledBack).isEqualTo(1);
    assertThat(tx.committed).isZero();
    verify(promptInputs, never()).upsert(any());
    verify(notifier, never()).publish(any());
    assertThat(execution.steps()).filteredOn(s -> s.name().equals("SAVE")).extracting(AdvisorExecution.StepResult::status).containsExactly("FAILED");
  }

  @Test
  @DisplayName("SAVE 가 부르는 writer 메서드는 전부 REQUIRED(기본) 전파라 바깥 TransactionTemplate 트랜잭션에 합류한다 — REQUIRES_NEW 면 묶이지 않는다")
  void saveWritersJoinOuterTransaction() throws Exception {
    List<java.lang.reflect.Method> writers = List.of(
        AdviceWriter.class.getMethod("insertHeader", AdviceHeader.class),
        AdviceWriter.class.getMethod("insertCandidates", long.class, List.class),
        AdviceWriter.class.getMethod("insertPicks", long.class, List.class),
        PromptInputWriter.class.getMethod("upsert", kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class),
        LessonRepository.class.getMethod("addApplied", long.class, int.class));
    for (java.lang.reflect.Method method : writers) {
      org.springframework.transaction.annotation.Transactional annotation = method.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
      assertThat(annotation).as(method.getName()).isNotNull();
      assertThat(annotation.propagation()).as(method.getName()).isEqualTo(org.springframework.transaction.annotation.Propagation.REQUIRED);
    }
  }

  @Test
  @DisplayName("M6: 시장 특징의 합성 국면은 LIVE 헤더 regime_json 으로 저장되고 가드가 그 정책 한도를 적용해 guard_json.policy 에 남긴다 — 정량 섀도는 국면·정책 없음")
  void regimeSavedAndPolicyApplied() {
    MarketFeatures m = AdvicePromptBuilderTest.market();
    MarketRegime regime = new MarketRegime("0001", m.asOf(), MarketTrendCode.BEAR, -3, VolRegimeCode.HIGH, 0.9, 0.02, 1200,
        new RegimePolicy(properties).limits(MarketTrendCode.BEAR, VolRegimeCode.HIGH), List.of());
    when(marketFeatures.features(base)).thenReturn(new MarketFeatures(m.asOf(), m.indices(), m.flows(), m.global(), m.topSectors(),
        m.bottomSectors(), m.sigma5d(), m.globalAsOf(), m.globalAgeTradingDays(), m.flowAsOf(), m.sectorAsOf(), m.entryDate(),
        m.exitDate(), m.trends(), m.links(), m.sectorIndexAsOf(), regime));
    AdvisorExecution execution = execution();
    job.execute(execution);

    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    AdviceHeader quant = headers.getAllValues().get(0);
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.regime()).isEqualTo(regime);
    assertThat(quant.regime()).as("정량 섀도는 대조군 — 정책 미적용·국면 미저장").isNull();
    assertThat(live.guard()).containsKey("policy");
    @SuppressWarnings("unchecked")
    Map<String, Object> applied = (Map<String, Object>) live.guard().get("policy");
    assertThat(applied).containsEntry("version", "regime-policy-v2").containsEntry("longMax", 8).containsEntry("convictionCap", 0.65);
    assertThat(execution.metadata("regime")).isEqualTo("BEAR·HIGH");
  }

  @Test
  @DisplayName("note-v1: recentOutcomes 가 있으면 LIVE 프롬프트에 실리고 헤더 memory_json 이 채워지며, 메모리 없는 섀도(LLM_NOMEM)가 한 번 더 돌아 LLM 2회")
  void recentOutcomesInjectedRunsNomemShadow() {
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE + LLM_NOMEM").isEqualTo(2);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM);
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.memoryJson()).containsEntry("recentOutcomes", 2).containsEntry("lessons", List.of()).containsEntry("scoreboard", false);
    assertThat(headers.getAllValues().get(2).memoryJson()).as("NOMEM 섀도는 메모리 없음 → null").isNull();
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs, org.mockito.Mockito.times(2)).upsert(inputs.capture());
    assertThat(inputs.getAllValues().get(0).variant()).isEqualTo(AdviceVariant.LIVE);
    assertThat(inputs.getAllValues().get(0).userPayload()).contains("\"recentOutcomes\":{\"windowTradingDays\":20").contains("\"IDIOSYNCRATIC\",1,14,");
    assertThat(inputs.getAllValues().get(1).variant()).isEqualTo(AdviceVariant.LLM_NOMEM);
    assertThat(inputs.getAllValues().get(1).userPayload()).as("NOMEM 프롬프트에는 빈도표가 없다").doesNotContain("recentOutcomes");
    assertThat(execution.metadata("memory")).isEqualTo(live.memoryJson());
    assertThat(execution.metadata("shadowNomemAdviceId")).isEqualTo(844L);
    assertThat(execution.metadata("skip.NOTES")).isNull();
    assertThat(execution.metadata("memoryOn")).as("300 게이트(느린 층)는 그대로 꺼져 있다").isEqualTo(false);
  }

  @Test
  @DisplayName("note-v1: 메모리가 처음 실린 LIVE 판단이 nomem-weeks 보다 오래됐으면 NOMEM 섀도는 '섀도 기간 종료' 로 건너뛴다 (nomem-weeks 미사용 결함 수정)")
  void nomemShadowClosesAfterWeeks() {
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));
    when(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).thenReturn(Optional.of(base.minusWeeks(properties.getShadow().getNomemWeeks()).minusDays(1)));

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE 만").isEqualTo(1);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(any());
    assertThat(execution.metadata("skip.SHADOW_NOMEM")).isEqualTo("섀도 기간 종료");
    assertThat(execution.metadata("memory")).isNotNull();

    // 창 경계: 첫 메모리 판단일 + nomem-weeks 당일까지는 열려 있고, 첫 판단이 없으면(오늘이 처음) 열린다
    when(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).thenReturn(Optional.of(base.minusWeeks(properties.getShadow().getNomemWeeks())));
    assertThat(job.nomemShadowOpen(base)).isTrue();
    when(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).thenReturn(Optional.empty());
    assertThat(job.nomemShadowOpen(base)).isTrue();
  }

  @Test
  @DisplayName("수시 판단(ADHOC): DAILY 가 이미 있는 날도 돌고, 채점·IC·정량 섀도·LLM 섀도·교훈 카운트 없이 LIVE 1건을 kind=ADHOC 로 저장·발행한다")
  void adhocSavesOnlyLiveWithAdhocKind() {
    // 같은 기준일 DAILY 가 이미 있다(alreadyDone) — DAILY 게이트는 막지만 수시 판단은 막지 않는다
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(true, true, true, false, DataQuality.OK, "이미 판단이 있습니다"));
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));   // 메모리가 실려도 NOMEM 섀도는 돌지 않아야 한다
    properties.getNews().setEnabled(false);
    AdviseJob.ScoreHook hook = mock(AdviseJob.ScoreHook.class);
    when(hookProvider.getIfAvailable()).thenReturn(hook);

    AdvisorExecution execution = adhocExecution();
    new AdhocAdviseJob(job).execute(execution);

    assertThat(execution.isSkipped()).isFalse();
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE 1회만").isEqualTo(1);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter).insertHeader(headers.capture());
    assertThat(headers.getValue().adviceKind()).isEqualTo(AdviceKind.ADHOC);
    assertThat(headers.getValue().variant()).isEqualTo(AdviceVariant.LIVE);
    verify(hook, never()).scoreDue(any());
    verify(icService, never()).computeIncremental(any());
    verify(lessons, never()).addApplied(anyLong(), org.mockito.ArgumentMatchers.anyInt());
    ArgumentCaptor<SlackMessage> message = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(message.capture());
    assertThat(message.getValue().getFallbackText()).contains("수시 판단");
    assertThat(execution.metadata("adviceKind")).isEqualTo("ADHOC");
    assertThat(execution.metadata("skip.SHADOW_QUANT")).isEqualTo(AdviseJob.ADHOC_SKIP);
    assertThat(execution.metadata("skip.SHADOW_NOMEM")).isEqualTo(AdviseJob.ADHOC_SKIP);
    assertThat(execution.metadata("skip.SHADOW_TOOLS")).isEqualTo(AdviseJob.ADHOC_SKIP);
    assertThat(execution.metadata("skip.SCORE")).isEqualTo(AdviseJob.ADHOC_SKIP);
  }

  @Test
  @DisplayName("수시 판단(ADHOC): 같은 기준일 ADHOC 가 이미 있거나 입력이 준비되지 않았으면 LLM 없이 SKIPPED")
  void adhocSkipsWhenExistsOrNotReady() {
    when(adviceWriter.find(base, AdviceKind.ADHOC, AdviceVariant.LIVE)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(77L).build()));
    AdvisorExecution existing = adhocExecution();
    new AdhocAdviseJob(job).execute(existing);
    assertThat(existing.isSkipped()).isTrue();
    assertThat(existing.skipReason()).contains("advice=77");

    when(adviceWriter.find(base, AdviceKind.ADHOC, AdviceVariant.LIVE)).thenReturn(Optional.empty());
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(true, false, false, true, DataQuality.OK, "DAILY 미완료"));
    AdvisorExecution notReady = adhocExecution();
    new AdhocAdviseJob(job).execute(notReady);
    assertThat(notReady.isSkipped()).isTrue();
    verify(notifier, never()).alert(any(), org.mockito.ArgumentMatchers.anyBoolean());   // 수시 판단은 마감 경보를 울리지 않는다
    assertThat(llmCalls.get()).isZero();
    verify(adviceWriter, never()).insertHeader(any());
  }

  // ----- 공급자 폴백(2026-11-11): LLM 섀도는 LIVE 와 같은 공급자일 때만 저장 -----

  /** 뉴스 블록(시장 1 + 종목 1) — NONEWS 섀도를 켜는 입력 */
  private static kr.hvy.blog.modules.advisor.domain.model.NewsBlock newsBlock() {
    return new kr.hvy.blog.modules.advisor.domain.model.NewsBlock(
        java.time.Instant.parse("2026-09-11T10:30:00Z"), 36,
        List.of(new kr.hvy.blog.modules.advisor.domain.model.NewsBlock.Headline("N1", "09-11 16:20", "외국인 이틀째 순매수", List.of())),
        java.util.Map.of("T00", List.of(new kr.hvy.blog.modules.advisor.domain.model.NewsBlock.Headline("N2", "09-11 08:40", "종목0 신제품 발표", List.of("T00")))));
  }

  @Test
  @DisplayName("섀도 호출이 LIVE 와 다른 공급자로 답하면 그 섀도는 저장하지 않고(사용량·비용은 기록) 메타에 남긴다 — 같은 공급자로 답한 다른 섀도는 그대로 저장한다")
  void shadowSkippedWhenProviderDiffersFromLive() {
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));
    properties.getNews().setEnabled(true);
    when(newsFeatures.news(eq(base), any())).thenReturn(Optional.of(newsBlock()));
    properties.getCost().setInputPer1mUsd(new java.math.BigDecimal("1"));
    properties.getClaude().getCost().setInputPer1mUsd(new java.math.BigDecimal("4"));
    // ① LIVE = Claude, ② LLM_NOMEM = OpenAI(그 사이 Claude 장애로 폴백), ③ LLM_NONEWS = Claude(복귀)
    providerOfCall = n -> n == 2 ? LlmProvider.OPENAI : LlmProvider.CLAUDE;
    fallbackReason = "UNAVAILABLE: 529 overloaded";

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).as("폴백은 실패가 아니다").isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE + NOMEM + NONEWS — 섀도 호출 자체는 일어난다").isEqualTo(3);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).as("LLM_NOMEM 헤더 없음")
        .containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NONEWS);
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs, org.mockito.Mockito.times(2)).upsert(inputs.capture());
    assertThat(inputs.getAllValues()).extracting(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow::variant)
        .containsExactly(AdviceVariant.LIVE, AdviceVariant.LLM_NONEWS);
    assertThat(inputs.getAllValues().get(0).optionsJson()).as("LIVE 입력 스냅샷에 판단 주체가 남는다").contains("\"provider\":\"CLAUDE\"");

    assertThat(execution.metadata("shadowNomemAdviceId")).isNull();
    assertThat(execution.metadata("shadowNonewsAdviceId")).isEqualTo(844L);
    assertThat(execution.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_NOMEM"))
        .isEqualTo(Map.of("live", "CLAUDE", "shadow", "OPENAI", "fallbackReason", "UNAVAILABLE: 529 overloaded"));
    assertThat(execution.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_NONEWS")).isNull();
    assertThat(execution.steps()).filteredOn(step -> step.name().equals("SHADOW_NOMEM")).extracting(AdvisorExecution.StepResult::status).containsExactly("OK");

    // 저장하지 않은 섀도 호출도 사용량·비용에 든다: Claude 2회 × (4 × 6000 / 1M) + OpenAI 1회 × (1 × 6000 / 1M) = 0.054
    assertThat(execution.llmCalls()).isEqualTo(3);
    assertThat(execution.promptTokens()).isEqualTo(18_000);
    assertThat(execution.costUsd()).isEqualByComparingTo("0.054");
  }

  @Test
  @DisplayName("LIVE 와 섀도가 같은 공급자면 섀도를 저장한다. 한쪽이라도 공급자 표시가 없으면(null) 비교할 수 없어 기존대로 저장한다")
  void shadowSavedWhenSameOrUnknownProvider() {
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));
    providerOfCall = n -> LlmProvider.CLAUDE;

    AdvisorExecution same = execution();
    job.execute(same);

    assertThat(same.metadata("shadowNomemAdviceId")).isEqualTo(844L);
    assertThat(same.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_NOMEM")).isNull();

    // LIVE 는 Claude, 섀도 응답에는 공급자 표시가 없다 → 불일치로 보지 않는다
    when(adviceWriter.insertHeader(any())).thenReturn(852L, 853L, 854L);
    providerOfCall = n -> n == 3 ? LlmProvider.CLAUDE : null;   // 이 테스트의 3번째 호출 = 두 번째 run 의 LIVE
    AdvisorExecution unknown = execution();
    job.execute(unknown);

    assertThat(llmCalls.get()).isEqualTo(4);
    assertThat(unknown.metadata("shadowNomemAdviceId")).isEqualTo(854L);
    assertThat(unknown.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_NOMEM")).isNull();
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(6)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).containsExactly(
        AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM, AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM);
  }

  // ----- v12 비교 실험(2026-12-22): LLM_AA(v11 재실행)·LLM_V12 한 쌍 -----

  /** 저장된 헤더 전부 (저장 순) */
  private List<AdviceHeader> savedHeaders() {
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.atLeastOnce()).insertHeader(headers.capture());
    return headers.getAllValues();
  }

  /** 저장된 입력 스냅샷 전부 (저장 순) */
  private List<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> savedInputs() {
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs, org.mockito.Mockito.atLeastOnce()).upsert(inputs.capture());
    return inputs.getAllValues();
  }

  @Test
  @DisplayName("v12 비교: 기본(꺼짐)이면 SHADOW_AA·SHADOW_V12 를 건너뛰고, 켜도 LIVE 헤더·픽·발행은 꺼진 때와 같다")
  void v12PairOffSkipsAndLiveIsUnchanged() {
    AdvisorExecution off = execution();
    job.execute(off);

    assertThat(off.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE 만").isEqualTo(1);
    assertThat(off.metadata("skip.SHADOW_AA")).isEqualTo("v12 비교 섀도 꺼짐");
    assertThat(off.metadata("skip.SHADOW_V12")).isEqualTo("v12 비교 섀도 꺼짐");
    verify(adviceWriter, never()).firstVariantAdviceDate(any(), any());

    properties.getShadow().setV12Enabled(true);
    when(adviceWriter.insertHeader(any())).thenReturn(842L, 843L, 844L, 845L);
    job.execute(execution());

    List<AdviceHeader> live = savedHeaders().stream().filter(h -> h.variant() == AdviceVariant.LIVE).toList();
    assertThat(live).hasSize(2);
    assertThat(live.get(1)).as("LIVE 헤더는 섀도를 켜기 전과 같다").isEqualTo(live.get(0));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(eq(843L), picks.capture());
    assertThat(picks.getAllValues().get(1)).isEqualTo(picks.getAllValues().get(0)).hasSize(3);
    ArgumentCaptor<SlackMessage> published = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier, org.mockito.Mockito.times(2)).publish(published.capture());
    // SlackTableBlock 은 toString 이 없어 객체 해시만 지우고 비교한다(표 내용은 위 픽 동일성이 덮는다)
    List<String> blocks = published.getAllValues().stream().map(m -> m.toBlocks().toString().replaceAll("SlackTableBlock@[0-9a-f]+", "SlackTableBlock")).toList();
    assertThat(blocks.get(1)).isEqualTo(blocks.get(0));
  }

  @Test
  @DisplayName("v12 비교: 켜면 LLM_AA·LLM_V12 를 LIVE 와 같은 입력으로 저장하고, 프롬프트·버전·sha·픽 격자만 spec 을 따른다(0.45 는 V12 스키마의 픽에만)")
  void v12PairSavedWithOwnSpec() {
    properties.getShadow().setV12Enabled(true);
    properties.getNews().setEnabled(true);
    when(newsFeatures.news(eq(base), any())).thenReturn(Optional.of(newsBlock()));
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));
    when(adviceWriter.insertHeader(any())).thenReturn(842L, 843L, 844L, 845L, 846L, 847L);

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    List<AdviceHeader> headers = savedHeaders();
    assertThat(headers).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM,
        AdviceVariant.LLM_NONEWS, AdviceVariant.LLM_AA, AdviceVariant.LLM_V12);
    assertThat(headers.subList(1, 6)).extracting(AdviceHeader::promptVersion)
        .containsExactly("advice-v11", "advice-v11", "advice-v11", "advice-v11", "advice-v12");
    AdviceHeader live = headers.get(1);
    assertThat(headers.subList(4, 6)).allSatisfy(h -> {
      assertThat(h.memoryJson()).as("메모리는 LIVE 와 같다").isNotNull().isEqualTo(live.memoryJson());
      assertThat(h.newsIds()).isEqualTo(live.newsIds());
    });
    assertThat(execution.metadata("shadowAaAdviceId")).isEqualTo(846L);
    assertThat(execution.metadata("shadowV12AdviceId")).isEqualTo(847L);

    PromptResources resources = new PromptResources();
    assertThat(resources.adviceV12Sha256()).as("v12 는 v11 사본이 아니다").isNotEqualTo(resources.adviceSha256());
    List<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = savedInputs();
    assertThat(inputs).hasSize(5);
    assertThat(inputs.get(3)).satisfies(r -> {
      assertThat(r.variant()).isEqualTo(AdviceVariant.LLM_AA);
      assertThat(r.promptVersion()).isEqualTo("advice-v11");
      assertThat(r.systemSha256()).isEqualTo(resources.adviceSha256());
      assertThat(r.userPayload()).as("LIVE 와 같은 입력").isEqualTo(inputs.get(0).userPayload());
    });
    assertThat(inputs.get(4)).satisfies(r -> {
      assertThat(r.variant()).isEqualTo(AdviceVariant.LLM_V12);
      assertThat(r.promptVersion()).isEqualTo("advice-v12");
      assertThat(r.systemSha256()).isEqualTo(resources.adviceV12Sha256());
      assertThat(r.userPayload()).as("LIVE 와 같은 입력").isEqualTo(inputs.get(0).userPayload());
    });
    assertThat(prompts.subList(0, 4)).allSatisfy(p -> assertThat(p.getSystemMessage().getText()).isEqualTo(resources.adviceSystem()));
    assertThat(prompts.get(4).getSystemMessage().getText()).isEqualTo(resources.adviceV12System());
    assertThat(schemas).hasSize(5);
    assertThat(schemas.subList(0, 4)).allSatisfy(s -> assertThat(s).doesNotContain("\"0.45\"", "\"0.50\""));
    assertThat(schemas.get(3)).as("AA 스키마는 LIVE 와 같다").isEqualTo(schemas.get(0));
    assertThat(schemas.get(4).split("\"0.45\"", -1)).as("픽 conviction 한 곳에만 — pUp·추세 confidence 는 기존 격자").hasSize(2);
    assertThat(citePayloads).as("판단마다 자기 payload 로 인용 조회표를 만든다")
        .extracting(kr.hvy.blog.modules.advisor.domain.model.PromptPayload::json)
        .containsExactlyElementsOf(inputs.stream().map(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow::userPayload).toList());
  }

  @Test
  @DisplayName("v12 비교: 0.45 픽은 V12 에서만 제거(belowEven)되고 AA·LIVE 에서는 0.55 로 스냅된다 — 섀도의 높은 제거율은 PARTIAL 경보를 울리지 않는다")
  void v12BelowEvenDoesNotAlert() {
    properties.getShadow().setV12Enabled(true);
    when(adviceWriter.insertHeader(any())).thenReturn(842L, 843L, 844L, 845L);
    llmReply = REPLY.replace("\"conviction\":\"0.65\"", "\"conviction\":\"0.45\"").replace("\"conviction\":\"0.60\"", "\"conviction\":\"0.45\"");

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).as("V12 제거율 67% 라도 SUCCESS").isEqualTo(AdvisorStatus.SUCCESS);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(4)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).as("LIVE").extracting(PickRow::conviction).containsExactly(0.80, 0.55, 0.55);
    assertThat(picks.getAllValues().get(2)).as("AA").isEqualTo(picks.getAllValues().get(1));
    assertThat(picks.getAllValues().get(3)).as("V12").extracting(PickRow::ticker).containsExactly("T00");
    assertThat(savedHeaders().get(3).guard()).containsEntry("belowEven", 2).containsEntry("removed", 2);
    assertThat(savedHeaders().get(1).guard()).doesNotContainKey("belowEven");
  }

  @Test
  @DisplayName("v12 비교: 변형마다 첫 저장일부터 자기 주 수가 지나면 '섀도 기간 종료' 로 건너뛴다 — 경계일은 열려 있고 한쪽이 끝나도 다른 쪽은 돈다")
  void v12PairClosesAfterWeeks() {
    properties.getShadow().setV12Enabled(true);
    properties.getShadow().setAaWeeks(4);
    properties.getShadow().setV12Weeks(8);
    when(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_AA)).thenReturn(Optional.of(base.minusWeeks(4).minusDays(1)));
    when(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_V12)).thenReturn(Optional.of(base.minusWeeks(8)));

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.metadata("skip.SHADOW_AA")).isEqualTo("섀도 기간 종료");
    assertThat(execution.metadata("skip.SHADOW_V12")).as("창 경계일은 열려 있다").isNull();
    assertThat(savedHeaders()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_V12);

    assertThat(job.v12PairBlocked(AdviceVariant.LLM_V12, 8, base.plusDays(1))).contains("섀도 기간 종료");
    when(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_AA)).thenReturn(Optional.empty());
    assertThat(job.v12PairBlocked(AdviceVariant.LLM_AA, 4, base)).as("첫 저장 전이면 연다").isEmpty();
  }

  @Test
  @DisplayName("v12 비교: AA 가 다른 공급자로 답하고 V12 가 빈 판단이면 둘 다 저장하지 않고 사유를 각각 메타에 남긴다 — AA 미저장이 V12 호출을 막지 않는다")
  void v12PairNotSavedOnMismatchOrIncomplete() {
    properties.getShadow().setV12Enabled(true);
    providerOfCall = n -> n == 2 ? LlmProvider.OPENAI : LlmProvider.CLAUDE;   // ① LIVE ② AA(폴백) ③ V12
    replyOfCall = n -> n == 3 ? EMPTY_REPLY : REPLY;

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).isEqualTo(3);
    assertThat(savedHeaders()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE);
    assertThat(savedInputs()).hasSize(1);
    assertThat(execution.metadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + ".LLM_AA")).isEqualTo(Map.of("live", "CLAUDE", "shadow", "OPENAI"));
    assertThat(execution.metadata(AdviseJob.SHADOW_INCOMPLETE + ".LLM_V12")).isEqualTo(List.of("summary", "rationale", "thesis:T00", "risk:T00"));
    assertThat(execution.metadata("shadowAaAdviceId")).isNull();
    assertThat(execution.metadata("shadowV12AdviceId")).isNull();
  }

  @Test
  @DisplayName("v12 비교: AA 호출이 예외로 죽어도 격리되어 V12 는 저장되고 run 은 PARTIAL — LIVE 는 이미 발행됐다")
  void v12StillRunsWhenAaFails() {
    properties.getShadow().setV12Enabled(true);
    replyOfCall = n -> {
      if (n == 2) {
        throw new IllegalStateException("aa boom");
      }
      return REPLY;
    };

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.failures()).extracting(AdvisorExecution.Failure::target).containsExactly("STEP:SHADOW_AA");
    assertThat(savedHeaders()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_V12);
    verify(adviceWriter).markPublished(eq(843L), any());
  }

  @Test
  @DisplayName("v12 비교: 수시 판단(ADHOC)은 스위치가 켜져 있어도 두 섀도를 돌리지 않는다")
  void v12PairSkippedForAdhoc() {
    properties.getShadow().setV12Enabled(true);
    AdvisorExecution execution = adhocExecution();
    new AdhocAdviseJob(job).execute(execution);

    assertThat(llmCalls.get()).isEqualTo(1);
    assertThat(execution.metadata("skip.SHADOW_AA")).isEqualTo(AdviseJob.ADHOC_SKIP);
    assertThat(execution.metadata("skip.SHADOW_V12")).isEqualTo(AdviseJob.ADHOC_SKIP);
  }

  @Test
  @DisplayName("인용 조회표 생성이 실패해도 LIVE 판단·픽·발행은 그대로다(기록 전용)")
  void citeIndexFailureDoesNotBreakLive() {
    citeIndexFails = true;
    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(citePayloads).hasSize(1);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(843L), picks.capture());
    assertThat(picks.getValue()).extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");
    verify(notifier).publish(any(SlackMessage.class));
  }

  @Test
  @DisplayName("통합: LIVE guard_json.cited 에 시장·업종 인용이 전송 payload 와 대조한 판정으로 남고(unverified 0), 불일치·출처 불명이 있어도 LIVE 픽은 그대로다")
  void liveGuardRecordsCitedVerdicts() {
    // T01 의 빈 인용을 시장·업종 인용 4건으로 바꾼다: 일치 2, 값 불일치 1(rs5 실제 0.0123), 형식 밖 이름 1
    llmReply = REPLY.replace("추세가 살아났다\",\"risk\":\"수급 반전 시 되돌림 가능\",\"citedFeatures\":[]",
        "추세가 살아났다\",\"risk\":\"수급 반전 시 되돌림 가능\",\"citedFeatures\":[{\"name\":\"market.index.0001.r5\",\"value\":-0.0113},"
            + "{\"name\":\"sectors.G2510.rs20\",\"value\":0.0456},{\"name\":\"sectors.G2510.rs5\",\"value\":0.5},{\"name\":\"kospiR5\",\"value\":-0.0113}]");
    assertThat(llmReply).isNotEqualTo(REPLY);

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    AdviceHeader live = savedHeaders().get(1);
    assertThat(live.variant()).isEqualTo(AdviceVariant.LIVE);
    assertThat(live.guard().get("cited")).isEqualTo(Map.ofEntries(Map.entry("picks", 3), Map.entry("emptyPicks", 1), Map.entry("total", 5),
        Map.entry("match", 3), Map.entry("mismatchCandidate", 0), Map.entry("mismatchContext", 1), Map.entry("nullFeature", 0), Map.entry("unknown", 0),
        Map.entry("ambiguous", 1), Map.entry("unverified", 0), Map.entry("groups", Map.of("0", 1, "1", 1, "2", 1))));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(843L), picks.capture());
    assertThat(picks.getValue()).as("기록 전용 — 픽·확신도는 인용이 없던 응답과 같다").extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");
    assertThat(picks.getValue()).extracting(PickRow::conviction).containsExactly(0.80, 0.65, 0.60);
  }

  private AdvisorExecution adhocExecution() {
    AdvisorRun run = AdvisorRun.builder().runId(1300L).jobType(AdvisorJobType.ADVISE_ADHOC).triggerType(AdvisorTriggerType.CHAT).baseDate(base).build();
    return new AdvisorExecution(run, base, properties);
  }

  @Test
  @DisplayName("advice-v7: 픽 유니버스가 KOSPI200 이면 필터 없는(ALL) 스크리닝으로 QUANT_TOPN_BROAD 섀도를 LLM 없이 하나 더 저장하고, Slack 에 유니버스 라벨을 붙인다")
  void kospi200AddsBroadShadow() {
    properties.setPickUniverse(PickUniverse.KOSPI200);
    when(screening.screen(base, PickUniverse.ALL)).thenReturn(AdvicePromptBuilderTest.screening(10));

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("BROAD 는 비용 0").isEqualTo(1);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant)
        .containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.QUANT_TOPN_BROAD, AdviceVariant.LIVE);
    AdviceHeader broad = headers.getAllValues().get(1);
    assertThat(broad.adviceKind()).isEqualTo(AdviceKind.DAILY);
    assertThat(broad.model()).isEqualTo("quant-top-" + properties.getShadow().getQuantTopN());
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<kr.hvy.blog.modules.advisor.domain.model.CandidateRow>> candidates = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertCandidates(anyLong(), candidates.capture());
    assertThat(candidates.getAllValues().get(1)).as("BROAD 후보는 ALL 스크리닝 결과").hasSize(10);
    assertThat(execution.metadata("shadowQuantBroadAdviceId")).isEqualTo(843L);
    assertThat(execution.metadata("pickUniverse")).isEqualTo("KOSPI200");
    ArgumentCaptor<SlackMessage> message = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(message.capture());
    assertThat(message.getValue().toBlocks().toString()).contains("유니버스: KOSPI200");
  }

  /** RecentOutcomesService 가 만든 형식의 빈도표 2행 */
  private static java.util.Map<String, Object> outcomesBlock() {
    java.util.Map<String, Object> block = new java.util.LinkedHashMap<>();
    block.put("windowTradingDays", 20);
    block.put("finalizedAsOf", "2026-09-11");
    block.put("columns", List.of("class", "secCons", "n", "confirmRate", "meanFinalExcess", "se", "underpowered"));
    block.put("rows", List.of(List.of("IDIOSYNCRATIC", 1, 14, 0.64, -0.0121, 0.0048, true), List.of("ON_TRACK", 1, 22, 0.55, 0.0031, 0.0039, true)));
    return block;
  }

  @Test
  @DisplayName("뉴스가 켜지면 news 블록·citedNews 스키마가 붙고, 뉴스 없는 섀도(LLM_NONEWS)가 한 번 더 돌아 LLM 2회·헤더 3개가 된다")
  void newsEnabledAddsNonewsShadow() {
    properties.getNews().setEnabled(true);
    kr.hvy.blog.modules.advisor.domain.model.NewsBlock block = new kr.hvy.blog.modules.advisor.domain.model.NewsBlock(
        java.time.Instant.parse("2026-09-11T10:30:00Z"), 36,
        List.of(new kr.hvy.blog.modules.advisor.domain.model.NewsBlock.Headline("N1", "09-11 16:20", "외국인 이틀째 순매수", List.of())),
        java.util.Map.of("T00", List.of(new kr.hvy.blog.modules.advisor.domain.model.NewsBlock.Headline("N2", "09-11 08:40", "종목0 신제품 발표", List.of("T00")))));
    when(newsFeatures.news(eq(base), any())).thenReturn(Optional.of(block));
    llmReply = REPLY.replace("\"citedFeatures\":[{\"name\":\"r20\",\"value\":0.0123}]", "\"citedFeatures\":[{\"name\":\"r20\",\"value\":0.0123}],\"citedNews\":[\"N2\",\"N1\",\"N9\"]");

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE + LLM_NONEWS").isEqualTo(2);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE, AdviceVariant.LLM_NONEWS);
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.newsIds()).containsExactly("N1", "N2");
    assertThat(headers.getAllValues().get(2).newsIds()).as("뉴스 없는 섀도").isEmpty();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(3)).insertPicks(anyLong(), picks.capture());
    PickRow t00 = picks.getAllValues().get(1).stream().filter(p -> p.ticker().equals("T00")).findFirst().orElseThrow();
    assertThat(t00.citedNews()).as("입력에 없던 N9 는 제거").containsExactly("N2", "N1");
    assertThat(live.guard()).containsEntry("unknownNews", 1);
    assertThat(execution.metadata("newsIds")).isEqualTo(2);
    assertThat(execution.metadata("shadowNonewsAdviceId")).isEqualTo(844L);
    assertThat(execution.steps()).extracting(AdvisorExecution.StepResult::name).contains("NEWS", "SHADOW_NONEWS");
  }

  @Test
  @DisplayName("매수 전용: 모델이 빈 picks(관망)를 내면 FAILED 가 아니라 픽 0행 헤더로 저장·발행하고 SUCCESS — 메타 abstain=true")
  void abstainIsSavedAndPublished() {
    llmReply = REPLY.replaceAll("(?s)\"picks\":\\[.*?\\],\\s*\"summary\"", "\"picks\":[], \"summary\"");
    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(execution.metadata("abstain")).isEqualTo(true);
    assertThat(execution.metadata("picks")).isEqualTo(0);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(843L), picks.capture());
    assertThat(picks.getValue()).isEmpty();
    verify(promptInputs).upsert(any());
    ArgumentCaptor<SlackMessage> published = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(published.capture());
    assertThat(published.getValue().getFallbackText()).contains(kr.hvy.blog.modules.advisor.application.slack.DailyAdviceMessage.ABSTAIN_TEXT);
    verify(adviceWriter).markPublished(eq(843L), any());
  }

  @Test
  @DisplayName("가드가 픽을 전부 지워 0픽이 되어도 관망으로 저장·발행한다 — 제거율 100% 라 PARTIAL(모델·프롬프트 점검 신호)")
  void allRemovedIsPartialButPublished() {
    llmReply = REPLY.replace("\"T0", "\"ZZ"); // 후보 밖 티커 → 전부 제거
    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.metadata("abstain")).isEqualTo(true);
    verify(adviceWriter).insertPicks(eq(843L), eq(List.of()));
    verify(notifier).publish(any(SlackMessage.class));
  }

  // ----- 빈 판단 차단(2026-12-21): 불완전하면 1회 재요청, 두 번 다 비면 관망 + PARTIAL -----

  @Test
  @DisplayName("빈 판단 차단: 첫 응답이 빈 판단이면 같은 payload 로 1회 재요청하고, 두 번째가 완전하면 그 응답으로 픽을 정상 저장·발행한다 — 첫 응답은 judgeRetry 메타에만 남는다")
  void incompleteThenCompleteRetriesOnce() {
    replyOfCall = n -> n == 1 ? EMPTY_REPLY : REPLY;

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).as("재요청으로 회복하면 SUCCESS").isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("첫 시도 + 재요청 1회").isEqualTo(2);
    assertThat(execution.llmCalls()).as("시도마다 사용량을 누적").isEqualTo(2);
    assertThat(execution.promptTokens()).isEqualTo(12_000);
    // 재요청: 같은 user payload, 시스템 프롬프트 끝에만 보정 문구
    assertThat(prompts.get(1).getUserMessage().getText()).isEqualTo(prompts.get(0).getUserMessage().getText());
    assertThat(prompts.get(0).getSystemMessage().getText()).doesNotContain("[재요청]");
    assertThat(prompts.get(1).getSystemMessage().getText()).isEqualTo(prompts.get(0).getSystemMessage().getText() + AdviseJob.RETRY_NOTE);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.summary()).startsWith("반도체 주도");
    assertThat(live.kospiDir()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.DirectionCall.UP);
    assertThat(live.guard()).doesNotContainKey("incomplete");
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(inputs.getValue().rawOutput()).as("입력 스냅샷은 최종 시도의 응답").isEqualTo(REPLY);
    verify(notifier).publish(any(SlackMessage.class));
    verify(adviceWriter).markPublished(eq(843L), any());

    @SuppressWarnings("unchecked")
    Map<String, Object> retry = (Map<String, Object>) execution.metadata(AdviseJob.JUDGE_RETRY);
    assertThat(retry).containsEntry("attempts", 2)
        .containsEntry("reasons", List.of("summary", "rationale", "thesis:T00", "risk:T00"))
        .containsEntry("firstRaw", EMPTY_REPLY);
    assertThat(execution.steps()).filteredOn(step -> step.name().startsWith("JUDGE")).extracting(AdvisorExecution.StepResult::name, AdvisorExecution.StepResult::status)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("JUDGE", "OK"), org.assertj.core.groups.Tuple.tuple("JUDGE_RETRY", "OK"));
    assertThat(execution.metadata("abstain")).isNull();
  }

  @Test
  @DisplayName("빈 판단 차단: 재요청까지 빈 판단이면 픽 0행·고정 문구 summary·방향 콜 null 의 관망으로 저장·발행하고, guard_json 에 incomplete 를 남기며 run 은 PARTIAL(운영 알림)")
  void incompleteTwiceAbstainsAndAlerts() {
    replyOfCall = n -> EMPTY_REPLY;

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.warnings()).anySatisfy(w -> assertThat(w).contains("빈 판단 2회").contains("thesis:T00"));
    assertThat(llmCalls.get()).as("재요청은 1회만").isEqualTo(2);
    assertThat(execution.llmCalls()).isEqualTo(2);

    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.variant()).isEqualTo(AdviceVariant.LIVE);
    assertThat(live.summary()).isEqualTo(AdviceCompleteness.ABSTAIN_SUMMARY);
    assertThat(live.kospiDir()).as("국면 콜 채점이 건너뛰게 방향은 비운다").isNull();
    assertThat(live.kosdaqDir()).isNull();
    @SuppressWarnings("unchecked")
    Map<String, Object> incomplete = (Map<String, Object>) live.guard().get("incomplete");
    assertThat(incomplete).containsEntry("attempts", 2).containsEntry("reasons", List.of("summary", "rationale", "thesis:T00", "risk:T00"));
    assertThat(live.guard()).containsEntry("abstain", true);
    assertThat(live.guard()).as("관망 전환 결과에도 근거 비율이 남는다").containsKey("evidence");
    assertThat(execution.metadata("guard")).as("run 메타 guard 도 같은 stats").isEqualTo(live.guard());
    assertThat(execution.metadata("abstain")).isEqualTo(true);
    assertThat(execution.metadata("picks")).isEqualTo(0);
    assertThat(execution.metadata(AdviseJob.JUDGE_RETRY)).isNotNull();
    verify(adviceWriter).insertPicks(eq(843L), eq(List.of()));

    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(inputs.getValue().rawOutput()).isEqualTo(EMPTY_REPLY);
    ArgumentCaptor<SlackMessage> published = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(published.capture());
    assertThat(published.getValue().getFallbackText()).contains(kr.hvy.blog.modules.advisor.application.slack.DailyAdviceMessage.ABSTAIN_TEXT)
        .contains(AdviceCompleteness.ABSTAIN_SUMMARY);
    verify(adviceWriter).markPublished(eq(843L), any());
  }

  @Test
  @DisplayName("빈 판단 차단: 재요청 호출 자체가 실패하면(격리) 첫 응답으로 관망 처리한다 — JUDGE_RETRY FAILED, 잡은 FAILED 가 아니라 PARTIAL 로 저장·발행")
  void retryFailureFallsBackToAbstain() {
    replyOfCall = n -> n == 1 ? EMPTY_REPLY : "not json";

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.failures()).extracting(AdvisorExecution.Failure::target).contains("STEP:JUDGE_RETRY");
    assertThat(execution.warnings()).anySatisfy(w -> assertThat(w).contains("빈 판단 후 재요청 실패").contains("summary"));
    assertThat(execution.llmCalls()).as("실패한 재요청은 응답이 없어 사용량을 남기지 않는다").isEqualTo(1);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    assertThat(headers.getAllValues().get(1).summary()).isEqualTo(AdviceCompleteness.ABSTAIN_SUMMARY);
    verify(adviceWriter).insertPicks(eq(843L), eq(List.of()));
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(inputs.getValue().rawOutput()).as("최종 응답 = 첫 응답").isEqualTo(EMPTY_REPLY);
    verify(notifier).publish(any(SlackMessage.class));
  }

  @Test
  @DisplayName("빈 판단 차단: LLM 섀도(LLM_NOMEM)가 빈 판단이면 재요청 없이 저장하지 않고 shadowIncomplete 메타에 사유만 남긴다 — LIVE 는 영향 없음")
  void incompleteShadowIsNotSaved() {
    when(recentOutcomes.block(base)).thenReturn(Optional.of(outcomesBlock()));
    replyOfCall = n -> n == 2 ? EMPTY_REPLY : REPLY;   // ① LIVE 완전 ② LLM_NOMEM 빈 판단

    AdvisorExecution execution = execution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE + NOMEM, 섀도는 재요청하지 않는다").isEqualTo(2);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).as("LLM_NOMEM 헤더 없음").containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");
    verify(promptInputs).upsert(any());
    verify(notifier).publish(any(SlackMessage.class));

    assertThat(execution.metadata(AdviseJob.SHADOW_INCOMPLETE + ".LLM_NOMEM")).isEqualTo(List.of("summary", "rationale", "thesis:T00", "risk:T00"));
    assertThat(execution.metadata("shadowNomemAdviceId")).isNull();
    assertThat(execution.metadata(AdviseJob.JUDGE_RETRY)).as("LIVE 는 재요청 없음").isNull();
    assertThat(execution.steps()).filteredOn(step -> step.name().equals("SHADOW_NOMEM")).extracting(AdvisorExecution.StepResult::status).containsExactly("OK");
  }

  @Test
  @DisplayName("채점 훅·IC 가 죽어도 판단은 진행하고 run 은 PARTIAL")
  void scoringFailureIsIsolated() {
    when(hookProvider.getIfAvailable()).thenReturn(e -> {
      throw new IllegalStateException("scoring boom");
    });
    when(icService.computeIncremental(any())).thenThrow(new IllegalStateException("ic boom"));
    AdvisorExecution execution = execution();
    job.execute(execution);
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.failures()).extracting(AdvisorExecution.Failure::target).contains("STEP:SCORE", "STEP:IC");
    verify(notifier).publish(any(SlackMessage.class));
  }

  @Test
  @DisplayName("IC 증분이 상한에 잘리면 경고와 icGapFrom 메타를 남기되 run 상태는 SUCCESS 그대로")
  void icGapIsWarnedNotFailed() {
    when(icService.computeIncremental(any())).thenReturn(List.of(
        new SignalIcService.IncrementalResult(LocalDate.of(2026, 7, 28), LocalDate.of(2026, 9, 4), LocalDate.of(2020, 1, 1), 480, 2, 5),
        new SignalIcService.IncrementalResult(LocalDate.of(2026, 6, 20), LocalDate.of(2026, 8, 5), LocalDate.of(2020, 1, 1), 300, 2, 20)));
    AdvisorExecution execution = execution();
    job.execute(execution);
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(execution.metadata("icRange")).isEqualTo("2026-07-28~2026-09-04");
    assertThat(execution.metadata("icGapFrom")).isEqualTo("2020-01-01");
    assertThat(execution.metadata("icChunks")).isEqualTo(2);
    assertThat(execution.warnings()).anySatisfy(w -> assertThat(w).contains("IC 공백 2020-01-01~2026-07-27").contains("IC_BACKFILL?baseDate=2020-01-01 "));
    // M5: DAILY 결정 호라이즌(5)은 기존 키, 그 밖(20)은 "@h" 접미 키와 horizon 파라미터가 붙은 보충 명령
    assertThat(execution.metadata("icRange@20")).isEqualTo("2026-06-20~2026-08-05");
    assertThat(execution.metadata("icGapFrom@20")).isEqualTo("2020-01-01");
    assertThat(execution.warnings()).anySatisfy(w -> assertThat(w).contains("IC 공백(h=20)").contains("IC_BACKFILL?baseDate=2020-01-01&horizon=20"));
  }

  // ----- M7 H20 (주간 20거래일) -----

  /** H20 경로 스텁: H20 활성 세트·20거래일 창 특징(regime 포함)·H20 스크리닝 */
  private void stubH20(MarketRegime regime) {
    WeightSet h20Set = WeightSet.builder().weightSetId(2L).source(WeightSetSource.SEED).active(true)
        .weights(List.of(SignalWeightRow.builder().signalCode("MOM_60D").baseWeight(0.10).multiplier(1).weight(0.10).enabled(true).build())).build();
    when(screening.weightSetFor(AdviceKind.H20)).thenReturn(Optional.of(h20Set));
    MarketFeatures m = AdvicePromptBuilderTest.market();
    // 20거래일 창: 09-14 진입 → 10-13 청산 (featuresFor(base, 20) 이 계산한 값이라고 가정)
    when(marketFeatures.features(base, 20)).thenReturn(new MarketFeatures(m.asOf(), m.indices(), m.flows(), m.global(), m.topSectors(),
        m.bottomSectors(), m.sigma5d(), m.globalAsOf(), m.globalAgeTradingDays(), m.flowAsOf(), m.sectorAsOf(), LocalDate.of(2026, 9, 14),
        LocalDate.of(2026, 10, 13), m.trends(), m.links(), m.sectorIndexAsOf(), regime));
    kr.hvy.blog.modules.advisor.domain.model.ScreeningResult s8 = AdvicePromptBuilderTest.screening(8);
    when(screening.screen(eq(base), eq(AdviceKind.H20), any())).thenReturn(Optional.of(
        new kr.hvy.blog.modules.advisor.domain.model.ScreeningResult(s8.baseDate(), s8.universeSize(), s8.cutSize(), 2L, s8.candidates())));
    when(weightSets.find(2L)).thenReturn(Optional.of(h20Set));
  }

  private AdvisorExecution h20Execution() {
    AdvisorRun run = AdvisorRun.builder().runId(1400L).jobType(AdvisorJobType.ADVISE_H20).triggerType(AdvisorTriggerType.SCHEDULER).baseDate(base).build();
    return new AdvisorExecution(run, base, properties);
  }

  @Test
  @DisplayName("M7: H20 활성 가중치 세트가 없으면 DAILY 세트로 폴백하지 않고 SKIPPED — 사유가 skip.WEIGHTS 메타에 남고 LLM·스크리닝·저장 0")
  void h20SkipsWithoutWeightSet() {
    when(screening.weightSetFor(AdviceKind.H20)).thenReturn(Optional.empty());

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);

    assertThat(execution.isSkipped()).isTrue();
    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SKIPPED);
    assertThat((String) execution.metadata("skip.WEIGHTS")).contains("H20").contains("h=20").contains("IC_BACKFILL?horizon=20");
    assertThat(execution.skipReason()).isEqualTo(execution.metadata("skip.WEIGHTS"));
    assertThat(llmCalls.get()).isZero();
    verify(screening, never()).screen(any());
    verify(screening, never()).screen(any(), any(AdviceKind.class), any());
    verify(adviceWriter, never()).insertHeader(any());
  }

  @Test
  @DisplayName("M7: H20 은 horizon_days=20·kind=H20 으로 LIVE 와 QUANT_TOPN 섀도를 저장하고, 뉴스·recentOutcomes·교훈·실적 블록 없이 advice-h20-v4 로 1회 판단해 '20일 관점 추천' 으로 발행한다")
  void h20SavesTwentyDayAdviceWithoutNewsOrMemory() {
    properties.getNews().setEnabled(true);   // 뉴스가 켜져 있어도 H20 입력에는 싣지 않는다
    when(adviceWriter.countLivePicks(AdviceKind.DAILY)).thenReturn(10_000);   // 300 게이트를 넘겨도 메모리를 싣지 않는다
    AdviseJob.ScoreHook hook = mock(AdviseJob.ScoreHook.class);
    when(hookProvider.getIfAvailable()).thenReturn(hook);
    stubH20(null);

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(llmCalls.get()).as("LIVE 1회 — LLM 섀도 없음").isEqualTo(1);
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    assertThat(headers.getAllValues()).extracting(AdviceHeader::variant).containsExactly(AdviceVariant.QUANT_TOPN, AdviceVariant.LIVE);
    assertThat(headers.getAllValues()).allSatisfy(h -> {
      assertThat(h.adviceKind()).isEqualTo(AdviceKind.H20);
      assertThat(h.horizonDays()).isEqualTo(20);
      assertThat(h.weightSetId()).as("H20 가중치 세트").isEqualTo(2L);
      assertThat(h.exitDate()).as("20거래일 창").isEqualTo(LocalDate.of(2026, 10, 13));
    });
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.promptVersion()).isEqualTo(PromptResources.H20_VERSION).isEqualTo("advice-h20-v4");
    assertThat(live.memoryJson()).isNull();
    assertThat(live.activeLessonIds()).isEmpty();
    verify(adviceWriter).find(base, AdviceKind.H20, AdviceVariant.LIVE);
    verify(adviceWriter).find(base, AdviceKind.H20, AdviceVariant.QUANT_TOPN);

    // 뉴스·메모리 조회 자체가 없다 (뉴스·빠른 층·느린 층·교훈)
    verify(newsFeatures, never()).news(any(), any());
    verify(recentOutcomes, never()).block(any());
    verify(adviceWriter, never()).countLivePicks(any());
    verify(lessons, never()).findByStatus(any());
    verify(hook, never()).scoreDue(any());
    verify(icService, never()).computeIncremental(any());
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(inputs.getValue().promptVersion()).isEqualTo("advice-h20-v4");
    assertThat(inputs.getValue().userPayload()).contains("\"horizonDays\":20").contains("20번째 영업일 종가")
        .doesNotContain("\"news\"").doesNotContain("recentOutcomes").doesNotContain("\"scoreboard\"").doesNotContain("\"lessons\"");
    assertThat(execution.metadata("skip.NEWS")).isEqualTo(AdviseJob.H20_SKIP);
    assertThat(execution.metadata("skip.NOTES")).isEqualTo(AdviseJob.H20_SKIP);
    assertThat(execution.metadata("skip.SHADOW_QUANT_BROAD")).isEqualTo(AdviseJob.H20_SKIP);
    assertThat(execution.metadata("skip.SHADOW_NOMEM")).isEqualTo(AdviseJob.H20_SKIP);
    assertThat(execution.metadata("skip.SHADOW_TOOLS")).isEqualTo(AdviseJob.H20_SKIP);
    assertThat(execution.metadata("horizonDays")).isEqualTo(20);

    ArgumentCaptor<SlackMessage> message = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(message.capture());
    assertThat(message.getValue().getFallbackText()).contains("20일 관점 추천");
    assertThat(message.getValue().toBlocks().toString()).contains("20일 관점 추천 (20거래일)").contains("주간 20거래일 판단입니다");
  }

  @Test
  @DisplayName("M7: 금요일이 휴장이면(게이트 tradingDay=false) H20 은 LLM 없이 SKIPPED — 마감 경보도 없다")
  void h20SkipsOnHoliday() {
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(false, false, false, false, DataQuality.OK, "휴장일 " + base));
    stubH20(null);

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);

    assertThat(execution.isSkipped()).isTrue();
    assertThat(execution.skipReason()).contains("휴장일");
    assertThat(llmCalls.get()).isZero();
    verify(adviceWriter, never()).insertHeader(any());
    verify(notifier, never()).alert(any(), org.mockito.ArgumentMatchers.anyBoolean());
  }

  @Test
  @DisplayName("M7: 같은 기준일 H20 LIVE 가 이미 있으면 SKIPPED — 같은 날 DAILY 가 있는 것(alreadyDone)은 막지 않는다")
  void h20SkipsWhenAlreadyExists() {
    when(gate.decide(any(), any())).thenReturn(new AdvisorGateService.Decision(true, true, true, false, DataQuality.OK, "이미 판단이 있습니다"));
    stubH20(null);
    when(adviceWriter.find(base, AdviceKind.H20, AdviceVariant.LIVE)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(91L).build()));

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);
    assertThat(execution.isSkipped()).isTrue();
    assertThat(execution.skipReason()).contains("advice=91");
    assertThat(llmCalls.get()).isZero();
  }

  @Test
  @DisplayName("M7: 정책 표는 H20 픽 범위(3~8)로 다시 계산돼 가드가 강제한다 — BEAR 면 LONG ≤ max(3, 8−2)=6·확신 ≤ 0.70, regime_json·프롬프트도 같은 한도")
  void h20PolicyRecomputedForOwnBounds() {
    MarketRegime daily = new MarketRegime("0001", LocalDate.of(2026, 9, 11), MarketTrendCode.BEAR, -3, VolRegimeCode.NORMAL, 0.5, 0.01, 1200,
        new RegimePolicy(properties).limits(MarketTrendCode.BEAR, VolRegimeCode.NORMAL), List.of());
    assertThat(daily.policy().longMax()).as("DAILY 범위(3~10) 한도").isEqualTo(8);
    stubH20(daily);

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);

    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.regime().policy().longMax()).isEqualTo(6);
    assertThat(live.regime().policy().convictionCap()).isEqualTo(0.70);
    @SuppressWarnings("unchecked")
    Map<String, Object> applied = (Map<String, Object>) live.guard().get("policy");
    assertThat(applied).containsEntry("longMax", 6).containsEntry("convictionCap", 0.70).containsEntry("cappedConviction", 1);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).filteredOn(p -> p.ticker().equals("T00")).extracting(PickRow::conviction).containsExactly(0.70);
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(inputs.getValue().userPayload()).contains("\"longMax\":6");
  }

  @Test
  @DisplayName("M7: H20 가드는 H20 픽 상한으로 자른다 — pick-max 2 면 확신 상위 2개만 남는다(DAILY pick-max 와 무관)")
  void h20GuardUsesOwnPickMax() {
    properties.getH20().setPickMin(1);
    properties.getH20().setPickMax(2);
    stubH20(null);

    AdvisorExecution execution = h20Execution();
    new H20AdviseJob(job).execute(execution);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).extracting(PickRow::ticker).containsExactly("T00", "T01");
    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    assertThat(headers.getAllValues().get(1).guard()).containsEntry("truncated", 1);
  }

  @Test
  @DisplayName("도구 섀도(LLM_TOOLS): 기본(꺼짐)이면 SHADOW_TOOLS 를 '도구 섀도 꺼짐' 으로 건너뛰고 실행기를 부르지 않는다")
  void toolShadowOffSkips() {
    AdvisorExecution execution = todayExecution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(execution.metadata("skip.SHADOW_TOOLS")).isEqualTo("도구 섀도 꺼짐");
    assertThat(execution.steps()).filteredOn(s -> s.name().equals("SHADOW_TOOLS")).extracting(AdvisorExecution.StepResult::status)
        .containsExactly("SKIPPED");
    verify(toolRunner, never()).run(any(), any());
  }

  @Test
  @DisplayName("도구 섀도: 켜짐·오늘 기준일·구현 빈이 있으면 LIVE 발행 뒤 1회 부르고, 입력은 LIVE 와 같은 기준일·payload·후보·세트·품질·공급자·advice id")
  void toolShadowRunsAfterPublishForToday() {
    properties.getShadow().getTools().setEnabled(true);
    providerOfCall = n -> LlmProvider.CLAUDE;
    AdvisorExecution execution = todayExecution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    ArgumentCaptor<ToolShadowInput> captured = ArgumentCaptor.forClass(ToolShadowInput.class);
    verify(toolRunner).run(eq(execution), captured.capture());
    org.mockito.InOrder order = org.mockito.Mockito.inOrder(notifier, toolRunner);
    order.verify(notifier).publish(any());
    order.verify(toolRunner).run(any(), any());

    ToolShadowInput input = captured.getValue();
    assertThat(input.baseDate()).isEqualTo(MarketClock.today());
    assertThat(input.kind()).isEqualTo(AdviceKind.DAILY);
    assertThat(input.horizonDays()).isEqualTo(5);
    assertThat(input.included()).as("LIVE 프롬프트에 실린 후보 전부").hasSize(8)
        .extracting(kr.hvy.blog.modules.advisor.domain.model.CandidateRow::ticker).startsWith("T00", "T01", "T02");
    assertThat(input.payload().candidatesIncluded()).isEqualTo(input.included().size());
    ArgumentCaptor<kr.hvy.blog.modules.advisor.domain.model.PromptInputRow> inputs = ArgumentCaptor.forClass(kr.hvy.blog.modules.advisor.domain.model.PromptInputRow.class);
    verify(promptInputs).upsert(inputs.capture());
    assertThat(input.payload().json()).as("LIVE 와 같은 입력").isEqualTo(inputs.getValue().userPayload());
    assertThat(input.weightSet().weightSetId()).isEqualTo(1L);
    assertThat(input.market().entryDate()).isEqualTo(LocalDate.of(2026, 9, 14));
    assertThat(input.dataQuality()).isEqualTo(DataQuality.OK);
    assertThat(input.liveProvider()).isEqualTo(LlmProvider.CLAUDE);
    assertThat(input.liveAdviceId()).isEqualTo(843L);
    assertThat(execution.steps()).filteredOn(s -> s.name().equals("SHADOW_TOOLS")).extracting(AdvisorExecution.StepResult::status)
        .containsExactly("OK");
  }

  @Test
  @DisplayName("도구 섀도: 켜져 있어도 기준일이 오늘이 아니면(수동 재실행) '과거 기준일' 로 건너뛴다 — 도구의 KIS 시점값을 되돌릴 수 없다")
  void toolShadowSkipsPastBaseDate() {
    properties.getShadow().getTools().setEnabled(true);
    AdvisorExecution execution = execution();   // base 2026-09-11
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(execution.metadata("skip.SHADOW_TOOLS")).isEqualTo("과거 기준일 — 도구 시점값 재현 불가");
    verify(toolRunner, never()).run(any(), any());
  }

  @Test
  @DisplayName("도구 섀도: 켜짐·오늘이어도 구현 빈이 없으면 '도구 섀도 구현 없음' 으로 건너뛴다")
  void toolShadowSkipsWithoutRunnerBean() {
    properties.getShadow().getTools().setEnabled(true);
    when(toolProvider.getIfAvailable()).thenReturn(null);
    AdvisorExecution execution = todayExecution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.SUCCESS);
    assertThat(execution.metadata("skip.SHADOW_TOOLS")).isEqualTo("도구 섀도 구현 없음");
  }

  @Test
  @DisplayName("도구 섀도: 실행기가 예외를 던져도 격리 단계라 LIVE 는 저장·발행되고 run 만 PARTIAL")
  void toolShadowFailureIsIsolated() {
    properties.getShadow().getTools().setEnabled(true);
    org.mockito.Mockito.doThrow(new IllegalStateException("도구 호출 실패")).when(toolRunner).run(any(), any());
    AdvisorExecution execution = todayExecution();
    job.execute(execution);

    assertThat(execution.decideStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(execution.failures()).extracting(AdvisorExecution.Failure::target).contains("STEP:SHADOW_TOOLS");
    assertThat(execution.steps()).filteredOn(s -> s.name().equals("SHADOW_TOOLS")).extracting(AdvisorExecution.StepResult::status)
        .containsExactly("FAILED");
    assertThat(execution.metadata("adviceId")).isEqualTo(843L);
    verify(notifier).publish(any(SlackMessage.class));
    verify(adviceWriter).markPublished(eq(843L), any());
  }

  @Test
  @DisplayName("근거 비율(기록 전용): 활성 세트로 계산해 run 메타 evidence·LIVE guard_json.evidence·Slack 데이터 줄에 남기고 픽은 그대로다")
  void evidenceRecordedInMetaGuardAndSlack() {
    when(weightSets.find(1L)).thenReturn(Optional.of(WeightSet.builder().weightSetId(1L).source(WeightSetSource.WEEKLY).active(true).weights(List.of(
        SignalWeightRow.builder().signalCode("MOM_20D").baseWeight(0.12).multiplier(0).weight(0).enabled(true).icMean(-0.02).nDays(120).build(),
        SignalWeightRow.builder().signalCode("FOREIGN_FLOW").baseWeight(0.12).multiplier(0.5).weight(0.12).enabled(true).icMean(0.01).nDays(120).build(),
        SignalWeightRow.builder().signalCode("VALUE_RANK").baseWeight(0.05).multiplier(1).weight(0.05).enabled(true).build())).build()));
    AdvisorExecution execution = execution();
    job.execute(execution);

    @SuppressWarnings("unchecked")
    Map<String, Object> evidence = (Map<String, Object>) execution.metadata("evidence");
    // 대상 = MOM_20D·FOREIGN_FLOW (VALUE_RANK 는 IC 없음) → (0.12×0 + 0.12×0.5) / 0.24 = 0.25
    assertThat((Double) evidence.get("ratio")).isCloseTo(0.25, org.assertj.core.api.Assertions.within(1e-12));
    assertThat(evidence).containsEntry("validated", 2).containsEntry("zeroed", 1).containsEntry("weightSetId", 1L);

    ArgumentCaptor<AdviceHeader> headers = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertHeader(headers.capture());
    AdviceHeader live = headers.getAllValues().get(1);
    assertThat(live.guard()).containsEntry("evidence", evidence);
    assertThat(headers.getAllValues().get(0).guard()).as("정량 섀도에는 없다").isNull();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter, org.mockito.Mockito.times(2)).insertPicks(anyLong(), picks.capture());
    assertThat(picks.getAllValues().get(1)).as("기록만 — 픽은 그대로").extracting(PickRow::ticker).containsExactly("T00", "T01", "T02");

    ArgumentCaptor<SlackMessage> published = ArgumentCaptor.forClass(SlackMessage.class);
    verify(notifier).publish(published.capture());
    assertThat(published.getValue().toBlocks().toString()).contains("*근거 비율*  0.25 · 검증 시그널 2개 중 1개 배수 0");
  }

  private AdvisorExecution execution() {
    AdvisorRun run = AdvisorRun.builder().runId(1284L).jobType(AdvisorJobType.ADVISE).triggerType(AdvisorTriggerType.SCHEDULER).baseDate(base).build();
    return new AdvisorExecution(run, base, properties);
  }

  /**
   * 기준일 = 오늘(KST) 실행. 도구 섀도는 오늘 기준일에서만 돌므로 시장 특징·스크리닝 스텁을 오늘 날짜로도 건다(픽스처 내용은 base 와 같다).
   */
  private AdvisorExecution todayExecution() {
    LocalDate today = MarketClock.today();
    when(marketFeatures.features(today)).thenReturn(AdvicePromptBuilderTest.market());
    when(screening.screen(today)).thenReturn(AdvicePromptBuilderTest.screening(8));
    AdvisorRun run = AdvisorRun.builder().runId(1284L).jobType(AdvisorJobType.ADVISE).triggerType(AdvisorTriggerType.SCHEDULER).baseDate(today).build();
    return new AdvisorExecution(run, today, properties);
  }
}
