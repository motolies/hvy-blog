package kr.hvy.blog.modules.advisor.application.service;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 이동 블록 부트스트랩 (순수 함수). 보유 구간이 날짜마다 겹쳐 자기상관이 있는 날짜열의 평균 구간을 잰다 — 날짜를 하나씩 뽑으면 겹침이 깨져 구간이 과소추정된다.
 */
public final class BlockBootstrap {

  /** 기본 재표본 수·시드 — 같은 데이터는 언제 조회해도 같은 구간이 나온다 */
  public static final int DEFAULT_RESAMPLES = 2000;
  public static final long DEFAULT_SEED = 20261222L;

  /** 평균의 95% 구간 */
  public record Ci(double low, double high) {
  }

  private BlockBootstrap() {
  }

  /**
   * 평균의 95% 백분위 구간. 날짜 순서를 유지한 길이 blockLen 의 연속 블록(원형 아님 — 끝에서 처음으로 이어 붙이지 않는다)을 복원 추출해 이어 붙이고 원 길이로 자른다.
   * 표본이 blockLen × 2 미만이면 서로 다른 블록을 거의 뽑을 수 없어 null.
   */
  public static Ci meanCi(List<Double> series, int blockLen, int resamples, long seed) {
    if (blockLen < 1 || resamples < 1) {
      throw new IllegalArgumentException("blockLen·resamples 는 1 이상: " + blockLen + ", " + resamples);
    }
    int n = series.size();
    if (n < blockLen * 2) {
      return null;
    }
    double[] x = series.stream().mapToDouble(Double::doubleValue).toArray();
    Random random = new Random(seed);
    double[] means = new double[resamples];
    for (int r = 0; r < resamples; r++) {
      double sum = 0;
      int filled = 0;
      while (filled < n) {
        int start = random.nextInt(n - blockLen + 1);
        for (int i = 0; i < blockLen && filled < n; i++, filled++) {
          sum += x[start + i];
        }
      }
      means[r] = sum / n;
    }
    Arrays.sort(means);
    return new Ci(quantile(means, 0.025), quantile(means, 0.975));
  }

  /** 정렬된 배열의 분위수 (선형 보간) */
  private static double quantile(double[] sorted, double q) {
    double pos = q * (sorted.length - 1);
    int lower = (int) Math.floor(pos);
    int upper = Math.min(lower + 1, sorted.length - 1);
    return sorted[lower] + (pos - lower) * (sorted[upper] - sorted[lower]);
  }
}
