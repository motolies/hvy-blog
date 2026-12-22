package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.client.llm.MorningAdviceResponse;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.MorningVerdict;
import kr.hvy.blog.modules.advisor.domain.code.PickAction;
import kr.hvy.blog.modules.advisor.domain.code.PickDirection;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.GlobalLink;
import kr.hvy.blog.modules.advisor.domain.model.MorningCheckRow;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.PromptInputRow;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.MorningCheckWriter;
import kr.hvy.blog.modules.advisor.repository.jdbc.PromptInputWriter;
import kr.hvy.blog.modules.stock.application.service.MarketCalendarService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

/**
 * 아침 재판정 잡: 게이트(휴장·08:50 마감·저녁 판단 없음·중복), 밤사이 블록 룩어헤드(현지일 ≥ 오늘 행 제외), 트리거는 호출 여부와 무관(매일 1회 호출),
 * 저장된 MORNING 헤더의 parent·같은 창·diff_json, 픽 action.
 */
class MorningAdviseJobTest {

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final MarketCalendarService calendar = mock(MarketCalendarService.class);
  private final AdviceWriter adviceWriter = mock(AdviceWriter.class);
  private final PromptInputWriter promptInputs = mock(PromptInputWriter.class);
  private final MorningCheckWriter morningChecks = mock(MorningCheckWriter.class);
  private final GlobalLinkService links = mock(GlobalLinkService.class);
  private final MarketJudgeClient judge = mock(MarketJudgeClient.class);
  private final AdvisorNotifier notifier = mock(AdvisorNotifier.class);
  private final RecordingTransactionManager tx = new RecordingTransactionManager();

  private final LocalDate base = LocalDate.of(2026, 9, 24); // 목요일 저녁 판단
  private final LocalDate today = LocalDate.of(2026, 9, 25); // 금요일 07:40
  /** 07:40 KST = 22:40 UTC 전날 */
  private final Instant at0740 = Instant.parse("2026-09-24T22:40:00Z");
  private final AdviceHeader evening = AdviceHeader.builder().adviceId(900L).runId(55L).baseDate(base).adviceKind(AdviceKind.DAILY)
      .variant(AdviceVariant.LIVE).horizonDays(5).kospiDir(DirectionCall.UP).kosdaqDir(DirectionCall.NEUTRAL).pUp(0.7).summary("저녁 종합 판단으로 시장 전반의 상승 가능성을 봤습니다.").regimeRationale("시장 수급과 추세를 종합해 중립으로 판단했습니다.")
      .entryDate(LocalDate.of(2026, 9, 25)).exitDate(LocalDate.of(2026, 10, 1)).weightSetId(3L).dataQuality(DataQuality.OK)
      .dataAsOf(Map.of("domestic", "2026-09-24")).build();
  private final List<PickRow> eveningPicks = List.of(
      pick("000001", 1, 0.80), pick("000002", 2, 0.70), pick("000003", 3, 0.65));
  private final List<CandidateRow> candidates = List.of(cand("000001"), cand("000002"), cand("000003"), cand("000004"), cand("000005"));

  @BeforeEach
  void setUp() {
    when(calendar.isTradingDay(any())).thenReturn(true);
    when(calendar.lastTradingDayOnOrBefore(today.minusDays(1))).thenReturn(base);
    when(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, today.minusDays(1))).thenReturn(Optional.of(evening));
    when(adviceWriter.find(base, AdviceKind.MORNING, AdviceVariant.LIVE)).thenReturn(Optional.empty());
    when(adviceWriter.picks(900L)).thenReturn(eveningPicks);
    when(adviceWriter.candidates(900L)).thenReturn(candidates);
    when(adviceWriter.insertHeader(any())).thenReturn(901L);
    when(promptInputs.find(55L, AdviceVariant.LIVE)).thenReturn(Optional.of(new PromptInputRow(55L, AdviceVariant.LIVE, "advice-v7", "sha",
        "{\"asOf\":\"2026-09-24\",\"candidates\":{\"columns\":[\"tkr\"],\"rows\":[[\"000001\"]]}}", "{}", "{}")));
    when(morningChecks.findByAdvice(900L)).thenReturn(Optional.empty());
    when(notifier.publish(any())).thenReturn(true);
    when(notifier.morningNotice(anyString())).thenReturn(true);
    // 미국: 기준일 현지일(정상 밤사이) 세션 + 오늘 현지일 행(수집 시계 오류 흉내 — 들어가면 룩어헤드)
    when(links.overnight(anyList(), eq(today))).thenReturn(Map.of(
        "SPX", new GlobalLinkService.Overnight("SPX", base, 0.004),
        "COMP", new GlobalLinkService.Overnight("COMP", today, 0.09),
        "FX@KRW", new GlobalLinkService.Overnight("FX@KRW", base, 0.002)));
    when(links.link(eq("0001"), eq("SPX"), eq(base))).thenReturn(new GlobalLink("0001", "SPX", 0.5, 0.5, 60));
    when(links.link(eq("1001"), eq("COMP"), eq(base))).thenReturn(new GlobalLink("1001", "COMP", 0.8, 0.5, 60));
    when(links.sigma1d(anyString(), eq(base))).thenReturn(0.02);   // payload 표기용 종가 σ
    when(links.sigmaGap(anyString(), eq(base))).thenReturn(0.01);  // 갭 트리거 임계(sigma-basis GAP, 2026-10-16)
    when(links.sectorMoves(today)).thenReturn(List.of(
        new GlobalLinkService.SectorMove("SOXX", "SEMICON", base, 0.01, 0.02),
        new GlobalLinkService.SectorMove("XBI", "BIO", today, 0.20, 0.02)));
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class))).thenReturn(callResult(new MorningAdviceResponse(
        List.of(new MorningAdviceResponse.Decision("000001", "KEEP", "SOX 강세가 thesis 지지"),
            new MorningAdviceResponse.Decision("000002", "DROP", "밤사이 관련 업종의 급락으로 역풍"),
            new MorningAdviceResponse.Decision("000003", "KEEP", "관련 업종 변동이 평소 범위 안에 있음")),
        List.of(new MorningAdviceResponse.Addition("000004", "LONG", "0.60", "기관 매수와 업종 상승으로 실적 개선이 기대됩니다.", "업종 급락 시 동반 하락 위험", "밤사이 업종 급등에 따른 수혜"),
            new MorningAdviceResponse.Addition("999999", "LONG", "0.60", "기관 매수와 업종 상승으로 실적 개선이 기대됩니다.", "업종 급락 시 동반 하락 위험", "후보 밖")),
        "밤사이 지수와 섹터 신호를 반영해 일부 조정했습니다.")));
  }

  @Test
  @DisplayName("저장된 MORNING 행: 저녁과 같은 base_date·창, parent_advice_id, 픽 = KEEP + ADD(action·사유), DROP 은 diff_json 에만, 후보는 저녁 스냅샷 복사")
  void savesMorningAdvice() {
    AdvisorExecution execution = execution();
    job(at0740).execute(execution);

    assertThat(execution.isSkipped()).isFalse();
    ArgumentCaptor<AdviceHeader> header = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter).insertHeader(header.capture());
    AdviceHeader saved = header.getValue();
    assertThat(saved.adviceKind()).isEqualTo(AdviceKind.MORNING);
    assertThat(saved.variant()).isEqualTo(AdviceVariant.LIVE);
    assertThat(saved.baseDate()).isEqualTo(base);
    assertThat(saved.entryDate()).isEqualTo(evening.entryDate());
    assertThat(saved.exitDate()).isEqualTo(evening.exitDate());
    assertThat(saved.horizonDays()).isEqualTo(5);
    assertThat(saved.parentAdviceId()).isEqualTo(900L);
    assertThat(saved.promptVersion()).isEqualTo(PromptResources.MORNING_VERSION).isEqualTo("morning-v4");
    assertThat(saved.kospiDir()).as("아침은 국면을 다시 판단하지 않는다 — 국면 콜 채점이 중복되지 않게 비운다").isNull();

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> drops = (List<Map<String, Object>>) saved.diffJson().get("drop");
    assertThat(drops).singleElement().satisfies(d -> assertThat(d).containsEntry("ticker", "000002").containsEntry("reason", "밤사이 관련 업종의 급락으로 역풍"));
    assertThat(saved.diffJson()).containsEntry("parentAdviceId", 900L).containsKey("triggers");
    assertThat(saved.guard()).containsEntry("addOutsideCandidates", 1);

    verify(adviceWriter).insertCandidates(901L, candidates);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(901L), picks.capture());
    assertThat(picks.getValue()).extracting(PickRow::ticker, PickRow::action)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("000001", PickAction.KEEP), org.assertj.core.groups.Tuple.tuple("000003", PickAction.KEEP),
            org.assertj.core.groups.Tuple.tuple("000004", PickAction.ADD));
    assertThat(picks.getValue().getFirst().actionReason()).isEqualTo("SOX 강세가 thesis 지지");
    verify(promptInputs).upsert(any());
    verify(adviceWriter).markPublished(eq(901L), any());
    assertThat(execution.metadata("drop")).isEqualTo(1);
    assertThat(tx.committed).as("SAVE 는 한 트랜잭션").isEqualTo(1);
    assertThat(execution.decideStatus()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus.SUCCESS);
  }

  @Test
  @DisplayName("발행 실패면 run 이 PARTIAL(→ #hvy-notify)이고 published_at 을 찍지 않는다. SAVE 중 픽 저장이 실패하면 롤백되고 잡은 예외로 끝난다")
  void publishFailurePartialAndSaveRollback() {
    when(notifier.publish(any())).thenReturn(false);
    AdvisorExecution execution = execution();
    job(at0740).execute(execution);
    assertThat(execution.decideStatus()).isEqualTo(kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus.PARTIAL);
    assertThat(execution.warnings()).anyMatch(w -> w.contains("아침 재판정 Slack 발행 실패"));
    verify(adviceWriter, org.mockito.Mockito.never()).markPublished(org.mockito.ArgumentMatchers.anyLong(), any());

    when(adviceWriter.insertPicks(eq(901L), any())).thenThrow(new IllegalStateException("픽 저장 실패"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> job(at0740).execute(execution())).hasMessage("픽 저장 실패");
    assertThat(tx.rolledBack).isEqualTo(1);
    assertThat(tx.committed).as("첫 실행의 커밋 1건뿐").isEqualTo(1);
  }

  @Test
  @DisplayName("룩어헤드: 현지일 = 오늘인 미국·섹터 행은 입력에서 빠진다 (us_date ≤ 오늘−1), β·σ 는 저녁 기준일로 추정")
  void noLookahead() {
    when(morningChecks.findByAdvice(900L)).thenReturn(Optional.of(MorningCheckRow.builder().adviceId(900L)
        .usDate(base).gapKosdaq(0.09).verdict(MorningVerdict.CAUTION).build()));
    job(at0740).execute(execution());

    ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
    verify(judge).call(anyString(), payload.capture(), anyString(), eq(MorningAdviceResponse.class));
    Map<String, Object> json = AdvisorJson.readMap(payload.getValue());
    @SuppressWarnings("unchecked")
    Map<String, Object> overnight = (Map<String, Object>) json.get("overnight");
    @SuppressWarnings("unchecked")
    Map<String, Object> us = (Map<String, Object>) overnight.get("us");
    assertThat(us).containsOnlyKeys("SPX");
    assertThat(overnight).doesNotContainKey("morningCheck");
    assertThat(payload.getValue()).as("오늘 현지일 섹터 행(XBI)·오늘 현지일 COMP r1(0.09) 은 없다").doesNotContain("XBI").doesNotContain("0.09");
    assertThat(overnight).containsEntry("usDate", base.toString()).containsKey("fx");
    @SuppressWarnings("unchecked")
    Map<String, Object> evening = (Map<String, Object>) json.get("evening");
    assertThat(evening).as("저녁 입력 스냅샷이 원문 그대로 실린다").containsEntry("asOf", "2026-09-24");
    verify(links).link("0001", "SPX", base);
    verify(links).sigma1d("0001", base);
    verify(links).sigmaGap("0001", base);
  }

  @Test
  @DisplayName("트리거 미달(|갭| 0.2% < σ 1%, 섹터 z 0.5, 점검 없음)이어도 LLM 은 1회 호출되고 트리거는 diff_json 에 false 로만 남는다")
  void callsEveryDayEvenWithoutTrigger() {
    job(at0740).execute(execution());

    verify(judge, times(1)).call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class));
    ArgumentCaptor<AdviceHeader> header = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter).insertHeader(header.capture());
    @SuppressWarnings("unchecked")
    Map<String, Object> triggers = (Map<String, Object>) header.getValue().diffJson().get("triggers");
    assertThat(triggers).containsEntry("any", false).containsEntry("gap", false).containsEntry("sector", false).containsEntry("caution", false);
  }

  @Test
  @DisplayName("트리거: |β×r1| ≥ σ₁d, 섹터 연동 |z| ≥ 2, 07:30 CAUTION 을 각각 기록한다")
  void triggersRecorded() {
    when(links.overnight(anyList(), eq(today))).thenReturn(Map.of("SPX", new GlobalLinkService.Overnight("SPX", base, -0.03)));
    when(links.sectorMoves(today)).thenReturn(List.of(new GlobalLinkService.SectorMove("SOXX", "SEMICON", base, -0.06, 0.02)));
    when(morningChecks.findByAdvice(900L)).thenReturn(Optional.of(MorningCheckRow.builder().adviceId(900L).usDate(base).verdict(MorningVerdict.CAUTION).build()));

    MorningAdviseJob.Overnight o = job(at0740).overnight(today, evening);

    assertThat(o.triggers()).containsEntry("gap", true).containsEntry("gapIndexes", List.of("0001")).containsEntry("sector", true)
        .containsEntry("sectorSymbols", List.of("SOXX")).containsEntry("caution", true).containsEntry("any", true);
    assertThat(MorningAdviseJob.overnightLines(o)).anyMatch(l -> l.contains("SOXX(SEMICON)")).anyMatch(l -> l.contains("CAUTION"));
  }

  @Test
  @DisplayName("08:50 KST 이후 실행은 SKIPPED — LLM·저장 없음")
  void skipAfterDeadline() {
    AdvisorExecution execution = execution();
    job(Instant.parse("2026-09-24T23:50:00Z")).execute(execution); // 08:50 KST

    assertThat(execution.isSkipped()).isTrue();
    assertThat(execution.skipReason()).contains("08:50");
    verify(judge, never()).call(anyString(), anyString(), anyString(), any());
    verify(adviceWriter, never()).insertHeader(any());
    verify(notifier, never()).alert(anyString(), anyBoolean());
  }

  @Test
  @DisplayName("저녁 DAILY LIVE 판단이 없거나 직전 영업일보다 오래됐으면 SKIPPED + #hvy-notify 경보(보충 절차), 이미 재판정했으면 조용히 SKIPPED")
  void skipWithoutEvening() {
    when(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, today.minusDays(1))).thenReturn(Optional.empty());
    AdvisorExecution none = execution();
    job(at0740).execute(none);
    assertThat(none.isSkipped()).isTrue();

    when(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, today.minusDays(1)))
        .thenReturn(Optional.of(evening.toBuilder().baseDate(base.minusDays(1)).build()));
    AdvisorExecution stale = execution();
    job(at0740).execute(stale);
    assertThat(stale.isSkipped()).isTrue();

    when(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, today.minusDays(1))).thenReturn(Optional.of(evening));
    when(adviceWriter.find(base, AdviceKind.MORNING, AdviceVariant.LIVE)).thenReturn(Optional.of(evening.toBuilder().adviceId(77L).build()));
    AdvisorExecution already = execution();
    job(at0740).execute(already);
    assertThat(already.isSkipped()).isTrue();
    assertThat(already.skipReason()).contains("advice=77");

    // 2026-10-16(P1-8): 없음·오래됨 두 경우만 경보(멘션 없음), 중복 재판정은 정상이라 알리지 않는다
    verify(notifier, times(2)).alert(contains("아침 재판정 미실행"), eq(false));
    verify(notifier, times(2)).alert(contains("MORNING_ADVISE"), eq(false));
    verify(judge, never()).call(anyString(), anyString(), anyString(), any());
    verify(adviceWriter, never()).insertHeader(any());
    verify(adviceWriter, never()).markPublished(anyLong(), any());
  }

  @Test
  @DisplayName("morning-v2: 저녁이 관망(0픽)이어도 후보가 있으면 재판정한다 — 결정 enum 은 저녁 후보로 대신하고, ADD 만 저장·발행된다")
  void eveningAbstainStillRejudges() {
    when(adviceWriter.picks(900L)).thenReturn(List.of());
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class))).thenReturn(callResult(new MorningAdviceResponse(
        List.of(), List.of(new MorningAdviceResponse.Addition("000004", null, "0.60", "기관 매수와 업종 상승으로 실적 개선이 기대됩니다.", "업종 급락 시 동반 하락 위험", "SOX 강세로 반도체 수혜")), "밤사이 반도체 강세로 관련 업종에서 1종목 추가")));
    AdvisorExecution execution = execution();
    job(at0740).execute(execution);

    assertThat(execution.isSkipped()).isFalse();
    assertThat(execution.metadata("eveningPicks")).isEqualTo(0);
    ArgumentCaptor<String> schema = ArgumentCaptor.forClass(String.class);
    verify(judge).call(anyString(), anyString(), schema.capture(), eq(MorningAdviceResponse.class));
    assertThat(schema.getValue()).as("strict enum 은 빈 목록을 거부 — 결정 ticker 는 저녁 후보로 대신한다").doesNotContain("\"enum\":[]")
        .doesNotContain("\"direction\"");
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<PickRow>> picks = ArgumentCaptor.forClass(List.class);
    verify(adviceWriter).insertPicks(eq(901L), picks.capture());
    assertThat(picks.getValue()).extracting(PickRow::ticker, PickRow::action, PickRow::direction)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("000004", PickAction.ADD, PickDirection.LONG));
    verify(adviceWriter).markPublished(eq(901L), any());
  }

  @Test
  @DisplayName("morning-v2: 전부 DROP 한 0픽 아침도 저장·발행한다 — 픽 0행, DROP 은 diff_json 에, 발행 문구는 관망")
  void allDropIsSavedAndPublished() {
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class))).thenReturn(callResult(new MorningAdviceResponse(
        List.of(new MorningAdviceResponse.Decision("000001", "DROP", "관련 업종의 급락으로 제외"), new MorningAdviceResponse.Decision("000002", "DROP", "관련 업종의 급락으로 제외"),
            new MorningAdviceResponse.Decision("000003", "DROP", "관련 업종의 급락으로 제외")), List.of(), "밤사이 관련 업종 급락으로 모든 종목을 제외합니다.")));
    AdvisorExecution execution = execution();
    job(at0740).execute(execution);

    assertThat(execution.isSkipped()).isFalse();
    verify(adviceWriter).insertPicks(eq(901L), eq(List.of()));
    ArgumentCaptor<AdviceHeader> header = ArgumentCaptor.forClass(AdviceHeader.class);
    verify(adviceWriter).insertHeader(header.capture());
    assertThat((List<?>) header.getValue().diffJson().get("drop")).hasSize(3);
    assertThat(header.getValue().guard()).doesNotContainKey("dropReverted");
    ArgumentCaptor<kr.hvy.common.infrastructure.notification.slack.message.SlackMessage> message =
        ArgumentCaptor.forClass(kr.hvy.common.infrastructure.notification.slack.message.SlackMessage.class);
    verify(notifier).publish(message.capture());
    assertThat(message.getValue().getFallbackText()).endsWith(kr.hvy.blog.modules.advisor.application.slack.DailyAdviceMessage.ABSTAIN_TEXT);
    verify(adviceWriter).markPublished(eq(901L), any());
  }

  @Test
  @DisplayName("현대위아 선정 근거가 비면 재판정과 아침 채점을 생략한다")
  void emptyEveningPick() {
    when(adviceWriter.picks(900L)).thenReturn(List.of(pick("011210", 1, 0.60).toBuilder().thesis("").riskNote(null).build()));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.skipReason()).contains("선정 근거 011210", "위험 요인 011210");
    verify(notifier).morningNotice(contains("아침 채점 제외"));
    verify(notifier).alert(contains("011210"), eq(false));
    verify(judge, never()).call(anyString(), anyString(), anyString(), any());
    verify(adviceWriter, never()).insertHeader(any());
  }

  @Test
  @DisplayName("모델 오류로 강제 관망한 날은 ADD를 허용하지 않는다")
  void forcedAbstention() {
    when(adviceWriter.picks(900L)).thenReturn(List.of());
    when(adviceWriter.findLatest(AdviceKind.DAILY, AdviceVariant.LIVE, today.minusDays(1)))
        .thenReturn(Optional.of(evening.toBuilder().guard(Map.of("incomplete", Map.of())).build()));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.skipReason()).contains("관망");
    verify(judge, never()).call(anyString(), anyString(), anyString(), any());
  }

  @Test
  @DisplayName("주 지수가 오래되거나 수익률이 없으면 환율과 섹터만으로 호출하지 않는다")
  void noFreshPrimary() {
    when(links.overnight(anyList(), eq(today))).thenReturn(Map.of(
        "SPX", new GlobalLinkService.Overnight("SPX", base.minusDays(1), 0.02),
        "COMP", new GlobalLinkService.Overnight("COMP", base, null),
        "FX@KRW", new GlobalLinkService.Overnight("FX@KRW", base, 0.03)));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.isSkipped()).isTrue();
    verify(notifier).morningNotice(contains("신규 미국"));
    verify(notifier, never()).alert(anyString(), anyBoolean());
    verify(judge, never()).call(anyString(), anyString(), anyString(), any());
    verify(adviceWriter, never()).insertHeader(any());
  }

  @Test
  @DisplayName("결정 누락은 자동 KEEP 발행 없이 한 번만 재요청하고 계속 누락되면 PARTIAL")
  void missingDecisionTwice() {
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class)))
        .thenReturn(callResult(new MorningAdviceResponse(List.of(), List.of(), "모든 종목에 대해 밤사이 시장 변동을 점검했습니다.")));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.llmCalls()).isEqualTo(2);
    assertThat(run.decideStatus().name()).isEqualTo("PARTIAL");
    assertThat(run.metadata("validation2")).isEqualTo(List.of("missingDecision"));
    verify(notifier).morningNotice(contains("재요청"));
    verify(adviceWriter, never()).insertHeader(any());
    verify(promptInputs).upsert(any());
    verify(notifier, never()).publish(any());
  }

  @Test
  @DisplayName("아침 총평 누락 후 재요청 성공 시 최종 결과만 저장한다")
  void retrySucceeds() {
    when(adviceWriter.picks(900L)).thenReturn(List.of());
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class)))
        .thenReturn(callResult(new MorningAdviceResponse(List.of(), List.of(), "")))
        .thenReturn(callResult(new MorningAdviceResponse(List.of(), List.of(), "저녁 관망 판단을 바꿀 만한 새로운 신호가 없습니다.")));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.llmCalls()).isEqualTo(2);
    assertThat(run.decideStatus().name()).isEqualTo("SUCCESS");
    verify(adviceWriter).insertHeader(any());
    verify(promptInputs).upsert(any());
    verify(notifier).publish(any());
  }

  @Test
  @DisplayName("Slack의 예상 갭 비교값은 설정에 따라 갭 또는 종가 표준편차를 표시한다")
  void sigmaBasis() {
    MorningAdviseJob job = job(at0740);
    assertThat(MorningAdviseJob.overnightLines(job.overnight(today, evening))).anyMatch(l -> l.contains("갭 σ 1.00%"));
    properties.getMorning().setSigmaBasis(AdvisorProperties.Morning.SigmaBasis.CLOSE);
    assertThat(MorningAdviseJob.overnightLines(job.overnight(today, evening))).anyMatch(l -> l.contains("종가 σ 2.00%"));
  }

  @Test
  @DisplayName("보정 요청 자체가 실패하면 최초 원문만 보존하고 추천은 발행하지 않는다")
  void retryThrows() {
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class)))
        .thenReturn(callResult(new MorningAdviceResponse(List.of(), List.of(), "")))
        .thenThrow(new IllegalStateException("재요청 실패"));
    AdvisorExecution run = execution();
    job(at0740).execute(run);
    assertThat(run.decideStatus().name()).isEqualTo("PARTIAL");
    assertThat(run.metadata("judgeAttempts")).isEqualTo(2);
    verify(promptInputs).upsert(any());
    verify(adviceWriter, never()).insertHeader(any());
    verify(notifier, never()).publish(any());
  }

  @Test
  @DisplayName("첫 응답 직후 08:50이면 재호출 없이 스냅샷만 보존한다")
  @SuppressWarnings("unchecked")
  void deadlineWhileJudging() {
    Clock clock = mock(Clock.class);
    when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    when(clock.instant()).thenReturn(at0740, at0740, Instant.parse("2026-09-24T23:50:00Z"));
    ObjectProvider<Clock> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable(any())).thenReturn(clock);
    when(judge.call(anyString(), anyString(), anyString(), eq(MorningAdviceResponse.class)))
        .thenReturn(callResult(new MorningAdviceResponse(List.of(), List.of(), "")));
    AdvisorExecution run = execution();
    new MorningAdviseJob(properties, calendar, adviceWriter, promptInputs, morningChecks, links, new PromptResources(), judge, notifier,
        provider, tx).execute(run);
    assertThat(run.skipReason()).contains("08:50");
    assertThat(run.llmCalls()).isEqualTo(1);
    verify(promptInputs).upsert(any());
    verify(adviceWriter, never()).insertHeader(any());
  }

  private MorningAdviseJob job(Instant now) {
    return new MorningAdviseJob(properties, calendar, adviceWriter, promptInputs, morningChecks, links, new PromptResources(), judge, notifier,
        clockProvider(now), tx);
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<Clock> clockProvider(Instant fixedNow) {
    ObjectProvider<Clock> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable(any())).thenReturn(Clock.fixed(fixedNow, ZoneOffset.UTC));
    return provider;
  }

  private static MarketJudgeClient.CallResult<MorningAdviceResponse> callResult(MorningAdviceResponse response) {
    return new MarketJudgeClient.CallResult<>(response, "{}", null, 0, 0, "judge-model", "resp_1", Map.of(), null);
  }

  private static PickRow pick(String ticker, int rank, double conviction) {
    return PickRow.builder().ticker(ticker).pickRank(rank).direction(PickDirection.LONG).conviction(conviction).thesis("기관 매수와 업종 상승으로 실적 개선이 기대됩니다.").riskNote("업종 급락 시 동반 하락 위험")
        .cited(List.of()).citedNews(List.of()).build();
  }

  private static CandidateRow cand(String ticker) {
    return CandidateRow.builder().ticker(ticker).quantRank(1).quantScore(0.5).stockName("종목" + ticker).marketType("KOSPI").benchIndexCode("0001")
        .sectorCode("0013").signals(Map.of()).features(Map.of()).build();
  }

  private AdvisorExecution execution() {
    AdvisorRun run = AdvisorRun.builder().runId(71L).jobType(AdvisorJobType.MORNING_ADVISE).triggerType(AdvisorTriggerType.SCHEDULER).baseDate(today).build();
    return new AdvisorExecution(run, today, properties);
  }
}
