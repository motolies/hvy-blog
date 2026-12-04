package kr.hvy.blog.modules.stock.application.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import kr.hvy.blog.modules.stock.client.FinancialKind;
import kr.hvy.blog.modules.stock.client.KisMarketDataPort;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.entity.StockCollectCheckpoint;
import kr.hvy.blog.modules.stock.domain.model.FinancialRow;
import kr.hvy.blog.modules.stock.repository.jdbc.StockFinancialWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 재무제표 수집(FINANCIAL_BACKFILL 잡 + 주간 재조회). 종목당 12호출(FinancialKind 6종 × 연/분기).
 * 값이 바뀐 결산기만 revision_seq+1 로 쌓이므로 주간 재조회는 정정 공시 감지기 역할을 한다.
 * 연간은 마스터 결산월 행만 남긴다(FinancialRowMapper — KIS 연간 응답 끝의 진행 중 회계연도 중간기간 제외, 2026-10-16).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockFinancialCollectService implements CollectJob {

  private static final int RESUMABLE_FETCH_LIMIT = 10_000;

  private final KisMarketDataPort marketDataPort;
  private final StockFinancialWriter financialWriter;
  private final TargetResolver targetResolver;
  private final ConcurrentTargetRunner runner;
  private final CollectCheckpointService checkpointService;

  @Override
  public CollectJobType jobType() {
    return CollectJobType.FINANCIAL_BACKFILL;
  }

  /**
   * 체크포인트로 재개 가능한 백필. 재무는 페이징이 없어 종목 단위 DONE/FAILED 만 기록한다.
   */
  @Override
  public void execute(CollectExecution execution) {
    List<String> tickers = targetResolver.resolveTickers(execution.request());
    if (tickers.isEmpty()) {
      throw new IllegalStateException("재무 백필 대상 종목이 없습니다. MASTER 잡을 먼저 실행하세요");
    }
    checkpointService.initialize(CollectJobType.FINANCIAL_BACKFILL, tickers, null, execution.request().reset());
    execution.putMetadata("targets", tickers.size());
    java.util.Set<String> targets = new java.util.HashSet<>(tickers);
    List<StockCollectCheckpoint> pending = checkpointService.findResumable(CollectJobType.FINANCIAL_BACKFILL, RESUMABLE_FETCH_LIMIT)
        .stream().filter(cp -> targets.contains(cp.getId().getTargetKey())).toList();
    Map<String, String> settleMonths = targetResolver.settleMonths(tickers);
    SystemicFailureGuard guard = new SystemicFailureGuard();
    AtomicInteger skipped = new AtomicInteger();
    runner.run(execution, pending, checkpoint -> {
      if (guard.isOpen()) {
        // 체크포인트를 건드리지 않아 PENDING 으로 남는다 — 원인 해소 후 같은 잡을 다시 돌리면 이어서 받는다
        skipped.incrementAndGet();
        return;
      }
      String ticker = checkpoint.getId().getTargetKey();
      checkpoint.start(execution.runId());
      StockCollectCheckpoint cp = checkpointService.save(checkpoint);
      try {
        execution.addRows(collectOne(execution, ticker, settleMonths.get(ticker)));
        cp.markDone();
        execution.targetDone();
        guard.onSuccess();
      } catch (RuntimeException e) {
        cp.markFailed(e.getMessage());
        execution.recordFailure(ticker, e.getMessage());
        guard.onFailure(e);
      } finally {
        checkpointService.save(cp);
        execution.flush();
      }
    });
    abortIfSystemic(guard, skipped.get());
  }

  /**
   * 주간 재조회: 체크포인트 없이 전 종목을 다시 받아 정정만 추가한다.
   * KIS 가 재무 API 자체를 거절하면(성공 0건 + 같은 업무 오류 연속) 남은 종목을 건너뛰고 예외로 단계를 FAILED 처리한다.
   */
  public void collectAll(CollectExecution execution, List<String> tickers) {
    Map<String, String> settleMonths = targetResolver.settleMonths(tickers);
    SystemicFailureGuard guard = new SystemicFailureGuard();
    AtomicInteger skipped = new AtomicInteger();
    runner.run(execution, tickers, ticker -> {
      if (guard.isOpen()) {
        skipped.incrementAndGet();
        return;
      }
      try {
        execution.addRows(collectOne(execution, ticker, settleMonths.get(ticker)));
        execution.targetDone();
        guard.onSuccess();
      } catch (RuntimeException e) {
        execution.recordFailure(ticker, e.getMessage());
        guard.onFailure(e);
      }
    });
    execution.flush();
    abortIfSystemic(guard, skipped.get());
  }

  /**
   * 차단기가 열렸으면 예외를 던진다. 주간 파이프라인에서는 PipelineSteps 가 단계 FAILED 로, 단독 백필에서는 오케스트레이터가 run FAILED 로 알린다.
   * Slack 단계 토막이 120자에서 잘리므로 오류 코드·미처리 수를 앞에 둔다.
   */
  private static void abortIfSystemic(SystemicFailureGuard guard, int skipped) {
    if (guard.isOpen()) {
      throw new IllegalStateException(String.format(
          "재무 API 거절(%s) — 성공 0건인 채 %d건 연속이라 중단, 미처리 %d종목. KIS 응답 확인 후 재실행",
          guard.trippedCode(), guard.threshold(), skipped));
    }
  }

  /**
   * 종목 1개: 연간·분기 각각 6종을 FinancialKind 선언 순서로 받아 결산기별로 합친 뒤 리비전 규칙으로 저장한다.
   *
   * @param settleMonth 마스터 결산월. null 이면 연간 행을 거르지 않는다
   */
  int collectOne(CollectExecution execution, String ticker, String settleMonth) {
    int applied = 0;
    for (boolean quarterly : new boolean[]{false, true}) {
      List<List<Map<String, String>>> sources = new ArrayList<>();
      for (FinancialKind kind : FinancialKind.values()) {
        sources.add(marketDataPort.fetchFinancial(kind, ticker, quarterly, execution.context(ticker)));
      }
      List<FinancialRow> rows = FinancialRowMapper.merge(ticker, quarterly, settleMonth, sources);
      applied += financialWriter.apply(ticker, rows);
    }
    return applied;
  }
}
