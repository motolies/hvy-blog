package kr.hvy.blog.modules.advisor.repository.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.CallSubject;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.IntradayVerdict;
import kr.hvy.blog.modules.advisor.domain.code.LessonScope;
import kr.hvy.blog.modules.advisor.domain.code.LessonStatus;
import kr.hvy.blog.modules.advisor.domain.code.MarketRegimeCode;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStage;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStatus;
import kr.hvy.blog.modules.advisor.domain.code.WeightSetSource;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CallScoreRow;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.CandidateScoreRow;
import kr.hvy.blog.modules.advisor.domain.model.CitedFeature;
import kr.hvy.blog.modules.advisor.domain.model.IntradayCheckRow;
import kr.hvy.blog.modules.advisor.domain.model.LessonRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.domain.model.SectorCall;
import kr.hvy.blog.modules.advisor.domain.model.SignalIcRow;
import kr.hvy.blog.modules.advisor.domain.model.SignalValue;
import kr.hvy.blog.modules.advisor.domain.model.SignalWeightRow;
import kr.hvy.blog.modules.advisor.domain.model.WeightSet;
import kr.hvy.blog.modules.stock.repository.jdbc.BatchUpsertSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 실제 PostgreSQL 로 검증하는 advisor 스키마·writer 테스트 (Spring 컨텍스트 미사용).
 * <p>
 * stock 스키마·파생 뷰 위에 advisor 스키마와 시드를 얹는다(스크리닝·채점 SQL 이 stock 테이블을 읽으므로 같은 DB 여야 한다).
 * 부분 유니크 인덱스(RUNNING 1개, 활성 세트 1개)·복합 FK(픽 ⊂ 후보)·JSONB 왕복은 H2 로 검증할 수 없다.
 * Docker 소켓은 colima 사용 시 DOCKER_HOST 로 지정한다(testcontainers-colima-socket 메모).
 */
@Testcontainers
class AdvisorSchemaPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  private JdbcTemplate jdbc;
  private AdviceWriter adviceWriter;
  private ScoreWriter scoreWriter;
  private WeightSetRepository weightSets;
  private SignalIcWriter icWriter;
  private LessonRepository lessons;
  private IntradayCheckWriter intradayWriter;
  private PromptInputWriter promptInputs;

  @BeforeAll
  static void schema() throws Exception {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      // ; 분리는 직접 하지 않는다 — 주석·달러 인용을 잘못 자른다
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-derived.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-seed.sql"));
    }
  }

  @BeforeEach
  void setUp() {
    DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    adviceWriter = new AdviceWriter(jdbc);
    scoreWriter = new ScoreWriter(new BatchUpsertSupport(jdbc), jdbc);
    weightSets = new WeightSetRepository(jdbc);
    icWriter = new SignalIcWriter(new BatchUpsertSupport(jdbc), jdbc);
    lessons = new LessonRepository(jdbc);
    intradayWriter = new IntradayCheckWriter(jdbc);
    promptInputs = new PromptInputWriter(jdbc);
    jdbc.update("TRUNCATE tb_advisor_advice CASCADE");
    jdbc.update("TRUNCATE tb_advisor_run CASCADE");
    jdbc.update("TRUNCATE tb_advisor_lesson, tb_advisor_signal_ic_daily");
  }

  @Test
  @DisplayName("advisor 스키마는 tb_advisor_ 접두 테이블 16개(2026-12-21 tb_advisor_tool_call 추가)를 만들고 stock 25개는 그대로다")
  void schemaCreatesAdvisorTables() {
    assertThat(count("tb\\_advisor\\_%")).isEqualTo(16);
    assertThat(count("tb\\_stock\\_%")).isEqualTo(25);
  }

  @Test
  @DisplayName("같은 job_type 의 RUNNING run 은 부분 유니크 인덱스가 두 번째를 막는다")
  void runningPartialUniqueIndex() {
    insertRun("ADVISE", "RUNNING");
    assertThatThrownBy(() -> insertRun("ADVISE", "RUNNING")).isInstanceOf(DataIntegrityViolationException.class);
    insertRun("ADVISE", "SUCCESS"); // 종료 상태는 여러 개 가능
    insertRun("SCORE", "RUNNING");  // 다른 잡은 동시 실행 가능
  }

  @Test
  @DisplayName("시드는 SEED 세트를 활성으로 만들고 시그널 12개를 담는다. 활성 세트는 하나뿐이다")
  void seedActivatesWeightSet() {
    WeightSet active = weightSets.active(5).orElseThrow();
    assertThat(active.source()).isEqualTo(WeightSetSource.SEED);
    assertThat(active.createdAt()).as("조회 시 created_at 을 채운다").isNotNull();
    assertThat(active.horizonDays()).as("시드는 DAILY 결정 호라이즌").isEqualTo(5);
    // advice-v6: SECTOR_MOM_20D/60D 시드 2행 추가 → 14행. 2026-10-16 RS_INDEX base 0(비활성) → 활성 12·사전 합 1.02 (점수는 Σw 정규화라 합 1.0 을 지킬 필요 없음)
    assertThat(active.weights()).hasSize(14);
    assertThat(active.enabledWeights()).hasSize(12).doesNotContainKeys("GLOBAL_LINK", "RS_INDEX").containsKeys("SECTOR_MOM_20D", "SECTOR_MOM_60D");
    double sum = active.enabledWeights().values().stream().mapToDouble(Double::doubleValue).sum();
    assertThat(sum).isCloseTo(1.02, org.assertj.core.data.Offset.offset(1e-9));

    long id = weightSets.insert(active.toBuilder().source(WeightSetSource.WEEKLY).asOf(LocalDate.of(2026, 9, 12)).reason("test").build(), true);
    assertThat(weightSets.active(5).orElseThrow().weightSetId()).isEqualTo(id);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_weight_set WHERE is_active", Integer.class)).isEqualTo(1);

    weightSets.activate(active.weightSetId());
    assertThat(weightSets.active(5).orElseThrow().weightSetId()).isEqualTo(active.weightSetId());
  }

  @Test
  @DisplayName("M5: 활성 가중치 세트는 호라이즌마다 1개씩 공존하고, 활성화·롤백은 같은 호라이즌 안에서만 일어난다")
  void activeWeightSetPerHorizon() {
    WeightSet seed = weightSets.active(5).orElseThrow();
    assertThat(weightSets.active(20)).as("h=20 은 첫 학습 전이라 없다").isEmpty();

    long h20 = weightSets.insert(seed.toBuilder().source(WeightSetSource.BACKFILL).horizonDays(20).windowDays(480).reason("h20").build(), true);
    assertThat(weightSets.active(20).orElseThrow().weightSetId()).isEqualTo(h20);
    assertThat(weightSets.active(20).orElseThrow().horizonDays()).isEqualTo(20);
    assertThat(weightSets.active(5).orElseThrow().weightSetId()).as("h=20 활성화가 DAILY 세트를 내리지 않는다").isEqualTo(seed.weightSetId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_weight_set WHERE is_active", Integer.class)).isEqualTo(2);

    long h5 = weightSets.insert(seed.toBuilder().source(WeightSetSource.WEEKLY).reason("h5").build(), true);
    assertThat(weightSets.active(5).orElseThrow().weightSetId()).isEqualTo(h5);
    assertThat(weightSets.active(20).orElseThrow().weightSetId()).as("DAILY 갱신이 H20 세트를 내리지 않는다").isEqualTo(h20);

    weightSets.activate(seed.weightSetId());
    assertThat(weightSets.active(5).orElseThrow().weightSetId()).as("롤백은 그 세트의 호라이즌 안에서만").isEqualTo(seed.weightSetId());
    assertThat(weightSets.active(20).orElseThrow().weightSetId()).isEqualTo(h20);
    assertThat(weightSets.recent(20, 10)).extracting(WeightSet::weightSetId).containsExactly(h20);

    assertThatThrownBy(() -> jdbc.update("UPDATE tb_advisor_weight_set SET is_active = TRUE WHERE weight_set_id = ?", h5))
        .as("같은 호라이즌 두 번째 활성은 부분 유니크가 막는다").isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> weightSets.insert(seed.toBuilder().horizonDays(0).build(), false))
        .as("호라이즌 없는 세트(빌더 기본값 0)는 거부").isInstanceOf(IllegalArgumentException.class);

    // 다른 테스트가 시드 1개 활성 상태를 가정하므로 원복
    jdbc.update("DELETE FROM tb_advisor_weight_set WHERE weight_set_id IN (?, ?)", h20, h5);
  }

  @Test
  @DisplayName("헤더·후보·픽 저장 후 그대로 읽히고, 후보 밖 픽은 FK 가 막고, 같은 날 같은 변형은 유니크가 막는다")
  void adviceRoundTrip() {
    long runId = insertRun("ADVISE", "RUNNING");
    AdviceHeader header = header(runId, LocalDate.of(2026, 9, 11), AdviceVariant.LIVE);
    long adviceId = adviceWriter.insertHeader(header);
    List<CandidateRow> candidates = List.of(candidate("005930", 1, 0.72), candidate("000660", 2, 0.61));
    assertThat(adviceWriter.insertCandidates(adviceId, candidates)).isEqualTo(2);
    assertThat(adviceWriter.insertPicks(adviceId, List.of(pick("005930", 1)))).isEqualTo(1);

    AdviceHeader read = adviceWriter.find(LocalDate.of(2026, 9, 11), AdviceKind.DAILY, AdviceVariant.LIVE).orElseThrow();
    assertThat(read.adviceId()).isEqualTo(adviceId);
    assertThat(read.regimeCode()).isEqualTo(MarketRegimeCode.RISK_ON);
    assertThat(read.leadingSectors()).extracting(SectorCall::code).containsExactly("G2510");
    assertThat(read.activeLessonIds()).containsExactly(3L, 7L);
    assertThat(read.guard()).containsEntry("removed", 1);
    assertThat(read.publishedAt()).isNull();

    List<CandidateRow> readCandidates = adviceWriter.candidates(adviceId);
    assertThat(readCandidates).extracting(CandidateRow::ticker).containsExactly("005930", "000660");
    assertThat(readCandidates.getFirst().signals()).containsKey("MOM_20D");
    assertThat(readCandidates.getFirst().signals().get("MOM_20D").pct()).isEqualTo(0.94);
    assertThat(readCandidates.getFirst().features()).containsEntry("ret20", 0.081);

    List<PickRow> picks = adviceWriter.picks(adviceId);
    assertThat(picks).hasSize(1);
    assertThat(picks.getFirst().cited()).extracting(CitedFeature::name).containsExactly("ret20");
    assertThat(adviceWriter.countLivePicks(AdviceKind.DAILY)).isEqualTo(1);

    adviceWriter.markPublished(adviceId, Instant.parse("2026-09-11T10:31:00Z"));
    assertThat(adviceWriter.findById(adviceId).orElseThrow().publishedAt()).isEqualTo(Instant.parse("2026-09-11T10:31:00Z"));
    // note-v1: memory_json 왕복 — 헤더 픽스처는 메모리 요약을 싣고, 첫 메모리 판단일은 LIVE 만 본다
    assertThat(read.memoryJson()).containsEntry("recentOutcomes", 2).containsEntry("scoreboard", false).containsEntry("lessons", List.of(3, 7));
    assertThat(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).contains(LocalDate.of(2026, 9, 11));

    assertThatThrownBy(() -> adviceWriter.insertPicks(adviceId, List.of(pick("999999", 2))))
        .as("후보 밖 티커는 복합 FK 가 막는다")
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> adviceWriter.insertHeader(header))
        .as("같은 (base_date, kind, variant) 는 유니크")
        .isInstanceOf(DataIntegrityViolationException.class);

    long shadow = adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 11), AdviceVariant.QUANT_TOPN).toBuilder().memoryJson(null).build());
    assertThat(adviceWriter.findByBaseDate(LocalDate.of(2026, 9, 11))).extracting(AdviceHeader::variant)
        .containsExactly(AdviceVariant.LIVE, AdviceVariant.QUANT_TOPN);
    assertThat(shadow).isNotEqualTo(adviceId);
    // v12 비교 섀도의 기간 시작점: 그 종류·변형의 첫 기준일만 본다(다른 변형·종류는 무관, 없으면 empty)
    assertThat(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_V12)).isEmpty();
    adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 15), AdviceVariant.LLM_V12));
    adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 14), AdviceVariant.LLM_V12));
    adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 10), AdviceVariant.LLM_AA));
    assertThat(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_V12)).contains(LocalDate.of(2026, 9, 14));
    assertThat(adviceWriter.firstVariantAdviceDate(AdviceKind.DAILY, AdviceVariant.LLM_AA)).contains(LocalDate.of(2026, 9, 10));
    assertThat(adviceWriter.firstVariantAdviceDate(AdviceKind.MORNING, AdviceVariant.LLM_V12)).isEmpty();
    assertThat(adviceWriter.findById(shadow).orElseThrow().memoryJson()).as("메모리 없는 헤더는 NULL 그대로(빈 맵이 아니다)").isNull();

    assertThat(adviceWriter.delete(adviceId)).isEqualTo(1);
    assertThat(adviceWriter.candidates(adviceId)).as("CASCADE 로 후보·픽도 지워진다").isEmpty();
    assertThat(adviceWriter.firstMemoryAdviceDate(AdviceKind.DAILY)).as("LIVE 가 지워지면 섀도의 NULL 만 남아 empty").isEmpty();
  }

  @Test
  @DisplayName("채점 upsert 는 같은 키를 덮어써 잠정 → 확정 재채점이 멱등하다")
  void scoreUpsertIsIdempotent() {
    long runId = insertRun("ADVISE", "RUNNING");
    long adviceId = adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 11), AdviceVariant.LIVE));
    adviceWriter.insertCandidates(adviceId, List.of(candidate("005930", 1, 0.72)));

    CandidateScoreRow provisional = CandidateScoreRow.builder().adviceId(adviceId).ticker("005930").horizonDays(5)
        .stage(ScoreStage.PROVISIONAL).status(ScoreStatus.SCORED).entryDate(LocalDate.of(2026, 9, 12)).entryPrice(70000.0)
        .exitDate(LocalDate.of(2026, 9, 18)).exitPrice(71400.0).ret(0.02).dividendRet(0).benchRet(0.005).excessRet(0.015)
        .costAdjExcess(0.012).build();
    assertThat(scoreWriter.upsertCandidateScores(List.of(provisional))).isEqualTo(1);
    assertThat(scoreWriter.provisionalAdviceIdsExitedBefore(LocalDate.of(2026, 9, 20))).containsExactly(adviceId);

    CandidateScoreRow confirmed = provisional.toBuilder().stage(ScoreStage.CONFIRMED).exitPrice(71500.0).ret(0.0214).excessRet(0.0164).build();
    scoreWriter.upsertCandidateScores(List.of(confirmed));
    List<CandidateScoreRow> read = scoreWriter.candidateScores(adviceId);
    assertThat(read).hasSize(1);
    assertThat(read.getFirst().stage()).isEqualTo(ScoreStage.CONFIRMED);
    assertThat(read.getFirst().excessRet()).isEqualTo(0.0164);
    assertThat(scoreWriter.provisionalAdviceIdsExitedBefore(LocalDate.of(2026, 9, 20))).isEmpty();

    CallScoreRow call = CallScoreRow.builder().adviceId(adviceId).subjectType(CallSubject.INDEX).subjectCode("0001").horizonDays(5)
        .stage(ScoreStage.PROVISIONAL).status(ScoreStatus.SCORED).predicted("UP").pUp(0.7).baseValue(2700.0).exitValue(2730.0)
        .actualRet(0.0111).band(0.01).actualDir("UP").hit(true).brier(0.09).build();
    assertThat(scoreWriter.upsertCallScores(List.of(call))).isEqualTo(1);
    assertThat(scoreWriter.upsertCallScores(List.of(call.toBuilder().stage(ScoreStage.CONFIRMED).build()))).isEqualTo(1);
    assertThat(scoreWriter.callScores(adviceId)).hasSize(1).first().extracting(CallScoreRow::stage).isEqualTo(ScoreStage.CONFIRMED);
  }

  @Test
  @DisplayName("IC 행은 값이 같으면 0건, 창 조회는 시그널별 최근 N일만 돌려준다")
  void signalIcWindow() {
    List<SignalIcRow> rows = List.of(
        new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 1), 5, 0.03, 1200),
        new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 2), 5, -0.01, 1210),
        new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 3), 5, 0.05, 1190),
        new SignalIcRow("TV_SURGE", LocalDate.of(2026, 9, 3), 5, 0.02, 1190));
    assertThat(icWriter.upsert(rows)).isEqualTo(4);
    assertThat(icWriter.upsert(rows)).as("IS DISTINCT FROM 으로 UPDATE 생략").isZero();
    assertThat(icWriter.maxTradeDate(5)).contains(LocalDate.of(2026, 9, 3));
    List<SignalIcRow> window = icWriter.window(5, LocalDate.of(2026, 9, 3), 2);
    assertThat(window).hasSize(3);
    assertThat(window.stream().filter(r -> r.signalCode().equals("MOM_20D")).map(SignalIcRow::tradeDate))
        .containsExactly(LocalDate.of(2026, 9, 2), LocalDate.of(2026, 9, 3));
  }

  @Test
  @DisplayName("M5: 같은 (시그널, 기준일) 의 h=20 IC 는 별도 행으로 저장되고 h=5 행을 덮어쓰지 않는다. 조회·최신일은 호라이즌별")
  void signalIcRowsPerHorizon() {
    icWriter.upsert(List.of(new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 1), 5, 0.03, 1200),
        new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 2), 5, 0.04, 1200)));
    assertThat(icWriter.upsert(List.of(new SignalIcRow("MOM_20D", LocalDate.of(2026, 9, 1), 20, 0.11, 1100)))).isEqualTo(1);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_signal_ic_daily WHERE signal_code = 'MOM_20D' AND trade_date = '2026-09-01'",
        Integer.class)).isEqualTo(2);
    assertThat(icWriter.window(5, LocalDate.of(2026, 9, 30), 10)).extracting(SignalIcRow::rankIc).containsExactly(0.03, 0.04);
    assertThat(icWriter.window(20, LocalDate.of(2026, 9, 30), 10)).extracting(SignalIcRow::rankIc, SignalIcRow::horizonDays)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(0.11, 20));
    assertThat(icWriter.maxTradeDate(5)).contains(LocalDate.of(2026, 9, 2));
    assertThat(icWriter.maxTradeDate(20)).contains(LocalDate.of(2026, 9, 1));
    assertThat(icWriter.maxTradeDate(60)).isEmpty();
    assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'pk_advisor_signal_ic_daily'", String.class))
        .isEqualTo("PRIMARY KEY (signal_code, trade_date, horizon_days)");
  }

  @Test
  @DisplayName("교훈·장중 점검·프롬프트 입력은 JSONB 를 왕복한다")
  void lessonIntradayPromptRoundTrip() {
    long runId = insertRun("ADVISE", "RUNNING");
    long adviceId = adviceWriter.insertHeader(header(runId, LocalDate.of(2026, 9, 11), AdviceVariant.LIVE));

    long lessonId = lessons.insert(LessonRow.builder().status(LessonStatus.CANDIDATE).scope(LessonScope.SIGNAL)
        .condition(Map.of("signal", "TV_SURGE", "op", ">=", "pct", 0.9, "regime", "RISK_OFF"))
        .observation("하락 국면 거래대금 급증 픽 초과수익 -1.1%").evidence(Map.of("n", 32, "t", -2.3))
        .rule("신뢰도 ≤ 0.6").lessonText("[관찰] ... [규칙] ...").appliedCount(0).model("assist").runId(runId).build());
    lessons.updateStatus(lessonId, LessonStatus.ACTIVE, Instant.parse("2026-09-13T00:00:00Z"), null);
    lessons.addApplied(lessonId, 3);
    LessonRow lesson = lessons.findByStatus(LessonStatus.ACTIVE).getFirst();
    assertThat(lesson.lessonId()).isEqualTo(lessonId);
    assertThat(lesson.condition()).containsEntry("signal", "TV_SURGE").containsEntry("pct", 0.9);
    assertThat(lesson.appliedCount()).isEqualTo(3);
    assertThat(lesson.activatedAt()).isEqualTo(Instant.parse("2026-09-13T00:00:00Z"));

    long checkId = intradayWriter.insert(IntradayCheckRow.builder().adviceId(adviceId).runId(runId).checkedAt(Instant.parse("2026-09-12T03:00:00Z"))
        .indexJson(Map.of("0001", Map.of("price", 2740.1, "changeRate", 0.31)))
        .pickJson(List.of(Map.of("ticker", "005930", "changeRate", 1.2, "agree", true)))
        .agreementRatio(1.0).verdict(IntradayVerdict.ON_TRACK).comment("유지").build());
    IntradayCheckRow check = intradayWriter.findByAdvice(adviceId).getFirst();
    assertThat(check.checkId()).isEqualTo(checkId);
    assertThat(check.pickJson()).hasSize(1);
    assertThat(check.indexJson()).containsKey("0001");

    PromptInputRow input = new PromptInputRow(runId, AdviceVariant.LIVE, "advice-v1", "abc", "{\"asOf\":\"2026-09-11\"}", "{\"model\":\"m\"}", null);
    promptInputs.upsert(input);
    promptInputs.upsert(input);
    PromptInputRow read = promptInputs.find(runId, AdviceVariant.LIVE).orElseThrow();
    assertThat(read.userPayload()).contains("2026-09-11");
    assertThat(read.rawOutput()).isNull();
    assertThat(promptInputs.deleteOlderThan(180)).isZero();
  }

  @Test
  @DisplayName("2026-12-21 마이그레이션 2개는 적용된 스키마에 재실행해도 안전하다 — 채점 동일가중 컬럼은 NULL 허용, 도구 호출 기록은 (run, variant, seq) PK·run 삭제 시 함께 삭제")
  void adviceQualityMigrationsAreIdempotent() throws Exception {
    for (String file : List.of("db/migrate/20261221_01_candidate_score_eq_bench.sql", "db/migrate/20261221_02_advisor_tool_call.sql")) {
      String script;
      try (var in = getClass().getClassLoader().getResourceAsStream(file)) {
        assertThat(in).as(file).isNotNull();
        script = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      }
      jdbc.execute(script);
      jdbc.execute(script);
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'tb_advisor_candidate_score' "
        + "AND column_name IN ('bench_eq_ret', 'excess_eq_ret') AND is_nullable = 'YES' AND data_type = 'double precision'", Integer.class)).isEqualTo(2);
    assertThat(count("tb\\_advisor\\_%")).as("재실행해도 테이블이 늘지 않는다").isEqualTo(16);

    long runId = insertRun("ADVISE", "SUCCESS");
    jdbc.update("INSERT INTO tb_advisor_tool_call (run_id, variant, seq, tool_name, args_json, result_json, latency_ms) "
        + "VALUES (?, 'LLM_TOOLS', 1, 'marketStats', '{\"tickers\":[\"005930\"]}'::jsonb, '{\"rows\":[]}'::jsonb, 12)", runId);
    assertThatThrownBy(() -> jdbc.update("INSERT INTO tb_advisor_tool_call (run_id, variant, seq, tool_name) VALUES (?, 'LLM_TOOLS', 1, 'corporateEvents')", runId))
        .as("같은 run·변형·순번은 하나").isInstanceOf(DataIntegrityViolationException.class);
    jdbc.update("INSERT INTO tb_advisor_tool_call (run_id, variant, seq, tool_name, error_code) VALUES (?, 'LLM_TOOLS', 2, 'investOpinions', 'CALL_LIMIT')", runId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_tool_call WHERE run_id = ? AND created_at IS NOT NULL", Integer.class, runId)).isEqualTo(2);
    jdbc.update("DELETE FROM tb_advisor_run WHERE run_id = ?", runId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_advisor_tool_call", Integer.class)).as("run 삭제 시 함께 삭제").isZero();
  }

  private int count(String pattern) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE ?",
        Integer.class, pattern);
    return n == null ? 0 : n;
  }

  private long insertRun(String jobType, String status) {
    return jdbc.queryForObject("INSERT INTO tb_advisor_run (job_type, trigger_type, status, created_at, updated_at) "
        + "VALUES (?, 'API', ?, NOW(), NOW()) RETURNING run_id", Long.class, jobType, status);
  }

  private static AdviceHeader header(long runId, LocalDate baseDate, AdviceVariant variant) {
    return AdviceHeader.builder().runId(runId).baseDate(baseDate).adviceKind(AdviceKind.DAILY).variant(variant).horizonDays(5)
        .regimeCode(MarketRegimeCode.RISK_ON).kospiDir(DirectionCall.UP).kosdaqDir(DirectionCall.NEUTRAL).pUp(0.65)
        .regimeRationale("반도체 수급").leadingSectors(List.of(new SectorCall("G2510", "반도체", "외인 순매수")))
        .summary("요약").promptVersion("advice-v1").model("judge").systemFingerprint("fp_1").weightSetId(null)
        .activeLessonIds(List.of(3L, 7L)).dataQuality(DataQuality.OK).guard(Map.of("removed", 1))
        .memoryJson(Map.of("recentOutcomes", 2, "lessons", List.of(3L, 7L), "scoreboard", false)).build();
  }

  private static CandidateRow candidate(String ticker, int rank, double score) {
    return CandidateRow.builder().ticker(ticker).quantRank(rank).quantScore(score).stockName("이름").marketType("KOSPI").benchIndexCode("0001")
        .sectorCode("G2510").sectorName("반도체")
        .signals(Map.of("MOM_20D", new SignalValue(0.94, 0.12, 0.081), "VALUE_RANK", new SignalValue(0.5, 0.05, null)))
        .features(Map.of("ret20", 0.081, "per", 14.2)).appliedLessonIds(List.of()).refRawClose(new BigDecimal("70000.00")).refAdjClose(70000.0).build();
  }

  private static PickRow pick(String ticker, int rank) {
    return PickRow.builder().ticker(ticker).pickRank(rank).direction(PickDirection.LONG).conviction(0.7).thesis("근거").riskNote("리스크")
        .cited(List.of(new CitedFeature("ret20", 0.081))).build();
  }
}
