package kr.hvy.blog.modules.stock.client.gdelt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;
import kr.hvy.blog.modules.stock.client.GdeltProperties;
import kr.hvy.blog.modules.stock.domain.code.TimelineMode;
import kr.hvy.blog.modules.stock.domain.model.EventTheme;
import kr.hvy.blog.modules.stock.domain.model.EventTimelinePoint;
import kr.hvy.blog.modules.stock.domain.model.FeedArticle;
import kr.hvy.blog.modules.stock.domain.model.SourceFetch;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;

/**
 * GDELT DOC 2.0 실측 (네트워크 필요, 키 불필요). 2026-09-20 첫 실측에서 timelinetone 은 7일 창에 <b>시간 단위</b> 버킷으로 왔고,
 * 연속 호출은 429("one every 5 seconds") 를 냈으며 60초 간격에서도 429 가 섞였다. 확인할 것: ① 30일 창의 버킷 해상도(일/시간) ② volraw 의 norm 필드
 * ③ artlist 필드명·건수(빈 응답 {} 이면 창을 넓혀 본다) ④ 429 빈도 — 어댑터 스로틀(응답 수신 뒤 6초)·백오프(120초×1, 2026-12-22 이전 30초×3)로 충분한지.
 * 당시 이 테스트는 RestClient.create() 라 HttpClient 가 429 를 1초 뒤 자동 재전송했다(5초 규칙 위반) — 2026-12-22 운영 구성 클라이언트로 교체.
 * 2026-12-22: 운영 서버와 같은 공인 IP 에서 돌리면 운영 잡과 레이트 리밋을 나눠 쓴다 — 운영 NEWS 잡이 도는 동안 실행 금지.
 * <pre>
 * GDELT_PROBE=true ./gradlew test --tests "kr.hvy.blog.modules.stock.client.gdelt.GdeltDocManualTest" -i
 * </pre>
 */
class GdeltDocManualTest {

  @Test
  @DisplayName("한 테마의 3모드 응답 형태·해상도·건수를 출력한다")
  void probe() {
    Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("GDELT_PROBE")), "GDELT_PROBE=true 일 때만 실행");
    GdeltProperties properties = new GdeltProperties();
    GdeltDocAdapter adapter = GdeltDocAdapterTest.operationalAdapter(properties);
    EventTheme theme = EventTheme.parse("KR_GEO:한반도·북한:(\"North Korea\" OR \"Korean Peninsula\") sourcelang:english");
    LocalDate to = LocalDate.now(ZoneOffset.UTC).minusDays(1);
    LocalDate from = to.minusDays(29);

    SourceFetch<EventTimelinePoint> volume = adapter.fetchTimeline(theme, TimelineMode.VOLUME, from, to);
    print("volraw", volume.rows());
    SourceFetch<EventTimelinePoint> tone = adapter.fetchTimeline(theme, TimelineMode.TONE, from, to);
    print("tone", tone.rows());
    Instant now = Instant.now();
    SourceFetch<FeedArticle> articles = adapter.fetchArticles(theme, now.minus(Duration.ofHours(36)), now, 10);
    System.out.printf("[gdelt] artlist rows=%d%n", articles.rows().size());
    articles.rows().stream().limit(3).forEach(a -> System.out.printf("  %s | %s | %s | %s%n", a.seenDate(), a.domain(), a.language(), a.title()));

    assertThat(volume.rows()).as("30일 창 기사량 시계열").isNotEmpty();
    assertThat(volume.rows().getFirst().norm()).as("volraw 는 norm(전체 모니터 건수)을 줘야 비율을 만들 수 있다").isNotNull();
  }

  @Test
  @DisplayName("운영 설정의 전체 테마 × 3모드를 순서대로 호출해 성공률과 소요를 출력한다(단언 없음)")
  void allThemes() throws IOException {
    Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("GDELT_PROBE")), "GDELT_PROBE=true 일 때만 실행");
    GdeltProperties properties = applicationProperties();
    GdeltDocAdapter adapter = GdeltDocAdapterTest.operationalAdapter(properties);
    LocalDate to = LocalDate.now(ZoneOffset.UTC).minusDays(1);
    LocalDate from = to.minusDays(Math.max(1, properties.getTimelineDays()) - 1L);
    long startedAt = System.nanoTime();
    int ok = 0;
    int total = 0;

    for (EventTheme theme : properties.themeList()) {
      for (TimelineMode mode : List.of(TimelineMode.VOLUME, TimelineMode.TONE)) {
        total++;
        ok += measure(theme, mode.name(), () -> adapter.fetchTimeline(theme, mode, from, to)) ? 1 : 0;
      }
      total++;
      ok += measure(theme, "ARTICLES", () -> {
        Instant now = Instant.now();
        return adapter.fetchArticles(theme, now.minus(Duration.ofHours(properties.getWindowHours())), now, properties.getMaxRecords());
      }) ? 1 : 0;
    }
    System.out.printf("[gdelt] SUMMARY ok=%d/%d totalSec=%d%n", ok, total, Duration.ofNanos(System.nanoTime() - startedAt).toSeconds());
  }

  /**
   * 호출 1건을 재고 결과를 한 줄로 출력한다. 실패해도 다음 호출이 이어지도록 예외는 출력만 하고 성공 여부를 돌려준다.
   */
  private static boolean measure(EventTheme theme, String mode, Supplier<? extends SourceFetch<?>> call) {
    long startedAt = System.nanoTime();
    try {
      int rows = call.get().rows().size();
      System.out.printf("[gdelt] %s %s OK rows=%d ms=%d%n", theme.code(), mode, rows, elapsedMs(startedAt));
      return true;
    } catch (RuntimeException e) {
      String message = String.valueOf(e.getMessage()).replaceAll("\\s+", " ");
      System.out.printf("[gdelt] %s %s FAIL %s: %s ms=%d%n", theme.code(), mode, e.getClass().getSimpleName(),
          message.substring(0, Math.min(120, message.length())), elapsedMs(startedAt));
      return false;
    }
  }

  private static long elapsedMs(long startedAt) {
    return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
  }

  /**
   * Spring 컨텍스트 없이 운영 application.yml 의 gdelt.* 를 바인딩한다(테마·간격·백오프·타임아웃을 운영과 같게).
   */
  private static GdeltProperties applicationProperties() throws IOException {
    MutablePropertySources sources = new MutablePropertySources();
    new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).forEach(sources::addLast);
    return new Binder(ConfigurationPropertySources.from(sources)).bind("gdelt", GdeltProperties.class).get();
  }

  private static void print(String label, List<EventTimelinePoint> points) {
    if (points.isEmpty()) {
      System.out.printf("[gdelt] %s rows=0%n", label);
      return;
    }
    Duration step = points.size() > 1 ? Duration.between(points.get(0).at(), points.get(1).at()) : Duration.ZERO;
    System.out.printf("[gdelt] %s rows=%d first=%s last=%s bucket=%s value0=%s norm0=%s%n", label, points.size(), points.getFirst().at(),
        points.getLast().at(), step, points.getFirst().value(), points.getFirst().norm());
  }
}
