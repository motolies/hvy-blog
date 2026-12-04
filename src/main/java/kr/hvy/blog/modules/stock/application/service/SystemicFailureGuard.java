package kr.hvy.blog.modules.stock.application.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import kr.hvy.blog.modules.stock.client.KisApiException;

/**
 * 체계적 실패 차단기. 종목 단위 수집은 실패를 삼키고 계속 가는데, KIS 가 API 자체를 거절하는 상황(점검·권한·KIS 측 변경)에서는
 * 전 종목이 같은 업무 오류로 끝까지 실패한다(2026-11-29 WEEKLY run=430: 재무 2,725종목 전부 OPSQ0001).
 * 성공이 한 건도 없는 채로 같은 msg_cd 의 재시도 불가 업무 오류가 임계만큼 쌓이면 열리고, 호출부는 남은 대상을 건너뛴다.
 * <p>
 * 한 건이라도 성공하면 "API 는 살아 있고 종목별 문제"이므로 영구히 해제된다. 여러 가상 스레드에서 함께 쓴다.
 */
final class SystemicFailureGuard {

  /** 성공 없이 같은 오류가 이만큼 쌓이면 연다. 동시 실행 수(kis.backfill.concurrency)보다 충분히 커야 우연한 묶음에 열리지 않는다 */
  static final int DEFAULT_THRESHOLD = 20;

  private final int threshold;
  private final Map<String, AtomicInteger> failuresByCode = new ConcurrentHashMap<>();
  private volatile boolean succeeded = false;
  private volatile String trippedCode;

  SystemicFailureGuard() {
    this(DEFAULT_THRESHOLD);
  }

  SystemicFailureGuard(int threshold) {
    this.threshold = threshold;
  }

  /**
   * 대상 1개가 성공했다. 이후로는 열리지 않는다.
   */
  void onSuccess() {
    succeeded = true;
  }

  /**
   * 대상 1개가 실패했다. msg_cd 가 있는 재시도 불가 KIS 업무 오류만 센다(네트워크·한도 소진은 일시적이라 제외).
   */
  void onFailure(RuntimeException e) {
    if (succeeded || !(e instanceof KisApiException kis) || kis.isRetryable() || kis.getMsgCd() == null) {
      return;
    }
    int count = failuresByCode.computeIfAbsent(kis.getMsgCd(), key -> new AtomicInteger()).incrementAndGet();
    if (count >= threshold && !succeeded) {
      trippedCode = kis.getMsgCd();
    }
  }

  /**
   * 차단기가 열렸는지. 열렸으면 호출부는 남은 대상을 호출 없이 건너뛴다.
   */
  boolean isOpen() {
    return trippedCode != null;
  }

  /**
   * 차단기를 연 msg_cd (열리지 않았으면 null).
   */
  String trippedCode() {
    return trippedCode;
  }

  int threshold() {
    return threshold;
  }
}
