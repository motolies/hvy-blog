package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Map;
import kr.hvy.blog.modules.stock.client.dto.KisEnvelopeOnly;
import kr.hvy.blog.modules.stock.domain.code.KisErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * KIS 응답 분류와 재시도 — HTTP 200 으로 오는 업무 오류 중 백엔드 일시 장애(OPSQ0008)와 rt_cd 를 읽을 수 없는 본문만 다시 부른다.
 * 접근토큰 획득 실패는 데이터 API 호출 실패로 기록한다.
 */
class KisApiClientRetryTest {

  private static final String TRANSIENT = "{\"rt_cd\":\"1\",\"msg_cd\":\"OPSQ0008\",\"msg1\":\"호출 후처리(MCI전송) 오류 입니다.\"}";
  private static final String REJECTED = "{\"rt_cd\":\"1\",\"msg_cd\":\"OPSQ0001\",\"msg1\":\"호출 전처리 오류 입니다.\"}";
  private static final String OK = "{\"rt_cd\":\"0\",\"msg_cd\":\"MCA00000\",\"msg1\":\"정상처리 되었습니다.\"}";

  private final RestClient.Builder builder = RestClient.builder().baseUrl("https://kis.test");
  private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
  private final KisTokenManager tokenManager = mock(KisTokenManager.class);
  private final KisApiFailureRecorder failureRecorder = mock(KisApiFailureRecorder.class);
  private final KisApiClient client = client();

  @Test
  @DisplayName("OPSQ0008 은 백오프 후 다시 불러 성공하면 실패로 남지 않는다 — 2026-11-18 run=399 재현")
  void retriesBackendTransientError() {
    server.expect(once(), anything()).andRespond(withSuccess(TRANSIENT, MediaType.APPLICATION_JSON));
    server.expect(once(), anything()).andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
    KisCallContext context = KisCallContext.of(399L).withTarget("068930");

    KisResponse<KisEnvelopeOnly> response = client.get("/uapi/x", "FHPST04760000", Map.of("a", "1"),
        KisEnvelopeOnly.class, context);

    assertThat(response.body().rtCd()).isEqualTo("0");
    assertThat(context.stats().getApiCalls().get()).isEqualTo(2);
    assertThat(context.stats().getRetries().get()).isEqualTo(1);
    assertThat(context.stats().getApiFails().get()).isZero();
    server.verify();
  }

  @Test
  @DisplayName("그 밖의 업무 오류(OPSQ0001)는 재시도 없이 1회에 실패한다")
  void doesNotRetryOtherBusinessErrors() {
    server.expect(once(), anything()).andRespond(withSuccess(REJECTED, MediaType.APPLICATION_JSON));
    KisCallContext context = KisCallContext.of(430L).withTarget("000040");

    assertThatThrownBy(() -> client.get("/uapi/x", "FHKST66430200", Map.of("a", "1"), KisEnvelopeOnly.class, context))
        .isInstanceOfSatisfying(KisApiException.class, e -> {
          assertThat(e.getMsgCd()).isEqualTo("OPSQ0001");
          assertThat(e.isRetryable()).isFalse();
        });

    assertThat(context.stats().getApiCalls().get()).isEqualTo(1);
    server.verify();
  }

  @Test
  @DisplayName("HTTP 200 인데 본문이 JSON 이 아니면(점검 페이지) 업무 오류로 즉시 실패하지 않고 서버 오류처럼 백오프 후 다시 부른다")
  void retriesUnreadableSuccessBody() {
    server.expect(once(), anything()).andRespond(withSuccess("<html><body>시스템 점검 중입니다</body></html>", MediaType.TEXT_HTML));
    server.expect(once(), anything()).andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
    KisCallContext context = KisCallContext.of(500L).withTarget("005930");

    KisResponse<KisEnvelopeOnly> response = client.get("/uapi/x", "FHKST03010100", Map.of("a", "1"), KisEnvelopeOnly.class, context);

    assertThat(response.body().rtCd()).isEqualTo("0");
    assertThat(context.stats().getApiCalls().get()).isEqualTo(2);
    assertThat(context.stats().getRetries().get()).isEqualTo(1);
    assertThat(context.stats().getApiFails().get()).isZero();
    verify(failureRecorder, never()).record(any(), any(), any(), any(), any(), any(), any(), anyInt());
    server.verify();
  }

  @Test
  @DisplayName("JSON 이지만 rt_cd 가 없는 200 응답도 같은 재시도 경로를 탄다")
  void retriesSuccessWithoutRtCd() {
    server.expect(once(), anything()).andRespond(withSuccess("{\"message\":\"maintenance\"}", MediaType.APPLICATION_JSON));
    server.expect(once(), anything()).andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
    KisCallContext context = KisCallContext.of(501L).withTarget("005930");

    assertThat(client.get("/uapi/x", "FHKST03010100", Map.of(), KisEnvelopeOnly.class, context).body().rtCd()).isEqualTo("0");
    assertThat(context.stats().getRetries().get()).isEqualTo(1);
    server.verify();
  }

  @Test
  @DisplayName("접근토큰 획득 실패는 데이터 API 를 부르지 않고 재시도 불가 KisApiException 으로 실패 테이블에 남는다 — msg_cd 는 토큰 응답 error_code")
  void tokenFailureIsRecordedAsApiFailure() {
    String body = "{\"error_code\":\"EGW00133\",\"error_description\":\"접근토큰 발급 잠시 후 다시 시도하세요(1분당 1회)\"}";
    when(tokenManager.getAccessToken()).thenThrow(new KisTokenException(403, "EGW00133", body, "KIS 토큰 발급 실패", null));
    KisCallContext context = KisCallContext.of(600L).withTarget("005930");

    assertThatThrownBy(() -> client.get("/uapi/x", "FHKST03010100", Map.of("a", "1"), KisEnvelopeOnly.class, context))
        .isInstanceOfSatisfying(KisApiException.class, e -> {
          assertThat(e.getMsgCd()).isEqualTo("EGW00133");
          assertThat(e.getHttpStatus()).isEqualTo(403);
          assertThat(e.isRetryable()).as("SystemicFailureGuard 가 세는 모양(재시도 불가 + msg_cd)").isFalse();
          assertThat(e.getTrId()).isEqualTo("FHKST03010100");
        });

    verify(failureRecorder).record(eq(context), eq("FHKST03010100"), anyString(), eq(403), isNull(), eq("EGW00133"), eq(body), eq(1));
    assertThat(context.stats().getApiCalls().get()).as("데이터 API 는 부르지 않았다").isZero();
    assertThat(context.stats().getApiFails().get()).isEqualTo(1);
    server.verify();
  }

  @Test
  @DisplayName("error_code 가 없는 토큰 실패(네트워크·락·설정)는 내부 코드 TOKEN_ISSUE 로, 401 뒤 강제 재발급 실패도 같은 경로로 기록한다")
  void tokenFailureWithoutCodeAndForceRefreshFailure() {
    when(tokenManager.getAccessToken()).thenThrow(KisTokenException.wrap(new IllegalStateException("redis lock timeout")));
    KisCallContext first = KisCallContext.of(601L).withTarget("000660");
    assertThatThrownBy(() -> client.get("/uapi/x", "FHKST03010100", Map.of(), KisEnvelopeOnly.class, first))
        .isInstanceOfSatisfying(KisApiException.class, e -> {
          assertThat(e.getMsgCd()).isEqualTo(KisErrorCode.TOKEN_ISSUE_FAILED);
          assertThat(e.isRetryable()).isFalse();
        });

    reset(tokenManager);
    when(tokenManager.getAccessToken()).thenReturn("stale");
    when(tokenManager.forceRefresh()).thenThrow(new KisTokenException(null, null, null, "KIS 토큰 재발급 억제 중", null));
    server.expect(once(), anything()).andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00123\",\"msg1\":\"기간이 만료된 token\"}")
        .contentType(MediaType.APPLICATION_JSON));
    KisCallContext second = KisCallContext.of(602L).withTarget("000660");
    assertThatThrownBy(() -> client.get("/uapi/x", "FHKST03010100", Map.of(), KisEnvelopeOnly.class, second))
        .isInstanceOfSatisfying(KisApiException.class, e -> assertThat(e.getMsgCd()).isEqualTo(KisErrorCode.TOKEN_ISSUE_FAILED));
    assertThat(second.stats().getApiCalls().get()).isEqualTo(1);
    server.verify();
  }

  private KisApiClient client() {
    when(tokenManager.getAccessToken()).thenReturn("token");
    KisProperties properties = new KisProperties();
    properties.setAppKey("key");
    properties.setAppSecret("secret");
    return new KisApiClient(builder.build(), properties, tokenManager, mock(KisRateLimiter.class), failureRecorder);
  }
}
