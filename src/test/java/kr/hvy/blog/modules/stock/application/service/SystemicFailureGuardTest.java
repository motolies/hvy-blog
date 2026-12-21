package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import kr.hvy.blog.modules.stock.client.KisApiException;
import kr.hvy.blog.modules.stock.domain.code.KisErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 체계적 실패 차단기 — 성공 0건인 채 같은 업무 오류가 임계만큼 쌓일 때만 열린다.
 */
class SystemicFailureGuardTest {

  @Test
  @DisplayName("성공 없이 같은 업무 오류가 임계에 닿으면 열리고 코드를 기억한다")
  void opensOnSameBusinessErrorWithoutSuccess() {
    SystemicFailureGuard guard = new SystemicFailureGuard(3);

    guard.onFailure(business("OPSQ0001"));
    guard.onFailure(business("OPSQ0001"));
    assertThat(guard.isOpen()).isFalse();
    guard.onFailure(business("OPSQ0001"));

    assertThat(guard.isOpen()).isTrue();
    assertThat(guard.trippedCode()).isEqualTo("OPSQ0001");
  }

  @Test
  @DisplayName("한 건이라도 성공하면 이후 실패가 아무리 쌓여도 열리지 않는다 (종목별 문제)")
  void successDisarmsPermanently() {
    SystemicFailureGuard guard = new SystemicFailureGuard(3);

    guard.onFailure(business("OPSQ0001"));
    guard.onSuccess();
    for (int i = 0; i < 10; i++) {
      guard.onFailure(business("OPSQ0001"));
    }

    assertThat(guard.isOpen()).isFalse();
  }

  @Test
  @DisplayName("코드가 서로 다르면 합산하지 않는다")
  void differentCodesAreCountedSeparately() {
    SystemicFailureGuard guard = new SystemicFailureGuard(3);

    guard.onFailure(business("OPSQ0001"));
    guard.onFailure(business("OPSQ0001"));
    guard.onFailure(business("KIER2620"));
    guard.onFailure(business("KIER2620"));

    assertThat(guard.isOpen()).isFalse();
  }

  @Test
  @DisplayName("재시도 가능 실패(한도·서버 오류 소진)·msg_cd 없는 실패·KIS 외 예외는 세지 않는다")
  void transientOrUnknownFailuresAreIgnored() {
    SystemicFailureGuard guard = new SystemicFailureGuard(1);

    guard.onFailure(new KisApiException("TR", 500, null, "EGW00201", true, "한도 소진", null));
    guard.onFailure(new KisApiException("TR", null, null, null, false, "네트워크 오류", null));
    guard.onFailure(new IllegalStateException("DB 오류"));

    assertThat(guard.isOpen()).isFalse();
  }

  @Test
  @DisplayName("접근토큰 획득 실패(KisApiClient 가 재시도 불가 + 토큰 코드로 변환)도 성공 없이 쌓이면 연다")
  void tokenFailuresAreCounted() {
    SystemicFailureGuard guard = new SystemicFailureGuard(3);

    for (int i = 0; i < 3; i++) {
      guard.onFailure(new KisApiException("FHKST03010100", null, null, KisErrorCode.TOKEN_ISSUE_FAILED, false, "접근토큰 획득 실패", null));
    }

    assertThat(guard.isOpen()).isTrue();
    assertThat(guard.trippedCode()).isEqualTo(KisErrorCode.TOKEN_ISSUE_FAILED);
  }

  private static KisApiException business(String msgCd) {
    return new KisApiException("FHKST66430200", 200, "1", msgCd, false, "KIS 업무 오류: " + msgCd, null);
  }
}
