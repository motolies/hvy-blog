package kr.hvy.blog.modules.stock.domain.code;

import java.util.Set;

/**
 * KIS 응답 msg_cd 분류. EGW00201 은 공식 README 에 명시된 초당 거래건수 초과 코드이며,
 * 토큰 관련 코드는 커뮤니티 보고 기반(미검증)이라 실측 후 보정한다.
 */
public final class KisErrorCode {

  /** 초당 거래건수 초과 (공식) */
  public static final String RATE_LIMIT_EXCEEDED = "EGW00201";

  /** 접근토큰 발급 잠시 후 다시 시도 (1분 1회 제한, 커뮤니티 보고) */
  public static final String TOKEN_ISSUE_TOO_FREQUENT = "EGW00133";

  /** 조회할 자료가 없습니다 (rt_cd=7, 2026-11-29 WEEKLY run=430 주식기본조회 CTPF1002R 실측) */
  public static final String NO_DATA = "KIER2620";

  /**
   * 호출 후처리(MCI전송) 오류 — KIS 백엔드 일시 장애. HTTP 200·rt_cd=1 로 온다.
   * 2026-11-18 DAILY run=399 실측: 19:14~19:29 KST 15분간 공매도·신용·프로그램 3개 API 에서 간헐 발생(같은 시간대에 성공도 섞임).
   */
  public static final String BACKEND_TRANSIENT = "OPSQ0008";

  /**
   * KIS 코드가 아닌 내부 표지 — 데이터 API 호출 전에 접근토큰을 얻지 못했고 토큰 응답에 error_code 도 없을 때(네트워크·분산락·설정 누락·응답 형식 불명)
   * 실패 테이블 kis_msg_cd 와 SystemicFailureGuard 집계 키로 쓴다. 토큰 응답에 error_code 가 있으면 그 코드를 그대로 쓴다.
   */
  public static final String TOKEN_ISSUE_FAILED = "TOKEN_ISSUE";

  /** 토큰 만료·유효하지 않은 토큰 계열 (커뮤니티 보고, 미검증) */
  private static final Set<String> TOKEN_INVALID_CODES = Set.of("EGW00121", "EGW00123");

  private KisErrorCode() {
  }

  /**
   * 초당 호출 한도 초과 응답인지 판정한다.
   */
  public static boolean isRateLimited(String msgCd) {
    return RATE_LIMIT_EXCEEDED.equals(msgCd);
  }

  /**
   * "조회할 자료가 없습니다" 응답인지 판정한다. 오류가 아니라 빈 결과로 볼지는 호출부가 API 별로 정한다.
   */
  public static boolean isNoData(String msgCd) {
    return NO_DATA.equals(msgCd);
  }

  /**
   * 업무 오류 모양(HTTP 200·rt_cd≠0)으로 오지만 잠시 뒤 다시 부르면 풀리는 KIS 백엔드 일시 오류인지 판정한다.
   */
  public static boolean isBackendTransient(String msgCd) {
    return BACKEND_TRANSIENT.equals(msgCd);
  }

  /**
   * 토큰 재발급으로 해결되는 오류인지 판정한다.
   */
  public static boolean isTokenInvalid(String msgCd) {
    return msgCd != null && TOKEN_INVALID_CODES.contains(msgCd);
  }
}
