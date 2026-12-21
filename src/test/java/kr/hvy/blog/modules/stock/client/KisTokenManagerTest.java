package kr.hvy.blog.modules.stock.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import kr.hvy.blog.modules.stock.domain.entity.StockKisToken;
import kr.hvy.blog.modules.stock.repository.StockKisTokenRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * 토큰 발급 실패 뒤 재발급 억제: 억제 시간(issue-interval) 동안 토큰 엔드포인트를 다시 부르지 않고, 갱신 구간의 기존 토큰이 아직 유효하면 그것을 쓴다.
 */
class KisTokenManagerTest {

  private final KisTokenIssuer issuer = mock(KisTokenIssuer.class);
  private final StockKisTokenRepository repository = mock(StockKisTokenRepository.class);
  private final KisProperties properties = new KisProperties();
  private final KisTokenManager manager = new KisTokenManager(issuer, repository, properties);

  @Test
  @DisplayName("발급이 실패하면 억제 시간 동안 발급기를 다시 부르지 않고 같은 상태·코드로 즉시 실패한다 — 억제가 끝나면 다시 시도한다")
  void suppressesReissueAfterFailure() throws InterruptedException {
    properties.getToken().setIssueInterval(Duration.ofMillis(300));
    when(repository.findById(StockKisToken.KEY_REAL)).thenReturn(Optional.empty());
    when(issuer.issue(false)).thenThrow(new KisTokenException(403, "EGW00133", "{}", "KIS 토큰 발급 실패: status=403", null));

    assertThatThrownBy(manager::getAccessToken).isInstanceOfSatisfying(KisTokenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("EGW00133"));
    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(manager::getAccessToken).isInstanceOfSatisfying(KisTokenException.class, e -> {
        assertThat(e.getMessage()).contains("재발급 억제 중");
        assertThat(e.getErrorCode()).as("억제 중 실패도 같은 코드로 집계된다").isEqualTo("EGW00133");
        assertThat(e.getHttpStatus()).isEqualTo(403);
      });
    }
    assertThatThrownBy(manager::forceRefresh).isInstanceOf(KisTokenException.class);
    verify(issuer, times(1)).issue(anyBoolean());

    Thread.sleep(350);
    StockKisToken fresh = token("fresh", Instant.now().plus(Duration.ofHours(24)));
    doReturn(fresh).when(issuer).issue(false);
    assertThat(manager.getAccessToken()).as("억제가 끝나면 다시 발급한다").isEqualTo("fresh");
    verify(issuer, times(2)).issue(anyBoolean());
  }

  @Test
  @DisplayName("갱신 구간(만료 10분 전)에 발급이 실패하면 아직 만료되지 않은 기존 토큰을 계속 쓰고, 억제 중엔 발급기를 부르지 않는다")
  void keepsUnexpiredTokenWhileRefreshFails() {
    StockKisToken expiring = token("old", Instant.now().plus(Duration.ofMinutes(5)));
    when(repository.findById(StockKisToken.KEY_REAL)).thenReturn(Optional.of(expiring));
    when(issuer.issue(false)).thenThrow(new IllegalStateException("KIS 토큰 엔드포인트 연결 실패"));

    assertThat(manager.getAccessToken()).isEqualTo("old");
    assertThat(manager.getAccessToken()).isEqualTo("old");
    verify(issuer, times(1)).issue(false);

    // 토큰 무효 응답 뒤의 강제 갱신은 기존 토큰으로 되돌아가지 않는다
    assertThatThrownBy(manager::forceRefresh).isInstanceOf(KisTokenException.class);
    verify(issuer, times(1)).issue(anyBoolean());
  }

  @Test
  @DisplayName("발급기는 비-2xx 토큰 응답의 HTTP 상태·error_code·본문을 실어 던진다 (JSON 이 아니면 코드는 null)")
  void issuerCarriesErrorCode() {
    RestClient.Builder builder = RestClient.builder().baseUrl("https://kis.test");
    MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    properties.setAppKey("key");
    properties.setAppSecret("secret");
    when(repository.findById(StockKisToken.KEY_REAL)).thenReturn(Optional.empty());
    KisTokenIssuer realIssuer = new KisTokenIssuer(builder.build(), properties, repository);
    String body = "{\"error_description\":\"접근토큰 발급 잠시 후 다시 시도하세요(1분당 1회)\",\"error_code\":\"EGW00133\"}";
    server.expect(once(), requestTo("https://kis.test/oauth2/tokenP"))
        .andRespond(withStatus(HttpStatus.FORBIDDEN).body(body).contentType(MediaType.APPLICATION_JSON));

    assertThatThrownBy(() -> realIssuer.issue(true)).isInstanceOfSatisfying(KisTokenException.class, e -> {
      assertThat(e.getHttpStatus()).isEqualTo(403);
      assertThat(e.getErrorCode()).isEqualTo("EGW00133");
      assertThat(e.getResponseBody()).isEqualTo(body);
    });
    server.verify();
    assertThat(KisTokenIssuer.errorCode("<html>gateway</html>")).isNull();
  }

  private static StockKisToken token(String value, Instant expiresAt) {
    Instant now = Instant.now();
    return StockKisToken.builder().tokenKey(StockKisToken.KEY_REAL).accessToken(value).tokenType("Bearer").issuedAt(now.minus(Duration.ofHours(23)))
        .expiresAt(expiresAt).updatedAt(now).build();
  }
}
