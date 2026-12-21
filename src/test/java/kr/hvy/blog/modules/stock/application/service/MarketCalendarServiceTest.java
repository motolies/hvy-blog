package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Optional;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketHolidayWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketIndexWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 영업일 판정(2026-12): 과거 날짜는 실제 거래 발생일(vw_stock_market_calendar)이 정본이고, 뷰가 덮지 않는 구간과 오늘·미래는 휴장일 테이블 규칙.
 */
class MarketCalendarServiceTest {

  private final MarketHolidayWriter holidayWriter = mock(MarketHolidayWriter.class);
  private final MarketIndexWriter indexWriter = mock(MarketIndexWriter.class);
  private final MarketCalendarService service = new MarketCalendarService(mock(KisMarketDataPort.class), holidayWriter,
      new KisProperties(), indexWriter);

  /** 오늘 이전의 가장 가까운 수요일(평일) */
  private static LocalDate pastWednesday() {
    return MarketClock.today().minusDays(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.WEDNESDAY));
  }

  @Test
  @DisplayName("과거 평일인데 휴장일 테이블에 빠진 임시공휴일: 뷰에 거래가 없으면 휴장으로 판정한다")
  void pastMissingHolidayFollowsActualTrades() {
    LocalDate day = pastWednesday();
    when(indexWriter.tradedOnCalendar(day)).thenReturn(Optional.of(false));
    when(holidayWriter.findOpen(day)).thenReturn(Optional.empty());

    assertThat(service.isTradingDay(day)).isFalse();
    verify(holidayWriter, never()).findOpen(day);
  }

  @Test
  @DisplayName("과거 날짜라도 뷰가 덮지 않는 구간(수집 시작 이전·미수집)이면 휴장일 테이블, 없으면 평일=개장으로 폴백한다")
  void pastOutsideViewFallsBackToHolidayRule() {
    LocalDate wednesday = pastWednesday();
    LocalDate sunday = wednesday.with(TemporalAdjusters.previous(DayOfWeek.SUNDAY));
    when(indexWriter.tradedOnCalendar(any())).thenReturn(Optional.empty());
    when(holidayWriter.findOpen(any())).thenReturn(Optional.empty());

    assertThat(service.isTradingDay(wednesday)).isTrue();
    assertThat(service.isTradingDay(sunday)).isFalse();

    when(holidayWriter.findOpen(wednesday)).thenReturn(Optional.of(false));
    assertThat(service.isTradingDay(wednesday)).isFalse();
  }

  @Test
  @DisplayName("오늘·미래는 뷰를 보지 않고 기존 휴장일 테이블 규칙을 쓴다")
  void todayAndFutureUseHolidayTable() {
    LocalDate today = MarketClock.today();
    LocalDate future = today.plusDays(30);
    when(holidayWriter.findOpen(today)).thenReturn(Optional.of(true));
    when(holidayWriter.findOpen(future)).thenReturn(Optional.of(false));

    assertThat(service.isTradingDay(today)).isTrue();
    assertThat(service.isTradingDay(future)).isFalse();
    verify(indexWriter, never()).tradedOnCalendar(any());
  }

  @Test
  @DisplayName("직전 개장일 탐색도 같은 규칙: 어제가 누락된 임시공휴일이면 그 전 거래일을 돌려준다")
  void lastTradingDaySkipsActualHoliday() {
    LocalDate wednesday = pastWednesday();
    LocalDate tuesday = wednesday.minusDays(1);
    when(indexWriter.tradedOnCalendar(wednesday)).thenReturn(Optional.of(false));
    when(indexWriter.tradedOnCalendar(tuesday)).thenReturn(Optional.of(true));

    assertThat(service.lastTradingDayOnOrBefore(wednesday)).isEqualTo(tuesday);
  }
}
