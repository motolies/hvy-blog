package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Map;
import kr.hvy.blog.modules.stock.client.dto.KisEnvelopeOnly;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * KIS 응답 분류와 재시도 — HTTP 200 으로 오는 업무 오류 중 백엔드 일시 장애(OPSQ0008)만 다시 부른다.
 */
class KisApiClientRetryTest {

  private static final String TRANSIENT = "{\"rt_cd\":\"1\",\"msg_cd\":\"OPSQ0008\",\"msg1\":\"호출 후처리(MCI전송) 오류 입니다.\"}";
  private static final String REJECTED = "{\"rt_cd\":\"1\",\"msg_cd\":\"OPSQ0001\",\"msg1\":\"호출 전처리 오류 입니다.\"}";
  private static final String OK = "{\"rt_cd\":\"0\",\"msg_cd\":\"MCA00000\",\"msg1\":\"정상처리 되었습니다.\"}";

  private final RestClient.Builder builder = RestClient.builder().baseUrl("https://kis.test");
  private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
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

  private KisApiClient client() {
    KisTokenManager tokenManager = mock(KisTokenManager.class);
    when(tokenManager.getAccessToken()).thenReturn("token");
    KisProperties properties = new KisProperties();
    properties.setAppKey("key");
    properties.setAppSecret("secret");
    return new KisApiClient(builder.build(), properties, tokenManager, mock(KisRateLimiter.class),
        mock(KisApiFailureRecorder.class));
  }
}
