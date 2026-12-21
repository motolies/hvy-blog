package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.AdvisorProperties;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.code.DataQuality;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.repository.jdbc.AdviceWriter;
import kr.hvy.blog.modules.stock.application.service.MarketCalendarService;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.code.CollectStatus;
import kr.hvy.blog.modules.stock.domain.code.TriggerType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectRun;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.StockCollectRunRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

/**
 * 게이트 판정을 고정한다: 휴장일·이미 판단·데이터 없음·DAILY 미완료(마감 전 대기/후 경보)·필수 단계 실패·결손일 DEGRADED·과거 날짜 수동.
 */
class AdvisorGateServiceTest {

  private final StockCollectRunRepository runs = mock(StockCollectRunRepository.class);
  private final MarketCalendarService calendar = mock(MarketCalendarService.class);
  private final AdviceWriter adviceWriter = mock(AdviceWriter.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());
  private final LocalDate today = MarketClock.today();
  private AdvisorGateService gate;

  @BeforeEach
  void setUp() {
    gate = new AdvisorGateService(runs, calendar, adviceWriter, jdbc, properties);
    when(calendar.isTradingDay(any())).thenReturn(true);
    when(adviceWriter.find(any(), any(), any())).thenReturn(Optional.empty());
    when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(2700);
  }

  @Test
  @DisplayName("휴장일이면 실행하지 않고 조용히 대기한다")
  void holiday() {
    when(calendar.isTradingDay(today)).thenReturn(false);
    AdvisorGateService.Decision d = gate.decide(today, LocalTime.of(19, 30));
    assertThat(d.ready()).isFalse();
    assertThat(d.waitQuietly()).isTrue();
    assertThat(d.reason()).contains("휴장일");
  }

  @Test
  @DisplayName("이미 LIVE 판단이 있으면 멱등 종료")
  void alreadyDone() {
    when(adviceWriter.find(today, AdviceKind.DAILY, AdviceVariant.LIVE)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(1L).build()));
    AdvisorGateService.Decision d = gate.decide(today, LocalTime.of(19, 30));
    assertThat(d.alreadyDone()).isTrue();
    assertThat(d.ready()).isFalse();
    assertThat(d.waitQuietly()).isTrue();
  }

  @Test
  @DisplayName("회귀: DAILY 판단이 이미 있어도 품질은 실제 DAILY 수집 결과로 평가한다 — 결손일이면 DEGRADED(H20·H60·H180·ADHOC 가 이 값을 기록한다)")
  void alreadyDoneStillEvaluatesQuality() {
    when(adviceWriter.find(today, AdviceKind.DAILY, AdviceVariant.LIVE)).thenReturn(Optional.of(AdviceHeader.builder().adviceId(1L).build()));
    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any()))
        .thenReturn(Optional.of(run(List.of(step("PRICE", "OK"), step("VALUATION", "FAILED"), step("DERIVED", "OK")))));
    AdvisorGateService.Decision degraded = gate.decide(today, LocalTime.of(20, 10));
    assertThat(degraded.alreadyDone()).isTrue();
    assertThat(degraded.dataReady()).as("다른 필드 뜻은 그대로").isTrue();
    assertThat(degraded.pastDeadline()).isFalse();
    assertThat(degraded.tradingDay()).isTrue();
    assertThat(degraded.quality()).isEqualTo(DataQuality.DEGRADED);

    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any()))
        .thenReturn(Optional.of(run(List.of(step("PRICE", "OK"), step("DERIVED", "OK"), step("STATS", "SKIPPED")))));
    assertThat(gate.decide(today, LocalTime.of(20, 10)).quality()).isEqualTo(DataQuality.OK);
  }

  @Test
  @DisplayName("오늘 DAILY 가 안 끝났으면 마감 전엔 조용히 대기, 마감 후엔 경보 대상")
  void dailyNotFinished() {
    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any())).thenReturn(Optional.empty());
    AdvisorGateService.Decision before = gate.decide(today, LocalTime.of(19, 40));
    assertThat(before.ready()).isFalse();
    assertThat(before.pastDeadline()).isFalse();
    assertThat(before.waitQuietly()).isTrue();

    AdvisorGateService.Decision after = gate.decide(today, LocalTime.of(19, 55));
    assertThat(after.ready()).isFalse();
    assertThat(after.pastDeadline()).isTrue();
    assertThat(after.waitQuietly()).as("마감 후엔 run 을 만들어 SKIPPED + 경보").isFalse();
  }

  @Test
  @DisplayName("DAILY 가 끝났고 PRICE·DERIVED 가 OK 면 준비 완료, 다른 단계 실패는 DEGRADED 로 표시")
  void dailyFinished() {
    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any()))
        .thenReturn(Optional.of(run(List.of(step("PRICE", "OK"), step("VALUATION", "FAILED"), step("DERIVED", "OK"), step("STATS", "SKIPPED")))));
    AdvisorGateService.Decision d = gate.decide(today, LocalTime.of(19, 30));
    assertThat(d.ready()).isTrue();
    assertThat(d.quality()).isEqualTo(DataQuality.DEGRADED);

    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any()))
        .thenReturn(Optional.of(run(List.of(step("PRICE", "OK"), step("DERIVED", "OK"), step("STATS", "SKIPPED")))));
    assertThat(gate.decide(today, LocalTime.of(19, 30)).quality()).as("STATS 건너뜀은 설정이라 정상").isEqualTo(DataQuality.OK);

    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(today), any()))
        .thenReturn(Optional.of(run(List.of(step("PRICE", "FAILED"), step("DERIVED", "SKIPPED")))));
    AdvisorGateService.Decision broken = gate.decide(today, LocalTime.of(19, 56));
    assertThat(broken.ready()).isFalse();
    assertThat(broken.reason()).contains("PRICE·DERIVED");
  }

  @Test
  @DisplayName("파생 지표 행이 없으면 준비되지 않음, 과거 날짜는 데이터만 있으면 진행")
  void dataPresence() {
    when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(0);
    assertThat(gate.decide(today, LocalTime.of(19, 30)).ready()).isFalse();

    when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(2700);
    LocalDate past = today.minusDays(7);
    when(runs.findFirstByJobTypeAndTargetDateAndStatusInOrderByStartedAtDesc(eq(CollectJobType.DAILY), eq(past), any())).thenReturn(Optional.empty());
    AdvisorGateService.Decision d = gate.decide(past, LocalTime.of(10, 0));
    assertThat(d.ready()).isTrue();
    assertThat(d.pastDeadline()).isFalse();
    assertThat(d.quality()).isEqualTo(DataQuality.OK);
  }

  @Test
  @DisplayName("H180 월간: 첫 5거래일 안이고 이번 달 LIVE H180 이 없으면 발행 대상 — 지난달 판단만 있으면 true, 이번 달 있으면 false, 6번째 거래일·판단 없음 첫 거래일")
  void h180Due() {
    // 2026-10: 01(목) 휴장 가정 없이 주말만 휴장 → 01(1)·02(2)·05(3)·06(4)·07(5)·08(6)
    when(calendar.isTradingDay(any())).thenAnswer(inv -> {
      LocalDate d = inv.getArgument(0);
      return d.getDayOfWeek() != java.time.DayOfWeek.SATURDAY && d.getDayOfWeek() != java.time.DayOfWeek.SUNDAY;
    });
    LocalDate third = LocalDate.of(2026, 10, 5);
    when(adviceWriter.findLatest(AdviceKind.H180, AdviceVariant.LIVE, third))
        .thenReturn(Optional.of(AdviceHeader.builder().adviceId(9L).baseDate(LocalDate.of(2026, 9, 1)).build()));
    assertThat(gate.h180Due(third)).as("9월 판단만 있음 → 10월 3번째 거래일 따라잡기").isTrue();

    LocalDate fourth = LocalDate.of(2026, 10, 6);
    when(adviceWriter.findLatest(AdviceKind.H180, AdviceVariant.LIVE, fourth))
        .thenReturn(Optional.of(AdviceHeader.builder().adviceId(10L).baseDate(LocalDate.of(2026, 10, 5)).build()));
    assertThat(gate.h180Due(fourth)).as("이번 달 이미 발행").isFalse();

    LocalDate sixth = LocalDate.of(2026, 10, 8);
    when(adviceWriter.findLatest(AdviceKind.H180, AdviceVariant.LIVE, sixth)).thenReturn(Optional.empty());
    assertThat(gate.h180Due(sixth)).as("창(5) 밖").isFalse();

    LocalDate first = LocalDate.of(2026, 10, 1);
    when(adviceWriter.findLatest(AdviceKind.H180, AdviceVariant.LIVE, first)).thenReturn(Optional.empty());
    assertThat(gate.h180Due(first)).as("판단 없음·첫 거래일").isTrue();
  }

  private static StockCollectRun run(List<Map<String, Object>> steps) {
    return StockCollectRun.builder().runId(77L).jobType(CollectJobType.DAILY).triggerType(TriggerType.SCHEDULER).status(CollectStatus.SUCCESS)
        .metadataJson(Map.of("steps", steps)).build();
  }

  private static Map<String, Object> step(String name, String status) {
    return Map.of("step", name, "status", status);
  }
}
