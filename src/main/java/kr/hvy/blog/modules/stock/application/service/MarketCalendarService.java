package kr.hvy.blog.modules.stock.application.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.client.dto.KisHolidayResponse;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.model.HolidayRow;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketHolidayWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketIndexWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 영업일 캘린더(HOLIDAY 잡 + 판정). 오늘·미래 판정은 tb_stock_market_holiday(없으면 평일=개장), 과거(오늘 이전) 정본은
 * vw_stock_market_calendar(KOSPI 지수 일봉 날짜 = 실제 거래 발생일)다 — 2026-12 이전엔 과거도 휴장일 테이블만 봐서 테이블에 빠진
 * 임시공휴일을 개장일로 판정할 수 있었고, 그 판정을 쓰는 advisor 게이트·점검 잡이 오경보·SKIP 할 수 있었다. 뷰가 덮지 않는 구간(수집 시작 이전·아직 수집 전)은 기존 규칙으로 폴백한다.
 * 휴장일 API 는 원장 연동이라 하루 1회 호출이 권고되므로 스케줄러는 1페이지, 백필 트리거는 최대 페이지를 쓴다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MarketCalendarService implements CollectJob {

  private final KisMarketDataPort marketDataPort;
  private final MarketHolidayWriter holidayWriter;
  private final KisProperties properties;
  private final MarketIndexWriter indexWriter;

  @Override
  public CollectJobType jobType() {
    return CollectJobType.HOLIDAY;
  }

  /**
   * 오늘 기준 1페이지(약 1개월)를 받는다. startDate 를 지정하면 백필 의도로 보고 그 날부터 최대 페이지를 받는다.
   * 휴장일 API 는 원장 연동이라 평소에는 하루 1호출로 제한한다.
   */
  @Override
  public void execute(CollectExecution execution) {
    LocalDate requested = execution.request().startDate();
    LocalDate base = Optional.ofNullable(requested).orElse(MarketClock.today());
    int pages = requested == null ? 1 : properties.getCalendar().getMaxPages();
    int rows = collect(execution, base, pages);
    execution.addRows(rows);
    execution.targetDone();
  }

  /**
   * 기준일부터 maxPages 페이지를 받아 저장하고 변경 행 수를 돌려준다.
   */
  public int collect(CollectExecution execution, LocalDate base, int maxPages) {
    List<KisHolidayResponse.Day> days = marketDataPort.fetchHolidays(base, maxPages, execution.context("HOLIDAY"));
    List<HolidayRow> rows = StockRowMapper.toHolidayRows(days);
    int changed = holidayWriter.upsert(rows);
    LocalDate min = rows.stream().map(HolidayRow::tradeDate).min(LocalDate::compareTo).orElse(null);
    LocalDate max = rows.stream().map(HolidayRow::tradeDate).max(LocalDate::compareTo).orElse(null);
    execution.putMetadata("holidayFrom", min == null ? null : min.toString());
    execution.putMetadata("holidayTo", max == null ? null : max.toString());
    execution.putMetadata("holidayDays", rows.size());
    log.info("휴장일 수집: base={}, days={}, changed={}, range={}~{}", base, rows.size(), changed, min, max);
    return changed;
  }

  /**
   * 개장일 여부. 오늘(KST) 이전 날짜는 실제 거래 발생일 뷰가 덮는 구간이면 그것을 따르고, 아니면(오늘·미래·뷰 구간 밖) 휴장일 테이블,
   * 테이블에도 없으면 평일이면 개장으로 본다(보수적 기본값 — 잡을 건너뛰는 쪽이 더 위험).
   */
  public boolean isTradingDay(LocalDate date) {
    if (date.isBefore(MarketClock.today())) {
      Optional<Boolean> traded = indexWriter.tradedOnCalendar(date);
      if (traded.isPresent()) {
        return traded.get();
      }
    }
    return holidayWriter.findOpen(date).orElseGet(() -> isWeekday(date));
  }

  /**
   * 캘린더에 해당 일자가 수집되어 있는지.
   */
  public boolean isKnown(LocalDate date) {
    return holidayWriter.findOpen(date).isPresent();
  }

  /**
   * date 이하의 가장 최근 개장일. 캘린더 범위를 벗어나면 주말만 피한다.
   */
  public LocalDate lastTradingDayOnOrBefore(LocalDate date) {
    LocalDate cursor = date;
    for (int i = 0; i < 15; i++) {
      if (isTradingDay(cursor)) {
        return cursor;
      }
      cursor = cursor.minusDays(1);
    }
    return cursor;
  }

  static boolean isWeekday(LocalDate date) {
    DayOfWeek day = date.getDayOfWeek();
    return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
  }
}
