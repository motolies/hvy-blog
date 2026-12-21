package kr.hvy.blog.modules.stock.client.paginator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DateWindowPaginatorTest {

  private static final LocalDate TODAY = LocalDate.of(2026, 9, 3);
  private static final LocalDate TARGET = LocalDate.of(2015, 1, 1);

  private final DateWindowPaginator paginator = new DateWindowPaginator();
  private final List<LocalDate> checkpoints = new ArrayList<>();

  /** 영업일(주말 제외) 캔들을 dataFrom 이후만 돌려주는 가짜 KIS. 최신 100건만 준다 */
  private DateWindowPaginator.WindowFetcher<LocalDate> fakeKis(LocalDate dataFrom, boolean repeatAtLimit) {
    return (from, to) -> {
      List<LocalDate> page = new ArrayList<>();
      LocalDate cursor = to;
      while (!cursor.isBefore(from) && page.size() < 100) {
        if (cursor.getDayOfWeek().getValue() <= 5 && !cursor.isBefore(dataFrom)) {
          page.add(cursor);
        }
        cursor = cursor.minusDays(1);
      }
      if (page.isEmpty() && repeatAtLimit) {
        // 일부 API 는 한계 이전 구간을 요청해도 가장 오래된 데이터를 반복해 준다
        LocalDate d = dataFrom;
        while (page.size() < 5) {
          if (d.getDayOfWeek().getValue() <= 5) {
            page.add(d);
          }
          d = d.plusDays(1);
        }
      }
      return page;
    };
  }

  private DateWindowPaginator.Outcome run(DateWindowPaginator.WindowFetcher<LocalDate> fetcher, LocalDate floor, int maxWindows) {
    return paginator.paginateBackward(TODAY, TARGET, floor, 140, maxWindows, fetcher, Function.identity(),
        List::size, (next, earliest, latest, windows) -> checkpoints.add(next));
  }

  @Test
  @DisplayName("(b) 목표 시작일까지 내려가면 REACHED_TARGET, 윈도우마다 체크포인트가 기록된다")
  void reachesTarget() {
    DateWindowPaginator.Outcome outcome = run(fakeKis(LocalDate.of(2000, 1, 1), false), null, 60);

    assertThat(outcome.termination()).isEqualTo(DateWindowPaginator.Termination.REACHED_TARGET);
    assertThat(outcome.earliest()).isBeforeOrEqualTo(TARGET);
    assertThat(outcome.latest()).isEqualTo(TODAY);
    assertThat(outcome.windows()).isBetween(29, 33);
    assertThat(outcome.rows()).isGreaterThan(2_800);
    assertThat(checkpoints).hasSize(outcome.windows());
    assertThat(checkpoints).isSortedAccordingTo(java.util.Comparator.reverseOrder());
  }

  @Test
  @DisplayName("(a) 소급 한계에서 빈 응답이 오면 EXHAUSTED, 상장일이 알려져 있으면 REACHED_TARGET")
  void exhaustedOnEmpty() {
    LocalDate limit = LocalDate.of(2020, 3, 2);
    DateWindowPaginator.Outcome exhausted = run(fakeKis(limit, false), null, 60);
    assertThat(exhausted.termination()).isEqualTo(DateWindowPaginator.Termination.EXHAUSTED);
    assertThat(exhausted.earliest()).isEqualTo(limit);

    checkpoints.clear();
    DateWindowPaginator.Outcome listed = run(fakeKis(limit, false), limit, 60);
    assertThat(listed.termination()).isEqualTo(DateWindowPaginator.Termination.REACHED_TARGET);
  }

  @Test
  @DisplayName("(c) 같은 최소 일자가 반복되면 EXHAUSTED 로 끊어 무한 루프를 막는다")
  void exhaustedOnRepeat() {
    DateWindowPaginator.Outcome outcome = run(fakeKis(LocalDate.of(2021, 1, 4), true), null, 60);

    assertThat(outcome.termination()).isEqualTo(DateWindowPaginator.Termination.EXHAUSTED);
    assertThat(outcome.earliest()).isEqualTo(LocalDate.of(2021, 1, 4));
  }

  @Test
  @DisplayName("(d) 윈도우 상한을 넘으면 WINDOW_LIMIT, 데이터가 전혀 없으면 빈 창 3연속 뒤 EMPTY")
  void windowLimitAndEmpty() {
    DateWindowPaginator.Outcome limited = run(fakeKis(LocalDate.of(2000, 1, 1), false), null, 3);
    assertThat(limited.termination()).isEqualTo(DateWindowPaginator.Termination.WINDOW_LIMIT);
    assertThat(limited.windows()).isEqualTo(3);

    checkpoints.clear();
    DateWindowPaginator.Outcome empty = run((from, to) -> List.of(), null, 10);
    assertThat(empty.termination()).isEqualTo(DateWindowPaginator.Termination.EMPTY);
    assertThat(empty.windows()).as("현재 장기 정지 중인 종목도 1.1년 앞까지는 본다").isEqualTo(DateWindowPaginator.EMPTY_STREAK_LIMIT);
    assertThat(empty.rows()).isZero();
    assertThat(checkpoints).as("빈 창은 체크포인트를 옮기지 않는다").isEmpty();
  }

  /** dataFrom 이후 영업일 중 [gapFrom, gapTo] 를 비운 가짜 KIS (장기 거래정지) */
  private DateWindowPaginator.WindowFetcher<LocalDate> withGap(LocalDate dataFrom, LocalDate gapFrom, LocalDate gapTo) {
    DateWindowPaginator.WindowFetcher<LocalDate> base = fakeKis(dataFrom, false);
    return (from, to) -> base.fetch(from, to).stream().filter(d -> d.isBefore(gapFrom) || d.isAfter(gapTo)).toList();
  }

  @Test
  @DisplayName("(e) 중간 빈 창(1년 거래정지)은 소급 한계가 아니다 — 창을 더 과거로 옮겨 정지 이전 이력까지 받고 REACHED_TARGET")
  void bridgesMidHistoryGap() {
    LocalDate gapFrom = LocalDate.of(2020, 1, 1);
    LocalDate gapTo = LocalDate.of(2021, 1, 3);
    DateWindowPaginator.Outcome outcome = run(withGap(LocalDate.of(2000, 1, 1), gapFrom, gapTo), null, 60);

    assertThat(outcome.termination()).isEqualTo(DateWindowPaginator.Termination.REACHED_TARGET);
    assertThat(outcome.earliest()).as("정지 이전(2015)까지 받는다").isBeforeOrEqualTo(TARGET);
    assertThat(checkpoints).as("빈 창 2개를 건너 정지 이전 창에서 다시 저장").anyMatch(c -> c.isBefore(gapFrom));
  }

  @Test
  @DisplayName("(f) 빈 창이 3번 연속(≈1.1년 초과 공백)이면 EXHAUSTED — 공백 이후 최소 일자가 earliest")
  void exhaustedAfterEmptyStreak() {
    LocalDate gapTo = LocalDate.of(2021, 1, 3);
    DateWindowPaginator.Outcome outcome = run(withGap(LocalDate.of(2000, 1, 1), LocalDate.of(2018, 1, 1), gapTo), null, 60);

    assertThat(outcome.termination()).isEqualTo(DateWindowPaginator.Termination.EXHAUSTED);
    assertThat(outcome.earliest()).isEqualTo(LocalDate.of(2021, 1, 4));
    assertThat(outcome.windows()).isEqualTo(checkpoints.size() + DateWindowPaginator.EMPTY_STREAK_LIMIT);
  }

  @Test
  @DisplayName("(g) 빈 창이 하한일(상장일·목표 시작일)까지 덮으면 연속 3회를 기다리지 않고 바로 끝난다")
  void stopsWhenEmptyWindowCoversLowerBound() {
    // 상장일 2020-03-02, 첫 거래 2020-03-04 (상장일 + 2일) → 다음 빈 창이 상장일을 덮으니 1번에 REACHED_TARGET
    LocalDate listing = LocalDate.of(2020, 3, 2);
    DateWindowPaginator.Outcome listed = run(fakeKis(LocalDate.of(2020, 3, 4), false), listing, 60);
    assertThat(listed.termination()).isEqualTo(DateWindowPaginator.Termination.REACHED_TARGET);
    assertThat(listed.windows()).isEqualTo(checkpoints.size() + 1);

    // 목표 시작일이 가까우면(TODAY − 200일) 데이터가 없어도 두 번째 창이 목표를 덮어 EMPTY
    checkpoints.clear();
    DateWindowPaginator.Outcome nearTarget = paginator.paginateBackward(TODAY, TODAY.minusDays(200), null, 140, 60, (from, to) -> List.<LocalDate>of(),
        Function.identity(), List::size, (next, earliest, latest, windows) -> checkpoints.add(next));
    assertThat(nearTarget.termination()).isEqualTo(DateWindowPaginator.Termination.EMPTY);
    assertThat(nearTarget.windows()).isEqualTo(2);
  }

  @Test
  @DisplayName("(h) 무한 루프 없음: 빈 창만 오면 3창, 창을 무시하고 같은 최신 행을 반복하는 API 는 반복 감지로, 빈 창과 반복이 섞여도 끝난다 (상한 안전장치에 기대지 않는다)")
  void neverLoopsForever() {
    int hugeLimit = 100_000; // 상한이 사실상 없어도 종료 조건만으로 끝나는지 본다
    DateWindowPaginator.Outcome allEmpty = run((from, to) -> List.of(), null, hugeLimit);
    assertThat(allEmpty.termination()).isEqualTo(DateWindowPaginator.Termination.EMPTY);
    assertThat(allEmpty.windows()).isEqualTo(DateWindowPaginator.EMPTY_STREAK_LIMIT);

    DateWindowPaginator.Outcome ignoresWindow = run((from, to) -> List.of(TODAY.minusDays(1), TODAY), null, hugeLimit);
    assertThat(ignoresWindow.termination()).isEqualTo(DateWindowPaginator.Termination.EXHAUSTED);
    assertThat(ignoresWindow.windows()).isEqualTo(2);

    int[] calls = {0};
    DateWindowPaginator.Outcome alternating = run((from, to) -> ++calls[0] % 2 == 1 ? List.of(TODAY) : List.of(), null, hugeLimit);
    assertThat(alternating.termination()).as("빈 창 뒤에 같은 최소 일자가 다시 오면 반복").isEqualTo(DateWindowPaginator.Termination.EXHAUSTED);
    assertThat(alternating.windows()).isEqualTo(3);
  }
}
