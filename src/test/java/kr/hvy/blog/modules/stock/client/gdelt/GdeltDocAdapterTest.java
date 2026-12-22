package kr.hvy.blog.modules.stock.client.gdelt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import kr.hvy.blog.modules.stock.client.GdeltProperties;
import kr.hvy.blog.modules.stock.client.KisJson;
import kr.hvy.blog.modules.stock.client.gdelt.dto.GdeltArticleListResponse;
import kr.hvy.blog.modules.stock.client.gdelt.dto.GdeltTimelineResponse;
import kr.hvy.blog.modules.stock.domain.model.EventTheme;
import kr.hvy.blog.modules.stock.domain.model.EventTimelinePoint;
import kr.hvy.blog.modules.stock.domain.model.FeedArticle;
import kr.hvy.common.infrastructure.client.config.RestClientConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

/**
 * GDELT DOC 2.0 응답 파싱 (2026-09-20 실측 tone 응답 형식 + 문서 형식의 volraw·artlist). 알 수 없는 필드(query_details·url_mobile 등)는 무시된다.
 */
class GdeltDocAdapterTest {

  @Test
  @DisplayName("timelinetone: 시간 버킷·값, norm 없음")
  void tonePoints() {
    String body = """
        {"query_details": {"title": "(\\"North Korea\\") sourcelang:english", "date_resolution": "hour"},
         "timeline": [ { "series": "Average Tone", "data": [ { "date": "20260912T000000Z", "value": 0 },{ "date": "20260912T010000Z", "value": -1.6935 } ] } ]}
        """;
    List<EventTimelinePoint> points = GdeltDocAdapter.toPoints(KisJson.read(body, GdeltTimelineResponse.class));
    assertThat(points).hasSize(2);
    assertThat(points.get(1).at()).isEqualTo(Instant.parse("2026-09-12T01:00:00Z"));
    assertThat(points.get(1).value()).isEqualTo(-1.6935);
    assertThat(points.get(1).norm()).isNull();
  }

  @Test
  @DisplayName("timelinevolraw: value 와 norm(전체 모니터 기사 수), 날짜 불량 점은 버린다")
  void volumePoints() {
    String body = """
        {"timeline": [ { "series": "Article Count", "data": [ { "date": "20260912T000000Z", "value": 12, "norm": 34567 },
                                                                { "date": "bad", "value": 1, "norm": 2 } ] } ]}
        """;
    List<EventTimelinePoint> points = GdeltDocAdapter.toPoints(KisJson.read(body, GdeltTimelineResponse.class));
    assertThat(points).hasSize(1);
    assertThat(points.getFirst().value()).isEqualTo(12.0);
    assertThat(points.getFirst().norm()).isEqualTo(34567L);
    assertThat(GdeltDocAdapter.toPoints(KisJson.read("{}", GdeltTimelineResponse.class))).isEmpty();
  }

  @Test
  @DisplayName("artlist: 기사 필드, 빈 응답 {} 은 빈 목록, 제목·URL·시각 중 하나라도 없으면 버린다")
  void articles() {
    String body = """
        {"articles": [
          {"url": "https://ex.com/a", "url_mobile": "", "title": " North Korea fires missile ", "seendate": "20260918T233000Z",
           "socialimage": "", "domain": "ex.com", "language": "English", "sourcecountry": "United States"},
          {"url": "https://ex.com/b", "title": "", "seendate": "20260918T230000Z", "domain": "ex.com", "language": "English"},
          {"url": "https://ex.com/c", "title": "no date", "seendate": "", "domain": "ex.com", "language": "English"}
        ]}
        """;
    List<FeedArticle> articles = GdeltDocAdapter.toArticles(KisJson.read(body, GdeltArticleListResponse.class));
    assertThat(articles).hasSize(1);
    FeedArticle a = articles.getFirst();
    assertThat(a.title()).isEqualTo("North Korea fires missile");
    assertThat(a.seenDate()).isEqualTo(Instant.parse("2026-09-18T23:30:00Z"));
    assertThat(a.domain()).isEqualTo("ex.com");
    assertThat(GdeltDocAdapter.toArticles(KisJson.read("{}", GdeltArticleListResponse.class))).isEmpty();
  }

  @Test
  @DisplayName("쿼리 인코딩: 공백은 %20, 따옴표·괄호는 퍼센트 인코딩")
  void encode() {
    assertThat(GdeltDocAdapter.encode("(\"North Korea\" OR 북한) sourcelang:english")).doesNotContain(" ").doesNotContain("+")
        .contains("%22North%20Korea%22").contains("sourcelang%3Aenglish");
    assertThat(GdeltDocAdapter.seen("20260918T233000Z")).isEqualTo(Instant.parse("2026-09-18T23:30:00Z"));
    assertThat(GdeltDocAdapter.seen("2026-09-18")).isNull();
  }

  @Test
  @DisplayName("테마 쿼리: 따옴표·괄호·콜론이 든 쿼리도 코드·표시명·쿼리 3개로만 나눈다")
  void themeQueries() {
    assertThat(EventTheme.parse("KR_GEO_KO:한반도·북한(국내):(\"North Korea\" OR missile OR provocation) sourcelang:korean"))
        .isEqualTo(new EventTheme("KR_GEO_KO", "한반도·북한(국내)", "(\"North Korea\" OR missile OR provocation) sourcelang:korean"));
    assertThat(EventTheme.parse("SEMI_REG:반도체 규제:semiconductor (sanction OR \"export control\" OR chip) sourcelang:english"))
        .isEqualTo(new EventTheme("SEMI_REG", "반도체 규제", "semiconductor (sanction OR \"export control\" OR chip) sourcelang:english"));
  }

  /** 스로틀 0ms 로 MockRestServiceServer 에 묶은 어댑터 */
  private static GdeltDocAdapter adapter(org.springframework.web.client.RestClient.Builder builder) {
    kr.hvy.blog.modules.stock.client.GdeltProperties properties = new kr.hvy.blog.modules.stock.client.GdeltProperties();
    properties.setMinIntervalMs(0L);
    properties.setRetryBackoffMs(0L);
    return new GdeltDocAdapter(builder.build(), properties);
  }

  private static final kr.hvy.blog.modules.stock.domain.model.EventTheme THEME =
      new kr.hvy.blog.modules.stock.domain.model.EventTheme("KR_GEO", "한반도", "\"North Korea\"");
  private static final String TIMELINE = """
      {"timeline": [ { "series": "Article Count", "data": [ { "date": "20261218T000000Z", "value": 7, "norm": 100 } ] } ]}
      """;

  @Test
  @DisplayName("200 인데 JSON 이 아닌 본문(과부하 안내 HTML)은 1회 재시도해 다음 응답을 쓴다")
  void nonJsonBodyIsRetriedOnce() {
    org.springframework.web.client.RestClient.Builder builder = org.springframework.web.client.RestClient.builder();
    org.springframework.test.web.client.MockRestServiceServer server =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
            "<html>Please limit requests</html>", org.springframework.http.MediaType.TEXT_HTML));
    server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
            TIMELINE, org.springframework.http.MediaType.APPLICATION_JSON));

    var fetch = adapter(builder).fetchTimeline(THEME, kr.hvy.blog.modules.stock.domain.code.TimelineMode.VOLUME,
        java.time.LocalDate.of(2026, 12, 18), java.time.LocalDate.of(2026, 12, 18));

    assertThat(fetch.rows()).hasSize(1);
    server.verify();
  }

  @Test
  @DisplayName("응답 타임아웃은 1회 재시도하고, 두 번 연속 실패하면 예외를 던진다(무한 재시도 없음)")
  void timeoutIsRetriedOnceThenThrows() {
    org.springframework.web.client.RestClient.Builder builder = org.springframework.web.client.RestClient.builder();
    org.springframework.test.web.client.MockRestServiceServer server =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
    server.expect(org.springframework.test.web.client.ExpectedCount.twice(),
            org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
        .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withException(
            new java.net.SocketTimeoutException("Read timed out")));

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter(builder).fetchArticles(THEME,
            java.time.Instant.parse("2026-12-18T00:00:00Z"), java.time.Instant.parse("2026-12-19T00:00:00Z"), 10))
        .isInstanceOf(org.springframework.web.client.ResourceAccessException.class);
    server.verify();
  }

  private static final Instant FROM = Instant.parse("2026-12-18T00:00:00Z");
  private static final Instant UNTIL = Instant.parse("2026-12-19T00:00:00Z");

  @Test
  @DisplayName("운영 구성 클라이언트: 429 뒤 200 이면 백오프 재시도로 정상 결과를 받는다")
  void tooManyRequestsIsRetriedWithOperationalClient() throws IOException {
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = startServer(hits, hit -> hit == 1 ? 429 : 200);
    try {
      var fetch = operationalAdapter(stubProperties(server)).fetchArticles(THEME, FROM, UNTIL, 10);

      assertThat(fetch.rows()).isEmpty();
      assertThat(hits).hasValue(2);
    } finally {
      server.stop(0);
    }
  }

  @Test
  @DisplayName("운영 구성 클라이언트: 429 가 계속되면 maxRetries 만큼 재시도한 뒤 상태 예외를 던진다")
  void persistentTooManyRequestsThrowsWithOperationalClient() throws IOException {
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = startServer(hits, hit -> 429);
    try {
      GdeltProperties properties = stubProperties(server);

      assertThatThrownBy(() -> operationalAdapter(properties).fetchArticles(THEME, FROM, UNTIL, 10))
          .isInstanceOfSatisfying(HttpStatusCodeException.class, e -> {
            assertThat(e.getStatusCode().value()).isEqualTo(429);
            assertThat(e.getResponseBodyAsString()).contains("one every 5 seconds");
          });
      assertThat(hits).hasValue(properties.getMaxRetries() + 1);
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest(name = "첫 응답 {0}")
  @ValueSource(ints = {200, 500})
  @DisplayName("최소 간격은 직전 응답이 끝난 때부터 잰다(느린 응답이 간격을 깎지 않고, 실패로 끝난 호출도 같다)")
  void minIntervalStartsWhenPreviousCallEnds(int firstStatus) throws IOException {
    long delayMs = 300L;
    long minIntervalMs = 400L;
    List<Long> arrivedAt = new CopyOnWriteArrayList<>();
    List<Long> sentAt = new CopyOnWriteArrayList<>();
    HttpServer server = startServer(new AtomicInteger(), hit -> {
      arrivedAt.add(System.nanoTime());
      if (hit > 1) {
        return 200;
      }
      pause(delayMs);
      return firstStatus;
    }, () -> sentAt.add(System.nanoTime()));
    try {
      GdeltProperties properties = stubProperties(server);
      properties.setMinIntervalMs(minIntervalMs);
      GdeltDocAdapter adapter = operationalAdapter(properties);

      if (firstStatus == 200) {
        adapter.fetchArticles(THEME, FROM, UNTIL, 10);
      } else {
        assertThatThrownBy(() -> adapter.fetchArticles(THEME, FROM, UNTIL, 10)).isInstanceOf(HttpStatusCodeException.class);
      }
      adapter.fetchArticles(THEME, FROM, UNTIL, 10);

      assertThat(arrivedAt).hasSize(2);
      assertThat(TimeUnit.NANOSECONDS.toMillis(arrivedAt.get(1) - sentAt.getFirst())).as("첫 응답 송신 완료 → 두 번째 요청 도착(ms)")
          .isGreaterThanOrEqualTo(minIntervalMs - 50L);
    } finally {
      server.stop(0);
    }
  }

  /**
   * 스텁 응답을 늦추는 대기.
   */
  private static void pause(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * 응답 송신 뒤 할 일이 없는 스텁.
   */
  private static HttpServer startServer(AtomicInteger hits, IntUnaryOperator statusByHit) throws IOException {
    return startServer(hits, statusByHit, () -> {
    });
  }

  /**
   * 127.0.0.1 임의 포트의 GDELT 스텁. 몇 번째 호출인지(1부터)로 응답 상태를 정한다. 200 은 빈 기사 목록, 그 외는 GDELT 의 제한 안내 문구를 준다.
   * 응답을 다 보낸 뒤 afterSent 를 부른다. 요청은 서버 스레드 하나가 차례로 처리한다.
   */
  private static HttpServer startServer(AtomicInteger hits, IntUnaryOperator statusByHit, Runnable afterSent) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    server.createContext("/doc", exchange -> {
      int status = statusByHit.applyAsInt(hits.incrementAndGet());
      String text = status == 200 ? "{\"articles\":[]}" : "Please limit requests to one every 5 seconds";
      byte[] body = text.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", status == 200 ? "application/json" : "text/plain");
      exchange.sendResponseHeaders(status, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
      afterSent.run();
    });
    server.start();
    return server;
  }

  /**
   * 스텁 서버를 가리키고 스로틀·백오프 대기가 없는 설정.
   */
  private static GdeltProperties stubProperties(HttpServer server) {
    GdeltProperties properties = new GdeltProperties();
    properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/doc");
    properties.setMinIntervalMs(0L);
    properties.setRetryBackoffMs(0L);
    return properties;
  }

  /**
   * 운영과 같은 구성의 클라이언트를 쓰는 어댑터. GdeltDocManualTest 도 함께 쓴다.
   */
  static GdeltDocAdapter operationalAdapter(GdeltProperties properties) {
    RestClient client = new OperationalRestClients().gdelt(properties.getConnectTimeoutSeconds(), properties.getTimeoutSeconds());
    return new GdeltDocAdapter(client, properties);
  }

  /**
   * 운영 gdeltRestClient 빈과 같은 공통 헬퍼로 클라이언트를 만든다(자동 재시도 꺼짐, 예외를 던지지 않는 기본 상태 처리기 포함).
   * MockRestServiceServer 는 이 기본 처리기를 거치지 않아 429 백오프 결함을 잡지 못했다.
   */
  private static class OperationalRestClients extends RestClientConfigurer {

    RestClient gdelt(int connectTimeout, int readTimeout) {
      return restClient(connectTimeout, readTimeout, null, 64 * 1024);
    }
  }
}
