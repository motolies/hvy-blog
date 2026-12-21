package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import kr.hvy.blog.modules.stock.application.dto.BackfillRequest;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;

/**
 * 수집 잡 1개. 오케스트레이터가 run 생명주기(생성·카운터·종료·Slack)를 감싸므로 구현체는 본문만 쓴다.
 * 종목 단위 실패는 예외를 던지지 말고 {@link CollectExecution#recordFailure} 로 누적한다.
 * 잡 전체를 중단해야 하는 오류만 예외로 전파한다(run FAILED).
 */
public interface CollectJob {

  CollectJobType jobType();

  void execute(CollectExecution execution);

  /**
   * run.target_date 로 남길 대상일. 기본은 오늘(KST)이고, 요청 날짜를 기준일로 쓰는 잡(DAILY)만 재정의한다.
   * run 을 만들기 전에 불리므로 요청이 잘못됐으면 {@link CollectRequestException}(400) 으로 거부할 수 있다.
   */
  default LocalDate targetDate(BackfillRequest request) {
    return MarketClock.today();
  }
}
