package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import kr.hvy.blog.modules.advisor.application.chat.tool.ToolJson;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.stock.client.KisCallContext;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ToolContext;

/**
 * 도구 판단 1회(LLM_TOOLS 섀도의 run 1건)의 도구 실행 범위. Spring AI {@link ToolContext} 에 실어 보내 싱글톤 툴킷이 요청마다 기준일·후보·한도를 받는다
 * (모델에는 노출되지 않는다 — 채팅의 ChatRequestScope 와 같은 방식).
 * <ul>
 *   <li>한도·마감: {@link #admit} 이 호출마다 마감(소프트, 섀도 단계 시작 기준)·총 호출 수·도구별 호출 수를 검사한다. 초과 호출은 실행하지 않는다</li>
 *   <li>후보 제한: 도구의 tickers 는 이번 판단의 후보만 받는다({@link #accept}). 후보 밖은 무시하고 응답에 표시한다</li>
 *   <li>근거 추적: 도구가 실제로 조회한 (도구, 종목)을 남긴다({@link #cover}) — 가드가 "실제로 조회하지 않은 도구를 근거로 쓴 제외" 를 무효로 돌린다</li>
 *   <li>KIS 호출은 run 소속 컨텍스트({@code KisCallContext.of(runId)})를 공유해 기존 리미터·실패 통계를 탄다</li>
 * </ul>
 * 도구 루프는 한 스레드에서 돌지만 병렬 도구 호출에 대비해 상태 변경은 동기화한다.
 */
public final class JudgeToolSession {

  public static final String KEY = "advisor.judge.tools.session";
  /** 도구 1회의 tickers 상한(후보 수 상한과 같다) */
  public static final int MAX_TICKERS = 30;
  static final String DEADLINE_MESSAGE = "처리 시간이 초과되어 더 이상 조회하지 않습니다. 지금까지 얻은 값으로 답하세요";
  static final String LIMIT_MESSAGE = "도구 호출 한도(총 %d회·도구당 %d회)를 넘었습니다. 지금까지 얻은 값으로 답하세요";

  private final long runId;
  private final AdviceVariant variant;
  private final LocalDate baseDate;
  private final Map<String, CandidateRow> candidates;
  private final Instant deadline;
  private final int maxCalls;
  private final int maxCallsPerTool;
  private final KisCallContext kisContext;
  private final AtomicInteger seq;
  private int admitted;
  private int refused;
  private int toolErrors;
  private int tickerErrors;
  private final Map<String, Integer> perTool = new HashMap<>();
  private final Map<String, Set<String>> coverage = new HashMap<>();

  /**
   * @param candidates 이번 판단의 후보(순서 유지) — 도구가 받을 수 있는 종목 전부
   * @param deadline   소프트 마감. 지나면 도구는 실행하지 않고 deadline 오류를 돌려준다
   * @param seqBase    이 run·변형의 기존 마지막 순번(없으면 0) — 기록 순번은 그다음부터
   */
  public JudgeToolSession(long runId, AdviceVariant variant, LocalDate baseDate, List<CandidateRow> candidates, Instant deadline, int maxCalls,
      int maxCallsPerTool, int seqBase) {
    this.runId = runId;
    this.variant = variant;
    this.baseDate = baseDate;
    this.candidates = new LinkedHashMap<>();
    for (CandidateRow candidate : candidates) {
      this.candidates.putIfAbsent(candidate.ticker(), candidate);
    }
    this.deadline = deadline;
    this.maxCalls = Math.max(1, maxCalls);
    this.maxCallsPerTool = Math.max(1, maxCallsPerTool);
    this.kisContext = KisCallContext.of(runId);
    this.seq = new AtomicInteger(Math.max(0, seqBase));
  }

  /**
   * ToolContext 에 넣을 맵.
   */
  public Map<String, Object> toToolContext() {
    return Map.of(KEY, this);
  }

  /**
   * ToolContext 에서 꺼낸다. 범위 없이 부르면(직접 호출·잘못된 배선) 빈 Optional.
   */
  public static Optional<JudgeToolSession> from(ToolContext context) {
    if (context == null || context.getContext() == null) {
      return Optional.empty();
    }
    return context.getContext().get(KEY) instanceof JudgeToolSession session ? Optional.of(session) : Optional.empty();
  }

  /**
   * 도구 1회를 실행해도 되는지 판정한다. 허용이면 호출 수를 올리고 빈 Optional, 아니면 오류 코드(deadline·limit). 거절된 호출은 호출 수에 넣지 않는다.
   */
  public synchronized Optional<String> admit(String toolName, Instant now) {
    if (deadline != null && now.isAfter(deadline)) {
      refused++;
      return Optional.of(ToolJson.ERROR_DEADLINE);
    }
    int used = perTool.getOrDefault(toolName, 0);
    if (admitted >= maxCalls || used >= maxCallsPerTool) {
      refused++;
      return Optional.of(ToolJson.ERROR_LIMIT);
    }
    admitted++;
    perTool.put(toolName, used + 1);
    return Optional.empty();
  }

  /**
   * 거절 사유의 모델용 문구.
   */
  public String refusalMessage(String errorCode) {
    return ToolJson.ERROR_DEADLINE.equals(errorCode) ? DEADLINE_MESSAGE : String.format(LIMIT_MESSAGE, maxCalls, maxCallsPerTool);
  }

  /** 실행된 도구가 오류 응답(bad_argument·timeout·internal)을 돌려줬다 */
  public synchronized void toolError() {
    toolErrors++;
  }

  /** KIS 도구에서 종목 하나가 실패했다(나머지 종목은 응답에 있다) */
  public synchronized void tickerError() {
    tickerErrors++;
  }

  /** 다음 기록 순번 */
  public int nextSeq() {
    return seq.incrementAndGet();
  }

  /**
   * 요청 tickers 를 후보로 거른다: 공백 제거·중복 제거(순서 유지), 후보 밖은 ignored, 후보가 {@value #MAX_TICKERS}개를 넘으면 앞에서 자른다.
   */
  public Tickers accept(Collection<String> requested) {
    LinkedHashSet<String> distinct = new LinkedHashSet<>();
    if (requested != null) {
      for (String raw : requested) {
        String ticker = StringUtils.trimToNull(raw);
        if (ticker != null) {
          distinct.add(ticker);
        }
      }
    }
    List<String> accepted = new ArrayList<>();
    List<String> ignored = new ArrayList<>();
    boolean truncated = false;
    for (String ticker : distinct) {
      if (!candidates.containsKey(ticker)) {
        ignored.add(ticker);
      } else if (accepted.size() >= MAX_TICKERS) {
        truncated = true;
      } else {
        accepted.add(ticker);
      }
    }
    return new Tickers(List.copyOf(accepted), List.copyOf(ignored), truncated);
  }

  /**
   * 도구가 이 종목들을 실제로 조회했다(응답에 그 종목의 값 또는 "자료 없음" 이 실렸다). 종목별 오류가 난 종목은 넣지 않는다.
   */
  public synchronized void cover(String toolName, Collection<String> tickers) {
    coverage.computeIfAbsent(toolName, k -> new HashSet<>()).addAll(tickers);
  }

  /**
   * 이 도구가 이 종목을 실제로 조회했는가 — 제외 근거 검증용.
   */
  public synchronized boolean covered(String toolName, String ticker) {
    Set<String> tickers = coverage.get(toolName);
    return tickers != null && tickers.contains(ticker);
  }

  /**
   * 실제로 실행된(거절되지 않은) 도구 이름.
   */
  public synchronized Set<String> calledTools() {
    return Set.copyOf(perTool.keySet());
  }

  /**
   * 집계 스냅샷 — guard_json·run 메타용.
   */
  public synchronized Map<String, Object> stats() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("toolCalls", admitted);
    m.put("refused", refused);
    m.put("toolErrors", toolErrors);
    m.put("tickerErrors", tickerErrors);
    m.put("byTool", new TreeMap<>(perTool));
    return m;
  }

  /** 후보의 기준일 원 종가(목표가 괴리 계산용). 후보가 아니거나 값이 없으면 null */
  public BigDecimal refRawClose(String ticker) {
    CandidateRow candidate = candidates.get(ticker);
    return candidate == null ? null : candidate.refRawClose();
  }

  public long runId() {
    return runId;
  }

  public AdviceVariant variant() {
    return variant;
  }

  public LocalDate baseDate() {
    return baseDate;
  }

  public KisCallContext kisContext() {
    return kisContext;
  }

  /**
   * 후보 필터 결과.
   *
   * @param accepted  조회할 후보 종목(요청 순서, 최대 {@value #MAX_TICKERS})
   * @param ignored   후보가 아니라 무시한 코드
   * @param truncated 후보가 상한을 넘어 잘렸는가
   */
  public record Tickers(List<String> accepted, List<String> ignored, boolean truncated) {

    /**
     * 응답 맵에 무시·절단 표시를 단다(없으면 키를 넣지 않는다).
     */
    public Map<String, Object> annotate(Map<String, Object> response) {
      if (!ignored.isEmpty()) {
        response.put("ignored", ignored);
      }
      if (truncated) {
        response.put("truncated", true);
      }
      return response;
    }
  }
}
