package kr.hvy.blog.modules.advisor.application;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.dto.AdviceDetailResponse;
import kr.hvy.blog.modules.advisor.application.dto.AdvisorGateResponse;
import kr.hvy.blog.modules.advisor.application.dto.AdvisorRunResponse;
import kr.hvy.blog.modules.advisor.application.dto.ScoreSummaryResponse;
import kr.hvy.blog.modules.advisor.application.service.AdvisorAlreadyRunningException;
import kr.hvy.blog.modules.advisor.application.service.AdvisorGateService;
import kr.hvy.blog.modules.advisor.application.service.AdvisorKpiService;
import kr.hvy.blog.modules.advisor.application.service.AdvisorOrchestrator;
import kr.hvy.blog.modules.advisor.application.service.AdvisorRequestException;
import kr.hvy.blog.modules.advisor.application.service.AdvisorRunService;
import kr.hvy.blog.modules.advisor.application.service.IcBackfillJob;
import kr.hvy.blog.modules.advisor.application.service.RegimeIcService;
import kr.hvy.blog.modules.advisor.application.service.SignalWeightMath;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.LessonStatus;
import kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.LessonRow;
import kr.hvy.blog.modules.advisor.domain.model.PickNoteRow;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import kr.hvy.blog.modules.advisor.domain.model.ChatRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ChatWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.IntradayCheckWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.LessonRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.PickNoteRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.ScoreWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.SignalIcWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.common.aop.advice.dto.ApiResponse;
import kr.hvy.common.core.code.ApiResponseStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * AI 시장 판단 관리자 Controller (/api/advisor/admin). SecurityConfig 의 {@code /api/{module}/admin/**} 규칙으로 ROLE_ADMIN 이 강제된다.
 * <p>
 * 수동 트리거·판단 조회·KPI·가중치·교훈. 중복 실행(409)·요청 오류(400)·없음(404)은 여기서 처리해 전역 핸들러의 Slack 알림을 피한다.
 * advisor.enabled=false 면 이 컨트롤러도 뜨지 않는다(오케스트레이터 빈이 없다).
 */
@Slf4j
@RestController
@RequestMapping("/api/advisor/admin")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
public class AdvisorAdminController {

  private static final int DEFAULT_LIMIT = 50;
  private static final int MAX_LIMIT = 500;

  private final AdvisorOrchestrator orchestrator;
  private final AdvisorRunService runService;
  private final AdvisorGateService gate;
  private final AdviceWriter adviceWriter;
  private final ScoreWriter scoreWriter;
  private final IntradayCheckWriter intradayChecks;
  private final kr.hvy.blog.modules.advisor.repository.jdbc.MorningCheckWriter morningChecks;
  private final PromptInputWriter promptInputs;
  private final AdvisorKpiService kpi;
  private final WeightSetRepository weightSets;
  private final SignalIcWriter icWriter;
  private final RegimeIcService regimeIc;
  private final LessonRepository lessons;
  private final AdvisorProperties properties;
  private final ChatWriter chatWriter;
  private final PickNoteRepository pickNotes;

  // ========== 실행 ==========

  /**
   * 잡 실행. 장시간 잡(ADVISE·SCORE·WEEKLY_REVIEW·IC_BACKFILL)은 advisorExecutor 제출 후 202, INTRADAY 는 완료 후 200.
   * baseDate 를 주면 그 날짜 기준(과거 보충). 이미 LIVE 판단이 있는 날은 SKIPPED 로 닫히므로 재판단은 DELETE /advices/{id} 뒤에.
   * horizon 은 IC_BACKFILL 전용(M5): 그 호라이즌 하나만 백필한다(생략하면 학습 호라이즌 전부). IC 대상 호라이즌(advisor.horizons)이 아니거나 다른 잡에 주면 400.
   */
  @PostMapping("/jobs/{jobType}")
  public ResponseEntity<AdvisorRunResponse> trigger(@PathVariable AdvisorJobType jobType,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate baseDate,
      @RequestParam(required = false) Integer horizon) {
    Map<String, Object> extra = new LinkedHashMap<>();
    if (horizon != null) {
      if (jobType != AdvisorJobType.IC_BACKFILL) {
        throw new AdvisorRequestException("horizon 은 IC_BACKFILL 에만 줄 수 있습니다: " + jobType);
      }
      if (!properties.icHorizons().contains(horizon)) {
        throw new AdvisorRequestException("IC 대상 호라이즌이 아닙니다: " + horizon + " (허용 " + properties.icHorizons() + ")");
      }
      extra.put(IcBackfillJob.HORIZON_METADATA, horizon);
    }
    AdvisorOrchestrator.TriggerResult result = orchestrator.trigger(jobType, baseDate, AdvisorTriggerType.API, extra);
    log.info("advisor 잡 트리거: job={}, runId={}, base={}, horizon={}, async={}", jobType, result.run().getRunId(), baseDate, horizon, result.async());
    return ResponseEntity.status(result.async() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(AdvisorRunResponse.from(result.run()));
  }

  /**
   * 최근 run 목록. 조건은 전부 선택이며 기간은 startedAt 기준 KST 날짜 {@code [from, to]} 양끝 포함, 최신순 (stock 과 동형).
   */
  @GetMapping("/runs")
  public List<AdvisorRunResponse> runs(@RequestParam(required = false) AdvisorJobType jobType,
      @RequestParam(required = false) AdvisorStatus status,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(defaultValue = "50") int limit) {
    return runService.search(jobType, status, from, to, clamp(limit)).stream().map(AdvisorRunResponse::from).toList();
  }

  /**
   * 오늘(또는 baseDate) ADVISE 가 돌 수 있는지와 그 사유 — 스케줄러·AdviseJob 이 쓰는 판정과 같은 {@link AdvisorGateService#decide(LocalDate)}.
   * 관리자 화면이 "왜 판단이 안 나왔나(휴장일·DAILY 미완·마감)" 를 보이고, 수동 ADVISE 실행 전 SKIPPED 예고에 쓴다. 부작용 없음.
   */
  @GetMapping("/gate")
  public AdvisorGateResponse gate(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate baseDate) {
    LocalDate date = baseDate == null ? MarketClock.today() : baseDate;
    return AdvisorGateResponse.from(date, gate.decide(date));
  }

  @GetMapping("/runs/{runId}")
  public AdvisorRunResponse run(@PathVariable Long runId) {
    return AdvisorRunResponse.from(runService.get(runId));
  }

  /**
   * 협조적 취소 요청. 잡이 다음 단계·IC 청크 경계에서 감지해 스스로 멈춘다(run 은 즉시 CANCELED, 알림 없음).
   * 실행 중인 SQL 한 건은 끊지 못하므로 그 경우는 pg_stat_activity 에서 찾아 pg_cancel_backend 로 끊는다(운영 문서 §6).
   */
  @PostMapping("/runs/{runId}/cancel")
  public AdvisorRunResponse cancel(@PathVariable Long runId) {
    boolean applied = runService.requestCancel(runId);
    log.info("advisor run 취소 요청: runId={}, applied={}", runId, applied);
    return AdvisorRunResponse.from(runService.get(runId));
  }

  // ========== 판단 ==========

  @GetMapping("/advices")
  public List<AdviceHeader> advices(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(defaultValue = "DAILY") AdviceKind kind, @RequestParam(required = false) AdviceVariant variant,
      @RequestParam(defaultValue = "50") int limit) {
    LocalDate end = to == null ? MarketClock.today() : to;
    LocalDate start = from == null ? end.minusDays(30) : from;
    return adviceWriter.findRange(start, end, kind, variant, clamp(limit));
  }

  @GetMapping("/advices/{adviceId}")
  public AdviceDetailResponse advice(@PathVariable long adviceId) {
    AdviceHeader header = adviceWriter.findById(adviceId).orElseThrow(() -> new NoSuchElementException("판단을 찾을 수 없습니다: " + adviceId));
    return new AdviceDetailResponse(header, adviceWriter.candidates(adviceId), adviceWriter.picks(adviceId), scoreWriter.candidateScores(adviceId),
        scoreWriter.callScores(adviceId), intradayChecks.findByAdvice(adviceId), morningChecks.findByAdvice(adviceId).orElse(null),
        pickNotes.findByAdvice(adviceId));
  }

  /**
   * 프롬프트 스냅샷(tb_advisor_prompt_input)을 남기는 변형 — LIVE 와 LLM 섀도(LLM_NOMEM·LLM_NONEWS·LLM_TOOLS·LLM_AA·LLM_V12). QUANT 섀도는 LLM 이 없어 행이 없다.
   */
  static final List<AdviceVariant> PROMPT_VARIANTS =
      List.of(AdviceVariant.LIVE, AdviceVariant.LLM_NOMEM, AdviceVariant.LLM_NONEWS, AdviceVariant.LLM_TOOLS, AdviceVariant.LLM_AA,
          AdviceVariant.LLM_V12);

  /**
   * 재현용 입력·출력 원문. 판단 run 의 {@link #PROMPT_VARIANTS} 중 스냅샷이 있는 변형만 변형 코드를 키로 싣는다(없는 변형은 키가 없다).
   * LLM_NONEWS·LLM_TOOLS 는 2026-12-21, LLM_AA·LLM_V12 는 2026-12-22 추가 — 기존 키(LIVE·LLM_NOMEM)는 그대로라 응답을 읽는 쪽은 바뀌지 않는다.
   */
  @GetMapping("/advices/{adviceId}/prompt")
  public Map<String, PromptInputRow> prompt(@PathVariable long adviceId) {
    AdviceHeader header = adviceWriter.findById(adviceId).orElseThrow(() -> new NoSuchElementException("판단을 찾을 수 없습니다: " + adviceId));
    Map<String, PromptInputRow> result = new LinkedHashMap<>();
    for (AdviceVariant variant : PROMPT_VARIANTS) {
      Optional<PromptInputRow> row = promptInputs.find(header.runId(), variant);
      row.ifPresent(r -> result.put(variant.getCode(), r));
    }
    return result;
  }

  /**
   * 판단 삭제 (후보·픽·채점·장중 점검 CASCADE). 같은 날 재판단 전에만 쓴다.
   */
  @org.springframework.web.bind.annotation.DeleteMapping("/advices/{adviceId}")
  public Map<String, Object> deleteAdvice(@PathVariable long adviceId) {
    int deleted = adviceWriter.delete(adviceId);
    if (deleted == 0) {
      throw new NoSuchElementException("판단을 찾을 수 없습니다: " + adviceId);
    }
    log.warn("advisor 판단 삭제: adviceId={}", adviceId);
    return Map.of("adviceId", adviceId, "deleted", deleted);
  }

  // ========== KPI ==========

  /**
   * KPI 요약. kind(기본 DAILY)·horizon(기본 그 종류의 결정 호라이즌) 의 채점 행만 센다 — 기본값이면 M5 이전과 같은 결과다.
   * horizon 을 따로 주면 진단 호라이즌(예: DAILY·20)도 볼 수 있다. 종류의 호라이즌이 설정에 없으면 400.
   */
  @GetMapping("/scores/summary")
  public ScoreSummaryResponse summary(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(defaultValue = "DAILY") AdviceKind kind, @RequestParam(required = false) Integer horizon) {
    LocalDate end = to == null ? MarketClock.today() : to;
    LocalDate start = from == null ? end.minusDays(90) : from;
    int h = horizon != null ? horizon : properties.horizonOf(kind)
        .orElseThrow(() -> new AdvisorRequestException("advisor.horizons 에 " + kind + " 호라이즌이 없습니다"));
    return new ScoreSummaryResponse(start, end, h, kpi.variantSummaries(start, end, kind, h),
        kpi.regimeSummary(AdviceVariant.LIVE, start, end, kind, h), kpi.calibration(start, end, kind, h), kpi.recentPicks(start, end, 20, kind, h),
        "판정은 최소 6개월 뒤(승률 55% 검정 ≈620 독립 관측, 초과수익 0.5% 검출 ≈400). 부가가치 = 픽 − 후보군 평균이 LLM 층의 1차 KPI", kind);
  }

  @GetMapping("/scores/calibration")
  public List<AdvisorKpiService.CalibrationRow> calibration(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    LocalDate end = to == null ? MarketClock.today() : to;
    return kpi.calibration(from == null ? end.minusDays(90) : from, end);
  }

  /**
   * 아침 재판정 대응 비교 (M4): 같은 기준일 MORNING − DAILY LONG 픽 평균 초과수익의 날짜 단위 평균·se·t — 전체·트리거일·비트리거일.
   */
  @GetMapping("/scores/morning-vs-daily")
  public AdvisorKpiService.MorningVsDaily morningVsDaily(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    LocalDate end = to == null ? MarketClock.today() : to;
    return kpi.morningVsDaily(from == null ? end.minusDays(90) : from, end);
  }

  /**
   * 시그널 IC 창 통계 (asOf 이하 window 영업일, 호라이즌 horizon — 기본 DAILY 결정 호라이즌). window 기본값은 그 호라이즌의 ic-window.
   * n_eff 는 호라이즌 기준(IC 일수 / h)이라 60·180 모니터링 IC 는 t 가 작게 나온다.
   */
  @GetMapping("/scores/ic")
  public Map<String, SignalWeightMath.IcStat> ic(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
      @RequestParam(required = false) Integer window, @RequestParam(required = false) Integer horizon) {
    LocalDate end = asOf == null ? MarketClock.today() : asOf;
    int h = requireIcHorizon(horizon);
    int days = window == null ? properties.icWindowDays(h) : Math.max(5, window);
    List<SignalIcRow> rows = icWriter.window(h, end, days);
    return SignalWeightMath.aggregate(rows, h);
  }

  /**
   * 국면별 시그널 IC (2026-12-21, 측정 전용 — 점수에 반영하지 않는다): 기준일 [from, to] 의 일별 IC 를 국면 기준 지수(KOSPI)의 규칙 추세 × 변동성 라벨로
   * 묶은 평균·se·t·일수. 기간 기본은 [ic.backfill-from, 오늘], 호라이즌 기본은 DAILY 결정 호라이즌. 국면 9칸은 칸당 n_eff 가 작으니 byTrend·minNEff 와 함께 읽는다.
   */
  @GetMapping("/scores/ic/by-regime")
  public RegimeIcService.RegimeIcReport icByRegime(@RequestParam(required = false) Integer horizon,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    int h = requireIcHorizon(horizon);
    LocalDate end = to == null ? MarketClock.today() : to;
    LocalDate start = from == null ? LocalDate.parse(properties.getIc().getBackfillFrom()) : from;
    if (start.isAfter(end)) {
      throw new AdvisorRequestException("from 이 to 보다 늦습니다: " + start + " > " + end);
    }
    return regimeIc.report(h, start, end);
  }

  // ========== 가중치 ==========

  /**
   * 호라이즌의 활성 가중치 세트 (기본 DAILY 결정 호라이즌). h=20 은 첫 학습 전이면 404.
   */
  @GetMapping("/weights")
  public WeightSet activeWeights(@RequestParam(required = false) Integer horizon) {
    int h = horizon == null ? properties.getHorizonDays() : horizon;
    return weightSets.active(h).orElseThrow(() -> new NoSuchElementException(h == properties.getHorizonDays()
        ? "활성 가중치 세트가 없습니다 (advisor-seed.sql 적용 필요)"
        : "h=" + h + " 활성 가중치 세트가 없습니다 (IC_BACKFILL 또는 WEEKLY_REVIEW 가 n_eff 게이트를 넘긴 뒤 생긴다)"));
  }

  /**
   * 최근 가중치 세트 (horizon 을 주면 그 호라이즌만).
   */
  @GetMapping("/weights/sets")
  public List<WeightSet> weightSets(@RequestParam(defaultValue = "20") int limit, @RequestParam(required = false) Integer horizon) {
    return weightSets.recent(horizon, clamp(limit));
  }

  /**
   * 기존 세트를 활성화한다 (수동 롤백). 다음 ADVISE 부터 적용.
   */
  @PostMapping("/weights/sets/{weightSetId}/activate")
  public WeightSet activate(@PathVariable long weightSetId) {
    weightSets.activate(weightSetId);
    log.warn("advisor 가중치 세트 수동 활성화: {}", weightSetId);
    return weightSets.find(weightSetId).orElseThrow();
  }

  // ========== 교훈 ==========

  // ========== Slack 채팅 봇 ==========

  /**
   * 최근 채팅 대화(질문·답변·상태·토큰·비용·도구 목록·기준일) — 비용 관찰과 사후 검토용. 최신순.
   */
  @GetMapping("/chats")
  public List<ChatRow> chats(@RequestParam(defaultValue = "50") int limit) {
    return chatWriter.findRecent(Math.max(1, Math.min(limit, MAX_LIMIT)));
  }

  @GetMapping("/lessons")
  public List<LessonRow> lessons(@RequestParam(required = false) LessonStatus status, @RequestParam(defaultValue = "100") int limit) {
    return status == null ? lessons.findAll(clamp(limit)) : lessons.findByStatus(status);
  }

  /**
   * 잘못된 교훈 수동 폐기.
   */
  @PostMapping("/lessons/{lessonId}/retire")
  public LessonRow retire(@PathVariable long lessonId, @RequestParam(defaultValue = "관리자 수동 폐기") String reason) {
    lessons.find(lessonId).orElseThrow(() -> new NoSuchElementException("교훈을 찾을 수 없습니다: " + lessonId));
    lessons.updateStatus(lessonId, LessonStatus.RETIRED, java.time.Instant.now(), reason);
    return lessons.find(lessonId).orElseThrow();
  }

  // ========== 12:00 픽 노트 (오답노트, note-v1) ==========

  /**
   * 픽 노트 조회. 기준일 {@code [from, to]} 양끝 포함(둘 다 선택), status 선택(OPEN|CONFIRMED|REFUTED), 최신 점검 순. limit 기본 100·최대 500.
   * 화면은 후속 — 이 API 는 additive 라 기존 관리자 화면은 그대로 동작한다.
   */
  @GetMapping("/notes")
  public List<PickNoteRow> notes(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(required = false) PickNoteStatus status, @RequestParam(defaultValue = "100") int limit) {
    return pickNotes.search(from, to, status, clamp(limit));
  }

  // ========== 컨트롤러 지역 예외 처리 (Slack 미발송) ==========

  @ExceptionHandler(AdvisorAlreadyRunningException.class)
  public ResponseEntity<ApiResponse<Map<String, Object>>> handleAlreadyRunning(AdvisorAlreadyRunningException ex) {
    log.info("advisor 잡 중복 실행 거부: {}", ex.getMessage());
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.<Map<String, Object>>builder()
        .status(ApiResponseStatus.FAIL)
        .message(ex.getMessage())
        .data(Map.of("jobType", ex.getJobType().getCode(), "runningRunId", String.valueOf(ex.getRunningRunId())))
        .build());
  }

  @ExceptionHandler(AdvisorRequestException.class)
  public ResponseEntity<ApiResponse<Void>> handleBadRequest(AdvisorRequestException ex) {
    log.info("advisor 요청 거부: {}", ex.getMessage());
    return ResponseEntity.badRequest().body(ApiResponse.<Void>builder().status(ApiResponseStatus.FAIL).message(ex.getMessage()).build());
  }

  @ExceptionHandler(NoSuchElementException.class)
  public ResponseEntity<ApiResponse<Void>> handleNotFound(NoSuchElementException ex) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.<Void>builder().status(ApiResponseStatus.FAIL).message(ex.getMessage()).build());
  }

  /**
   * 쿼리 파라미터 형식 오류(enum 밖의 status·ISO 가 아닌 날짜 등) → 400 (stock 과 동형).
   * 전역 핸들러로 가면 ProblemDetail 이 {@code ApiResponse SUCCESS} 로 감싸져 프론트가 message 를 못 읽는다.
   */
  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
    String message = String.format("파라미터 형식 오류: %s=%s", ex.getName(), ex.getValue());
    log.info("advisor 요청 거부: {}", message);
    return ResponseEntity.badRequest().body(ApiResponse.<Void>builder().status(ApiResponseStatus.FAIL).message(message).build());
  }

  /**
   * IC 조회 호라이즌: 비면 DAILY 결정 호라이즌, IC 대상 호라이즌(advisor.horizons)이 아니면 400.
   */
  private int requireIcHorizon(Integer horizon) {
    if (horizon == null) {
      return properties.getHorizonDays();
    }
    if (!properties.icHorizons().contains(horizon)) {
      throw new AdvisorRequestException("IC 대상 호라이즌이 아닙니다: " + horizon + " (허용 " + properties.icHorizons() + ")");
    }
    return horizon;
  }

  private int clamp(int limit) {
    return Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
  }
}
