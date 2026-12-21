package kr.hvy.blog.modules.advisor.application.judge.tool;

import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.BASE;
import static kr.hvy.blog.modules.advisor.application.judge.tool.JudgeToolFixtures.candidates;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.hvy.blog.modules.advisor.application.service.AdvisorJson;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import kr.hvy.blog.modules.advisor.repository.jdbc.ToolCallWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 도구 콜백 데코레이터의 공통 규약 — 호출 기록(순번·인자 원문·응답·오류 코드), 총·도구별 한도, 소프트 마감, 기록 실패·도구 예외 격리.
 */
class JudgeToolCallbackTest {

  /** 받은 입력을 세고 응답 함수를 돌려주는 가짜 도구 */
  static final class FakeTool implements ToolCallback {

    final String name;
    final Function<String, String> body;
    final List<String> inputs = new ArrayList<>();

    FakeTool(String name, Function<String, String> body) {
      this.name = name;
      this.body = body;
    }

    @Override
    public ToolDefinition getToolDefinition() {
      return ToolDefinition.builder().name(name).description(name).inputSchema("{\"type\":\"object\"}").build();
    }

    @Override
    public String call(String toolInput) {
      inputs.add(toolInput);
      return body.apply(toolInput);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
      return call(toolInput);
    }
  }

  private final ToolCallWriter writer = mock(ToolCallWriter.class);

  private static JudgeToolSession session(Instant deadline, int maxCalls, int maxPerTool) {
    return new JudgeToolSession(5L, AdviceVariant.LLM_TOOLS, BASE, candidates(3), deadline, maxCalls, maxPerTool, 0);
  }

  private List<ToolCallWriter.Row> recorded(int times) {
    ArgumentCaptor<ToolCallWriter.Row> captor = ArgumentCaptor.forClass(ToolCallWriter.Row.class);
    verify(writer, org.mockito.Mockito.times(times)).insert(captor.capture());
    return captor.getAllValues();
  }

  @Test
  @DisplayName("호출마다 순번이 1부터 오르고 인자 원문·응답 전문·소요가 기록된다")
  void 기록_순번() {
    FakeTool tool = new FakeTool("marketStats", in -> "{\"items\":[]}");
    JudgeToolCallback callback = new JudgeToolCallback(tool, writer);
    ToolContext context = new ToolContext(session(Instant.now().plusSeconds(60), 12, 6).toToolContext());

    callback.call("{\"tickers\":[\"000001\"]}", context);
    callback.call("{\"tickers\":[\"000002\"],\"days\":10}", context);

    List<ToolCallWriter.Row> rows = recorded(2);
    assertThat(rows).extracting(ToolCallWriter.Row::seq).containsExactly(1, 2);
    assertThat(rows).allSatisfy(r -> {
      assertThat(r.runId()).isEqualTo(5L);
      assertThat(r.variant()).isEqualTo(AdviceVariant.LLM_TOOLS);
      assertThat(r.toolName()).isEqualTo("marketStats");
      assertThat(r.resultJson()).isEqualTo("{\"items\":[]}");
      assertThat(r.errorCode()).isNull();
      assertThat(r.latencyMs()).isNotNull().isGreaterThanOrEqualTo(0);
    });
    assertThat(rows.get(1).argsJson()).isEqualTo("{\"tickers\":[\"000002\"],\"days\":10}");
  }

  @Test
  @DisplayName("총 호출 한도를 넘은 호출은 실행하지 않고 limit 오류 응답(한도 수치 포함)을 돌려주며 error_code 와 함께 기록한다(result_json 없음)")
  void 총한도() {
    FakeTool a = new FakeTool("marketStats", in -> "{\"items\":[]}");
    FakeTool b = new FakeTool("corporateEvents", in -> "{\"items\":[]}");
    JudgeToolSession session = session(Instant.now().plusSeconds(60), 2, 6);
    ToolContext context = new ToolContext(session.toToolContext());

    new JudgeToolCallback(a, writer).call("{}", context);
    new JudgeToolCallback(b, writer).call("{}", context);
    String refused = new JudgeToolCallback(a, writer).call("{\"tickers\":[\"000001\"]}", context);

    assertThat(a.inputs).hasSize(1);
    Map<String, Object> response = AdvisorJson.readMap(refused);
    assertThat(response).containsEntry("error", "limit").containsEntry("asOf", "2026-12-18");
    assertThat((String) response.get("message")).contains("총 2회", "도구당 6회");
    ToolCallWriter.Row last = recorded(3).get(2);
    assertThat(last.seq()).isEqualTo(3);
    assertThat(last.errorCode()).isEqualTo("limit");
    assertThat(last.resultJson()).isNull();
    assertThat(last.argsJson()).isEqualTo("{\"tickers\":[\"000001\"]}");
    assertThat(session.stats()).containsEntry("toolCalls", 2).containsEntry("refused", 1).containsEntry("byTool", new java.util.TreeMap<>(
        Map.of("marketStats", 1, "corporateEvents", 1)));
  }

  @Test
  @DisplayName("도구별 한도를 넘으면 그 도구만 거절하고 다른 도구는 실행한다")
  void 도구별한도() {
    FakeTool a = new FakeTool("marketStats", in -> "{\"items\":[]}");
    FakeTool b = new FakeTool("corporateEvents", in -> "{\"items\":[]}");
    ToolContext context = new ToolContext(session(Instant.now().plusSeconds(60), 12, 1).toToolContext());

    new JudgeToolCallback(a, writer).call("{}", context);
    String refused = new JudgeToolCallback(a, writer).call("{}", context);
    String other = new JudgeToolCallback(b, writer).call("{}", context);

    assertThat(AdvisorJson.readMap(refused)).containsEntry("error", "limit");
    assertThat(AdvisorJson.readMap(other)).containsKey("items");
    assertThat(a.inputs).hasSize(1);
    assertThat(b.inputs).hasSize(1);
  }

  @Test
  @DisplayName("소프트 마감이 지나면 실행하지 않고 deadline 오류 응답 — 모델이 지금까지 값으로 답하게 한다")
  void 마감() {
    FakeTool tool = new FakeTool("marketStats", in -> "{\"items\":[]}");
    JudgeToolSession session = session(Instant.now().minusSeconds(1), 12, 6);

    String result = new JudgeToolCallback(tool, writer).call("{}", new ToolContext(session.toToolContext()));

    assertThat(tool.inputs).isEmpty();
    assertThat(AdvisorJson.readMap(result)).containsEntry("error", "deadline");
    assertThat(recorded(1).get(0).errorCode()).isEqualTo("deadline");
    assertThat(session.calledTools()).isEmpty();
  }

  @Test
  @DisplayName("도구가 오류 응답을 돌려주면 error_code 로 기록하고(응답 전문 없음) toolErrors 를 센다. 종목별 오류(items[].error)는 호출 실패가 아니다")
  void 오류응답() {
    JudgeToolSession session = session(Instant.now().plusSeconds(60), 12, 6);
    ToolContext context = new ToolContext(session.toToolContext());

    new JudgeToolCallback(new FakeTool("marketStats", in -> "{\"error\":\"timeout\",\"message\":\"x\"}"), writer).call("{}", context);
    new JudgeToolCallback(new FakeTool("investOpinions", in -> "{\"items\":[{\"ticker\":\"000001\",\"error\":\"unsupported\"}]}"), writer)
        .call("{}", context);

    List<ToolCallWriter.Row> rows = recorded(2);
    assertThat(rows.get(0).errorCode()).isEqualTo("timeout");
    assertThat(rows.get(0).resultJson()).isNull();
    assertThat(rows.get(1).errorCode()).isNull();
    assertThat(rows.get(1).resultJson()).contains("unsupported");
    assertThat(session.stats()).containsEntry("toolErrors", 1);
  }

  @Test
  @DisplayName("도구 예외는 internal 오류 응답으로 바꾸고, 기록 실패는 응답을 막지 않는다")
  void 예외격리() {
    ToolContext context = new ToolContext(session(Instant.now().plusSeconds(60), 12, 6).toToolContext());
    String thrown = new JudgeToolCallback(new FakeTool("marketStats", in -> {
      throw new IllegalStateException("boom");
    }), writer).call("{}", context);
    assertThat(AdvisorJson.readMap(thrown)).containsEntry("error", "internal");

    doThrow(new IllegalStateException("db down")).when(writer).insert(any());
    String ok = new JudgeToolCallback(new FakeTool("corporateEvents", in -> "{\"items\":[]}"), writer).call("{}", context);
    assertThat(ok).isEqualTo("{\"items\":[]}");
  }

  @Test
  @DisplayName("범위(세션) 없이 불리면 실행·기록 없이 internal 오류. JSON 이 아닌 인자 원문은 {raw} 로 감싸 기록한다")
  void 범위없음과_인자원문() {
    FakeTool tool = new FakeTool("marketStats", in -> "{}");
    assertThat(AdvisorJson.readMap(new JudgeToolCallback(tool, writer).call("{}"))).containsEntry("error", "internal");
    assertThat(tool.inputs).isEmpty();
    verify(writer, never()).insert(any());

    assertThat(JudgeToolCallback.argsJson(null)).isEqualTo("{}");
    assertThat(JudgeToolCallback.argsJson("not json")).isEqualTo("{\"raw\":\"not json\"}");
    assertThat(JudgeToolCallback.errorCode("{\"error\":\"limit\"}")).isEqualTo("limit");
    assertThat(JudgeToolCallback.errorCode("{\"items\":[]}")).isNull();
    assertThat(JudgeToolCallback.errorCode("oops")).isNull();
  }
}
