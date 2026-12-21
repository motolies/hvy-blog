package kr.hvy.blog.modules.advisor.application.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStage;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStatus;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateScoreRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PickNoteRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.ScoreWriter;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.CollectStatus;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.blog.modules.stock.repository.StockCollectRunRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 채점 잡 (SCORE, 관리자 보충 실행) 겸 ADVISE 앞단 훅.
 * <ol>
 *   <li>잠정 채점: 판단 종류마다 자기 호라이즌({@link AdvisorProperties#scoreHorizons} — DAILY·MORNING 은 결정 5 + 진단 1·20, H20·H60·H180 은 자기 결정
 *       호라이즌 하나)으로 청산일이 확보됐는데 아직 채점 행이 없는 판단. DAILY 결정 호라이즌 잠정 채점이 저장되면 같은 판단의 12:00 픽 노트를
 *       T+5 초과 부호로 확정한다(note-v1, 격리 — 실패해도 채점은 유지)</li>
 *   <li>확정 재채점: 잠정 상태이고 청산일이 마지막 WEEKLY 성공 시작일보다 앞선 판단(유상증자 계수 반영됨). 노트는 다시 건드리지 않는다(append-only)</li>
 *   <li>IC 증분 계산</li>
 *   <li>스코어보드(Slack 줄은 항상, 프롬프트 블록은 누적 픽 게이트를 넘겼을 때)</li>
 * </ol>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ScoreJob implements AdvisorJob, AdviseJob.ScoreHook {

  static final int SCOREBOARD_DAYS = 28;

  private final AdviceScoringService scoring;
  private final AdviceWriter adviceWriter;
  private final ScoreWriter scoreWriter;
  private final SignalIcService icService;
  private final AdvisorKpiService kpi;
  private final StockCollectRunRepository collectRuns;
  private final JdbcTemplate jdbc;
  private final AdvisorProperties properties;
  private final PickNoteRepository notes;

  @Override
  public AdvisorJobType jobType() {
    return AdvisorJobType.SCORE;
  }

  @Override
  public void execute(AdvisorExecution execution) {
    AdvisorSteps steps = new AdvisorSteps(execution);
    steps.run("SCORE", () -> scoreDue(execution));
    steps.run("IC", () -> icService.computeIncremental(steps::run).forEach(r -> r.record(execution)));
  }

  @Override
  public AdviseJob.Scoreboard scoreDue(AdvisorExecution execution) {
    LocalDate today = execution.baseDate();
    Map<Integer, List<AdviceKind>> plan = scoringPlan();
    Map<String, Object> summary = new LinkedHashMap<>();
    int provisional = 0;
    int confirmed = 0;
    int failed = 0;
    int notesFinalized = 0;
    Set<Long> noteHandled = new java.util.HashSet<>();

    // ① 잠정: 호라이즌마다 그 호라이즌으로 채점하는 종류의 미채점 판단. DAILY 결정 호라이즌이 저장되면 그 판단의 12:00 노트를 확정한다(격리).
    //    판단 1건의 실패는 그 판단만 SCORE:<id> 부분 실패로 남기고 다음 판단으로 간다 — 한 건이 이후 채점·노트 확정·스코어보드를 매일 막지 않게
    for (Map.Entry<Integer, List<AdviceKind>> entry : plan.entrySet()) {
      int h = entry.getKey();
      for (AdviceHeader advice : unscored(h, entry.getValue())) {
        throwIfCanceled(execution);
        try {
          Optional<AdviceScoringService.Outcome> outcome = scoring.score(advice, h, ScoreStage.PROVISIONAL);
          if (outcome.isPresent()) {
            provisional++;
            if (h == properties.getHorizonDays()) {
              notesFinalized += finalizeNotes(execution, advice);
              noteHandled.add(advice.adviceId());
            }
          }
        } catch (AdvisorCanceledException e) {
          throw e;
        } catch (RuntimeException e) {
          failed++;
          recordScoreFailure(execution, advice.adviceId(), h, ScoreStage.PROVISIONAL, e);
        }
      }
    }
    // ①-b 확정 누락 보충(격리): 이전 run 에서 확정이 실패해 OPEN 으로 남은 노트를 h=5 채점이 있으면 확정한다 — 이 훅은 ADVISE·WEEKLY·SCORE 어느 run 에서도 돈다
    int notesSwept = sweepOpenNotes(execution, noteHandled);
    // ② 확정: 마지막 WEEKLY 성공 이후 재채점 (판단 단위 격리는 ①과 같다)
    Optional<LocalDate> lastWeekly = lastWeeklySuccess();
    if (lastWeekly.isPresent()) {
      for (Long adviceId : scoreWriter.provisionalAdviceIdsExitedBefore(lastWeekly.get())) {
        throwIfCanceled(execution);
        try {
          Optional<AdviceHeader> advice = adviceWriter.findById(adviceId);
          if (advice.isEmpty()) {
            continue;
          }
          for (int h : properties.scoreHorizons(advice.get().adviceKind())) {
            if (scoring.score(advice.get(), h, ScoreStage.CONFIRMED).isPresent()) {
              confirmed++;
            }
          }
        } catch (AdvisorCanceledException e) {
          throw e;
        } catch (RuntimeException e) {
          failed++;
          recordScoreFailure(execution, adviceId, null, ScoreStage.CONFIRMED, e);
        }
      }
    }
    summary.put("provisional", provisional);
    summary.put("confirmed", confirmed);
    summary.put("failed", failed);
    summary.put("notesFinalized", notesFinalized);
    summary.put("notesSwept", notesSwept);
    execution.putMetadata("scoring", summary);
    log.info("채점 실행: base={}, provisional={}, confirmed={}, failed={}, notesFinalized={}, notesSwept={}", today, provisional, confirmed, failed,
        notesFinalized, notesSwept);

    // ③ 스코어보드
    LocalDate from = today.minusDays(SCOREBOARD_DAYS);
    List<String> lines = kpi.slackLines(from, today);
    boolean memoryOn = adviceWriter.countLivePicks(AdviceKind.DAILY) >= properties.getLesson().getMinPicks();
    Map<String, Object> block = memoryOn ? kpi.promptScoreboard(from, today) : null;
    return new AdviseJob.Scoreboard(lines, block);
  }

  /**
   * 취소가 요청됐으면 SCORE 단계를 빠져나온다 — 판단 단위 격리 catch 가 취소를 삼키지 않도록 루프 경계에서 직접 던진다.
   */
  private static void throwIfCanceled(AdvisorExecution execution) {
    if (execution.isCancelRequested()) {
      throw new AdvisorCanceledException(execution.runId(), "SCORE");
    }
  }

  /**
   * 판단 1건의 채점 실패를 SCORE:&lt;adviceId&gt; 부분 실패로 남긴다(run 은 PARTIAL). 그 판단은 채점 행이 커밋되지 않았으므로 다음 run 이 다시 집는다.
   */
  private static void recordScoreFailure(AdvisorExecution execution, Long adviceId, Integer h, ScoreStage stage, RuntimeException e) {
    execution.recordFailure("SCORE:" + adviceId, stage + (h == null ? "" : " h=" + h) + " " + e);
    log.warn("판단 채점 실패(격리, 다음 판단 계속): advice={}, stage={}, h={}", adviceId, stage, h, e);
  }

  /**
   * 결정 호라이즌 잠정 채점이 저장된 직후 같은 LIVE 판단의 OPEN 노트를 확정한다 — final_excess = 픽의 excess_ret(MISSING 제외), 12:00 초과와 부호가 같으면
   * CONFIRMED 아니면 REFUTED. 격리: 실패해도 채점은 유지되고 run 은 PARTIAL 로 남는다. 섀도 판단·CONFIRMED 재채점 경로에서는 부르지 않는다(노트는 append-only).
   * 12:00 노트는 DAILY LIVE 에만 생기므로(IntradayCheckJob) 다른 종류(M4 부터 채점되는 MORNING)는 조회 없이 0 이다 — MORNING 픽 채점으로 저녁 노트를 확정하면
   * 노트의 "판단 픽" 과 확정값의 판단이 어긋난다. 확정한 노트 수를 돌려준다.
   * <p>
   * 결정 호라이즌 채점이 <b>끝났는데</b> 픽의 초과수익이 없으면(MISSING·벤치 결측으로 excess NULL·채점 행 없음) 그 픽 노트는 영원히 확정값이 생기지 않는다 —
   * 12:00 초과가 없던 행과 같은 규약(상태 OPEN 유지 + finalized_at 만 기록)으로 닫아 확정 대기·OPEN 경보에서 뺀다. 결정 호라이즌 행이 하나도 없으면(아직 채점 전)
   * 건드리지 않는다.
   */
  int finalizeNotes(AdvisorExecution execution, AdviceHeader advice) {
    if (advice.adviceId() == null || advice.variant() != AdviceVariant.LIVE || advice.adviceKind() != AdviceKind.DAILY) {
      return 0;
    }
    try {
      Set<String> pickTickers = adviceWriter.picks(advice.adviceId()).stream().map(PickRow::ticker).collect(Collectors.toSet());
      Map<String, Double> finalExcess = new LinkedHashMap<>();
      boolean decisionScored = false;
      for (CandidateScoreRow s : scoreWriter.candidateScores(advice.adviceId())) {
        if (s.horizonDays() != properties.getHorizonDays()) {
          continue;
        }
        decisionScored = true;
        if (s.status() != ScoreStatus.MISSING && s.excessRet() != null && pickTickers.contains(s.ticker())) {
          finalExcess.put(s.ticker(), s.excessRet());
        }
      }
      if (!decisionScored) {
        return 0;
      }
      Instant now = Instant.now();
      int finalized = finalExcess.isEmpty() ? 0 : notes.finalize(advice.adviceId(), finalExcess, now);
      Set<String> unscorable = new java.util.TreeSet<>(pickTickers);
      unscorable.removeAll(finalExcess.keySet());
      int closed = unscorable.isEmpty() ? 0 : notes.closeWithoutExcess(advice.adviceId(), unscorable, now);
      if (closed > 0) {
        log.info("픽 노트 확정값 없음(T+5 채점 결측) → OPEN 유지·finalized_at 기록: advice={}, notes={}, tickers={}", advice.adviceId(), closed, unscorable);
      }
      return finalized + closed;
    } catch (RuntimeException e) {
      execution.recordFailure("NOTE_FINALIZE:" + advice.adviceId(), e.toString());
      log.warn("픽 노트 확정 실패(격리): advice={}", advice.adviceId(), e);
      return 0;
    }
  }

  /**
   * 확정 누락 보충(NOTE_SWEEP): OPEN·미확정 노트가 있는 판단 중 이번 run 에서 이미 다룬 것을 빼고 {@link #finalizeNotes} 를 다시 시도한다 — 결정 호라이즌 채점이
   * 아직 없으면 0건이고, 있으면 그때 확정된다(직후 호출이 격리 실패했던 판단이 영구 OPEN 으로 남지 않게). 조회 자체의 실패는 NOTE_SWEEP 부분 실패로 격리한다.
   * 확정한 노트 수를 돌려준다.
   */
  int sweepOpenNotes(AdvisorExecution execution, Set<Long> alreadyHandled) {
    int swept = 0;
    try {
      for (Long adviceId : notes.findAdviceIdsWithOpenNotes()) {
        if (adviceId == null || alreadyHandled.contains(adviceId)) {
          continue;
        }
        Optional<AdviceHeader> advice = adviceWriter.findById(adviceId);
        if (advice.isPresent()) {
          swept += finalizeNotes(execution, advice.get());
        }
      }
    } catch (RuntimeException e) {
      execution.recordFailure("NOTE_SWEEP", e.toString());
      log.warn("픽 노트 확정 보충 실패(격리)", e);
    }
    return swept;
  }

  /**
   * 호라이즌 → 그 호라이즌으로 채점하는 판단 종류 (DAILY 의 5·1·20 순서가 먼저, 그다음 60·180). {@link AdvisorProperties#scoreHorizons} 를 뒤집은 것 — 예: 5 → [DAILY, MORNING],
   * 20 → [DAILY, MORNING(진단), H20(결정)], 60 → [H60], 180 → [H180]. ADHOC 는 어디에도 없다(평가 루프 밖).
   */
  Map<Integer, List<AdviceKind>> scoringPlan() {
    Map<Integer, List<AdviceKind>> plan = new LinkedHashMap<>();
    for (AdviceKind kind : AdviceKind.values()) {
      for (int h : properties.scoreHorizons(kind)) {
        plan.computeIfAbsent(h, k -> new ArrayList<>()).add(kind);
      }
    }
    return plan;
  }

  /**
   * 호라이즌 h 로 채점하는 모든 종류({@link #scoringPlan})의 미채점 판단.
   */
  List<AdviceHeader> unscored(int h) {
    return unscored(h, scoringPlan().getOrDefault(h, List.of()));
  }

  /**
   * 호라이즌 h 로 아직 채점되지 않았고 청산일이 캘린더에 있는 판단(모든 변형) 중 종류가 kinds 인 것.
   * <p>
   * 종류마다 자기 호라이즌 행만 만든다(M5): DAILY·MORNING 은 결정·진단 호라이즌(5·1·20), H20·H60·H180 은 자기 결정 호라이즌 하나. MORNING(아침 재판정, M4)은
   * 저녁과 같은 base_date·창이라 같은 호라이즌을 적용해도 같은 창이 된다 — 그래서 같은 기준일 MORNING − DAILY 가 대응 비교다. 종류를 거르지 않으면 H20 판단에
   * 의미 없는 h=5 행이 쌓이고, NOT EXISTS 기준이라 한 번 쌓이면 다시 채점되지 않는다. kinds 가 비면 빈 목록.
   */
  List<AdviceHeader> unscored(int h, List<AdviceKind> kinds) {
    if (kinds.isEmpty()) {
      return List.of();
    }
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("h", h);
    params.put("kinds", kinds.stream().map(AdviceKind::getCode).toList());
    List<Long> ids = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).queryForList("""
        WITH cal AS (SELECT trade_date, ROW_NUMBER() OVER (ORDER BY trade_date) AS rn FROM vw_stock_market_calendar),
        last AS (SELECT MAX(rn) AS max_rn FROM cal)
        SELECT a.advice_id
        FROM tb_advisor_advice a
                 JOIN cal c ON c.trade_date = a.base_date
                 CROSS JOIN last
        WHERE a.advice_kind IN (:kinds)
          AND c.rn + :h <= last.max_rn
          AND NOT EXISTS (SELECT 1 FROM tb_advisor_candidate_score s WHERE s.advice_id = a.advice_id AND s.horizon_days = :h)
          AND EXISTS (SELECT 1 FROM tb_advisor_candidate cd WHERE cd.advice_id = a.advice_id)
        ORDER BY a.base_date, a.advice_id
        """, params, Long.class);
    List<AdviceHeader> result = new ArrayList<>();
    for (Long id : ids) {
      adviceWriter.findById(id).ifPresent(result::add);
    }
    return result;
  }

  /**
   * 마지막 WEEKLY 성공 run 의 대상일 (없으면 empty).
   */
  Optional<LocalDate> lastWeeklySuccess() {
    return collectRuns.findAllByJobTypeOrderByStartedAtDesc(CollectJobType.WEEKLY, PageRequest.of(0, 5)).stream()
        .filter(r -> r.getStatus() == CollectStatus.SUCCESS || r.getStatus() == CollectStatus.PARTIAL)
        .map(StockCollectRun::getTargetDate)
        .filter(d -> d != null)
        .findFirst();
  }
}
