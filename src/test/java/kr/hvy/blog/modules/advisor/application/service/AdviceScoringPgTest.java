package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.AdvisorSyntheticData;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.CallSubject;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.MarketRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStage;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStatus;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CallScoreRow;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.CandidateScoreRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SectorCall;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.IntradayCheckWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PickNoteRepository;
import kr.hvy.blog.modules.advisor.repository.jdbc.ScoreWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.SignalIcWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.WeightSetRepository;
import kr.hvy.blog.modules.stock.repository.StockCollectRunRepository;
import kr.hvy.blog.modules.stock.repository.jdbc.BatchUpsertSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 채점 규약을 합성 데이터로 고정한다: D+1 시가 진입/D+h 종가 청산, 벤치마크(지수 상수 → 0), 배당 가산, 정지 → 마지막 종가 SUSPENDED, 진입가 없음 MISSING,
 * 미도래 empty, 국면 밴드·Brier, 섹터 MV 폴백, 잠정→확정 덮어쓰기, ScoreJob 의 미채점 탐색·스코어보드, KPI 집계, 동일가중 벤치(KOSPI200 구성 종목 중앙값).
 */
@Testcontainers
class AdviceScoringPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  static final List<LocalDate> D = AdvisorSyntheticData.DATES;

  private JdbcTemplate jdbc;
  private AdviceWriter adviceWriter;
  private ScoreWriter scoreWriter;
  private AdviceScoringService scoring;
  private AdvisorKpiService kpi;
  private ScoreJob scoreJob;
  private AdvisorProperties properties;
  private kr.hvy.blog.modules.advisor.repository.jdbc.MorningCheckWriter morningChecks;
  private PickNoteRepository pickNotes;
  private IntradayCheckWriter intradayChecks;
  private NamedParameterJdbcTemplate named;
  private DataSourceTransactionManager transactionManager;
  private SignalIcService icService;
  private StockCollectRunRepository collectRuns;
  private long runId;

  @BeforeAll
  static void install() throws Exception {
    AdvisorSyntheticData.install(POSTGRES);
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    named = new NamedParameterJdbcTemplate(ds);
    properties = new AdvisorProperties(new MockEnvironment());
    properties.getLesson().setMinPicks(1);
    properties.setMarkets(List.of("KOSPI", "KOSDAQ")); // 합성 시드가 양시장이라 IC 증분(HAVING ≥30)이 조용히 0행이 되지 않게
    adviceWriter = new AdviceWriter(jdbc);
    scoreWriter = new ScoreWriter(new BatchUpsertSupport(jdbc), jdbc);
    morningChecks = new kr.hvy.blog.modules.advisor.repository.jdbc.MorningCheckWriter(jdbc);
    transactionManager = new DataSourceTransactionManager(ds);
    scoring = new AdviceScoringService(named, scoreWriter, properties, morningChecks, transactionManager);
    kpi = new AdvisorKpiService(named, properties);
    collectRuns = mock(StockCollectRunRepository.class);
    when(collectRuns.findAllByJobTypeOrderByStartedAtDesc(any(), any())).thenReturn(List.of());
    icService = new SignalIcService(named, new SignalIcWriter(new BatchUpsertSupport(jdbc), jdbc), new WeightSetRepository(jdbc), properties);
    pickNotes = new PickNoteRepository(jdbc);
    intradayChecks = new IntradayCheckWriter(jdbc);
    scoreJob = new ScoreJob(scoring, adviceWriter, scoreWriter, icService, kpi, collectRuns, jdbc, properties, pickNotes);

    jdbc.update("TRUNCATE tb_advisor_advice CASCADE");
    jdbc.update("TRUNCATE tb_advisor_run CASCADE");
    jdbc.update("TRUNCATE tb_advisor_signal_ic_daily, tb_stock_corporate_action");
    // 합성 데이터 원복 (정지·결측 시나리오가 지운 행)
    for (int k = 11; k <= 15; k++) {
      restore(1, k);
    }
    restore(20, 11);
    clearEqMembers();
    runId = jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES ('ADVISE', 'API', 'SUCCESS', NOW(), NOW()) RETURNING run_id", Long.class);
  }

  @Test
  @DisplayName("종목 채점: D+1 시가 → D+5 종가, 벤치 0, 배당 가산, 정지는 마지막 종가 SUSPENDED, 진입가 없음 MISSING, 미도래 empty")
  void candidateScoringRules() {
    // T01 은 D12 이후 거래정지, T20 은 진입일(D11) 행 없음, T10 은 D13 배당락 10원
    for (int k = 13; k <= 15; k++) {
      jdbc.update("DELETE FROM tb_stock_daily_price WHERE ticker = 'T01' AND trade_date = ?", D.get(k));
      jdbc.update("DELETE FROM tb_stock_daily_metric WHERE ticker = 'T01' AND trade_date = ?", D.get(k));
    }
    jdbc.update("DELETE FROM tb_stock_daily_price WHERE ticker = 'T20' AND trade_date = ?", D.get(11));
    jdbc.update("INSERT INTO tb_stock_corporate_action (ticker, effective_date, action_type, cash_amount, source) VALUES ('T10', ?, 'DIVIDEND', 10, 'KSD')", D.get(13));
    AdvisorSyntheticData.refresh(jdbc);

    long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 20), Map.of(5, PickDirection.LONG, 10, PickDirection.AVOID));
    AdviceHeader advice = adviceWriter.findById(adviceId).orElseThrow();

    assertThat(scoring.score(advice, 20, ScoreStage.PROVISIONAL)).as("D+20 은 캘린더 밖 → 미도래").isEmpty();
    AdviceScoringService.Outcome outcome = scoring.score(advice, 5, ScoreStage.PROVISIONAL).orElseThrow();
    assertThat(outcome.candidates()).isEqualTo(4);
    assertThat(outcome.missing()).isEqualTo(1);

    Map<String, CandidateScoreRow> rows = new java.util.HashMap<>();
    scoreWriter.candidateScores(adviceId).forEach(r -> rows.put(r.ticker(), r));
    CandidateScoreRow t05 = rows.get("T05");
    assertThat(t05.status()).isEqualTo(ScoreStatus.SCORED);
    assertThat(t05.entryDate()).isEqualTo(D.get(11));
    assertThat(t05.exitDate()).isEqualTo(D.get(15));
    assertThat(t05.entryPrice()).isEqualTo(AdvisorSyntheticData.close(5, 11));
    assertThat(t05.exitPrice()).isEqualTo(AdvisorSyntheticData.close(5, 15));
    double expected = AdvisorSyntheticData.close(5, 15) / AdvisorSyntheticData.close(5, 11) - 1;
    assertThat(t05.ret()).isCloseTo(expected, within(1e-9));
    assertThat(t05.benchRet()).isCloseTo(0.0, within(1e-9));
    assertThat(t05.excessRet()).isCloseTo(expected, within(1e-9));
    assertThat(t05.costAdjExcess()).isCloseTo(expected - 0.003, within(1e-9));

    CandidateScoreRow t10 = rows.get("T10");
    assertThat(t10.dividendRet()).isCloseTo(10 / AdvisorSyntheticData.close(10, 11), within(1e-9));
    assertThat(t10.ret()).isCloseTo(AdvisorSyntheticData.close(10, 15) / AdvisorSyntheticData.close(10, 11) - 1 + t10.dividendRet(), within(1e-9));

    CandidateScoreRow t01 = rows.get("T01");
    assertThat(t01.status()).isEqualTo(ScoreStatus.SUSPENDED);
    assertThat(t01.exitDate()).isEqualTo(D.get(12));
    assertThat(t01.exitPrice()).isEqualTo(AdvisorSyntheticData.close(1, 12));
    assertThat(t01.excessRet()).as("정지도 학습 포함").isNotNull();

    CandidateScoreRow t20 = rows.get("T20");
    assertThat(t20.status()).isEqualTo(ScoreStatus.MISSING);
    assertThat(t20.ret()).isNull();

    // 국면: 지수 상수 → 수익률 0, σ 0 → 밴드 0 → NEUTRAL, 예측 UP 은 빗나감, Brier = (0.7 − 0)^2
    List<CallScoreRow> calls = scoreWriter.callScores(adviceId);
    CallScoreRow kospi = calls.stream().filter(c -> c.subjectType() == CallSubject.INDEX && c.subjectCode().equals("0001")).findFirst().orElseThrow();
    assertThat(kospi.actualDir()).isEqualTo("NEUTRAL");
    assertThat(kospi.hit()).isFalse();
    assertThat(kospi.brier()).isCloseTo(0.49, within(1e-9));
    assertThat(kospi.stage()).isEqualTo(ScoreStage.PROVISIONAL);
    // 섹터: 업종 지수(S1, −0.5%/일)가 있으면 지수 종가 D10 → D15 로 채점 — 시장 0 대비 미달 → 빗나감 (advice-v6 합성 데이터부터 업종 지수 포함)
    CallScoreRow sector = calls.stream().filter(c -> c.subjectType() == CallSubject.SECTOR).findFirst().orElseThrow();
    assertThat(sector.subjectCode()).isEqualTo("S1");
    double sectorExpected = AdvisorSyntheticData.sectorIndexClose(1, 15) / AdvisorSyntheticData.sectorIndexClose(1, 10) - 1;
    assertThat(sector.actualRet()).as("NUMERIC(18,4) 반올림 오차 허용").isCloseTo(sectorExpected, within(1e-6));
    assertThat(sector.baseValue()).isNotNull();
    assertThat(sector.exitValue()).isNotNull();
    assertThat(sector.hit()).isFalse();
    // 폴백: 청산일 업종 지수 행이 없으면 MV 동일가중 등락 합(change_rate 0.5 × 5일 / 100)으로 채점 → 시장 0 대비 초과 → 적중
    java.math.BigDecimal exitClose = jdbc.queryForObject("SELECT close_price FROM tb_stock_index_daily WHERE index_code = 'S1' AND trade_date = ?",
        java.math.BigDecimal.class, D.get(15));
    jdbc.update("DELETE FROM tb_stock_index_daily WHERE index_code = 'S1' AND trade_date = ?", D.get(15));
    try {
      CallScoreRow fallback = scoring.sectorScores(advice, 5, ScoreStage.PROVISIONAL).getFirst();
      assertThat(fallback.exitValue()).isNull();
      assertThat(fallback.actualRet()).isCloseTo(0.025, within(1e-9));
      assertThat(fallback.hit()).isTrue();
    } finally {
      jdbc.update("INSERT INTO tb_stock_index_daily (index_code, trade_date, open_price, high_price, low_price, close_price) VALUES ('S1', ?, ?, ?, ?, ?)",
          D.get(15), exitClose, exitClose, exitClose, exitClose);
    }

    // 업종 지수도 MV 행도 없는 섹터(정리된 '0000' 같은 코드)는 NPE 없이 MISSING — 같은 판단의 나머지 섹터는 그대로 채점된다
    AdviceHeader unknownSector = advice.toBuilder()
        .leadingSectors(List.of(new SectorCall("0000", "0000", "r"), new SectorCall("S1", "섹터1", "r"))).build();
    Map<String, CallScoreRow> bySector = new java.util.HashMap<>();
    scoring.sectorScores(unknownSector, 5, ScoreStage.PROVISIONAL).forEach(r -> bySector.put(r.subjectCode(), r));
    assertThat(bySector.get("0000").status()).isEqualTo(ScoreStatus.MISSING);
    assertThat(bySector.get("0000").actualRet()).isNull();
    assertThat(bySector.get("0000").hit()).isNull();
    assertThat(bySector.get("S1").status()).isEqualTo(ScoreStatus.SCORED);

    // 확정 재채점은 같은 키를 덮어쓴다
    scoring.score(advice, 5, ScoreStage.CONFIRMED);
    assertThat(scoreWriter.candidateScores(adviceId)).allMatch(r -> r.stage() == ScoreStage.CONFIRMED);
    assertThat(scoreWriter.callScores(adviceId)).allMatch(r -> r.stage() == ScoreStage.CONFIRMED);
  }

  @Test
  @DisplayName("ScoreJob: 청산일이 확보된 미채점 판단만 찾아 잠정 채점하고 스코어보드를 만든다. h=5 잠정 채점 직후 12:00 노트를 T+5 부호로 확정한다. KPI 는 LONG 픽·후보군·AVOID·보정을 나눈다")
  void scoreJobAndKpi() {
    long a1 = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30), Map.of(5, PickDirection.LONG, 30, PickDirection.LONG, 10, PickDirection.AVOID));
    long a2 = insertAdvice(D.get(26), AdviceVariant.LIVE, List.of(3, 7), Map.of(3, PickDirection.LONG)); // D+5 = D31 없음 → 미도래
    long shadow = insertAdvice(D.get(10), AdviceVariant.QUANT_TOPN, List.of(1, 5, 10, 30), Map.of(1, PickDirection.LONG, 30, PickDirection.LONG));
    // a1 의 12:00 노트: T05 는 +(T+5 도 + → CONFIRMED), T30 은 −(T+5 는 + → REFUTED), 후보만인 T01 은 노트 없음
    long checkId = intradayChecks.insert(kr.hvy.blog.modules.advisor.domain.model.IntradayCheckRow.builder().adviceId(a1).runId(runId)
        .checkedAt(java.time.Instant.parse("2026-08-18T03:00:00Z")).indexJson(Map.of()).pickJson(List.of()).agreementRatio(0.5)
        .verdict(kr.hvy.blog.modules.advisor.domain.code.IntradayVerdict.MIXED).comment("c").build());
    pickNotes.insertAll(List.of(
        note(a1, checkId, AdvisorSyntheticData.ticker(5), 0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.ON_TRACK),
        note(a1, checkId, AdvisorSyntheticData.ticker(30), -0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.IDIOSYNCRATIC)));

    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).containsExactlyInAnyOrder(a1, shadow);
    assertThat(scoreJob.unscored(1)).extracting(AdviceHeader::adviceId).containsExactlyInAnyOrder(a1, a2, shadow);

    AdvisorRun run = AdvisorRun.builder().runId(runId).jobType(AdvisorJobType.SCORE).triggerType(AdvisorTriggerType.API).baseDate(D.getLast()).build();
    AdvisorExecution execution = new AdvisorExecution(run, D.getLast(), properties);
    AdviseJob.Scoreboard board = scoreJob.scoreDue(execution);

    assertThat(scoreJob.unscored(5)).isEmpty();
    assertThat(scoreJob.unscored(1)).isEmpty();
    assertThat(scoreJob.unscored(20)).as("D+20 은 청산일이 캘린더에 없어 후보 목록에서 빠진다").isEmpty();
    assertThat(execution.metadata("scoring")).isNotNull();
    @SuppressWarnings("unchecked")
    Map<String, Object> scoringMeta = (Map<String, Object>) execution.metadata("scoring");
    assertThat(scoringMeta).containsEntry("notesFinalized", 2);
    Map<String, kr.hvy.blog.modules.advisor.domain.model.PickNoteRow> finalizedNotes = new java.util.HashMap<>();
    pickNotes.findByAdvice(a1).forEach(n -> finalizedNotes.put(n.ticker(), n));
    double e5Note = AdvisorSyntheticData.close(5, 15) / AdvisorSyntheticData.close(5, 11) - 1;
    assertThat(finalizedNotes.get(AdvisorSyntheticData.ticker(5)).status()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.CONFIRMED);
    assertThat(finalizedNotes.get(AdvisorSyntheticData.ticker(5)).finalExcess()).isCloseTo(e5Note, within(1e-9));
    assertThat(finalizedNotes.get(AdvisorSyntheticData.ticker(5)).finalizedAt()).isNotNull();
    assertThat(finalizedNotes.get(AdvisorSyntheticData.ticker(30)).status()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.REFUTED);
    assertThat(execution.failures()).as("확정은 격리돼 있고 실패가 없다").isEmpty();
    assertThat(scoringMeta).containsEntry("notesSwept", 0);

    // 확정 누락 보충: 채점이 이미 끝난 a1 에 뒤늦게 OPEN 노트(T10 AVOID, 12:00 초과 +)가 생기면 다음 run 의 scoreDue 가 h=5 채점으로 확정한다(e10 > 0 → CONFIRMED)
    long lateCheck = intradayChecks.insert(kr.hvy.blog.modules.advisor.domain.model.IntradayCheckRow.builder().adviceId(a1).runId(runId)
        .checkedAt(java.time.Instant.parse("2026-08-18T03:05:00Z")).indexJson(Map.of()).pickJson(List.of()).agreementRatio(0.5)
        .verdict(kr.hvy.blog.modules.advisor.domain.code.IntradayVerdict.MIXED).comment("c").build());
    pickNotes.insertAll(List.of(note(a1, lateCheck, AdvisorSyntheticData.ticker(10), 0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.ON_TRACK)));
    AdvisorExecution second = new AdvisorExecution(run, D.getLast(), properties);
    scoreJob.scoreDue(second);
    @SuppressWarnings("unchecked")
    Map<String, Object> secondMeta = (Map<String, Object>) second.metadata("scoring");
    assertThat(secondMeta).containsEntry("provisional", 0).containsEntry("notesFinalized", 0).containsEntry("notesSwept", 1);
    kr.hvy.blog.modules.advisor.domain.model.PickNoteRow swept = pickNotes.findByAdvice(a1).stream().filter(n -> n.checkId() == lateCheck).findFirst().orElseThrow();
    assertThat(swept.status()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.CONFIRMED);
    assertThat(swept.finalExcess()).isCloseTo(AdvisorSyntheticData.close(10, 15) / AdvisorSyntheticData.close(10, 11) - 1, within(1e-9));
    assertThat(pickNotes.findAdviceIdsWithOpenNotes()).isEmpty();
    assertThat(second.failures()).isEmpty();
    assertThat(board.slackLines()).isNotEmpty();
    assertThat(board.slackLines().getFirst()).contains("5일 픽 2개").contains("승률 100.0%");
    assertThat(board.promptBlock()).as("min-picks=1 이라 블록 생성").isNotNull().containsKeys("picks", "regime", "calibration");

    AdvisorKpiService.VariantSummary live = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(live.picks()).isEqualTo(2);
    assertThat(live.avoidPicks()).isEqualTo(1);
    assertThat(live.hitRate()).isEqualTo(1.0);
    double e5 = AdvisorSyntheticData.close(5, 15) / AdvisorSyntheticData.close(5, 11) - 1;
    double e30 = AdvisorSyntheticData.close(30, 15) / AdvisorSyntheticData.close(30, 11) - 1;
    assertThat(live.meanExcess()).isCloseTo((e5 + e30) / 2, within(1e-9));
    assertThat(live.seExcess()).isPositive();
    assertThat(live.poolMeanExcess()).isNotNull();
    assertThat(live.valueAdd()).isCloseTo(live.meanExcess() - live.poolMeanExcess(), within(1e-12));
    assertThat(live.byWeightSet()).as("세트 하나(픽스처 판단은 세트 없음)면 합계와 같은 1행").singleElement()
        .satisfies(s -> {
          assertThat(s.weightSetId()).isNull();
          assertThat(s.picks()).isEqualTo(2);
          assertThat(s.meanExcess()).isCloseTo(live.meanExcess(), within(1e-12));
        });

    AdvisorKpiService.VariantSummary quant = kpi.variantSummary(AdviceVariant.QUANT_TOPN, D.getFirst(), D.getLast());
    assertThat(quant.picks()).isEqualTo(2);
    assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).isEqualTo(2);
    assertThat(kpi.calibration(D.getFirst(), D.getLast())).hasSize(1).first().extracting(AdvisorKpiService.CalibrationRow::n).isEqualTo(2);
    assertThat(kpi.recentPicks(D.getFirst(), D.getLast(), 5)).hasSize(2);
  }

  @Test
  @DisplayName("같은 기준일·변형에 MORNING 판단이 있어도 findLatest·300 게이트·메모리 시작일·KPI·교훈 셀·채점 대상은 DAILY 만 본다")
  void nonDailyKindsDoNotLeakIntoDailyQueries() {
    properties.getLesson().setMinCellSamples(1);
    LessonService lessonService = new LessonService(new NamedParameterJdbcTemplate(jdbc), mock(kr.hvy.blog.modules.advisor.repository.jdbc.LessonRepository.class),
        properties);
    long daily = insertAdvice(AdviceKind.DAILY, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(5, PickDirection.LONG, 30, PickDirection.LONG, 10, PickDirection.AVOID), Map.of("scoreboard", true));
    scoring.score(adviceWriter.findById(daily).orElseThrow(), 5, ScoreStage.PROVISIONAL);

    // 기준값: DAILY 만 있을 때
    AdvisorKpiService.VariantSummary before = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    int regimeBefore = kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls();
    List<AdvisorKpiService.CalibrationRow> calibrationBefore = kpi.calibration(D.getFirst(), D.getLast());
    int recentBefore = kpi.recentPicks(D.getFirst(), D.getLast(), 10).size();
    List<Integer> cellsBefore = lessonService.cells(D.getFirst(), D.getLast()).stream().map(LessonService.Cell::n).sorted().toList();
    assertThat(before.picks()).isEqualTo(2);
    assertThat(cellsBefore).as("교훈 셀 비교가 공허하지 않게 DAILY 셀이 있어야 한다").isNotEmpty();

    // 같은 D10·LIVE 에 다른 픽의 MORNING 판단(더 큰 advice_id, 더 이른 메모리 주입일 흉내)과 D11 MORNING 을 넣고, 미래 M4 처럼 직접 채점까지 한다
    long morning = insertAdvice(AdviceKind.MORNING, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(1, PickDirection.LONG, 10, PickDirection.LONG), Map.of("scoreboard", true));
    long laterMorning = insertAdvice(AdviceKind.MORNING, D.get(11), AdviceVariant.LIVE, List.of(3, 7), Map.of(3, PickDirection.LONG), null);
    long earlyMemory = insertAdvice(AdviceKind.MORNING, D.get(2), AdviceVariant.LIVE, List.of(3), Map.of(3, PickDirection.LONG), Map.of("scoreboard", true));
    scoring.score(adviceWriter.findById(morning).orElseThrow(), 5, ScoreStage.PROVISIONAL);
    assertThat(morning).isGreaterThan(daily);

    assertThat(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, D.get(10))).map(AdviceHeader::adviceId).contains(daily);
    assertThat(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, D.get(11))).as("D11 MORNING 이 더 최근이어도 DAILY 는 D10")
        .map(AdviceHeader::adviceId).contains(daily);
    assertThat(adviceWriter.findLatest(AdviceKind.MORNING, AdviceVariant.LIVE, D.get(11))).map(AdviceHeader::adviceId).contains(laterMorning);
    assertThat(adviceWriter.countLivePicks(AdviceKind.DAILY)).as("300 게이트는 MORNING 픽을 이중 집계하지 않는다").isEqualTo(3);
    assertThat(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).as("D2 MORNING 의 메모리 주입은 NOMEM 창 시작점이 아니다").contains(D.get(10));
    assertThat(adviceWriter.findRange(D.getFirst(), D.getLast(), AdviceKind.DAILY, AdviceVariant.LIVE, 50)).extracting(AdviceHeader::adviceId)
        .containsExactly(daily);
    assertThat(adviceWriter.findRange(D.getFirst(), D.getLast(), null, AdviceVariant.LIVE, 50)).extracting(AdviceHeader::adviceId)
        .containsExactlyInAnyOrder(daily, morning, laterMorning, earlyMemory);

    AdvisorKpiService.VariantSummary after = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(after.advices()).isEqualTo(before.advices());
    assertThat(after.picks()).isEqualTo(before.picks());
    assertThat(after.avoidPicks()).isEqualTo(before.avoidPicks());
    assertThat(after.meanExcess()).isEqualTo(before.meanExcess());
    assertThat(after.poolMeanExcess()).as("후보군 평균도 MORNING 후보를 섞지 않는다").isEqualTo(before.poolMeanExcess());
    assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).isEqualTo(regimeBefore);
    assertThat(kpi.calibration(D.getFirst(), D.getLast())).isEqualTo(calibrationBefore);
    assertThat(kpi.recentPicks(D.getFirst(), D.getLast(), 10)).hasSize(recentBefore);
    assertThat(lessonService.cells(D.getFirst(), D.getLast()).stream().map(LessonService.Cell::n).sorted().toList()).isEqualTo(cellsBefore);

    // M4: MORNING 은 저녁과 같은 창이라 채점 대상이다(KPI·게이트는 위처럼 여전히 DAILY 만)
    assertThat(scoreJob.unscored(5)).as("이미 채점한 D10 두 판단은 빠지고 미채점 MORNING 은 집는다").extracting(AdviceHeader::adviceId)
        .doesNotContain(daily, morning).contains(laterMorning, earlyMemory);
    assertThat(scoreJob.unscored(1)).extracting(AdviceHeader::adviceId).contains(daily, morning);
  }

  @Test
  @DisplayName("M4: ScoreJob 이 MORNING 을 저녁과 같은 창으로 채점하고 DAILY KPI 는 불변, MORNING−DAILY 대응 비교는 날짜 단위 차이·트리거 분할을 낸다")
  void morningScoredWithSameWindowAndPairedKpi() {
    // D10: 저녁은 T05·T30 LONG, 아침은 T05 유지 + T01 추가(T30 제외, 트리거일). D11: 저녁 T03, 아침 T03 유지(비트리거일)
    long daily10 = insertAdvice(AdviceKind.DAILY, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(5, PickDirection.LONG, 30, PickDirection.LONG), null);
    long daily11 = insertAdvice(AdviceKind.DAILY, D.get(11), AdviceVariant.LIVE, List.of(3, 7), Map.of(3, PickDirection.LONG), null);
    scoreJob.scoreDue(execution(D.getLast()));
    AdvisorKpiService.VariantSummary dailyOnly = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());

    long morning10 = insertMorning(D.get(10), daily10, List.of(1, 5, 10, 30),
        List.of(PickRow.builder().ticker(AdvisorSyntheticData.ticker(5)).pickRank(1).direction(PickDirection.LONG).conviction(0.7)
                .action(kr.hvy.blog.modules.advisor.domain.code.PickAction.KEEP).actionReason("유지").build(),
            PickRow.builder().ticker(AdvisorSyntheticData.ticker(1)).pickRank(2).direction(PickDirection.LONG).conviction(0.6)
                .action(kr.hvy.blog.modules.advisor.domain.code.PickAction.ADD).actionReason("추가").build()), true);
    long morning11 = insertMorning(D.get(11), daily11, List.of(3, 7),
        List.of(PickRow.builder().ticker(AdvisorSyntheticData.ticker(3)).pickRank(1).direction(PickDirection.LONG).conviction(0.7)
            .action(kr.hvy.blog.modules.advisor.domain.code.PickAction.KEEP).actionReason("유지").build()), false);

    // 저장 왕복: parent·diff_json·픽 action
    AdviceHeader m10 = adviceWriter.findById(morning10).orElseThrow();
    assertThat(m10.parentAdviceId()).isEqualTo(daily10);
    assertThat(m10.diffJson()).containsKey("triggers");
    assertThat(adviceWriter.findById(daily10).orElseThrow().parentAdviceId()).isNull();
    assertThat(adviceWriter.picks(morning10)).extracting(PickRow::ticker, PickRow::action).containsExactly(
        org.assertj.core.groups.Tuple.tuple(AdvisorSyntheticData.ticker(5), kr.hvy.blog.modules.advisor.domain.code.PickAction.KEEP),
        org.assertj.core.groups.Tuple.tuple(AdvisorSyntheticData.ticker(1), kr.hvy.blog.modules.advisor.domain.code.PickAction.ADD));
    assertThat(adviceWriter.picks(daily10)).allMatch(p -> p.action() == null);

    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).contains(morning10, morning11);
    scoreJob.scoreDue(execution(D.getLast()));
    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).doesNotContain(morning10, morning11);

    // 같은 창: 두 판단에 공통인 T05 의 진입·청산·초과가 같다
    CandidateScoreRow d5 = scoreWriter.candidateScores(daily10).stream().filter(r -> r.ticker().equals(AdvisorSyntheticData.ticker(5)) && r.horizonDays() == 5)
        .findFirst().orElseThrow();
    CandidateScoreRow m5 = scoreWriter.candidateScores(morning10).stream().filter(r -> r.ticker().equals(AdvisorSyntheticData.ticker(5)) && r.horizonDays() == 5)
        .findFirst().orElseThrow();
    assertThat(m5.entryDate()).isEqualTo(d5.entryDate());
    assertThat(m5.exitDate()).isEqualTo(d5.exitDate());
    assertThat(m5.excessRet()).isEqualTo(d5.excessRet());
    assertThat(scoreWriter.callScores(morning10)).as("아침은 국면을 다시 판단하지 않아 콜 채점이 없다").isEmpty();

    // DAILY KPI 불변
    AdvisorKpiService.VariantSummary after = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(after.picks()).isEqualTo(dailyOnly.picks());
    assertThat(after.meanExcess()).isEqualTo(dailyOnly.meanExcess());
    assertThat(after.poolMeanExcess()).isEqualTo(dailyOnly.poolMeanExcess());
    assertThat(adviceWriter.countLivePicks(AdviceKind.DAILY)).isEqualTo(3);

    // 대응 비교: 날짜별 (아침 LONG 평균 − 저녁 LONG 평균)
    Map<String, Double> excess = new java.util.HashMap<>();
    for (long id : List.of(daily10, daily11)) {
      scoreWriter.candidateScores(id).stream().filter(r -> r.horizonDays() == 5).forEach(r -> excess.put(r.ticker(), r.excessRet()));
    }
    double t01 = excess.get(AdvisorSyntheticData.ticker(1));
    double t05 = excess.get(AdvisorSyntheticData.ticker(5));
    double t30 = excess.get(AdvisorSyntheticData.ticker(30));
    AdvisorKpiService.MorningVsDaily pair = kpi.morningVsDaily(D.getFirst(), D.getLast());
    assertThat(pair.pairs()).extracting(AdvisorKpiService.MorningPair::baseDate).containsExactly(D.get(10), D.get(11));
    assertThat(pair.pairs().getFirst().diff()).isCloseTo((t05 + t01) / 2 - (t05 + t30) / 2, within(1e-12));
    assertThat(pair.pairs().get(1).diff()).isCloseTo(0.0, within(1e-12));
    assertThat(pair.all().n()).isEqualTo(2);
    assertThat(pair.triggered().n()).isEqualTo(1);
    assertThat(pair.triggered().meanDiff()).isCloseTo(pair.pairs().getFirst().diff(), within(1e-12));
    assertThat(pair.untriggered().n()).isEqualTo(1);
    assertThat(pair.all().seDiff()).isNotNull();
    // 2026-10-16(P1-11): 조치 집계 — D10 KEEP 1·ADD 1(바뀐 날), D11 KEEP 1, drop 은 diff_json.drop 없음 → 0
    assertThat(pair.pairs().getFirst().keep()).isEqualTo(1);
    assertThat(pair.pairs().getFirst().add()).isEqualTo(1);
    assertThat(pair.pairs().getFirst().drop()).isZero();
    assertThat(pair.pairs().getFirst().changed()).isTrue();
    assertThat(pair.pairs().get(1).changed()).isFalse();
    assertThat(pair.actions()).isEqualTo(new AdvisorKpiService.ActionSummary(2, 1, 2, 1, 0, 2.0 / 3));
  }

  @Test
  @DisplayName("M5: H20 판단은 자기 결정 호라이즌(20) 하나로만 채점되고, 청산일 없는 H60 은 채점되지 않으며, DAILY KPI 는 불변·H20 KPI 는 kind=H20 으로 따로 집계된다")
  void longHorizonAdviceScoredWithOwnWindow() {
    long daily = insertAdvice(AdviceKind.DAILY, D.get(5), AdviceVariant.LIVE, List.of(1, 5, 10, 30), Map.of(5, PickDirection.LONG), null);
    scoreJob.scoreDue(execution(D.getLast()));
    AdvisorKpiService.VariantSummary dailyBefore = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    int dailyRegimeBefore = kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls();

    long h20 = insertAdvice(AdviceKind.H20, D.get(5), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(1, PickDirection.LONG, 30, PickDirection.LONG), null);
    long h60 = insertAdvice(AdviceKind.H60, D.get(5), AdviceVariant.LIVE, List.of(1, 5), Map.of(1, PickDirection.LONG), null);
    jdbc.update("UPDATE tb_advisor_advice SET horizon_days = 20 WHERE advice_id = ?", h20);
    jdbc.update("UPDATE tb_advisor_advice SET horizon_days = 60 WHERE advice_id = ?", h60);

    assertThat(scoreJob.scoringPlan()).containsEntry(5, List.of(AdviceKind.DAILY, AdviceKind.MORNING))
        .containsEntry(20, List.of(AdviceKind.DAILY, AdviceKind.MORNING, AdviceKind.H20)).containsEntry(60, List.of(AdviceKind.H60))
        .containsEntry(180, List.of(AdviceKind.H180)).doesNotContainKey(null);
    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).as("H20 에 h=5 행을 만들지 않는다").doesNotContain(h20, h60);
    assertThat(scoreJob.unscored(20)).extracting(AdviceHeader::adviceId).contains(h20).doesNotContain(h60);
    assertThat(scoreJob.unscored(60)).as("D5+60 청산일이 캘린더에 없다").isEmpty();
    scoreJob.scoreDue(execution(D.getLast()));

    List<CandidateScoreRow> h20Scores = scoreWriter.candidateScores(h20);
    assertThat(h20Scores).isNotEmpty().allMatch(r -> r.horizonDays() == 20);
    assertThat(h20Scores).allMatch(r -> r.entryDate().equals(D.get(6)) && r.exitDate().equals(D.get(25)));
    assertThat(scoreWriter.callScores(h20)).isNotEmpty().allMatch(c -> c.horizonDays() == 20);
    assertThat(scoreWriter.candidateScores(daily)).extracting(CandidateScoreRow::horizonDays).containsOnly(5, 1, 20);
    assertThat(scoreWriter.candidateScores(h60)).isEmpty();
    assertThat(scoreJob.unscored(20)).extracting(AdviceHeader::adviceId).doesNotContain(h20);

    // DAILY KPI 불변(기본 인자 = DAILY·5), H20 은 kind·h 로 따로
    AdvisorKpiService.VariantSummary dailyAfter = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(dailyAfter).isEqualTo(dailyBefore);
    assertThat(kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast(), AdviceKind.DAILY, 5)).isEqualTo(dailyBefore);
    assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).isEqualTo(dailyRegimeBefore);
    AdvisorKpiService.VariantSummary h20Kpi = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast(), AdviceKind.H20, 20);
    double t01 = h20Scores.stream().filter(r -> r.ticker().equals(AdvisorSyntheticData.ticker(1))).findFirst().orElseThrow().excessRet();
    double t30 = h20Scores.stream().filter(r -> r.ticker().equals(AdvisorSyntheticData.ticker(30))).findFirst().orElseThrow().excessRet();
    assertThat(h20Kpi.advices()).isEqualTo(1);
    assertThat(h20Kpi.picks()).isEqualTo(2);
    assertThat(h20Kpi.meanExcess()).isCloseTo((t01 + t30) / 2, within(1e-12));
    assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast(), AdviceKind.H20, 20).calls()).isEqualTo(2);
    assertThat(kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast(), AdviceKind.DAILY, 20).picks()).as("DAILY 진단 h=20").isEqualTo(1);
    assertThat(adviceWriter.countLivePicks(AdviceKind.DAILY)).as("300 게이트는 DAILY 만").isEqualTo(1);
  }

  @Test
  @DisplayName("채점 격리: 한 판단의 채점 예외는 SCORE:<id> 부분 실패(PARTIAL)로 남고 다음 판단·스코어보드는 계속된다. 취소 요청은 삼키지 않고 전파한다")
  void scoreFailureIsIsolatedPerAdvice() {
    // 기준일 순으로 돌므로 실패할 판단(D10)이 먼저다. D10·D11 은 h=5·h=1 만 청산일이 있다(h=20 없음)
    long bad = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5), Map.of(5, PickDirection.LONG));
    long good = insertAdvice(D.get(11), AdviceVariant.LIVE, List.of(1, 5, 10, 30), Map.of(5, PickDirection.LONG));
    AdviceScoringService flaky = spy(scoring);
    doThrow(new IllegalStateException("score boom")).when(flaky)
        .score(argThat((AdviceHeader a) -> a != null && a.adviceId() == bad), anyInt(), any());
    ScoreJob job = new ScoreJob(flaky, adviceWriter, scoreWriter, icService, kpi, collectRuns, jdbc, properties, pickNotes);

    AdvisorExecution execution = execution(D.getLast());
    AdviseJob.Scoreboard board = job.scoreDue(execution);

    assertThat(scoreWriter.candidateScores(good)).as("앞 판단이 실패해도 다음 판단은 채점된다").extracting(CandidateScoreRow::horizonDays).containsOnly(5, 1);
    assertThat(scoreWriter.candidateScores(bad)).isEmpty();
    assertThat(job.unscored(5)).extracting(AdviceHeader::adviceId).as("실패한 판단은 다음 run 이 다시 집는다").containsExactly(bad);
    assertThat(execution.failures()).extracting(AdvisorExecution.Failure::target).containsExactly("SCORE:" + bad, "SCORE:" + bad);
    assertThat(execution.decideStatus()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus.PARTIAL);
    @SuppressWarnings("unchecked")
    Map<String, Object> meta = (Map<String, Object>) execution.metadata("scoring");
    assertThat(meta).containsEntry("provisional", 2).containsEntry("failed", 2);
    assertThat(board.slackLines()).as("스코어보드까지 간다").isNotEmpty();

    AdvisorExecution canceled = execution(D.getLast());
    canceled.bind(() -> {
    }, () -> true);
    assertThatThrownBy(() -> job.scoreDue(canceled)).as("격리 catch 가 취소를 삼키지 않는다").isInstanceOf(AdvisorCanceledException.class);
    assertThat(canceled.failures()).isEmpty();
  }

  @Test
  @DisplayName("후보·콜 채점은 한 트랜잭션: 콜 저장·계산이 실패하면 후보 채점도 남지 않아 다음 run 이 같은 판단을 다시 채점한다(콜 채점 유실 없음)")
  void candidateAndCallScoresCommitAtomically() {
    long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30), Map.of(5, PickDirection.LONG));
    AdviceHeader advice = adviceWriter.findById(adviceId).orElseThrow();

    // 저장 단계: 후보 upsert 뒤 콜 upsert 가 실패 → 같은 트랜잭션이라 후보 행도 롤백
    ScoreWriter failingWriter = spy(scoreWriter);
    doThrow(new IllegalStateException("call upsert boom")).when(failingWriter).upsertCallScores(anyList());
    AdviceScoringService failingSave = new AdviceScoringService(named, failingWriter, properties, morningChecks, transactionManager);
    assertThatThrownBy(() -> failingSave.score(advice, 5, ScoreStage.PROVISIONAL)).hasMessageContaining("call upsert boom");
    assertThat(scoreWriter.candidateScores(adviceId)).as("후보 채점 행도 커밋되지 않는다").isEmpty();
    assertThat(scoreWriter.callScores(adviceId)).isEmpty();
    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).as("NOT EXISTS 기준으로 다시 채점 대상").contains(adviceId);

    // 계산 단계: 콜 계산(섹터) 이 실패해도 저장 전이라 아무것도 남지 않는다
    AdviceScoringService failingCalc = spy(scoring);
    doThrow(new IllegalStateException("sector boom")).when(failingCalc).sectorScores(any(), anyInt(), any());
    assertThatThrownBy(() -> failingCalc.score(advice, 5, ScoreStage.PROVISIONAL)).hasMessageContaining("sector boom");
    assertThat(scoreWriter.candidateScores(adviceId)).isEmpty();

    // 원인이 사라지면 다음 시도가 후보·콜을 함께 저장한다
    assertThat(scoring.score(advice, 5, ScoreStage.PROVISIONAL)).isPresent();
    assertThat(scoreWriter.candidateScores(adviceId)).hasSize(4);
    assertThat(scoreWriter.callScores(adviceId)).extracting(CallScoreRow::subjectType).contains(CallSubject.INDEX, CallSubject.SECTOR);
  }

  @Test
  @DisplayName("동일가중 벤치: 기준일 시점 KOSPI200 구성 종목(편입 전·편출 후·비구성·시가 0·청산가 결측 제외)의 D+1 시가→D+h 종가 수익률(배당 포함) 중앙값, "
      + "유효 종목 100 미만이면 NULL, 재채점이 값을 갱신하고 KPI 가 meanExcessEq·hitRateEq·eqPicks 를 낸다(기존 지표 불변)")
  void equalWeightBenchmark() {
    try {
      LocalDate entry = D.get(11);
      LocalDate exit = D.get(15);
      // 합성 구성 종목 14개(kospi200(i), 시가=종가) + 추가 구성 종목 Q000~Q084 85개 = 99개. Q010 은 D13 배당 2원(진입일 원주가 101 대비)
      for (int j = 0; j < 85; j++) {
        String t = eqTicker(j);
        insertEqHistory(t, D.getFirst(), null, true);
        insertEqPrice(t, entry, 100, 101);
        insertEqPrice(t, exit, eqExitClose(j), eqExitClose(j));
      }
      jdbc.update("INSERT INTO tb_stock_corporate_action (ticker, effective_date, action_type, cash_amount, source) VALUES (?, ?, 'DIVIDEND', 2, 'KSD')",
          eqTicker(10), D.get(13));
      // 제외돼야 하는 종목: 모두 +50% 라 섞이면 개수가 100 을 넘고 중앙값도 움직인다
      insertEqHistory("Q900", D.get(12), null, true);                 // 기준일(D10) 뒤 편입
      insertEqHistory("Q901", D.getFirst(), D.get(5), true);          // 기준일 전 편출
      insertEqHistory("Q901", D.get(5), null, false);
      insertEqHistory("Q903", D.getFirst(), null, false);             // 비구성
      insertEqHistory("Q904", D.getFirst(), null, true);              // 진입일 시가 0
      for (String t : List.of("Q900", "Q901", "Q903", "Q904")) {
        insertEqPrice(t, entry, t.equals("Q904") ? 0 : 100, 101);
        insertEqPrice(t, exit, 150, 150);
      }
      insertEqHistory("Q902", D.getFirst(), null, true);              // 청산일 가격 결측 → 아직 세지 않는다
      insertEqPrice("Q902", entry, 100, 101);

      long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(0, 5, 12, 30),
          Map.of(0, PickDirection.LONG, 5, PickDirection.LONG, 30, PickDirection.LONG));
      AdviceHeader advice = adviceWriter.findById(adviceId).orElseThrow();
      scoring.score(advice, 5, ScoreStage.PROVISIONAL);
      scoring.score(advice, 1, ScoreStage.PROVISIONAL);

      List<CandidateScoreRow> h5 = scoresAt(adviceId, 5);
      assertThat(h5).as("유효 구성 종목 99개 < 100 → NULL (제외 대상이 섞였다면 100 이상)").hasSize(4)
          .allSatisfy(r -> {
            assertThat(r.benchEqRet()).isNull();
            assertThat(r.excessEqRet()).isNull();
            assertThat(r.excessRet()).as("기존 지수 대비 초과는 그대로").isNotNull();
          });
      CandidateScoreRow t05 = byTicker(h5, 5);
      assertThat(t05.excessRet()).isCloseTo(AdvisorSyntheticData.close(5, 15) / AdvisorSyntheticData.close(5, 11) - 1, within(1e-9));
      // h=1(진입=청산=D11): Q902 도 D11 가격이 있어 100개 — 합성 14개 0, 추가 86개 101/100−1 → 중앙값 0.01. 모든 호라이즌에 같은 방식
      List<CandidateScoreRow> h1 = scoresAt(adviceId, 1);
      assertThat(h1).hasSize(4).allSatisfy(r -> assertThat(r.benchEqRet()).isCloseTo(101.0 / 100 - 1, within(1e-12)));
      assertThat(byTicker(h1, 5).excessEqRet()).isCloseTo(0 - (101.0 / 100 - 1), within(1e-12));

      // 청산가가 들어오면 100개 → 확정 재채점이 NULL 을 중앙값으로 덮어쓴다
      insertEqPrice("Q902", exit, 100.5, 100.5);
      scoring.score(advice, 5, ScoreStage.CONFIRMED);
      double median = median(eqReturns(100.5));
      h5 = scoresAt(adviceId, 5);
      assertThat(h5).allSatisfy(r -> {
        assertThat(r.stage()).isEqualTo(ScoreStage.CONFIRMED);
        assertThat(r.benchEqRet()).isCloseTo(median, within(1e-12));
        assertThat(r.excessEqRet()).isCloseTo(r.ret() - median, within(1e-12));
      });

      // 구성 종목 가격이 바뀌면 재채점이 값을 갱신한다
      jdbc.update("UPDATE tb_stock_daily_price SET open_price = 130, close_price = 130 WHERE ticker = 'Q902' AND trade_date = ?", exit);
      scoring.score(advice, 5, ScoreStage.CONFIRMED);
      double updated = median(eqReturns(130));
      assertThat(updated).isNotEqualTo(median);
      h5 = scoresAt(adviceId, 5);
      assertThat(h5).allSatisfy(r -> assertThat(r.benchEqRet()).isCloseTo(updated, within(1e-12)));
      double eq00 = byTicker(h5, 0).excessEqRet();
      double eq05 = byTicker(h5, 5).excessEqRet();
      double eq30 = byTicker(h5, 30).excessEqRet();
      assertThat(eq00).as("T00 은 수익률 0 → 중앙값 미달").isNegative();
      assertThat(eq05).isPositive();
      assertThat(eq30).isPositive();

      // 구성 종목 가격이 없는 구간(D5 → D6~D10: 추가 종목 가격 없음, 합성 14개뿐)은 NULL — KPI 는 그 픽을 eqPicks 에서 뺀다
      long early = insertAdvice(D.get(5), AdviceVariant.LIVE, List.of(12), Map.of(12, PickDirection.LONG));
      scoring.score(adviceWriter.findById(early).orElseThrow(), 5, ScoreStage.PROVISIONAL);
      assertThat(scoresAt(early, 5)).singleElement().satisfies(r -> {
        assertThat(r.benchEqRet()).isNull();
        assertThat(r.excessEqRet()).isNull();
      });

      AdvisorKpiService.VariantSummary live = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
      double e12 = byTicker(scoresAt(early, 5), 12).excessRet();
      assertThat(live.picks()).isEqualTo(4);
      assertThat(live.meanExcess()).as("기존 지표는 4픽 그대로")
          .isCloseTo((byTicker(h5, 0).excessRet() + byTicker(h5, 5).excessRet() + byTicker(h5, 30).excessRet() + e12) / 4, within(1e-12));
      assertThat(live.eqPicks()).isEqualTo(3);
      assertThat(live.meanExcessEq()).isCloseTo((eq00 + eq05 + eq30) / 3, within(1e-12));
      assertThat(live.hitRateEq()).isCloseTo(2.0 / 3, within(1e-12));
      assertThat(live.byWeightSet()).singleElement().satisfies(set -> assertThat(set.meanExcessEq()).isCloseTo(live.meanExcessEq(), within(1e-12)));
      AdvisorKpiService.VariantSummary quant = kpi.variantSummary(AdviceVariant.QUANT_TOPN, D.getFirst(), D.getLast());
      assertThat(quant.eqPicks()).isZero();
      assertThat(quant.meanExcessEq()).isNull();
      assertThat(quant.hitRateEq()).isNull();
    } finally {
      clearEqMembers();
    }
  }

  @Test
  @DisplayName("T+5 채점이 결측(MISSING)인 픽 노트는 OPEN 유지 + finalized_at 만 찍혀 확정 대기·보충에서 빠지고, 결정 호라이즌 채점 전 판단의 노트는 그대로 둔다")
  void missingPickNotesAreClosedWithoutExcess() {
    // T20 은 진입일(D11) 행이 없어 h=5 채점이 MISSING 이 된다
    jdbc.update("DELETE FROM tb_stock_daily_price WHERE ticker = 'T20' AND trade_date = ?", D.get(11));
    AdvisorSyntheticData.refresh(jdbc);
    long a1 = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(5, 20), Map.of(5, PickDirection.LONG, 20, PickDirection.LONG));
    // D26 은 D+5 가 캘린더 밖이라 h=1 만 채점된다 — 결정 호라이즌 행이 없으니 "아직 채점 전" 이다
    long pending = insertAdvice(D.get(26), AdviceVariant.LIVE, List.of(3, 7), Map.of(3, PickDirection.LONG));
    long check1 = insertIntradayCheck(a1);
    pickNotes.insertAll(List.of(
        note(a1, check1, AdvisorSyntheticData.ticker(5), 0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.ON_TRACK),
        note(a1, check1, AdvisorSyntheticData.ticker(20), 0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.ON_TRACK)));
    long check2 = insertIntradayCheck(pending);
    pickNotes.insertAll(List.of(note(pending, check2, AdvisorSyntheticData.ticker(3), 0.01, kr.hvy.blog.modules.advisor.domain.code.PickNoteClass.ON_TRACK)
        .toBuilder().baseDate(D.get(26)).build()));

    AdvisorExecution execution = execution(D.getLast());
    scoreJob.scoreDue(execution);

    CandidateScoreRow t20Score = scoreWriter.candidateScores(a1).stream()
        .filter(r -> r.horizonDays() == 5 && r.ticker().equals(AdvisorSyntheticData.ticker(20))).findFirst().orElseThrow();
    assertThat(t20Score.status()).isEqualTo(ScoreStatus.MISSING);
    Map<String, kr.hvy.blog.modules.advisor.domain.model.PickNoteRow> byTicker = new java.util.HashMap<>();
    pickNotes.findByAdvice(a1).forEach(n -> byTicker.put(n.ticker(), n));
    assertThat(byTicker.get(AdvisorSyntheticData.ticker(5)).status()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.CONFIRMED);
    kr.hvy.blog.modules.advisor.domain.model.PickNoteRow missing = byTicker.get(AdvisorSyntheticData.ticker(20));
    assertThat(missing.status()).as("새 상태값 없이 OPEN 유지").isEqualTo(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.OPEN);
    assertThat(missing.finalExcess()).isNull();
    assertThat(missing.finalizedAt()).as("확정 시도 완료 표시").isNotNull();
    @SuppressWarnings("unchecked")
    Map<String, Object> meta = (Map<String, Object>) execution.metadata("scoring");
    assertThat(meta).containsEntry("notesFinalized", 2);
    assertThat(execution.failures()).isEmpty();

    assertThat(scoreWriter.candidateScores(pending)).extracting(CandidateScoreRow::horizonDays).containsOnly(1);
    assertThat(pickNotes.findByAdvice(pending).getFirst().finalizedAt()).as("결정 호라이즌 채점 전 노트는 건드리지 않는다").isNull();
    assertThat(pickNotes.findAdviceIdsWithOpenNotes()).as("보충 대상은 채점 전 판단만").containsExactly(pending);
    assertThat(pickNotes.countStaleOpen(D.getLast().plusDays(1))).as("결측 픽 노트는 OPEN 경보에서 빠진다").isEqualTo(1);
  }

  @Test
  @DisplayName("대응 차이 통계: 평균·se(표본 sd/√n)·t, n<2 면 se·t 없음, 빈 목록은 전부 null")
  void pairedDiffMath() {
    AdvisorKpiService.PairedDiff p = AdvisorKpiService.paired(List.of(0.01, 0.03, 0.02));
    assertThat(p.n()).isEqualTo(3);
    assertThat(p.meanDiff()).isCloseTo(0.02, within(1e-12));
    assertThat(p.seDiff()).isCloseTo(0.01 / Math.sqrt(3), within(1e-12));
    assertThat(p.t()).isCloseTo(0.02 / (0.01 / Math.sqrt(3)), within(1e-9));
    assertThat(AdvisorKpiService.paired(List.of(0.05))).isEqualTo(new AdvisorKpiService.PairedDiff(1, 0.05, null, null));
    assertThat(AdvisorKpiService.paired(List.of())).isEqualTo(new AdvisorKpiService.PairedDiff(0, null, null, null));
  }

  @Test
  @DisplayName("채팅 수시 판단(ADHOC)은 같은 기준일·LIVE 에 있어도 KPI·300 게이트·채점 대상에 섞이지 않는다 (chat-v2)")
  void adhocAdviceExcludedFromKpiAndGate() {
    long daily = insertAdvice(AdviceKind.DAILY, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(5, PickDirection.LONG, 30, PickDirection.LONG, 10, PickDirection.AVOID), null);
    scoring.score(adviceWriter.findById(daily).orElseThrow(), 5, ScoreStage.PROVISIONAL);
    AdvisorKpiService.VariantSummary before = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    int regimeBefore = kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls();
    List<AdvisorKpiService.CalibrationRow> calibrationBefore = kpi.calibration(D.getFirst(), D.getLast());

    long adhoc = insertAdvice(AdviceKind.ADHOC, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(1, PickDirection.LONG, 5, PickDirection.LONG, 10, PickDirection.LONG, 30, PickDirection.LONG), null);
    // 누군가 실수로 ADHOC 을 채점해도 KPI 는 DAILY 만 본다
    scoring.score(adviceWriter.findById(adhoc).orElseThrow(), 5, ScoreStage.PROVISIONAL);

    assertThat(adviceWriter.countLivePicks(AdviceKind.DAILY)).as("300 게이트").isEqualTo(3);
    assertThat(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, D.get(10))).map(AdviceHeader::adviceId).contains(daily);
    assertThat(adviceWriter.findLatest(AdviceKind.ADHOC, AdviceVariant.LIVE, D.get(10))).map(AdviceHeader::adviceId).contains(adhoc);
    AdvisorKpiService.VariantSummary after = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(after.advices()).isEqualTo(before.advices());
    assertThat(after.picks()).isEqualTo(before.picks());
    assertThat(after.meanExcess()).isEqualTo(before.meanExcess());
    assertThat(after.poolMeanExcess()).isEqualTo(before.poolMeanExcess());
    assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).isEqualTo(regimeBefore);
    assertThat(kpi.calibration(D.getFirst(), D.getLast())).isEqualTo(calibrationBefore);
    assertThat(scoreJob.unscored(5)).extracting(AdviceHeader::adviceId).doesNotContain(adhoc);
  }

  @Test
  @DisplayName("추세 전망 채점(h=20): 라벨이 안 바뀌면 BEYOND_20D 적중, WITHIN_5D 는 빗나감, 무효화는 QUIET·전환 없음이면 적중, NONE 은 MISSING, √h 밴드")
  void trendOutlookScoring() {
    // 합성 지수는 2500 상수·MA 성분 0, 종목은 전부 MA20 위라 breadth +1 → 두 시장 모두 SIDEWAYS 로 고정
    AdviceHeader advice = AdviceHeader.builder().adviceId(9L).runId(runId).baseDate(D.get(5)).adviceKind(AdviceKind.DAILY).variant(AdviceVariant.LIVE)
        .horizonDays(5).kospiDir(DirectionCall.UP).kosdaqDir(DirectionCall.UP).pUp(0.7)
        .trendKospi(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.SIDEWAYS).trendKosdaq(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.SIDEWAYS)
        .outlooks(List.of(
            new kr.hvy.blog.modules.advisor.domain.model.TrendOutlook("0001", kr.hvy.blog.modules.advisor.domain.code.TrendHorizon.BEYOND_20D, 0.70,
                kr.hvy.blog.modules.advisor.domain.code.InvalidationType.BELOW_MA20),
            new kr.hvy.blog.modules.advisor.domain.model.TrendOutlook("1001", kr.hvy.blog.modules.advisor.domain.code.TrendHorizon.WITHIN_5D, 0.60,
                kr.hvy.blog.modules.advisor.domain.code.InvalidationType.NONE)))
        .build();

    assertThat(scoring.trendScores(advice, 5, ScoreStage.PROVISIONAL)).as("결정 호라이즌 패스에서는 채점하지 않는다").isEmpty();
    List<CallScoreRow> rows = scoring.trendScores(advice, 20, ScoreStage.PROVISIONAL);
    assertThat(rows).hasSize(4);
    Map<String, CallScoreRow> byKey = new java.util.HashMap<>();
    rows.forEach(r -> byKey.put(r.subjectType() + ":" + r.subjectCode(), r));

    CallScoreRow kospi = byKey.get("TREND:0001");
    assertThat(kospi.status()).isEqualTo(ScoreStatus.SCORED);
    assertThat(kospi.predicted()).isEqualTo("BEYOND_20D");
    assertThat(kospi.actualDir()).isEqualTo("BEYOND_20D");
    assertThat(kospi.hit()).isTrue();
    assertThat(kospi.brier()).isCloseTo(Math.pow(0.70 - 1, 2), within(1e-9));
    assertThat(kospi.eventDate()).isNull();
    assertThat(kospi.baseValue()).isEqualTo(2500.0);
    assertThat(kospi.exitValue()).isEqualTo(2500.0);

    CallScoreRow kosdaq = byKey.get("TREND:1001");
    assertThat(kosdaq.hit()).isFalse();
    assertThat(kosdaq.brier()).isCloseTo(Math.pow(0.60, 2), within(1e-9));

    CallScoreRow inv = byKey.get("TREND_INV:0001");
    assertThat(inv.status()).isEqualTo(ScoreStatus.SCORED);
    assertThat(inv.predicted()).isEqualTo("BELOW_MA20");
    assertThat(inv.actualDir()).as("종가 == MA20 이라 하향 이탈 없음").isEqualTo("QUIET");
    assertThat(inv.hit()).as("전환도 발동도 없음 = 적중").isTrue();
    assertThat(byKey.get("TREND_INV:1001").status()).isEqualTo(ScoreStatus.MISSING);

    // 저장·재조회 (event_date 컬럼 왕복)
    long adviceId = insertAdvice(D.get(5), AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG));
    List<CallScoreRow> persisted = rows.stream().map(r -> r.toBuilder().adviceId(adviceId).build()).toList();
    scoreWriter.upsertCallScores(persisted);
    assertThat(scoreWriter.callScores(adviceId)).hasSize(4).extracting(CallScoreRow::subjectType)
        .containsExactly(CallSubject.TREND, CallSubject.TREND, CallSubject.TREND_INV, CallSubject.TREND_INV);
    AdviceHeader saved = adviceWriter.findById(adviceId).orElseThrow();
    assertThat(saved.trendKospi()).isNull();

    // INDEX 진단 채점의 σ 가 √h 로 커진다 (변동성 0 인 합성 데이터라 밴드는 0 이지만 :h 파라미터 SQL 이 실행되는지 확인)
    assertThat(scoring.indexScores(advice, 20, ScoreStage.PROVISIONAL)).as("지수 2 × (INDEX, INDEX_OPEN)").hasSize(4)
        .allMatch(r -> r.band() != null && r.band() == 0.0);
  }

  @Test
  @DisplayName("INDEX(기준일 종가 → 청산일 종가) 회귀 고정: INDEX_OPEN 병행 채점이 붙어도 값·순서가 그대로다")
  void indexRowsUnchanged() {
    withIndexPrices(() -> {
      AdviceHeader advice = adviceWriter.findById(insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG))).orElseThrow();
      double band = properties.getScoring().getBandSigma() * indexSigma(5);
      assertThat(band).as("밴드가 0 이 아니고 2% 보다 작아야 의미 있는 고정이다").isBetween(0.001, 0.019);

      List<CallScoreRow> rows = scoring.indexScores(advice, 5, ScoreStage.PROVISIONAL).stream().filter(r -> r.subjectType() == CallSubject.INDEX).toList();

      assertThat(rows).extracting(CallScoreRow::subjectCode).containsExactlyInAnyOrder("0001", "1001");
      CallScoreRow kospi = rows.stream().filter(r -> r.subjectCode().equals("0001")).findFirst().orElseThrow();
      assertThat(kospi.status()).isEqualTo(ScoreStatus.SCORED);
      assertThat(kospi.stage()).isEqualTo(ScoreStage.PROVISIONAL);
      assertThat(kospi.horizonDays()).isEqualTo(5);
      assertThat(kospi.predicted()).isEqualTo("UP");
      assertThat(kospi.pUp()).isEqualTo(0.7);
      assertThat(kospi.baseValue()).isEqualTo(100.0);
      assertThat(kospi.exitValue()).isEqualTo(102.0);
      assertThat(kospi.actualRet()).isCloseTo(0.02, within(1e-12));
      assertThat(kospi.benchRet()).isNull();
      assertThat(kospi.band()).isCloseTo(band, within(1e-12));
      assertThat(kospi.actualDir()).isEqualTo("UP");
      assertThat(kospi.hit()).isTrue();
      assertThat(kospi.brier()).isCloseTo(0.09, within(1e-12));
      assertThat(kospi.eventDate()).isNull();
    });
  }

  @Test
  @DisplayName("INDEX_OPEN: 기준 종가 100·진입 시가 104·청산 종가 102 → INDEX +2.00% / INDEX_OPEN −1.92%. 밴드는 같고 적중은 밴드에 따라 갈린다. h=1 은 시가 → 당일 종가")
  void indexOpenScoring() {
    withIndexPrices(() -> {
      AdviceHeader advice = adviceWriter.findById(insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG))).orElseThrow();
      List<CallScoreRow> rows = scoring.indexScores(advice, 5, ScoreStage.PROVISIONAL);
      assertThat(rows).extracting(CallScoreRow::subjectType)
          .containsExactly(CallSubject.INDEX, CallSubject.INDEX, CallSubject.INDEX_OPEN, CallSubject.INDEX_OPEN);
      CallScoreRow close = call(rows, CallSubject.INDEX, "0001");
      CallScoreRow open = call(rows, CallSubject.INDEX_OPEN, "0001");
      assertThat(close.actualRet()).isCloseTo(0.02, within(1e-12));
      assertThat(open.status()).isEqualTo(ScoreStatus.SCORED);
      assertThat(open.baseValue()).isEqualTo(104.0);
      assertThat(open.exitValue()).isEqualTo(102.0);
      assertThat(open.actualRet()).isCloseTo(102.0 / 104.0 - 1, within(1e-12)).isCloseTo(-0.01923, within(1e-5));
      assertThat(open.band()).isEqualTo(close.band());
      assertThat(open.predicted()).isEqualTo("UP");
      assertThat(open.pUp()).isEqualTo(0.7);
      // 밴드 < 1.92%: 방향이 반대로 갈린다 — 예측 UP 은 INDEX 만 적중, Brier 는 (0.7 − 0)²
      assertThat(close.hit()).isTrue();
      assertThat(open.actualDir()).isEqualTo("DOWN");
      assertThat(open.hit()).isFalse();
      assertThat(open.brier()).isCloseTo(0.49, within(1e-12));

      // 밴드 1.96% (1.92% 와 2.00% 사이): INDEX 는 UP, INDEX_OPEN 은 NEUTRAL — 예측이 UP 이냐 NEUTRAL 이냐에 따라 적중이 서로 뒤집힌다
      properties.getScoring().setBandSigma(0.0196 / indexSigma(5));
      List<CallScoreRow> up = scoring.indexScores(advice, 5, ScoreStage.PROVISIONAL);
      assertThat(call(up, CallSubject.INDEX, "0001").hit()).isTrue();
      assertThat(call(up, CallSubject.INDEX_OPEN, "0001").actualDir()).isEqualTo("NEUTRAL");
      assertThat(call(up, CallSubject.INDEX_OPEN, "0001").hit()).isFalse();
      List<CallScoreRow> neutral = scoring.indexScores(advice.toBuilder().kospiDir(DirectionCall.NEUTRAL).build(), 5, ScoreStage.PROVISIONAL);
      assertThat(call(neutral, CallSubject.INDEX, "0001").hit()).isFalse();
      assertThat(call(neutral, CallSubject.INDEX_OPEN, "0001").hit()).isTrue();
      assertThat(call(neutral, CallSubject.INDEX_OPEN, "0001").brier()).isCloseTo(0.25, within(1e-12));

      // h=1: 진입일 = 청산일 — 시가 104 → 당일 종가 103
      List<CallScoreRow> h1 = scoring.indexScores(advice, 1, ScoreStage.PROVISIONAL);
      assertThat(call(h1, CallSubject.INDEX, "0001").actualRet()).isCloseTo(0.03, within(1e-12));
      assertThat(call(h1, CallSubject.INDEX_OPEN, "0001").actualRet()).isCloseTo(103.0 / 104.0 - 1, within(1e-12));

      // 예측이 없으면 두 종류 모두 없다 — 전부 없으면 빈 목록, KOSDAQ 만 없으면 KOSPI 2행
      assertThat(scoring.indexScores(advice.toBuilder().kospiDir(null).kosdaqDir(null).build(), 5, ScoreStage.PROVISIONAL)).isEmpty();
      assertThat(scoring.indexScores(advice.toBuilder().kosdaqDir(null).build(), 5, ScoreStage.PROVISIONAL)).hasSize(2)
          .allMatch(r -> r.subjectCode().equals("0001"));
    });
  }

  @Test
  @DisplayName("INDEX_OPEN MISSING: 진입일 시가가 0 이거나 진입일 행이 없으면 INDEX_OPEN 만 MISSING, 청산 종가가 없으면 둘 다 MISSING (예측·pUp·밴드는 채운다)")
  void indexOpenMissing() {
    withIndexPrices(() -> {
      AdviceHeader advice = adviceWriter.findById(insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG))).orElseThrow();
      // 캘린더가 0001 일봉에서 나오므로 0001 은 시가 0, 1001 은 행 없음으로 결측을 만든다
      jdbc.update("UPDATE tb_stock_index_daily SET open_price = 0 WHERE index_code = '0001' AND trade_date = ?", D.get(11));
      jdbc.update("DELETE FROM tb_stock_index_daily WHERE index_code = '1001' AND trade_date = ?", D.get(11));
      List<CallScoreRow> rows = scoring.indexScores(advice, 5, ScoreStage.PROVISIONAL);
      assertThat(rows).hasSize(4);
      for (String code : List.of("0001", "1001")) {
        assertThat(call(rows, CallSubject.INDEX, code).status()).isEqualTo(ScoreStatus.SCORED);
        assertMissing(call(rows, CallSubject.INDEX_OPEN, code));
      }

      jdbc.update("DELETE FROM tb_stock_index_daily WHERE index_code = '1001' AND trade_date = ?", D.get(15));
      List<CallScoreRow> noExit = scoring.indexScores(advice, 5, ScoreStage.PROVISIONAL);
      assertMissing(call(noExit, CallSubject.INDEX, "1001"));
      assertMissing(call(noExit, CallSubject.INDEX_OPEN, "1001"));
    });
  }

  @Test
  @DisplayName("저장: 지수 2 × (INDEX, INDEX_OPEN) = 4행, 재채점해도 행 수·값이 같고(멱등) 단계만 바뀐다. 국면 KPI·미채점 탐색은 INDEX_OPEN 에 영향받지 않는다")
  void indexOpenPersistedIdempotently() {
    withIndexPrices(() -> {
      long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5), Map.of(5, PickDirection.LONG));
      AdviceHeader advice = adviceWriter.findById(adviceId).orElseThrow();
      scoring.score(advice, 5, ScoreStage.PROVISIONAL).orElseThrow();
      List<CallScoreRow> first = indexCalls(adviceId);
      assertThat(first).hasSize(4);
      assertThat(first.stream().filter(r -> r.subjectType() == CallSubject.INDEX_OPEN)).hasSize(2);
      assertThat(call(first, CallSubject.INDEX_OPEN, "0001").actualRet()).isCloseTo(102.0 / 104.0 - 1, within(1e-12));

      scoring.score(advice, 5, ScoreStage.PROVISIONAL).orElseThrow();
      assertThat(indexCalls(adviceId)).isEqualTo(first);
      scoring.score(advice, 5, ScoreStage.CONFIRMED).orElseThrow();
      assertThat(indexCalls(adviceId)).isEqualTo(first.stream().map(r -> r.toBuilder().stage(ScoreStage.CONFIRMED).build()).toList());

      assertThat(kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).as("INDEX 만 센다").isEqualTo(2);
      assertThat(scoreJob.unscored(5)).isEmpty();
    });
  }

  @Test
  @DisplayName("통합: 채점이 저장한 INDEX_OPEN 행을 regimeSummary.openBasis 가 읽는다 — 시가 누락은 missing 으로 세고 INDEX 요약은 그대로다")
  void indexOpenFlowsIntoOpenBasis() {
    withIndexPrices(() -> {
      jdbc.update("UPDATE tb_stock_index_daily SET open_price = 0 WHERE index_code = '1001' AND trade_date = ?", D.get(11));
      long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1, 5), Map.of(5, PickDirection.LONG));
      scoring.score(adviceWriter.findById(adviceId).orElseThrow(), 5, ScoreStage.PROVISIONAL).orElseThrow();

      AdvisorKpiService.RegimeSummary summary = kpi.regimeSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());

      // INDEX: 두 지수 모두 100 → 102 로 UP 적중, Brier (0.7 − 1)²
      assertThat(summary.calls()).isEqualTo(2);
      assertThat(summary.hitRate()).isCloseTo(1.0, within(1e-9));
      assertThat(summary.meanBrier()).isCloseTo(0.09, within(1e-9));
      // INDEX_OPEN: 0001 은 104 → 102 로 DOWN 이라 빗나감, Brier (0.7 − 0)². 1001 은 시가 0 이라 MISSING
      assertThat(summary.openBasis().calls()).isEqualTo(1);
      assertThat(summary.openBasis().missing()).isEqualTo(1);
      assertThat(summary.openBasis().hitRate()).isCloseTo(0.0, within(1e-9));
      assertThat(summary.openBasis().meanBrier()).isCloseTo(0.49, within(1e-9));
      assertThat(summary.openBasis().brierSkill()).isCloseTo(1 - 0.49 / 0.25, within(1e-9));
    });
  }

  /** 예측·pUp·밴드만 있고 실현값이 없는 MISSING 행인지 확인한다 */
  private static void assertMissing(CallScoreRow row) {
    assertThat(row.status()).isEqualTo(ScoreStatus.MISSING);
    assertThat(row.predicted()).isEqualTo("UP");
    assertThat(row.pUp()).isEqualTo(0.7);
    assertThat(row.band()).isNotNull();
    assertThat(row.exitValue()).isNull();
    assertThat(row.actualRet()).isNull();
    assertThat(row.actualDir()).isNull();
    assertThat(row.hit()).isNull();
    assertThat(row.brier()).isNull();
  }

  private static CallScoreRow call(List<CallScoreRow> rows, CallSubject subject, String code) {
    return rows.stream().filter(r -> r.subjectType() == subject && r.subjectCode().equals(code)).findFirst().orElseThrow();
  }

  /** 저장된 지수 방향 콜(INDEX·INDEX_OPEN) */
  private List<CallScoreRow> indexCalls(long adviceId) {
    return scoreWriter.callScores(adviceId).stream()
        .filter(r -> r.subjectType() == CallSubject.INDEX || r.subjectType() == CallSubject.INDEX_OPEN).toList();
  }

  /** D10 기준 KOSPI σ_1d × √h (채점 SQL 과 같은 표본) */
  private double indexSigma(int h) {
    return jdbc.queryForObject("SELECT STDDEV_SAMP(ret_1d) FROM (SELECT ret_1d FROM mv_stock_index_metric WHERE index_code = '0001' AND trade_date <= ? "
        + "ORDER BY trade_date DESC LIMIT ?) s", Double.class, D.get(10), properties.getScoring().getSigmaLookbackDays()) * Math.sqrt(h);
  }

  /**
   * 두 지수의 일봉을 갭이 있는 값으로 바꾸고 본문을 실행한 뒤 원복한다: D0~D10 종가는 100·100.5 교대(D10 = 100, σ &gt; 0), D11 시가 104·종가 103, D15 종가 102.
   */
  private void withIndexPrices(Runnable body) {
    jdbc.execute("DROP TABLE IF EXISTS tmp_index_backup");
    jdbc.execute("CREATE TABLE tmp_index_backup AS SELECT * FROM tb_stock_index_daily WHERE index_code IN ('0001', '1001')");
    try {
      for (int k = 0; k <= 10; k++) {
        double close = k % 2 == 0 ? 100 : 100.5;
        jdbc.update("UPDATE tb_stock_index_daily SET open_price = ?, close_price = ? WHERE index_code IN ('0001', '1001') AND trade_date = ?", close, close, D.get(k));
      }
      jdbc.update("UPDATE tb_stock_index_daily SET open_price = 104, close_price = 103 WHERE index_code IN ('0001', '1001') AND trade_date = ?", D.get(11));
      jdbc.update("UPDATE tb_stock_index_daily SET close_price = 102 WHERE index_code IN ('0001', '1001') AND trade_date = ?", D.get(15));
      AdvisorSyntheticData.refresh(jdbc);
      body.run();
    } finally {
      jdbc.update("DELETE FROM tb_stock_index_daily WHERE index_code IN ('0001', '1001')");
      jdbc.update("INSERT INTO tb_stock_index_daily SELECT * FROM tmp_index_backup");
      jdbc.execute("DROP TABLE tmp_index_backup");
      AdvisorSyntheticData.refresh(jdbc);
    }
  }

  @Test
  @DisplayName("아침 점검 채점(h=1): 예상 갭 부호가 D+1 시가 갭(합성 0)과 어긋나면 빗나감, HOLD 는 |갭|<임계 적중, 예상 갭 없음은 MISSING, 점검 없는 판단은 빈 목록")
  void morningScoring() {
    long adviceId = insertAdvice(D.get(10), AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG));
    AdviceHeader advice = adviceWriter.findById(adviceId).orElseThrow();
    assertThat(scoring.morningScores(advice, 1, ScoreStage.PROVISIONAL)).as("점검 행 없음").isEmpty();

    Map<String, Object> detail = Map.of("index", Map.of(
        "0001", Map.of("symbol", "SPX", "beta", 0.6, "usR1", 0.02, "gapEst", 0.012, "threshold", 0.01, "sigma", 0.01, "sigmaBasis", "GAP", "predicted", "UP", "verdict", "REINFORCE"),
        "1001", new java.util.HashMap<>(Map.of("symbol", "COMP", "threshold", 0.01, "verdict", "HOLD"))));
    long checkId = morningChecks.insert(kr.hvy.blog.modules.advisor.domain.model.MorningCheckRow.builder().adviceId(adviceId).runId(runId)
        .baseDate(D.get(10)).usDate(D.get(10)).gapKospi(0.012).verdict(kr.hvy.blog.modules.advisor.domain.code.MorningVerdict.REINFORCE).detailJson(detail).build());
    assertThat(checkId).isPositive();
    assertThat(morningChecks.findByAdvice(adviceId)).isPresent();
    assertThat(morningChecks.findByAdvice(adviceId).get().detailJson()).containsKey("index");

    assertThat(scoring.morningScores(advice, 5, ScoreStage.PROVISIONAL)).as("h=1 패스에서만").isEmpty();
    List<CallScoreRow> rows = scoring.morningScores(advice, 1, ScoreStage.PROVISIONAL);
    assertThat(rows).hasSize(2).allMatch(r -> r.subjectType() == CallSubject.MORNING);
    CallScoreRow kospi = rows.stream().filter(r -> r.subjectCode().equals("0001")).findFirst().orElseThrow();
    assertThat(kospi.status()).isEqualTo(ScoreStatus.SCORED);
    assertThat(kospi.predicted()).isEqualTo("REINFORCE");
    assertThat(kospi.actualRet()).as("합성 지수는 시가=종가라 갭 0").isEqualTo(0.0);
    assertThat(kospi.actualDir()).isEqualTo("NEUTRAL");
    assertThat(kospi.hit()).as("+갭 예상인데 갭 0 → 부호 불일치").isFalse();
    assertThat(kospi.band()).isEqualTo(0.01);
    CallScoreRow kosdaq = rows.stream().filter(r -> r.subjectCode().equals("1001")).findFirst().orElseThrow();
    assertThat(kosdaq.status()).as("예상 갭 없음").isEqualTo(ScoreStatus.MISSING);

    // HOLD 는 |실제 갭| < 임계가 적중
    jdbc.update("UPDATE tb_advisor_morning_check SET detail_json = jsonb_set(detail_json, '{index,0001,verdict}', '\"HOLD\"') WHERE check_id = ?", checkId);
    CallScoreRow hold = scoring.morningScores(advice, 1, ScoreStage.PROVISIONAL).stream().filter(r -> r.subjectCode().equals("0001")).findFirst().orElseThrow();
    assertThat(hold.hit()).isTrue();

    scoreWriter.upsertCallScores(rows);
    assertThat(kpi.morningSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).calls()).isEqualTo(1);
    assertThat(kpi.morningSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast()).byBasis())
        .extracting(AdvisorKpiService.MorningBasisRow::basis, AdvisorKpiService.MorningBasisRow::calls).containsExactly(org.assertj.core.groups.Tuple.tuple("GAP", 1));

    // 2026-10-16: sigmaBasis 키가 없는 옛 행은 CLOSE, sigmaBasis 는 있는데 sigma 가 없으면(고정 임계 0.5%) FALLBACK 으로 따로 센다
    scoreMorning(D.get(11), Map.of("symbol", "SPX", "gapEst", 0.012, "threshold", 0.04, "predicted", "UP", "verdict", "REINFORCE"));
    scoreMorning(D.get(12), Map.of("symbol", "SPX", "gapEst", 0.012, "threshold", 0.005, "sigmaBasis", "GAP", "predicted", "UP", "verdict", "REINFORCE"));
    AdvisorKpiService.MorningSummary summary = kpi.morningSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(summary.calls()).isEqualTo(3);
    assertThat(summary.byBasis()).extracting(AdvisorKpiService.MorningBasisRow::basis).containsExactly("CLOSE", "FALLBACK", "GAP");
    assertThat(summary.byBasis().getFirst().meanThreshold()).as("CLOSE 행의 임계").isEqualTo(0.04);
  }

  /** 기준일 date 에 LIVE 판단 1건 + KOSPI(0001) 아침 점검 detail 1행을 넣고 h=1 콜을 채점·저장한다 */
  private void scoreMorning(LocalDate date, Map<String, Object> kospiDetail) {
    long id = insertAdvice(date, AdviceVariant.LIVE, List.of(1), Map.of(1, PickDirection.LONG));
    morningChecks.insert(kr.hvy.blog.modules.advisor.domain.model.MorningCheckRow.builder().adviceId(id).runId(runId).baseDate(date).usDate(date)
        .gapKospi(0.012).verdict(kr.hvy.blog.modules.advisor.domain.code.MorningVerdict.REINFORCE).detailJson(Map.of("index", Map.of("0001", kospiDetail))).build());
    scoreWriter.upsertCallScores(scoring.morningScores(adviceWriter.findById(id).orElseThrow(), 1, ScoreStage.PROVISIONAL));
  }

  @Test
  @DisplayName("advice-v2 헤더 컬럼(규칙 추세·전망·관측 기준일·적용 구간)이 JSONB 로 왕복한다")
  void headerRoundTripsTrendColumns() {
    kr.hvy.blog.modules.advisor.domain.model.MarketTrend trend = AdvicePromptBuilderTest.trend();
    AdviceHeader header = AdviceHeader.builder().runId(runId).baseDate(D.get(3)).adviceKind(AdviceKind.DAILY).variant(AdviceVariant.LIVE).horizonDays(5)
        .regimeCode(MarketRegimeCode.NEUTRAL).kospiDir(DirectionCall.NEUTRAL).kosdaqDir(DirectionCall.NEUTRAL).pUp(0.55)
        .trendKospi(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BULL).trendKosdaq(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BEAR)
        .trends(List.of(trend))
        .outlooks(List.of(new kr.hvy.blog.modules.advisor.domain.model.TrendOutlook("0001", kr.hvy.blog.modules.advisor.domain.code.TrendHorizon.ABOUT_20D, 0.65,
            kr.hvy.blog.modules.advisor.domain.code.InvalidationType.BELOW_MA60)))
        .dataAsOf(Map.of("domestic", D.get(3).toString(), "globalAgeTradingDays", 1, "flowProvisional", true))
        .entryDate(D.get(4)).exitDate(D.get(8)).newsIds(List.of("N1", "N2")).dataQuality(DataQuality.OK).promptVersion("advice-v2").model("m").build();

    assertThat(adviceWriter.firstNewsAdviceDate(AdviceKind.DAILY)).isEmpty();
    long id = adviceWriter.insertHeader(header);
    AdviceHeader saved = adviceWriter.findById(id).orElseThrow();
    assertThat(saved.newsIds()).containsExactly("N1", "N2");
    assertThat(adviceWriter.firstNewsAdviceDate(AdviceKind.DAILY)).contains(D.get(3));
    adviceWriter.insertCandidates(id, List.of(CandidateRow.builder().ticker(AdvisorSyntheticData.ticker(1)).quantRank(1).quantScore(0.5).stockName("종목1")
        .marketType("KOSDAQ").benchIndexCode("1001").sectorCode("S1").signals(Map.of()).features(Map.of()).appliedLessonIds(List.of()).build()));
    adviceWriter.insertPicks(id, List.of(PickRow.builder().ticker(AdvisorSyntheticData.ticker(1)).pickRank(1).direction(PickDirection.LONG).conviction(0.7)
        .citedNews(List.of("N2")).build()));
    assertThat(adviceWriter.picks(id).getFirst().citedNews()).containsExactly("N2");

    assertThat(saved.trendKospi()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BULL);
    assertThat(saved.trendKosdaq()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BEAR);
    assertThat(saved.trends()).hasSize(1);
    assertThat(saved.trends().getFirst()).isEqualTo(trend);
    assertThat(saved.outlooks()).containsExactlyElementsOf(header.outlooks());
    assertThat(saved.dataAsOf()).containsEntry("domestic", D.get(3).toString()).containsEntry("globalAgeTradingDays", 1).containsEntry("flowProvisional", true);
    assertThat(saved.entryDate()).isEqualTo(D.get(4));
    assertThat(saved.exitDate()).isEqualTo(D.get(8));
    assertThat(saved.trendOf("1001")).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode.BEAR);
    assertThat(saved.outlookOf("0001").invalidation()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.InvalidationType.BELOW_MA60);
  }

  @Test
  @DisplayName("매수 전용: 관망(0픽) 판단도 후보가 채점되고, KPI 는 그날 후보군을 부가가치 기준선에서 빼 abstainDays·abstainPoolMeanExcess 로 따로 낸다. "
      + "대응 비교는 한쪽만 관망이면 그쪽 초과를 0(현금)으로 둔다")
  void abstainDaysKpiAndCashPairs() {
    // D10: 저녁 T05·T30 매수 → 아침 전부 DROP(관망). D11: 저녁 관망(후보 T03·T07) → 아침 T03 ADD
    long daily10 = insertAdvice(AdviceKind.DAILY, D.get(10), AdviceVariant.LIVE, List.of(1, 5, 10, 30),
        Map.of(5, PickDirection.LONG, 30, PickDirection.LONG), null);
    long daily11 = insertAdvice(AdviceKind.DAILY, D.get(11), AdviceVariant.LIVE, List.of(3, 7), Map.of(), null);
    scoreJob.scoreDue(execution(D.getLast()));
    assertThat(scoreWriter.candidateScores(daily11)).as("관망 판단도 후보군은 채점된다(관망이 맞았는지의 근거)").isNotEmpty();

    Map<String, Double> excess = new java.util.HashMap<>();
    for (long id : List.of(daily10, daily11)) {
      scoreWriter.candidateScores(id).stream().filter(r -> r.horizonDays() == 5).forEach(r -> excess.put(r.ticker(), r.excessRet()));
    }
    double t05 = excess.get(AdvisorSyntheticData.ticker(5));
    double t30 = excess.get(AdvisorSyntheticData.ticker(30));
    double pool10 = List.of(1, 5, 10, 30).stream().mapToDouble(i -> excess.get(AdvisorSyntheticData.ticker(i))).average().orElseThrow();
    double pool11 = List.of(3, 7).stream().mapToDouble(i -> excess.get(AdvisorSyntheticData.ticker(i))).average().orElseThrow();

    AdvisorKpiService.VariantSummary live = kpi.variantSummary(AdviceVariant.LIVE, D.getFirst(), D.getLast());
    assertThat(live.picks()).isEqualTo(2);
    assertThat(live.poolMeanExcess()).as("픽이 있는 D10 후보군만 — 관망일 D11 후보군은 섞지 않는다").isCloseTo(pool10, within(1e-12));
    assertThat(live.valueAdd()).isCloseTo((t05 + t30) / 2 - pool10, within(1e-12));
    assertThat(live.abstainDays()).isEqualTo(1);
    assertThat(live.abstainPoolMeanExcess()).isCloseTo(pool11, within(1e-12));
    assertThat(kpi.variantSummary(AdviceVariant.QUANT_TOPN, D.getFirst(), D.getLast()).abstainDays()).as("판단이 없으면 0").isZero();

    insertMorning(D.get(10), daily10, List.of(1, 5, 10, 30), List.of(), false);
    insertMorning(D.get(11), daily11, List.of(3, 7),
        List.of(PickRow.builder().ticker(AdvisorSyntheticData.ticker(3)).pickRank(1).direction(PickDirection.LONG).conviction(0.6)
            .action(kr.hvy.blog.modules.advisor.domain.code.PickAction.ADD).actionReason("추가").build()), true);
    scoreJob.scoreDue(execution(D.getLast()));

    AdvisorKpiService.MorningVsDaily pair = kpi.morningVsDaily(D.getFirst(), D.getLast());
    assertThat(pair.pairs()).extracting(AdvisorKpiService.MorningPair::baseDate).containsExactly(D.get(10), D.get(11));
    AdvisorKpiService.MorningPair allDrop = pair.pairs().getFirst();
    assertThat(allDrop.morningMean()).as("아침 관망 = 현금 0").isZero();
    assertThat(allDrop.morningPicks()).isZero();
    assertThat(allDrop.diff()).isCloseTo(-(t05 + t30) / 2, within(1e-12));
    AdvisorKpiService.MorningPair addOnly = pair.pairs().get(1);
    assertThat(addOnly.dailyMean()).as("저녁 관망 = 현금 0").isZero();
    assertThat(addOnly.diff()).isCloseTo(excess.get(AdvisorSyntheticData.ticker(3)), within(1e-12));
    assertThat(pair.triggered().n()).isEqualTo(1);
  }

  @Test
  @DisplayName("대응 비교: 양쪽 다 관망인 날, LONG 픽이 있는데 아직 채점되지 않은 쪽이 있는 날은 짝에서 빠진다")
  void pairsSkipBothAbstainAndUnscored() {
    long daily10 = insertAdvice(AdviceKind.DAILY, D.get(10), AdviceVariant.LIVE, List.of(1, 5), Map.of(), null);
    insertMorning(D.get(10), daily10, List.of(1, 5), List.of(), false);
    // D26 은 청산일(D+5)이 캘린더 밖이라 채점되지 않는다 — 저녁 매수·아침 관망이어도 짝이 성립하지 않는다
    long daily26 = insertAdvice(AdviceKind.DAILY, D.get(26), AdviceVariant.LIVE, List.of(3, 7), Map.of(3, PickDirection.LONG), null);
    insertMorning(D.get(26), daily26, List.of(3, 7), List.of(), false);
    scoreJob.scoreDue(execution(D.getLast()));

    assertThat(kpi.morningVsDaily(D.getFirst(), D.getLast()).pairs()).isEmpty();
  }

  private long insertAdvice(LocalDate baseDate, AdviceVariant variant, List<Integer> candidateIdx, Map<Integer, PickDirection> picks) {
    return insertAdvice(AdviceKind.DAILY, baseDate, variant, candidateIdx, picks, null);
  }

  /**
   * 종류·메모리 요약을 지정해 헤더·후보·픽을 저장한다 (kind 안전화 픽스처용).
   */
  private long insertAdvice(AdviceKind kind, LocalDate baseDate, AdviceVariant variant, List<Integer> candidateIdx, Map<Integer, PickDirection> picks,
      Map<String, Object> memoryJson) {
    AdviceHeader header = AdviceHeader.builder().runId(runId).baseDate(baseDate).adviceKind(kind).variant(variant).horizonDays(5)
        .regimeCode(MarketRegimeCode.RISK_ON).kospiDir(DirectionCall.UP).kosdaqDir(DirectionCall.UP).pUp(0.7)
        .leadingSectors(List.of(new SectorCall("S1", "섹터1", "r"))).dataQuality(DataQuality.OK).promptVersion("advice-v1").model("m")
        .memoryJson(memoryJson).build();
    long id = adviceWriter.insertHeader(header);
    List<CandidateRow> candidates = candidateIdx.stream().map(i -> CandidateRow.builder().ticker(AdvisorSyntheticData.ticker(i)).quantRank(1)
        .quantScore(0.5).stockName("종목" + i).marketType(i % 2 == 0 ? "KOSPI" : "KOSDAQ").benchIndexCode(i % 2 == 0 ? "0001" : "1001")
        .sectorCode("S" + (i % 4)).signals(Map.of()).features(Map.of()).appliedLessonIds(List.of()).build()).toList();
    adviceWriter.insertCandidates(id, candidates);
    List<PickRow> pickRows = new java.util.ArrayList<>();
    int rank = 1;
    for (Map.Entry<Integer, PickDirection> e : picks.entrySet()) {
      pickRows.add(PickRow.builder().ticker(AdvisorSyntheticData.ticker(e.getKey())).pickRank(rank++).direction(e.getValue()).conviction(0.7).build());
    }
    adviceWriter.insertPicks(id, pickRows);
    return id;
  }

  /**
   * 아침 재판정 픽스처: 저녁과 같은 기준일·창, parent·diff_json(triggers.any)·픽 action 을 채운다. 국면 필드는 비운다(MorningAdviseJob 과 같게).
   */
  private long insertMorning(LocalDate baseDate, long parentId, List<Integer> candidateIdx, List<PickRow> picks, boolean triggered) {
    AdviceHeader header = AdviceHeader.builder().runId(runId).baseDate(baseDate).adviceKind(AdviceKind.MORNING).variant(AdviceVariant.LIVE).horizonDays(5)
        .dataQuality(DataQuality.OK).promptVersion(PromptResources.MORNING_VERSION).model("m").parentAdviceId(parentId)
        .diffJson(Map.of("triggers", Map.of("any", triggered))).build();
    long id = adviceWriter.insertHeader(header);
    adviceWriter.insertCandidates(id, candidateIdx.stream().map(i -> CandidateRow.builder().ticker(AdvisorSyntheticData.ticker(i)).quantRank(1)
        .quantScore(0.5).stockName("종목" + i).marketType(i % 2 == 0 ? "KOSPI" : "KOSDAQ").benchIndexCode(i % 2 == 0 ? "0001" : "1001")
        .sectorCode("S" + (i % 4)).signals(Map.of()).features(Map.of()).appliedLessonIds(List.of()).build()).toList());
    adviceWriter.insertPicks(id, picks);
    return id;
  }

  private AdvisorExecution execution(LocalDate baseDate) {
    AdvisorRun run = AdvisorRun.builder().runId(runId).jobType(AdvisorJobType.SCORE).triggerType(AdvisorTriggerType.API).baseDate(baseDate).build();
    return new AdvisorExecution(run, baseDate, properties);
  }

  /** 판단 1건에 12:00 점검 행을 하나 만든다 (노트 FK 용) */
  private long insertIntradayCheck(long adviceId) {
    return intradayChecks.insert(kr.hvy.blog.modules.advisor.domain.model.IntradayCheckRow.builder().adviceId(adviceId).runId(runId)
        .checkedAt(java.time.Instant.parse("2026-08-18T03:00:00Z")).indexJson(Map.of()).pickJson(List.of()).agreementRatio(0.5)
        .verdict(kr.hvy.blog.modules.advisor.domain.code.IntradayVerdict.MIXED).comment("c").build());
  }

  private kr.hvy.blog.modules.advisor.domain.model.PickNoteRow note(long adviceId, long checkId, String ticker, double excess,
      kr.hvy.blog.modules.advisor.domain.code.PickNoteClass cls) {
    return kr.hvy.blog.modules.advisor.domain.model.PickNoteRow.builder().adviceId(adviceId).checkId(checkId).ticker(ticker).baseDate(D.get(10))
        .notedAt(java.time.Instant.parse("2026-08-18T03:00:00Z")).direction(PickDirection.LONG).conviction(0.7).excessRate(excess).zScore(excess * 100)
        .noteClass(cls).tags(Map.of("excessBasis", "OPEN", "offHours", false)).status(kr.hvy.blog.modules.advisor.domain.code.PickNoteStatus.OPEN).runId(runId).build();
  }

  /** 동일가중 벤치용 추가 구성 종목: 마스터·지표·섹터 행이 없어 유니버스·breadth·섹터 MV·IC 에는 보이지 않고 이력·가격만으로 벤치에 잡힌다 */
  private static String eqTicker(int j) {
    return String.format("Q%03d", j);
  }

  /** 추가 구성 종목 j 의 청산일 종가 (96.0 + 0.1·j, NUMERIC(18,2) 에 정확히 들어가는 값) */
  private static double eqExitClose(int j) {
    return (960 + j) / 10.0;
  }

  /**
   * D10 기준 h=5(D11 시가 → D15 종가) 구성 종목 수익률 손계산: 합성 14개(시가=종가) + Q000~Q084(시가 100, Q010 은 배당 2/101 가산) + Q902(청산가 인자).
   */
  private static List<Double> eqReturns(double q902Exit) {
    List<Double> rets = new java.util.ArrayList<>();
    for (int i = 0; i < AdvisorSyntheticData.TICKERS; i++) {
      if (AdvisorSyntheticData.kospi200(i)) {
        rets.add(AdvisorSyntheticData.close(i, 15) / AdvisorSyntheticData.close(i, 11) - 1);
      }
    }
    for (int j = 0; j < 85; j++) {
      rets.add(eqExitClose(j) / 100.0 - 1 + (j == 10 ? 2.0 / 101.0 : 0));
    }
    rets.add(q902Exit / 100.0 - 1);
    return rets;
  }

  /** percentile_cont(0.5) 와 같은 중앙값: 짝수 개면 가운데 두 값의 평균 */
  private static double median(List<Double> values) {
    List<Double> sorted = values.stream().sorted().toList();
    int n = sorted.size();
    return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
  }

  /** 마스터 SCD2 이력 1행([validFrom, validTo) 반열림) */
  private void insertEqHistory(String ticker, LocalDate validFrom, LocalDate validTo, boolean kospi200) {
    jdbc.update("INSERT INTO tb_stock_master_history (ticker, valid_from, valid_to, stock_name, market_type, security_group, is_kospi200, is_krx300, is_suspended, "
        + "is_administrative, is_active, snapshot_hash) VALUES (?, ?, ?, ?, 'KOSPI', 'ST', ?, FALSE, FALSE, FALSE, TRUE, 'h')", ticker, validFrom, validTo, ticker, kospi200);
  }

  /** 원주가 일봉 1행 (시가·종가 지정, 고가·저가는 종가) */
  private void insertEqPrice(String ticker, LocalDate date, double open, double close) {
    java.math.BigDecimal o = java.math.BigDecimal.valueOf(open);
    java.math.BigDecimal c = java.math.BigDecimal.valueOf(close);
    jdbc.update("INSERT INTO tb_stock_daily_price (ticker, trade_date, open_price, high_price, low_price, close_price, volume, trading_value, change_rate) "
        + "VALUES (?, ?, ?, ?, ?, ?, 1000, 2000000000, 0.5)", ticker, date, o, c, c, c);
  }

  /** 추가 구성 종목(Q*) 이력·가격 정리 — 다른 테스트의 합성 데이터에 섞이지 않게 setUp·finally 에서 지운다 */
  private void clearEqMembers() {
    jdbc.update("DELETE FROM tb_stock_master_history WHERE ticker LIKE 'Q%'");
    jdbc.update("DELETE FROM tb_stock_daily_price WHERE ticker LIKE 'Q%'");
  }

  private List<CandidateScoreRow> scoresAt(long adviceId, int h) {
    return scoreWriter.candidateScores(adviceId).stream().filter(r -> r.horizonDays() == h).toList();
  }

  private static CandidateScoreRow byTicker(List<CandidateScoreRow> rows, int i) {
    return rows.stream().filter(r -> r.ticker().equals(AdvisorSyntheticData.ticker(i))).findFirst().orElseThrow();
  }

  private void restore(int i, int k) {
    LocalDate d = D.get(k);
    String t = AdvisorSyntheticData.ticker(i);
    Integer price = jdbc.queryForObject("SELECT COUNT(*) FROM tb_stock_daily_price WHERE ticker = ? AND trade_date = ?", Integer.class, t, d);
    if (price == 0) {
      AdvisorSyntheticData.insertPrice(jdbc, t, d, AdvisorSyntheticData.close(i, k));
    }
    Integer metric = jdbc.queryForObject("SELECT COUNT(*) FROM tb_stock_daily_metric WHERE ticker = ? AND trade_date = ?", Integer.class, t, d);
    if (metric == 0) {
      jdbc.update("INSERT INTO tb_stock_daily_metric (ticker, trade_date, adj_close, ret_1d, ret_20d, ma_60, tv_avg_5d, tv_avg_60d) VALUES (?, ?, ?, 0, ?, 90, 2e9, 2e9)",
          t, d, AdvisorSyntheticData.close(i, k), i / 40.0);
    }
  }
}
