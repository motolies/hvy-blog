package kr.hvy.blog.modules.stock.client;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;
import kr.hvy.blog.modules.stock.domain.entity.StockKisToken;
import kr.hvy.blog.modules.stock.repository.StockKisTokenRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * KIS 접근토큰 제공자. 프로세스 내 캐시 → DB(발급기) 순으로 조회한다.
 * <p>
 * 규칙: ① 만료 10분 전부터 갱신 ② 발급은 1분 1회이므로 게이트에 걸리면 기존 토큰 유지
 * ③ 인프로세스 {@link ReentrantLock} + 발급기의 분산락으로 크론/수동/다중 인스턴스 경합을 직렬화한다
 * ④ 발급이 <b>실패</b>하면 issue-interval(1분 1회) 동안 토큰 엔드포인트를 다시 부르지 않는다 — 갱신 시점 실패가 종목마다 재발급 호출로 번지지 않게.
 * 그동안 일반 조회는 기존 토큰이 아직 실제로 유효하면(갱신 구간) 그 토큰을 쓰고, 아니면 즉시 {@link KisTokenException} 으로 실패한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KisTokenManager {

  private final KisTokenIssuer issuer;
  private final StockKisTokenRepository repository;
  private final KisProperties properties;
  private final ReentrantLock lock = new ReentrantLock();
  private volatile StockKisToken cached;
  /** 직전 발급 실패 시각 (성공하면 지운다) */
  private volatile Instant issueFailedAt;
  /** 직전 발급 실패 (억제 중 실패에 상태·코드를 그대로 싣는다) */
  private volatile KisTokenException lastIssueFailure;

  /**
   * 유효한 접근토큰을 돌려준다. 캐시가 유효하면 DB 를 보지 않는다. 발급을 못 하면 {@link KisTokenException}.
   */
  public String getAccessToken() {
    StockKisToken token = cached;
    if (token != null && token.isValidAt(Instant.now(), buffer())) {
      return token.getAccessToken();
    }
    lock.lock();
    try {
      token = cached;
      Instant now = Instant.now();
      if (token != null && token.isValidAt(now, buffer())) {
        return token.getAccessToken();
      }
      return issue(false, now);
    } finally {
      lock.unlock();
    }
  }

  /**
   * 401 등 토큰 무효 응답을 받은 호출부가 강제 갱신을 요청한다. 1분 게이트에 걸리면 기존 토큰이 그대로 돌아온다.
   * 직전 발급 실패 후 억제 시간 안이거나 발급이 실패하면 {@link KisTokenException} — 무효라고 들은 기존 토큰으로 되돌아가지 않는다.
   */
  public String forceRefresh() {
    lock.lock();
    try {
      return issue(true, Instant.now());
    } finally {
      lock.unlock();
    }
  }

  /**
   * 발급기 호출(잠금 안에서만 부른다). 직전 실패 후 억제 시간 안이면 엔드포인트를 부르지 않는다. 발급 실패·억제 중에는 일반 조회(force=false)에 한해
   * 아직 만료되지 않은 기존 토큰을 돌려주고, 그것도 없으면 실패를 던진다.
   */
  private String issue(boolean force, Instant now) {
    KisTokenException failure = suppressedFailure(now);
    if (failure == null) {
      try {
        StockKisToken token = issuer.issue(force);
        cached = token;
        issueFailedAt = null;
        lastIssueFailure = null;
        return token.getAccessToken();
      } catch (RuntimeException e) {
        failure = KisTokenException.wrap(e);
        issueFailedAt = now;
        lastIssueFailure = failure;
        log.warn("KIS 토큰 발급 실패 — {}초 동안 재발급을 억제합니다(force={}): {}", issueInterval().toSeconds(), force, failure.getMessage());
      }
    }
    StockKisToken usable = force ? null : unexpiredToken(now);
    if (usable != null) {
      return usable.getAccessToken();
    }
    throw failure;
  }

  /**
   * 직전 발급 실패 후 issue-interval 이 지나지 않았으면 그 실패의 상태·코드를 실은 억제 실패를, 아니면 null 을 돌려준다.
   */
  private KisTokenException suppressedFailure(Instant now) {
    Instant failedAt = issueFailedAt;
    KisTokenException last = lastIssueFailure;
    if (failedAt == null || last == null || !now.isBefore(failedAt.plus(issueInterval()))) {
      return null;
    }
    return new KisTokenException(last.getHttpStatus(), last.getErrorCode(), last.getResponseBody(),
        "KIS 토큰 재발급 억제 중(직전 실패 " + failedAt + ", " + issueInterval().toSeconds() + "초 뒤 재시도): " + last.getMessage(), last);
  }

  /**
   * 갱신 구간(refresh-buffer)이라 갱신 대상이지만 아직 만료되지 않은 토큰. 없거나 조회가 실패하면 null.
   */
  private StockKisToken unexpiredToken(Instant now) {
    try {
      StockKisToken token = current();
      return token != null && token.isValidAt(now, Duration.ZERO) ? token : null;
    } catch (RuntimeException e) {
      log.warn("KIS 토큰 조회 실패(무시): {}", e.toString());
      return null;
    }
  }

  private Duration issueInterval() {
    return properties.getToken().getIssueInterval();
  }

  /**
   * 장시간 잡 시작 전에 호출한다. 예상 소요 시간 안에 만료될 토큰이면 선제 갱신한다.
   */
  public void ensureValidFor(Duration expectedDuration) {
    StockKisToken token = current();
    Instant needUntil = Instant.now().plus(expectedDuration).plus(buffer());
    if (token == null || token.getExpiresAt().isBefore(needUntil)) {
      log.info("KIS 토큰 잔여 시간이 예상 소요({})보다 짧아 선제 갱신합니다", expectedDuration);
      forceRefresh();
    }
  }

  /**
   * 관리자 화면용 상태. 토큰 값은 포함하지 않는다.
   */
  public KisTokenStatus status() {
    StockKisToken token = current();
    if (token == null) {
      return KisTokenStatus.absent(properties.isConfigured());
    }
    return KisTokenStatus.of(properties.isConfigured(), token.getIssuedAt(), token.getExpiresAt());
  }

  private StockKisToken current() {
    StockKisToken token = cached;
    if (token == null) {
      token = repository.findById(StockKisToken.KEY_REAL).orElse(null);
      cached = token;
    }
    return token;
  }

  private Duration buffer() {
    return properties.getToken().getRefreshBuffer();
  }
}
