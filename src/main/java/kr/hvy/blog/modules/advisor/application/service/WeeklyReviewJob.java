package kr.hvy.blog.modules.advisor.application.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.application.slack.WeeklyReviewMessage;
import kr.hvy.blog.modules.advisor.client.llm.AdviceResponse;
import kr.hvy.blog.modules.advisor.client.llm.LessonProposalResponse;
import kr.hvy.blog.modules.advisor.client.llm.LlmProvider;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PickNoteRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 주간 검토 (WEEKLY_REVIEW, 일요일 08:00 KST, WEEKLY 수집 종료 후).
 * <ol>
 *   <li>채점·확정 재채점·IC 증분</li>
 *   <li>가중치 세트 갱신 (n_eff 게이트) → 활성화</li>
 *   <li>교훈: 사후 성과 갱신·폐기 → 셀 집계 → 보조 모델 제안 → 규칙 검증 저장 (누적 픽 게이트 뒤)</li>
 *   <li>재현성: 직전 LIVE 입력을 동결한 채 N회 재실행 → 픽 집합 Jaccard (재실행끼리 판단 주체가 같을 때만 판정)</li>
 *   <li>메모리 점검(note-v1): 최근 4주 LIVE vs LLM_NOMEM 픽 Jaccard·|Δconviction|(사전 등록 판정의 재료, 운영 문서 §8) + 확정 지연 노트 수(finalize 정지 경보)</li>
 *   <li>주간 보고 발행, 프롬프트 스냅샷·도구 호출 기록 보존 정리</li>
 * </ol>
 * 각 단계는 격리되어 하나가 죽어도 나머지는 진행하고 run 은 PARTIAL 로 남는다.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
public class WeeklyReviewJob implements AdvisorJob {

  static final int REVIEW_WINDOW_DAYS = 90;
  /** LIVE vs NOMEM 대조 창(주) — 8주 섀도의 절반, 최근 행동 변화를 본다 */
  static final int MEMORY_COMPARE_WEEKS = 4;
  /** 확정 지연 판정: base_date 로부터 이 영업일이 지나도 finalized_at 이 없으면 정지 의심(T+5 채점은 D+6 ADVISE 에서 돈다) */
  static final int STALE_NOTE_TRADING_DAYS = 10;
  /** 대조 창 안 헤더 조회 상한(변형당) */
  static final int MEMORY_COMPARE_LIMIT = 60;
  /** 판단 주체(공급자·모델)를 알 수 없을 때의 라벨 */
  static final String UNKNOWN_JUDGE = "미상";
  /** 교훈 절에 싣는 LLM 문장 1줄의 상한(자) — 교훈 절 최대 6줄이 Slack 섹션 3000자 안에 들어오게 */
  static final int LESSON_LINE_MAX = 300;

  private final AdvisorProperties properties;
  private final ScoreJob scoreJob;
  private final SignalIcService icService;
  private final WeightSetRepository weightSets;
  private final LessonService lessonService;
  private final AdvisorKpiService kpi;
  private final AdviceWriter adviceWriter;
  private final PromptInputWriter promptInputs;
  private final ToolCallWriter toolCalls;
  private final PromptResources prompts;
  private final MarketJudgeClient judge;
  private final MarketJudgeClient assist;
  private final AdvisorNotifier notifier;
  private final JdbcTemplate jdbc;
  private final PickNoteRepository notes;
  private final TradingCalendar calendar;

  /**
   * 유일한 생성자. judge/assist 클라이언트는 AdvisorAiConfig 의 judgeClient/assistClient 빈을 받는다.
   * 생성자를 둘(Spring 용·테스트 용) 두면 @Autowired 없는 Spring 은 기본 생성자로 후퇴해 기동이 실패하므로(2026-09-13) 하나만 유지한다.
   */
  public WeeklyReviewJob(AdvisorProperties properties, ScoreJob scoreJob, SignalIcService icService, WeightSetRepository weightSets,
      LessonService lessonService, AdvisorKpiService kpi, AdviceWriter adviceWriter, PromptInputWriter promptInputs, ToolCallWriter toolCalls,
      PromptResources prompts,
      @Qualifier(MarketJudgeClient.JUDGE_BEAN) MarketJudgeClient judge, @Qualifier(MarketJudgeClient.ASSIST_BEAN) MarketJudgeClient assist,
      AdvisorNotifier notifier, JdbcTemplate jdbc, PickNoteRepository notes, TradingCalendar calendar) {
    this.properties = properties;
    this.scoreJob = scoreJob;
    this.icService = icService;
    this.weightSets = weightSets;
    this.lessonService = lessonService;
    this.kpi = kpi;
    this.adviceWriter = adviceWriter;
    this.promptInputs = promptInputs;
    this.toolCalls = toolCalls;
    this.prompts = prompts;
    this.judge = judge;
    this.assist = assist;
    this.notifier = notifier;
    this.jdbc = jdbc;
    this.notes = notes;
    this.calendar = calendar;
  }

  @Override
  public AdvisorJobType jobType() {
    return AdvisorJobType.WEEKLY_REVIEW;
  }

  @Override
  public void execute(AdvisorExecution execution) {
    LocalDate today = execution.baseDate();
    LocalDate from = today.minusDays(REVIEW_WINDOW_DAYS);
    AdvisorSteps steps = new AdvisorSteps(execution);
    List<String> warnings = new ArrayList<>();

    // ① 채점·IC
    steps.run("SCORE", () -> scoreJob.scoreDue(execution));
    steps.run("IC", () -> icService.computeIncremental(steps::run).forEach(r -> r.record(execution)));

    // ② 가중치: 학습 호라이즌마다 격리된 단계(WEIGHTS = DAILY 결정 호라이즌, WEIGHTS@20 …). 보고의 ĪC 줄은 DAILY 호라이즌만 싣는다
    List<String> weightLines = new ArrayList<>();
    List<String> icLines = new ArrayList<>();
    for (int h : properties.learnHorizons()) {
      boolean decision = h == properties.getHorizonDays();
      steps.run(decision ? "WEIGHTS" : "WEIGHTS@" + h,
          () -> updateWeights(execution, h, today, weightLines, decision ? icLines : new ArrayList<>(), warnings));
    }
    icLines.sort((a, b) -> b.compareTo(a));

    // ③ 교훈 (게이트: 누적 LIVE 픽)
    List<String> lessonLines = new ArrayList<>();
    boolean memoryOn = adviceWriter.countLivePicks(AdviceKind.DAILY) >= properties.getLesson().getMinPicks();
    if (memoryOn) {
      steps.run("LESSONS", () -> {
        Instant now = Instant.now();
        List<Long> retired = lessonService.review(now);
        List<LessonService.Cell> cells = lessonService.cells(from.minusDays(365), today);
        double degraded = degradedRatio(from, today);
        Map<String, Object> payload = lessonService.reviewPayload(cells, kpi.calibration(from, today), degraded);
        String schema = LessonSchemaFactory.schemaJson(sectorCodes());
        MarketJudgeClient.CallResult<LessonProposalResponse> r = assist.call(prompts.lessonSystem(), AdvisorJson.write(payload), schema,
            LessonProposalResponse.class);
        execution.recordLlmUsage(r.provider(), r.model(), PromptResources.LESSON_VERSION, r.usage(), r.reasoningTokens(), r.cachedTokens());
        LessonService.Applied applied = lessonService.apply(r.value(), execution.runId(), r.model(), now);
        lessonLines.add(String.format("셀 %d개 검토 · 제안 %d · 활성 +%d · 후보 +%d · 거부 %d · 폐기 %d", cells.size(),
            r.value().proposals() == null ? 0 : r.value().proposals().size(), applied.activated().size(), applied.candidates().size(),
            applied.rejected().size(), retired.size()));
        // LLM 이 만든 문장(nullResults, 거부 사유에 섞인 condition·scope)은 길이·제어문자를 정리해 싣는다 — Slack 섹션 3000자 상한
        Map<String, Object> textStats = new LinkedHashMap<>();
        applied.rejected().stream().limit(3).forEach(reason -> lessonLines.add("거부: " + AdviceGuard.sanitize(reason, LESSON_LINE_MAX, textStats)));
        if (r.value().nullResults() != null) {
          r.value().nullResults().stream().filter(s -> s != null && !s.isBlank()).limit(2)
              .forEach(s -> lessonLines.add("유의하지 않음: " + AdviceGuard.sanitize(s, LESSON_LINE_MAX, textStats)));
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("activated", applied.activated());
        meta.put("candidates", applied.candidates());
        meta.put("rejected", applied.rejected().size());
        meta.put("retired", retired);
        execution.putMetadata("lessons", meta);
      });
    } else {
      steps.skip("LESSONS", "누적 LIVE 픽 " + adviceWriter.countLivePicks(AdviceKind.DAILY) + " < " + properties.getLesson().getMinPicks());
      lessonLines.add("메모리 미활성 (누적 픽 " + adviceWriter.countLivePicks(AdviceKind.DAILY) + "/" + properties.getLesson().getMinPicks() + ")");
    }

    // ④ 재현성
    List<String> reproLines = new ArrayList<>();
    int runs = properties.getShadow().getReproducibilityRuns();
    if (runs > 1) {
      steps.run("REPRO", () -> reproducibility(execution, runs, reproLines, warnings));
    } else {
      steps.skip("REPRO", "reproducibility-runs=" + runs);
    }

    // ⑤ 보고
    List<String> kpiLines = new ArrayList<>();
    steps.run("KPI", () -> {
      for (AdvisorKpiService.VariantSummary v : kpi.variantSummaries(from, today)) {
        if (v.picks() == 0) {
          continue;
        }
        kpiLines.add(String.format("%s: n=%d 승률 %.1f%% · 초과 %+.2f%%p ±%.2f · 후보군 대비 %+.2f%%p · 비용차감 %+.2f%%p",
            v.variant(), v.picks(), pct(v.hitRate()), pct(v.meanExcess()), pct(v.seExcess()), pct(v.valueAdd()), pct(v.meanCostAdj())));
      }
      AdvisorKpiService.RegimeSummary regime = kpi.regimeSummary(AdviceVariant.LIVE, from, today);
      if (regime.calls() > 0) {
        kpiLines.add(String.format("국면 적중 %.0f%% (n=%d) · Brier skill %.2f", pct(regime.hitRate()), regime.calls(), nz(regime.brierSkill())));
      }
      // 추세 전망은 20영업일 뒤에야 첫 행이 생기고 4주간은 적중률을 판정하지 않는다(운영 문서 §7)
      AdvisorKpiService.TrendSummary trend = kpi.trendSummary(AdviceVariant.LIVE, from, today);
      if (trend.calls() > 0) {
        kpiLines.add(String.format("%d일 추세 지속 적중 %.0f%% (n=%d) · 무효화 신호 적중 %.0f%% (n=%d)", properties.getTrend().getScoreHorizonDays(),
            pct(trend.hitRate()), trend.calls(), pct(trend.invalidationHitRate()), trend.invalidationCalls()));
      }
      AdvisorKpiService.MorningSummary morning = kpi.morningSummary(AdviceVariant.LIVE, from, today);
      if (morning.calls() > 0) {
        kpiLines.add(String.format("아침 갭 판정 적중 %.0f%% (n=%d) · 주의 비율 %.0f%%", pct(morning.hitRate()), morning.calls(), pct(morning.cautionRate())));
      }
      if (kpiLines.isEmpty()) {
        kpiLines.add("채점된 픽 없음");
      }
      v12Line(from, today).ifPresent(kpiLines::add);
    });
    // 메모리 점검(note-v1, 격리): LIVE vs NOMEM 행동 차이 + 확정 지연 노트 — KPI 블록에 2줄
    steps.run("MEMORY", () -> memoryLines(execution, today, kpiLines));
    // 보정 표(격리): 집계 예외가 잡 전체를 FAILED 로 만들지 않게 단계로 감싼다 — 실패하면 보정 절 없이 보고한다
    List<String> calibrationLines = new ArrayList<>();
    steps.run("CALIBRATION", () -> {
      for (AdvisorKpiService.CalibrationRow c : kpi.calibration(from, today)) {
        calibrationLines.add(String.format("확신 %.2f: n=%d 실현 승률 %.0f%%", c.conviction(), c.n(), pct(c.hitRate())));
      }
    });
    steps.run("REPORT", () -> {
      WeeklyReviewMessage message = WeeklyReviewMessage.builder().periodLabel(from + " ~ " + today).kpiLines(kpiLines)
          .icLines(icLines.subList(0, Math.min(6, icLines.size()))).weightLines(weightLines).calibrationLines(calibrationLines)
          .lessonLines(lessonLines).reproducibilityLines(reproLines).warnings(warnings).runId(execution.runId()).build();
      if (!notifier.publish(message)) {
        // 보고가 안 나갔으면 사람이 알아야 한다 — PARTIAL 로 닫아 #hvy-notify 로 올린다
        execution.markPartial("주간 보고 Slack 발행 실패");
      }
    });

    // ⑥ 보존 정리: 프롬프트 스냅샷과 도구 호출 기록(LLM_TOOLS 섀도, 2026-12-21)을 같은 보존 일수(advisor.retention-days)로 지운다
    steps.run("CLEANUP", () -> {
      execution.putMetadata("promptInputsDeleted", promptInputs.deleteOlderThan(properties.getRetentionDays()));
      execution.putMetadata("toolCallsDeleted", toolCalls.deleteOlderThan(properties.getRetentionDays()));
    });
    warnings.forEach(execution::warn);
  }

  /**
   * 호라이즌 h 의 가중치 갱신 1회: 그 호라이즌 창(ic-window)·n_eff = 창/h 게이트로 WEEKLY 세트를 제안하고, 통과하면 같은 호라이즌 안에서 활성화한다.
   * 비교 기준은 그 호라이즌의 활성 세트이고, 없으면(h=20 첫 학습) DAILY 세트 대비 변화를 적는다. DAILY 결정 호라이즌은 기존 메타 키(weightSetId) 그대로,
   * 다른 호라이즌은 weightSetId@h 로 남기고 보고 줄에 [h=20] 접두를 붙인다.
   */
  void updateWeights(AdvisorExecution execution, int h, LocalDate today, List<String> weightLines, List<String> icLines, List<String> warnings) {
    boolean decision = h == properties.getHorizonDays();
    String prefix = decision ? "" : "[h=" + h + "] ";
    Optional<WeightSet> activeH = weightSets.active(h);
    WeightSet before = activeH.or(() -> weightSets.active(properties.getHorizonDays())).orElseThrow();
    LocalDate asOf = icService.latestScorableDate(h).orElse(today);
    Optional<WeightSet> proposed = icService.proposeWeightSet(h, asOf, WeightSetSource.WEEKLY, execution.runId());
    if (proposed.isEmpty()) {
      // 2026-10-16(P1-9): "표본 부족" 만으로는 백필이 안 된 건지 창이 짧은 건지 알 수 없었다 — n_eff·창·공백을 채우는 명령을 적고, SEED 가 계속 유지되면 경고한다
      double nEff = icService.learnableNEff(h, asOf);
      int window = properties.icWindowDays(h);
      int minNEff = properties.getIc().getMinNEff();
      String backfill = "POST /api/advisor/admin/jobs/IC_BACKFILL" + (decision ? "" : "?horizon=" + h);
      if (activeH.isPresent()) {
        weightLines.add(prefix + String.format("갱신 없음 — n_eff %.1f < %d (h=%d, 창 %d일). 활성 세트 #%d(%s) 유지 — IC 공백은 %s",
            nEff, minNEff, h, window, before.weightSetId(), before.source(), backfill));
        if (before.source() == WeightSetSource.SEED) {
          warnings.add(prefix + "가중치가 아직 SEED(학습 0회) — " + backfill + " 로 IC 창(" + window + "일)을 채워야 학습이 시작된다");
        }
      } else {
        weightLines.add(prefix + String.format("갱신 없음 — n_eff %.1f < %d (h=%d, 창 %d일). 활성 세트 없음(발행 SKIP) — %s", nEff, minNEff, h, window, backfill));
        warnings.add(prefix + "활성 가중치 세트 없음 — 이 호라이즌 판단이 발행되지 않는다. " + backfill);
      }
      return;
    }
    long id = weightSets.insert(proposed.get(), true);
    execution.putMetadata(decision ? "weightSetId" : "weightSetId@" + h, id);
    List<String> changes = new ArrayList<>();
    Map<String, SignalWeightRow> old = before.byCode();
    for (SignalWeightRow w : proposed.get().weights()) {
      SignalWeightRow o = old.get(w.signalCode());
      if (o != null && Math.abs(o.weight() - w.weight()) >= 0.005) {
        changes.add(prefix + String.format("%s %.3f → %.3f (m=%.2f%s)", w.signalCode(), o.weight(), w.weight(), w.multiplier(), w.flagged() ? " ⚑" : ""));
      }
      if (w.icMean() != null) {
        icLines.add(String.format("%s ĪC %+.3f t=%+.1f n=%d%s", w.signalCode(), w.icMean(), w.tStat() == null ? 0 : w.tStat(),
            w.nDays() == null ? 0 : w.nDays(), w.flagged() ? " ⚑" : ""));
      }
    }
    if (changes.isEmpty()) {
      weightLines.add(prefix + "세트 #" + id + " 활성화 (변경 폭 0.005 미만)");
    } else {
      weightLines.add(prefix + "세트 #" + id + " 활성화 (n_eff " + String.format("%.1f", proposed.get().nEff()) + ")");
      weightLines.addAll(changes);
    }
    long flagged = proposed.get().weights().stream().filter(SignalWeightRow::flagged).count();
    if (flagged > 0) {
      warnings.add(prefix + "IC 음수 시그널 " + flagged + "개 — GET /api/advisor/admin/weights" + (decision ? "" : "?horizon=" + h) + " 검토");
    }
  }

  /**
   * 직전 LIVE 입력을 동결한 채 N회 재실행해 픽 집합 Jaccard·방향 일치·확신 편차를 잰다. Jaccard < 0.7 이면 경고.
   * <p>
   * 재현성은 "같은 입력·같은 판단 주체" 의 표본 잡음이다. Jaccard 는 <b>재실행끼리만</b> 짝지어 계산한다(원 LIVE 판단의 픽은 들어가지 않는다).
   * <ul>
   *   <li>공급자 폴백(Claude 1순위 → OpenAI, 2026-11-11)으로 재실행끼리 공급자·모델이 갈렸으면 Jaccard 는 모델 간 차이가 섞인 값이다 —
   *       "재현성 낮음" 경고를 내지 않고 판정을 보류한다(메타 reproComparable=false)</li>
   *   <li>재실행이 모두 같은 주체로 돌았으면 그 주체의 재현성으로 유효하므로 판정한다. 원 LIVE 판단과 주체가 달라도 마찬가지다 — 그때는 무엇의
   *       재현성인지 보고 줄과 메타(reproDiffersFromLive)에 남긴다</li>
   * </ul>
   * 쓰인 판단 주체 목록(reproModels)과 측정값(reproJaccard)은 어느 경우에나 기록한다.
   */
  private void reproducibility(AdvisorExecution execution, int runs, List<String> lines, List<String> warnings) {
    Optional<AdviceHeader> latest = adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, execution.baseDate());
    if (latest.isEmpty()) {
      lines.add("측정 대상 없음");
      return;
    }
    Optional<PromptInputRow> input = promptInputs.find(latest.get().runId(), AdviceVariant.LIVE);
    if (input.isEmpty()) {
      lines.add("직전 LIVE 입력 스냅샷 없음");
      return;
    }
    Map<String, Object> payload = AdvisorJson.readMap(input.get().userPayload());
    List<String> tickers = new ArrayList<>();
    Set<String> sectors = new HashSet<>();
    if (payload.get("candidates") instanceof Map<?, ?> c && c.get("rows") instanceof List<?> rows) {
      for (Object row : rows) {
        if (row instanceof List<?> r && !r.isEmpty()) {
          tickers.add(String.valueOf(r.get(0)));
          if (r.size() > 2 && r.get(2) != null) {
            sectors.add(String.valueOf(r.get(2)));
          }
        }
      }
    }
    if (payload.get("sectors") instanceof Map<?, ?> s) {
      for (String key : List.of("top", "bottom")) {
        if (s.get(key) instanceof List<?> rows) {
          rows.forEach(row -> {
            if (row instanceof List<?> r && !r.isEmpty()) {
              sectors.add(String.valueOf(r.get(0)));
            }
          });
        }
      }
    }
    if (tickers.isEmpty()) {
      // 후보 티커 enum 이 비면 공급자가 스키마를 400 으로 거부한다 — 호출하지 않고 사유를 남긴다(동결 페이로드 형식이 바뀐 경우 등)
      String reason = "동결 입력(run=" + latest.get().runId() + ")에서 후보 티커를 읽지 못해 재현성 측정을 건너뜀";
      lines.add(reason);
      warnings.add(reason);
      execution.putMetadata("skip.REPRO", reason);
      log.warn("{} — candidates.rows 형식 확인 필요: runId={}", reason, execution.runId());
      return;
    }
    // advice-v4: 동결 페이로드의 news 블록 id 도 스키마 enum 에 넣어야 strict 불일치로 재실행이 깨지지 않는다
    List<String> newsIds = newsIdsOf(payload);
    String schema = AdviceSchemaFactory.schemaJson(tickers, new ArrayList<>(sectors), newsIds);
    List<Set<String>> pickSets = new ArrayList<>();
    List<String> regimes = new ArrayList<>();
    // 원 LIVE 판단의 판단 주체: 모델은 헤더(tb_advisor_advice.model), 공급자는 입력 스냅샷 options_json.provider(이 키가 생기기 전 행은 null)
    String liveModel = latest.get().model();
    LlmProvider liveProvider = LlmProvider.from(AdvisorJson.readMap(input.get().optionsJson()).get("provider"));
    List<String> runJudges = new ArrayList<>();
    boolean differsFromLive = false;
    for (int i = 0; i < runs; i++) {
      MarketJudgeClient.CallResult<AdviceResponse> r = judge.call(prompts.adviceSystem(), input.get().userPayload(), schema, AdviceResponse.class);
      execution.recordLlmUsage(r.provider(), r.model(), PromptResources.ADVICE_VERSION, r.usage(), r.reasoningTokens(), r.cachedTokens());
      runJudges.add(judgeLabel(r.provider(), r.model()));
      differsFromLive |= differentJudge(liveProvider, liveModel, r.provider(), r.model());
      Set<String> picks = new HashSet<>();
      if (r.value().picks() != null) {
        r.value().picks().forEach(p -> picks.add(p.ticker()));
      }
      pickSets.add(picks);
      regimes.add(r.value().regime() == null ? "-" : r.value().regime().kospiDir());
    }
    double jaccardSum = 0;
    int pairs = 0;
    for (int i = 0; i < pickSets.size(); i++) {
      for (int j = i + 1; j < pickSets.size(); j++) {
        jaccardSum += jaccard(pickSets.get(i), pickSets.get(j));
        pairs++;
      }
    }
    double jaccard = pairs == 0 ? 1.0 : jaccardSum / pairs;
    long distinctRegimes = regimes.stream().distinct().count();
    execution.putMetadata("reproJaccard", Math.round(jaccard * 1000) / 1000.0);
    lines.add(String.format("동결 입력 %d회: 픽 집합 Jaccard %.2f · KOSPI 방향 %s", runs, jaccard, distinctRegimes == 1 ? "일치" : "불일치(" + distinctRegimes + "종)"));
    List<String> judges = runJudges.stream().distinct().toList();
    execution.putMetadata("reproModels", judges);
    String liveJudge = judgeLabel(liveProvider, liveModel);
    if (judges.size() > 1) {
      execution.putMetadata("reproComparable", false);
      lines.add(String.format("재실행의 판단 주체가 섞임 — 재현성 판정 보류 (재실행 %s · 원 판단 %s)", String.join(", ", judges), liveJudge));
      log.warn("재현성 판정 보류 — 재실행의 판단 주체가 섞임: 재실행={}, 원 판단={}, jaccard={}, runId={}", judges, liveJudge, jaccard, execution.runId());
      return;
    }
    if (differsFromLive) {
      // Jaccard 는 재실행끼리의 값이라 원 판단과 주체가 달라도 유효하다 — 판정은 하되 무엇의 재현성인지 남긴다
      execution.putMetadata("reproDiffersFromLive", true);
      lines.add(String.format("참고: 재실행 판단 주체(%s)가 원 판단(%s)과 다름 — 위 수치는 재실행 주체의 재현성", String.join(", ", judges), liveJudge));
    }
    if (jaccard < 0.7) {
      // 경고는 보고 본문과 따로 PARTIAL 알림에도 실린다 — 원 판단과 주체가 다르면 누구의 재현성인지 경고 문구에도 적는다
      warnings.add(String.format("재현성 낮음 (Jaccard %.2f < 0.70%s) — LLM 랭킹 관여 축소 검토", jaccard,
          differsFromLive ? ", 재실행 주체 " + String.join(", ", judges) + " · 원 판단 " + liveJudge : ""));
    }
  }

  /**
   * 판단 주체 라벨 — "공급자:모델". 공급자 표시가 없는 응답(이전 행·테스트 스텁)은 모델만, 둘 다 없으면 {@link #UNKNOWN_JUDGE}.
   */
  static String judgeLabel(LlmProvider provider, String model) {
    if (provider == null) {
      return StringUtils.defaultIfBlank(model, UNKNOWN_JUDGE);
    }
    return StringUtils.isBlank(model) ? provider.name() : provider.name() + ":" + model;
  }

  /**
   * 재실행이 원 LIVE 판단과 다른 판단 주체로 돌았는가. 양쪽 값이 모두 알려진 항목(공급자·모델)만 비교한다 — 원 판단의 값을 모르면(null·공백) 다르다고 보지 않는다.
   */
  static boolean differentJudge(LlmProvider liveProvider, String liveModel, LlmProvider provider, String model) {
    if (liveProvider != null && provider != null && liveProvider != provider) {
      return true;
    }
    return StringUtils.isNotBlank(liveModel) && StringUtils.isNotBlank(model) && !liveModel.equals(model);
  }

  /**
   * 픽 집합 Jaccard (둘 다 비면 1).
   */
  static double jaccard(Set<String> a, Set<String> b) {
    Set<String> union = new HashSet<>(a);
    union.addAll(b);
    Set<String> inter = new HashSet<>(a);
    inter.retainAll(b);
    return union.isEmpty() ? 1.0 : (double) inter.size() / union.size();
  }

  /**
   * KPI 블록의 메모리 점검 2줄(note-v1).
   * ① 최근 4주 같은 기준일의 LIVE·LLM_NOMEM 판단 쌍에서 픽 Jaccard 평균과 공통 티커의 |Δconviction| 평균 — 8주 뒤 사전 등록 판정(Jaccard ≥ 0.9 ∧ |Δconv| < 0.05 → 주입 off)의 재료.
   *   쌍이 없으면 "쌍 없음"(메모리 미주입 기간·섀도 종료 뒤).
   * ② base_date 로부터 10 영업일이 지나도 finalized_at 이 없는 노트 수 — 0 이 아니면 T+5 finalize 가 멈춘 것이라 recentOutcomes 가 조용히 빈다.
   */
  void memoryLines(AdvisorExecution execution, LocalDate today, List<String> lines) {
    LocalDate from = today.minusWeeks(MEMORY_COMPARE_WEEKS);
    Map<LocalDate, AdviceHeader> nomem = new LinkedHashMap<>();
    for (AdviceHeader h : adviceWriter.findRange(from, today, AdviceKind.DAILY, AdviceVariant.LLM_NOMEM, MEMORY_COMPARE_LIMIT)) {
      nomem.putIfAbsent(h.baseDate(), h);
    }
    double jaccardSum = 0;
    double convictionSum = 0;
    int convictionPairs = 0;
    int days = 0;
    for (AdviceHeader live : adviceWriter.findRange(from, today, AdviceKind.DAILY, AdviceVariant.LIVE, MEMORY_COMPARE_LIMIT)) {
      AdviceHeader shadow = nomem.get(live.baseDate());
      if (shadow == null || live.adviceId() == null || shadow.adviceId() == null) {
        continue;
      }
      Map<String, Double> livePicks = new LinkedHashMap<>();
      adviceWriter.picks(live.adviceId()).forEach(p -> livePicks.put(p.ticker(), p.conviction()));
      Map<String, Double> shadowPicks = new LinkedHashMap<>();
      adviceWriter.picks(shadow.adviceId()).forEach(p -> shadowPicks.put(p.ticker(), p.conviction()));
      jaccardSum += jaccard(livePicks.keySet(), shadowPicks.keySet());
      for (Map.Entry<String, Double> e : livePicks.entrySet()) {
        Double other = shadowPicks.get(e.getKey());
        if (other != null) {
          convictionSum += Math.abs(e.getValue() - other);
          convictionPairs++;
        }
      }
      days++;
    }
    if (days == 0) {
      lines.add(String.format("LIVE vs NOMEM(최근 %d주): 쌍 없음", MEMORY_COMPARE_WEEKS));
    } else {
      double jaccard = jaccardSum / days;
      Double dConviction = convictionPairs == 0 ? null : convictionSum / convictionPairs;
      lines.add(String.format("LIVE vs NOMEM(최근 %d주): 픽 Jaccard 평균 %.2f · |Δconviction| 평균 %s (n=%d일)", MEMORY_COMPARE_WEEKS, jaccard,
          dConviction == null ? "-" : String.format("%.2f", dConviction), days));
      execution.putMetadata("nomemJaccard", Math.round(jaccard * 1000) / 1000.0);
      if (dConviction != null) {
        execution.putMetadata("nomemDeltaConviction", Math.round(dConviction * 1000) / 1000.0);
      }
    }
    LocalDate staleBefore = calendar.previousTradingDays(today, STALE_NOTE_TRADING_DAYS).getLast();
    int stale = notes.countStaleOpen(staleBefore);
    lines.add(String.format("OPEN 노트 %d영업일 초과: %d건", STALE_NOTE_TRADING_DAYS, stale));
    execution.putMetadata("staleNotes", stale);
  }

  /**
   * v12 비교 실험 1줄: 문구 효과(V12−AA)와 표본 잡음(AA−LIVE)의 선택 효과 ± se (n = 채점된 짝 날 수), 픽 겹침. se 는 5거래일 보유 구간의 겹침을 반영하지 않아 문구에 밝힌다. 같은 기준일의 AA·V12 짝이 없으면(섀도 꺼짐) 줄을 내지 않는다.
   */
  private Optional<String> v12Line(LocalDate from, LocalDate to) {
    AdvisorKpiService.VariantComparison v12 = kpi.variantVsVariant(AdviceVariant.LLM_V12, AdviceVariant.LLM_AA, from, to);
    if (v12.pairedDays() == 0) {
      return Optional.empty();
    }
    AdvisorKpiService.VariantComparison aa = kpi.variantVsVariant(AdviceVariant.LLM_AA, AdviceVariant.LIVE, from, to);
    return Optional.of(String.format("v12 비교 %d일: V12−AA 선택 효과 %s · AA−LIVE(잡음) %s · Jaccard V12/AA %s, AA/LIVE %s (se 는 겹침 미반영)", v12.pairedDays(),
        diffText(v12.selection().diff()), diffText(aa.selection().diff()), ratioText(v12.meanJaccard()), ratioText(aa.meanJaccard())));
  }

  /** 대응 차이 표기: "+0.12%p ±0.30 (n=8)", 채점된 짝이 없으면 "채점 대기" */
  private static String diffText(AdvisorKpiService.PairedDiff diff) {
    if (diff.meanDiff() == null) {
      return "채점 대기";
    }
    return String.format("%+.2f%%p ±%s (n=%d)", pct(diff.meanDiff()), diff.seDiff() == null ? "-" : String.format("%.2f", pct(diff.seDiff())), diff.n());
  }

  private static String ratioText(Double v) {
    return v == null ? "-" : String.format("%.2f", v);
  }

  private double degradedRatio(LocalDate from, LocalDate to) {
    Double ratio = jdbc.queryForObject("SELECT COALESCE(AVG(CASE WHEN data_quality <> 'OK' THEN 1.0 ELSE 0.0 END), 0) "
        + "FROM tb_advisor_advice WHERE advice_kind = 'DAILY' AND variant = 'LIVE' AND base_date BETWEEN ? AND ?", Double.class, from, to);
    return ratio == null ? 0 : ratio;
  }

  private List<String> sectorCodes() {
    return jdbc.queryForList("SELECT DISTINCT sector_code FROM tb_stock_sector_map WHERE source = 'KRX' AND valid_to IS NULL ORDER BY sector_code",
        String.class);
  }

  /**
   * 동결 페이로드의 news 블록(market[[id,time,title]], byTicker{tkr:[[id,…]]})에서 헤드라인 id 를 순서대로 뽑는다. 뉴스가 없으면 빈 목록.
   */
  static List<String> newsIdsOf(Map<String, Object> payload) {
    java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
    if (payload.get("news") instanceof Map<?, ?> news) {
      if (news.get("market") instanceof List<?> rows) {
        rows.forEach(row -> {
          if (row instanceof List<?> r && !r.isEmpty()) {
            ids.add(String.valueOf(r.get(0)));
          }
        });
      }
      if (news.get("byTicker") instanceof Map<?, ?> byTicker) {
        byTicker.values().forEach(v -> {
          if (v instanceof List<?> rows) {
            rows.forEach(row -> {
              if (row instanceof List<?> r && !r.isEmpty()) {
                ids.add(String.valueOf(r.get(0)));
              }
            });
          }
        });
      }
    }
    return new ArrayList<>(ids);
  }

  private static double pct(Double v) {
    return v == null ? 0 : v * 100;
  }

  private static double nz(Double v) {
    return v == null ? 0 : v;
  }
}
