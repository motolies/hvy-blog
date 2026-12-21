package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import kr.hvy.blog.modules.advisor.application.chat.tool.ToolJson;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 도구 판단 툴킷의 실행 공통 — 툴킷 본문은 {@link #query}(DB) 또는 {@link #external}(KIS) 안에서 돈다. 채팅 ToolSupport 와 같은 규약을 판단용으로 따로 둔다
 * (채팅 설정·요청 범위와 섞지 않는다). 한도·마감·기록은 {@link JudgeToolCallback} 이 맡는다.
 * <ul>
 *   <li>DB 도구: 읽기 전용 트랜잭션 + {@code SET LOCAL statement_timeout}({@value #STATEMENT_TIMEOUT_SECONDS}초)</li>
 *   <li>KIS 도구: <b>트랜잭션을 열지 않는다</b> — 커넥션을 쥔 채 외부 HTTP 를 기다리지 않는다</li>
 *   <li>예외는 밖으로 내지 않고 {@code {"error":…}} 로 바꾼다. 범위(ToolContext 의 세션)가 없으면 internal 오류</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "advisor.enabled", havingValue = "true")
public class JudgeToolSupport {

  /** 판단 도구 SQL 1건의 상한(초) — 후보 30종목 × 최대 20거래일·90일 일정이라 PK 범위 조회로 충분히 짧다 */
  static final int STATEMENT_TIMEOUT_SECONDS = 10;

  private final TransactionTemplate readOnly;
  private final JdbcTemplate jdbc;

  public JudgeToolSupport(PlatformTransactionManager transactionManager, JdbcTemplate jdbc) {
    this.readOnly = new TransactionTemplate(transactionManager);
    this.readOnly.setReadOnly(true);
    this.jdbc = jdbc;
  }

  /**
   * DB 도구 본문 실행: 읽기 전용 트랜잭션 + statement_timeout, 예외 → 오류 맵.
   */
  public Map<String, Object> query(String tool, ToolContext context, Function<JudgeToolSession, Map<String, Object>> body) {
    return run(tool, context, session -> readOnly.execute(status -> {
      jdbc.execute("SET LOCAL statement_timeout = " + STATEMENT_TIMEOUT_SECONDS * 1_000);
      return body.apply(session);
    }));
  }

  /**
   * 외부(KIS) 도구 본문 실행: 트랜잭션 없이, 예외 → 오류 맵. 종목별 실패는 본문이 흡수한다.
   */
  public Map<String, Object> external(String tool, ToolContext context, Function<JudgeToolSession, Map<String, Object>> body) {
    return run(tool, context, body);
  }

  /**
   * 공통: 범위 확인 → 본문 → 예외를 오류 맵으로.
   */
  private Map<String, Object> run(String tool, ToolContext context, Function<JudgeToolSession, Map<String, Object>> body) {
    Optional<JudgeToolSession> session = JudgeToolSession.from(context);
    if (session.isEmpty()) {
      return ToolJson.error(ToolJson.ERROR_INTERNAL, JudgeToolCallback.NO_SESSION_MESSAGE, null);
    }
    long started = System.currentTimeMillis();
    try {
      Map<String, Object> result = body.apply(session.get());
      log.debug("도구 판단 {}: {}ms", tool, System.currentTimeMillis() - started);
      return result == null ? ToolJson.noData(session.get().baseDate()) : result;
    } catch (QueryTimeoutException e) {
      return timeout(tool, started, session.get());
    } catch (DataAccessException e) {
      String message = String.valueOf(e.getMostSpecificCause() == null ? e.getMessage() : e.getMostSpecificCause().getMessage());
      if (message.contains("statement timeout")) {
        return timeout(tool, started, session.get());
      }
      log.warn("도구 판단 DB 오류: tool={}, cause={}", tool, message);
      return ToolJson.error(ToolJson.ERROR_INTERNAL, "조회 중 오류가 났습니다", session.get().baseDate());
    } catch (RuntimeException e) {
      log.warn("도구 판단 오류: tool={}, cause={}", tool, e.toString());
      return ToolJson.error(ToolJson.ERROR_INTERNAL, "조회 중 오류가 났습니다", session.get().baseDate());
    }
  }

  private static Map<String, Object> timeout(String tool, long started, JudgeToolSession session) {
    log.warn("도구 판단 타임아웃: tool={}, {}ms", tool, System.currentTimeMillis() - started);
    return ToolJson.error(ToolJson.ERROR_TIMEOUT, "조회가 " + STATEMENT_TIMEOUT_SECONDS + "초를 넘겨 취소됐습니다", session.baseDate());
  }

  /**
   * 정수 인자를 기본값·상한으로 클램프한다(null·0 이하는 기본값).
   */
  public static int clamp(Integer requested, int defaultValue, int max) {
    if (requested == null || requested <= 0) {
      return defaultValue;
    }
    return Math.min(requested, max);
  }

  /**
   * 소수 2자리 반올림(null·NaN 은 null). 퍼센트 값에 쓴다.
   */
  public static Double r2(Number value) {
    if (value == null) {
      return null;
    }
    double d = value.doubleValue();
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      return null;
    }
    return BigDecimal.valueOf(d).setScale(2, RoundingMode.HALF_UP).doubleValue();
  }

  /**
   * 변화율(%) = (last − first) / |first| × 100. first 가 0·null 이거나 last 가 null 이면 null.
   */
  public static Double changePct(Number first, Number last) {
    if (first == null || last == null || first.doubleValue() == 0) {
      return null;
    }
    return r2((last.doubleValue() - first.doubleValue()) / Math.abs(first.doubleValue()) * 100);
  }

  /**
   * 기준가 대비 괴리율(%) = (target / reference − 1) × 100. 어느 쪽이든 없거나 기준가가 0 이하면 null.
   */
  public static Double gapPct(Number target, Number reference) {
    if (target == null || reference == null || reference.doubleValue() <= 0) {
      return null;
    }
    return r2((target.doubleValue() / reference.doubleValue() - 1) * 100);
  }
}
