package kr.hvy.blog.modules.advisor.repository.jdbc;

import java.util.List;
import kr.hvy.blog.modules.advisor.domain.code.AdviceVariant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 판단 LLM 의 도구 호출 기록 (tb_advisor_tool_call, LLM_TOOLS 섀도 2026-12-21). 호출 1건 = 1행이고 인자·응답 전문을 남겨 재현에 쓴다.
 * <p>
 * 기록은 도구 응답과 독립이다: insert 는 자기 트랜잭션(REQUIRES_NEW)으로 커밋해 바깥 저장이 롤백돼도 남고, 호출측(JudgeToolCallback)은 기록 실패를
 * 삼켜 도구 응답을 막지 않는다.
 */
@Repository
@RequiredArgsConstructor
public class ToolCallWriter {

  private final JdbcTemplate jdbc;

  /**
   * 도구 호출 1건.
   *
   * @param runId      도구를 부른 run
   * @param variant    판단 변형 (현재 LLM_TOOLS)
   * @param seq        같은 run·변형 안의 호출 순번 (1부터)
   * @param toolName   도구 이름
   * @param argsJson   모델이 보낸 인자 원문(JSON)
   * @param resultJson 모델에 돌려준 응답 전문(JSON). 도구가 오류 응답을 돌려줬으면 null(사유는 errorCode)
   * @param errorCode  오류 코드(limit·deadline·bad_argument·internal …). 성공이면 null
   * @param latencyMs  도구 실행 소요(ms)
   */
  public record Row(long runId, AdviceVariant variant, int seq, String toolName, String argsJson, String resultJson, String errorCode,
                    Integer latencyMs) {
  }

  /**
   * 호출 1건을 저장한다 — 독립 트랜잭션.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void insert(Row row) {
    jdbc.update("INSERT INTO tb_advisor_tool_call (run_id, variant, seq, tool_name, args_json, result_json, error_code, latency_ms) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        row.runId(), row.variant().getCode(), row.seq(), row.toolName(), AdvisorJdbc.jsonbRaw(row.argsJson()), AdvisorJdbc.jsonbRaw(row.resultJson()),
        row.errorCode(), row.latencyMs());
  }

  /**
   * 같은 run·변형의 마지막 순번(없으면 0). 순번은 이 값 + 1 부터 이어 붙인다 — 같은 run 에서 다시 돌아도 PK 가 겹치지 않게.
   */
  public int maxSeq(long runId, AdviceVariant variant) {
    Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(seq), 0) FROM tb_advisor_tool_call WHERE run_id = ? AND variant = ?", Integer.class,
        runId, variant.getCode());
    return max == null ? 0 : max;
  }

  /**
   * run·변형의 호출 기록(순번 순). 인자·응답은 JSON 문자열 그대로.
   */
  public List<Row> findByRun(long runId, AdviceVariant variant) {
    return jdbc.query("SELECT run_id, variant, seq, tool_name, args_json::text AS args_json, result_json::text AS result_json, error_code, latency_ms "
            + "FROM tb_advisor_tool_call WHERE run_id = ? AND variant = ? ORDER BY seq",
        (rs, i) -> new Row(rs.getLong("run_id"), AdvisorJdbc.enumOrNull(rs, "variant", AdviceVariant.class), rs.getInt("seq"), rs.getString("tool_name"),
            rs.getString("args_json"), rs.getString("result_json"), rs.getString("error_code"), AdvisorJdbc.nullableInt(rs, "latency_ms")),
        runId, variant.getCode());
  }

  /**
   * 보존 기간이 지난 기록을 지운다 (PromptInputWriter.deleteOlderThan 과 같은 기준 — created_at).
   */
  @Transactional
  public int deleteOlderThan(int days) {
    return jdbc.update("DELETE FROM tb_advisor_tool_call WHERE created_at < NOW() - make_interval(days => ?)", days);
  }
}
