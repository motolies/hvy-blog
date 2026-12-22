package kr.hvy.blog.modules.advisor.domain.code;

import kr.hvy.common.core.code.base.EnumCode;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 판단 변형. Slack 은 LIVE 만 발행하고 나머지는 대조군(섀도)으로 채점만 한다.
 * <p>
 * code 는 상수명과 같다 — DB 컬럼·부분 인덱스·REST 경로 변수(Enum.valueOf)가 모두 상수명 기준이다(stock 모듈 규약).
 */
@Getter
@AllArgsConstructor
public enum AdviceVariant implements EnumCode<String> {
  LIVE("LIVE", "발행본(LLM + 메모리)"),
  QUANT_TOPN("QUANT_TOPN", "정량 top-N 동일가중 섀도(LLM 없음)"),
  LLM_NOMEM("LLM_NOMEM", "메모리 없는 LLM 섀도"),
  /** 뉴스 블록만 뺀 같은 입력(메모리는 LIVE 와 동일) — 뉴스 가치 = LIVE − LLM_NONEWS (advice-v4) */
  LLM_NONEWS("LLM_NONEWS", "뉴스 없는 LLM 섀도"),
  /**
   * 픽 유니버스 필터 없는 정량 top-N 섀도(advice-v7) — QUANT_TOPN 과 같은 규칙·비용 0, 후보만 advisor.markets 전체에서 뽑는다.
   * 같은 기준일 QUANT_TOPN(KOSPI200) − QUANT_TOPN_BROAD 가 유니버스 제한의 비용·편익이다(8주 뒤 날짜 대응 비교로 판정).
   */
  QUANT_TOPN_BROAD("QUANT_TOPN_BROAD", "유니버스 필터 없는 정량 top-N 섀도"),
  /**
   * 한투(KIS)·DB 도구를 쓰는 LLM 섀도(2026-12-21) — LIVE 와 같은 입력·후보에서 "뺄 종목"만 고르고, 남긴 후보 전부를 LONG·확신 0.55 픽으로,
   * 뺀 후보는 diff_json.drop 에 저장한다. 그래서 KPI 의 부가가치(픽 − 후보군)가 곧 "제외 효과"다. 기준일이 오늘(KST)인 DAILY 에서만 돈다(도구 시점값 재현 불가).
   */
  LLM_TOOLS("LLM_TOOLS", "도구를 쓰는 LLM 제외 판단 섀도"),
  /**
   * LIVE 와 같은 입력·같은 advice-v11 로 한 번 더 부른 섀도(2026-12-22) — LLM_AA − LIVE 가 표본 잡음이다. 문구를 바꾼 섀도(LLM_V12)의 차이가 잡음보다 큰지 재는 기준선.
   */
  LLM_AA("LLM_AA", "v11 재실행 A/A 섀도(잡음 기준선)"),
  /**
   * LIVE 와 같은 입력에 시스템 프롬프트만 advice-v12 로 바꾼 섀도(2026-12-22) — LLM_V12 − LLM_AA 가 문구 효과다(둘 다 섀도 단계의 추가 호출이라 조건이 같다).
   */
  LLM_V12("LLM_V12", "advice-v12 프롬프트 섀도");

  private final String code;
  private final String desc;
}
