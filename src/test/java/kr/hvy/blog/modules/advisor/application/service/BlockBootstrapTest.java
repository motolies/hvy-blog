package kr.hvy.blog.modules.advisor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 이동 블록 부트스트랩: 결정론, 상수열 폭 0, 표본 부족 null, 자기상관이 있으면 하루 단위 추출보다 넓은 구간.
 */
class BlockBootstrapTest {

  @Test
  @DisplayName("같은 입력·시드면 같은 구간이고 표본 평균을 포함한다")
  void deterministic() {
    List<Double> series = List.of(0.01, -0.02, 0.03, 0.00, 0.015, -0.01, 0.02, 0.005, -0.005, 0.01, 0.02, -0.03);
    BlockBootstrap.Ci ci = BlockBootstrap.meanCi(series, 5, 2000, 7L);
    assertThat(ci).isEqualTo(BlockBootstrap.meanCi(series, 5, 2000, 7L));
    double mean = series.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    assertThat(ci.low()).isLessThan(mean);
    assertThat(ci.high()).isGreaterThan(mean);
  }

  @Test
  @DisplayName("상수열이면 구간 폭이 0 이다")
  void constantSeries() {
    BlockBootstrap.Ci ci = BlockBootstrap.meanCi(Collections.nCopies(12, 0.01), 5, 500, 1L);
    assertThat(ci.low()).isCloseTo(0.01, within(1e-12));
    assertThat(ci.high()).isCloseTo(0.01, within(1e-12));
  }

  @Test
  @DisplayName("표본이 블록 길이의 2배 미만이면 null, 정확히 2배면 구간을 낸다. 잘못된 인자는 거부한다")
  void minimumLength() {
    assertThat(BlockBootstrap.meanCi(List.of(), 5, 100, 1L)).isNull();
    assertThat(BlockBootstrap.meanCi(Collections.nCopies(9, 0.01), 5, 100, 1L)).isNull();
    assertThat(BlockBootstrap.meanCi(Collections.nCopies(10, 0.01), 5, 100, 1L)).isNotNull();
    assertThatThrownBy(() -> BlockBootstrap.meanCi(List.of(0.1), 0, 100, 1L)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("연속 5일이 같은 값인 열(겹침 자기상관)은 블록 5 구간이 하루 단위(블록 1) 구간보다 넓다")
  void blockKeepsAutocorrelation() {
    List<Double> series = new ArrayList<>();
    double[] levels = {0.03, -0.02, 0.01, -0.03, 0.02, -0.01, 0.03, -0.03};
    for (double level : levels) {
      series.addAll(Collections.nCopies(5, level));
    }
    BlockBootstrap.Ci block = BlockBootstrap.meanCi(series, 5, 2000, 3L);
    BlockBootstrap.Ci daily = BlockBootstrap.meanCi(series, 1, 2000, 3L);
    assertThat(block.high() - block.low()).isGreaterThan(1.3 * (daily.high() - daily.low()));
  }
}
