package kr.hvy.blog.modules.stock.client;

import lombok.Getter;

/**
 * KIS 접근토큰 발급 실패. 토큰 엔드포인트의 HTTP 상태·error_code·응답 본문을 함께 실어 {@link KisApiClient} 가 데이터 API 호출 실패로 기록할 수 있게 한다
 * (실패 테이블·SystemicFailureGuard 집계). 네트워크·분산락·설정 누락처럼 응답이 없는 실패는 상태·코드가 null 이다.
 */
@Getter
public class KisTokenException extends RuntimeException {

  /** 토큰 엔드포인트 HTTP 상태 (응답이 없으면 null) */
  private final Integer httpStatus;
  /** 토큰 오류 응답의 error_code (예: EGW00133, 없으면 null) */
  private final String errorCode;
  /** 토큰 엔드포인트 응답 본문 (실패 응답만, 없으면 null) */
  private final String responseBody;

  public KisTokenException(Integer httpStatus, String errorCode, String responseBody, String message, Throwable cause) {
    super(message, cause);
    this.httpStatus = httpStatus;
    this.errorCode = errorCode;
    this.responseBody = responseBody;
  }

  /**
   * 발급 경로의 예외를 토큰 발급 실패로 감싼다. 이미 토큰 발급 실패면 그대로 돌려준다.
   */
  static KisTokenException wrap(RuntimeException e) {
    if (e instanceof KisTokenException token) {
      return token;
    }
    return new KisTokenException(null, null, null, "KIS 토큰 발급 실패: " + e, e);
  }
}
