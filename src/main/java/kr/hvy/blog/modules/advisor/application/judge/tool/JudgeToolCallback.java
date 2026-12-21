package kr.hvy.blog.modules.advisor.application.judge.tool;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import kr.hvy.blog.modules.advisor.application.chat.tool.ToolJson;
import kr.hvy.blog.modules.advisor.application.service.AdvisorJson;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * 도구 판단(LLM_TOOLS)의 도구 콜백 데코레이터 — 모든 도구 호출이 여기를 지난다. 툴킷(@Tool 메서드)은 조회만 하고, 이 클래스가 공통 규약을 맡는다:
 * <ol>
 *   <li>한도·마감({@link JudgeToolSession#admit}) — 넘으면 실행하지 않고 {@code {"error":"limit"|"deadline"}} 을 돌려줘 모델이 마무리하게 한다</li>
 *   <li>실행 — 툴킷이 예외를 오류 맵으로 바꾸지만, 그래도 새어 나온 예외는 internal 오류 응답으로 바꾼다(예외는 도구 루프를 죽인다)</li>
 *   <li>기록 — 성공·실패·거절 전부 tb_advisor_tool_call 1행(인자 원문·응답 전문·오류 코드·소요). 기록 실패는 warn 로그만 남기고 응답은 그대로 돌려준다</li>
 * </ol>
 * 인자는 Spring AI 가 받은 원문(JSON 문자열) 그대로 남긴다 — 모델이 실제로 보낸 값이다. 오류 응답의 result_json 은 남기지 않는다(DDL 규약: 실패면 NULL, 사유는 error_code).
 */
@Slf4j
public final class JudgeToolCallback implements ToolCallback {

  static final String NO_SESSION_MESSAGE = "도구 실행 범위가 없습니다";

  private final ToolCallback delegate;
  private final ToolCallWriter writer;

  public JudgeToolCallback(ToolCallback delegate, ToolCallWriter writer) {
    this.delegate = delegate;
    this.writer = writer;
  }

  @Override
  public ToolDefinition getToolDefinition() {
    return delegate.getToolDefinition();
  }

  @Override
  public ToolMetadata getToolMetadata() {
    return delegate.getToolMetadata();
  }

  /**
   * ToolContext 없는 호출 — 범위가 없으니 실행하지 않는다.
   */
  @Override
  public String call(String toolInput) {
    return call(toolInput, null);
  }

  /**
   * 한도·마감 판정 → 실행 → 기록. 반환값은 모델에 돌려줄 JSON 문자열이다.
   */
  @Override
  public String call(String toolInput, ToolContext toolContext) {
    String name = getToolDefinition().name();
    Optional<JudgeToolSession> found = JudgeToolSession.from(toolContext);
    if (found.isEmpty()) {
      log.warn("도구 판단: 실행 범위 없이 불린 도구 — tool={}", name);
      return ToolJson.write(ToolJson.error(ToolJson.ERROR_INTERNAL, NO_SESSION_MESSAGE, null));
    }
    JudgeToolSession session = found.get();
    long started = System.currentTimeMillis();
    Optional<String> refusal = session.admit(name, Instant.now());
    String result;
    String errorCode;
    if (refusal.isPresent()) {
      errorCode = refusal.get();
      result = ToolJson.write(ToolJson.error(errorCode, session.refusalMessage(errorCode), session.baseDate()));
      log.info("도구 판단: 도구 거절 — tool={}, reason={}, runId={}", name, errorCode, session.runId());
    } else {
      result = execute(name, toolInput, toolContext);
      errorCode = errorCode(result);
      if (errorCode != null) {
        session.toolError();
      }
    }
    record(session, name, toolInput, errorCode == null ? result : null, errorCode, (int) (System.currentTimeMillis() - started));
    return result;
  }

  /**
   * 툴킷 실행. 새어 나온 예외는 internal 오류 응답으로 바꾼다.
   */
  private String execute(String name, String toolInput, ToolContext toolContext) {
    try {
      return delegate.call(toolInput, toolContext);
    } catch (RuntimeException e) {
      log.warn("도구 판단: 도구 실행 예외 — tool={}, cause={}", name, e.toString());
      return ToolJson.write(ToolJson.error(ToolJson.ERROR_INTERNAL, "조회 중 오류가 났습니다", null));
    }
  }

  /**
   * 응답 JSON 의 최상위 error 코드(없으면 null). 종목별 오류(items[].error)는 호출 실패가 아니다.
   */
  static String errorCode(String result) {
    try {
      Map<String, Object> map = AdvisorJson.readMap(result);
      return map != null && map.get("error") instanceof String code ? code : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * 호출 1건을 기록한다. 인자가 JSON 이 아니면 원문을 {"raw": …} 로 감싼다. 어떤 실패도 응답을 막지 않는다.
   */
  private void record(JudgeToolSession session, String name, String toolInput, String resultJson, String errorCode, int latencyMs) {
    try {
      writer.insert(new ToolCallWriter.Row(session.runId(), session.variant(), session.nextSeq(), name, argsJson(toolInput), resultJson, errorCode,
          latencyMs));
    } catch (RuntimeException e) {
      log.warn("도구 판단: 호출 기록 실패(응답은 그대로) — tool={}, runId={}, cause={}", name, session.runId(), e.toString());
    }
  }

  /**
   * 모델 인자 원문 → jsonb 에 넣을 JSON. 비었으면 {@code {}}, JSON 객체가 아니면 원문을 감싼다.
   */
  static String argsJson(String toolInput) {
    if (toolInput == null || toolInput.isBlank()) {
      return "{}";
    }
    try {
      AdvisorJson.MAPPER.readTree(toolInput);
      return toolInput;
    } catch (RuntimeException e) {
      return AdvisorJson.write(Map.of("raw", toolInput));
    }
  }
}
