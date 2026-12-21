package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.client.KisProperties;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.model.DailyPriceRow;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 일일 증분 파이프라인(DAILY, 평일 18:30 KST). 단계 순서가 단일 출처다:
 * INDEX → PRICE → VALUATION → INVESTOR → MARKET_INVESTOR → ETF_NAV → STATS(kis.stats.enabled) → CA_HINT → VALIDATE → DERIVED.
 * 단계 실패는 다음 단계를 막지 않지만, PRICE 실패 시 DERIVED 는 건너뛴다(잘못된 가격 위에 지표를 만들지 않는다).
 * 기준일은 요청 endDate(자정을 넘긴 보충), 없으면 오늘(KST)이고 run.target_date·휴장일 판정·VALIDATE 가 모두 이 날짜를 쓴다.
 * 기준일이 휴장일이면 run 기록만 남기고 끝낸다(force 로 무시 가능). VALUATION(현재가 스냅샷)은 기준일이 오늘이고 개장일이며
 * 장 마감 뒤일 때만 돌고, 아니면 사유와 함께 SKIPPED 로 남는다(force 여도 같다 — 직전 개장일 값을 다른 날짜로 저장하지 않는다).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StockDailyPipelineJob implements CollectJob {

  private final MarketCalendarService calendarService;
  private final TargetResolver targetResolver;
  private final StockIndexCollectService indexService;
  private final StockDailyPriceCollectService priceService;
  private final StockValuationCollectService valuationService;
  private final StockInvestorCollectService investorService;
  private final CorporateActionCollectService corporateActionService;
  private final CollectValidationService validationService;
  private final DerivedMetricRefreshService derivedRefreshService;
  private final StockMarketStatCollectService marketStatService;
  private final StockEtfNavCollectService etfNavService;
  private final StockMarketInvestorCollectService marketInvestorService;
  private final KisProperties properties;

  @Override
  public CollectJobType jobType() {
    return CollectJobType.DAILY;
  }

  /**
   * run.target_date = 기준일(요청 endDate, 없으면 오늘). 미래 날짜는 run 을 만들기 전에 400 으로 거부한다.
   */
  @Override
  public LocalDate targetDate(BackfillRequest request) {
    return baseDate(request);
  }

  /**
   * 기준일: 요청 endDate 가 있으면 그 날짜(자정을 넘긴 보충), 없으면 오늘(KST). 오늘 이후면 {@link CollectRequestException}.
   */
  static LocalDate baseDate(BackfillRequest request) {
    LocalDate today = MarketClock.today();
    LocalDate base = Optional.ofNullable(request.endDate()).orElse(today);
    if (base.isAfter(today)) {
      throw new CollectRequestException("DAILY 기준일(endDate) " + base + " 이 오늘(" + today + ") 이후입니다");
    }
    return base;
  }

  @Override
  public void execute(CollectExecution execution) {
    LocalDate baseDate = baseDate(execution.request());
    execution.putMetadata("baseDate", baseDate.toString());
    if (!execution.request().isForce() && !calendarService.isTradingDay(baseDate)) {
      execution.putMetadata("skipped", "휴장일 " + baseDate);
      log.info("일일 수집 건너뜀(휴장일): {}", baseDate);
      return;
    }
    List<String> tickers = targetResolver.activeTickers();
    execution.putMetadata("targets", tickers.size());
    PipelineSteps steps = new PipelineSteps(execution);
    List<DailyPriceRow> hints = new ArrayList<>();

    steps.run("INDEX", () -> indexService.collectRecent(execution, indexService.indexCodes()));
    boolean priceOk = steps.run("PRICE", () -> hints.addAll(priceService.collectRecent(execution, tickers).actionHints()));
    Optional<String> valuationSkip = valuationService.snapshotSkipReason(baseDate);
    if (valuationSkip.isEmpty()) {
      steps.run("VALUATION", () -> valuationService.collectSnapshot(execution, tickers, baseDate));
    } else {
      log.warn("VALUATION 단계 건너뜀(현재가 스냅샷은 기준일 당일 장 마감 후에만 적재): {}", valuationSkip.get());
      steps.skip("VALUATION", valuationSkip.get());
    }
    steps.run("INVESTOR", () -> investorService.collectRecent(execution, tickers));
    steps.run("MARKET_INVESTOR", () -> marketInvestorService.collectRecent(execution));
    steps.run("ETF_NAV", () -> etfNavService.collectRecent(execution, targetResolver.activeTickers(StockEtfNavCollectService.ETF_GROUPS)));
    if (properties.getStats().isEnabled()) {
      steps.run("STATS", () -> marketStatService.collectRecent(execution, tickers));
    } else {
      steps.skip("STATS", "kis.stats.enabled=false");
    }
    steps.run("CA_HINT", () -> {
      int recorded = corporateActionService.recordChartHints(hints);
      execution.putMetadata("chartHints", recorded);
    });
    steps.run("VALIDATE", () -> validationService.validate(execution, baseDate));
    if (priceOk) {
      steps.run("DERIVED", () -> derivedRefreshService.refreshAll(execution));
    } else {
      steps.skip("DERIVED", "PRICE 단계 실패");
    }
    steps.finish();
  }
}
