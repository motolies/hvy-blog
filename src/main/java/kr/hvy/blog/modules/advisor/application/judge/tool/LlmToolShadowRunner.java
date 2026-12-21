package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.application.service.AdviseJob;
import kr.hvy.blog.modules.advisor.application.service.AdvisorExecution;
import kr.hvy.blog.modules.advisor.application.service.AdvisorJson;
import kr.hvy.blog.modules.advisor.application.service.MarketJudgeClient;
import kr.hvy.blog.modules.advisor.application.service.PromptResources;
import kr.hvy.blog.modules.advisor.application.service.ToolShadowInput;
import kr.hvy.blog.modules.advisor.application.service.ToolShadowRunner;
import kr.hvy.blog.modules.advisor.application.service.ToolVetoGuard;
import kr.hvy.blog.modules.advisor.application.service.ToolVetoSchemaFactory;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.client.llm.ToolVetoResponse;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketFeatures;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import kr.hvy.blog.modules.stock.client.KisProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 도구 섀도(LLM_TOOLS, advice-tools-v1, 2026-12-21) 실행기 — {@link ToolShadowRunner} 계약의 구현. LIVE 와 같은 입력·후보에서 판단 LLM 에
 * DB·KIS 일괄 조회 도구를 주고 "뺄 종목" 만 받아, 남긴 후보 전부를 픽으로 저장한다. 그러면 KPI 의 부가가치(픽 평균 초과 − 후보군 평균 초과)가 곧 제외 효과다.
 * <pre>
 * 이미 있음 → 끝 │ 도구 목록(허용 이름 ∩ KIS 설정) → 세션(마감·한도·후보·순번) → callWithTools → 사용량 기록 → 공급자 불일치면 메타만
 * → 가드(근거 없는 제외 무효) → 저장(헤더·후보·픽·입력 스냅샷, 한 트랜잭션)
 * </pre>
 * 예외는 그대로 던진다 — SHADOW_TOOLS 는 격리 단계라 run 만 PARTIAL 이 된다. 저장 전에 실패하면 advice 행은 남지 않는다(도구 호출 기록은 남는다).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
public class LlmToolShadowRunner implements ToolShadowRunner {

  /** 저장한 LLM_TOOLS advice_id 를 남기는 run 메타 키 */
  static final String ADVICE_ID_KEY = "shadowToolsAdviceId";
  /** 도구 섀도 요약(제외·무효·도구 호출 수)을 남기는 run 메타 키 */
  static final String STATS_KEY = "shadowTools";
  /** 도구를 하나도 줄 수 없어 건너뛴 사유 메타 키 */
  static final String SKIP_KEY = "skip.SHADOW_TOOLS";
  /** 남긴 후보 픽의 확신 — QUANT 섀도와 같은 최저 이산값 */
  static final double CONVICTION = 0.55;

  private final AdvisorProperties properties;
  private final KisProperties kisProperties;
  private final MarketJudgeClient judge;
  private final PromptResources prompts;
  private final AdviceWriter adviceWriter;
  private final PromptInputWriter promptInputs;
  private final ToolCallWriter toolCalls;
  private final JudgeMarketToolkit marketToolkit;
  private final JudgeKisToolkit kisToolkit;
  /** 저장(헤더·후보·픽·입력 스냅샷)을 한 트랜잭션으로 묶는다 — AdviseJob SAVE 와 같은 방식 */
  private final TransactionTemplate transactionTemplate;

  public LlmToolShadowRunner(AdvisorProperties properties, KisProperties kisProperties, @Qualifier(MarketJudgeClient.JUDGE_TOOLS_BEAN) MarketJudgeClient judge,
      PromptResources prompts, AdviceWriter adviceWriter, PromptInputWriter promptInputs, ToolCallWriter toolCalls, JudgeMarketToolkit marketToolkit,
      JudgeKisToolkit kisToolkit, PlatformTransactionManager transactionManager) {
    this.properties = properties;
    this.kisProperties = kisProperties;
    this.judge = judge;
    this.prompts = prompts;
    this.adviceWriter = adviceWriter;
    this.promptInputs = promptInputs;
    this.toolCalls = toolCalls;
    this.marketToolkit = marketToolkit;
    this.kisToolkit = kisToolkit;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
  }

  @Override
  public void run(AdvisorExecution execution, ToolShadowInput input) {
    if (adviceWriter.find(input.baseDate(), input.kind(), AdviceVariant.LLM_TOOLS).isPresent()) {
      log.info("도구 섀도 생략 — 이미 저장됨: baseDate={}, kind={}, runId={}", input.baseDate(), input.kind(), execution.runId());
      return;
    }
    List<ToolCallback> tools = tools();
    if (tools.isEmpty()) {
      execution.putMetadata(SKIP_KEY, "줄 수 있는 도구 없음(advisor.shadow.tools.names·KIS 설정)");
      log.warn("도구 섀도 생략 — 줄 수 있는 도구 없음: names={}, kisConfigured={}", properties.getShadow().getTools().getNames(),
          kisProperties.isConfigured());
      return;
    }
    AdvisorProperties.Tools config = properties.getShadow().getTools();
    Instant deadline = Instant.now().plusSeconds(config.getDeadlineSeconds());
    JudgeToolSession session = new JudgeToolSession(execution.runId(), AdviceVariant.LLM_TOOLS, input.baseDate(), input.included(), deadline,
        config.getMaxCalls(), config.getMaxCallsPerTool(), toolCalls.maxSeq(execution.runId(), AdviceVariant.LLM_TOOLS));
    List<String> toolNames = tools.stream().map(t -> t.getToolDefinition().name()).toList();
    String schema = ToolVetoSchemaFactory.schemaJson(input.included().stream().map(CandidateRow::ticker).toList(), toolNames);

    MarketJudgeClient.ToolsResult<ToolVetoResponse> called = judge.callWithTools(prompts.toolsSystem(), input.payload().json(), schema,
        ToolVetoResponse.class, tools, session.toToolContext(), deadline);
    MarketJudgeClient.CallResult<ToolVetoResponse> result = called.result();
    execution.recordLlmUsage(result.provider(), result.model(), PromptResources.TOOLS_VERSION, result.usage(), result.reasoningTokens(),
        result.cachedTokens());
    if (providerMismatch(execution, input.liveProvider(), result)) {
      return;
    }

    ToolVetoGuard.Result guarded = ToolVetoGuard.apply(result.value(), input.included(), session::covered);
    Map<String, Object> guardJson = new LinkedHashMap<>(guarded.stats());
    guardJson.putAll(session.stats());
    guardJson.put("rounds", called.rounds());
    guardJson.put("modelToolCalls", called.toolCalls());
    AdviceHeader header = header(execution, input, result, guarded, guardJson);
    List<PickRow> picks = picks(guarded.kept());
    long adviceId = save(execution, input, header, picks, result);

    execution.putMetadata(ADVICE_ID_KEY, adviceId);
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("applied", guarded.drops().size());
    summary.put("invalid", guardJson.get("invalid"));
    summary.put("kept", picks.size());
    summary.put("toolCalls", guardJson.get("toolCalls"));
    summary.put("refused", guardJson.get("refused"));
    summary.put("toolErrors", guardJson.get("toolErrors"));
    summary.put("rounds", called.rounds());
    execution.putMetadata(STATS_KEY, summary);
    log.info("도구 섀도 저장: advice={}, baseDate={}, provider={}, drops={}, invalid={}, kept={}/{}, tools={}, rounds={}, runId={}", adviceId,
        input.baseDate(), result.provider(), guarded.drops().size(), guardJson.get("invalid"), picks.size(), input.included().size(),
        session.stats().get("byTool"), called.rounds(), execution.runId());
  }

  /**
   * LLM 에 줄 도구: 툴킷의 @Tool 중 advisor.shadow.tools.names 에 있는 것, KIS 가 미설정이면 KIS 도구 제외. 이름순으로 고정하고
   * 전부 {@link JudgeToolCallback}(한도·마감·기록)으로 감싼다.
   */
  List<ToolCallback> tools() {
    AdvisorProperties.Tools config = properties.getShadow().getTools();
    List<Object> toolkits = new ArrayList<>();
    toolkits.add(marketToolkit);
    if (kisProperties.isConfigured()) {
      toolkits.add(kisToolkit);
    }
    return Arrays.stream(ToolCallbacks.from(toolkits.toArray()))
        .filter(callback -> config.allows(callback.getToolDefinition().name()))
        .sorted(Comparator.comparing((ToolCallback callback) -> callback.getToolDefinition().name()))
        .map(callback -> (ToolCallback) new JudgeToolCallback(callback, toolCalls))
        .toList();
  }

  /**
   * 섀도가 LIVE 와 다른 공급자로 답했으면(둘 다 알려져 있고 다름) 저장하지 않고 메타 {live, shadow, fallbackReason?} 만 남긴다 — AdviseJob 의 LLM 섀도와
   * 같은 규칙·키(SHADOW_PROVIDER_MISMATCH.LLM_TOOLS). 다른 요인(판단 주체)이 섞이면 제외 효과를 LIVE 와 비교할 수 없다.
   */
  private boolean providerMismatch(AdvisorExecution execution, LlmProvider liveProvider, MarketJudgeClient.CallResult<ToolVetoResponse> result) {
    if (liveProvider == null || result.provider() == null || liveProvider == result.provider()) {
      return false;
    }
    Object fallbackReason = result.options() == null ? null : result.options().get("fallbackReason");
    Map<String, Object> mismatch = new LinkedHashMap<>();
    mismatch.put("live", liveProvider.name());
    mismatch.put("shadow", result.provider().name());
    if (fallbackReason != null) {
      mismatch.put("fallbackReason", fallbackReason);
    }
    execution.putMetadata(AdviseJob.SHADOW_PROVIDER_MISMATCH + "." + AdviceVariant.LLM_TOOLS.getCode(), mismatch);
    log.warn("도구 섀도 저장 생략 — LIVE 와 공급자가 달라 비교가 안 된다: live={}, shadow={}, fallbackReason={}, runId={}", liveProvider, result.provider(),
        fallbackReason, execution.runId());
    return true;
  }

  /**
   * LLM_TOOLS 헤더. 종류·호라이즌·세트·품질·추세·국면·적용 구간·dataAsOf·뉴스 id 는 입력값 그대로이고, 국면 방향 콜(regime_code·kospi_dir·kosdaq_dir·p_up·
   * rationale·sectors·outlooks)은 null — 이 변형은 방향을 판단하지 않는다. diff_json = {drop:[{ticker, reason, evidence}], liveAdviceId}.
   */
  private static AdviceHeader header(AdvisorExecution execution, ToolShadowInput input, MarketJudgeClient.CallResult<ToolVetoResponse> result,
      ToolVetoGuard.Result guarded, Map<String, Object> guardJson) {
    MarketFeatures market = input.market();
    Map<String, MarketTrendCode> trendCodes = market.trendCodes();
    Map<String, Object> diff = new LinkedHashMap<>();
    diff.put("drop", guarded.drops().stream().map(ToolVetoGuard.Drop::toJson).toList());
    diff.put("liveAdviceId", input.liveAdviceId());
    return AdviceHeader.builder()
        .runId(execution.runId()).baseDate(input.baseDate()).adviceKind(input.kind()).variant(AdviceVariant.LLM_TOOLS)
        .horizonDays(input.horizonDays()).summary(guarded.summary())
        .trendKospi(trendCodes.get("0001")).trendKosdaq(trendCodes.get("1001")).trends(market.trends())
        .dataAsOf(market.dataAsOf()).entryDate(market.entryDate()).exitDate(market.exitDate()).newsIds(input.payload().newsIds())
        .promptVersion(PromptResources.TOOLS_VERSION).model(result.model()).systemFingerprint(result.responseId())
        .weightSetId(input.weightSet() == null ? null : input.weightSet().weightSetId())
        .dataQuality(input.dataQuality()).guard(guardJson).diffJson(diff).regime(market.regime())
        .build();
  }

  /**
   * 남긴 후보 → 픽: 후보 순서대로 순위 1부터, LONG·확신 {@value #CONVICTION}, 논거·리스크 없음(QUANT 섀도와 같은 모양). 전부 뺐으면 0픽(정상).
   */
  static List<PickRow> picks(List<CandidateRow> kept) {
    List<PickRow> picks = new ArrayList<>(kept.size());
    for (int i = 0; i < kept.size(); i++) {
      picks.add(PickRow.builder().ticker(kept.get(i).ticker()).pickRank(i + 1).direction(PickDirection.LONG).conviction(CONVICTION).build());
    }
    return picks;
  }

  /**
   * 헤더·후보(included 전부)·픽·입력 스냅샷(raw_output = 최종 응답 원문)을 한 트랜잭션으로 저장하고 advice_id 를 돌려준다. writer 는 REQUIRED 라 합류한다.
   */
  private long save(AdvisorExecution execution, ToolShadowInput input, AdviceHeader header, List<PickRow> picks,
      MarketJudgeClient.CallResult<ToolVetoResponse> result) {
    Long id = transactionTemplate.execute(status -> {
      long adviceId = adviceWriter.insertHeader(header);
      adviceWriter.insertCandidates(adviceId, input.included());
      adviceWriter.insertPicks(adviceId, picks);
      promptInputs.upsert(new PromptInputRow(execution.runId(), AdviceVariant.LLM_TOOLS, PromptResources.TOOLS_VERSION, prompts.toolsSha256(),
          input.payload().json(), AdvisorJson.write(result.options()), result.rawText()));
      return adviceId;
    });
    if (id == null) {
      throw new IllegalStateException("도구 섀도 저장 결과가 없습니다");
    }
    return id;
  }
}
