package dev.canarygate.controller.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class HistogramTest {

  // bounds 10,20,40,80 -> buckets: <10, [10,20), [20,40), [40,80), >=80
  private static final double[] BOUNDS = {10, 20, 40, 80};

  private static Histogram sample() {
    return Histogram.of(BOUNDS, new long[] {0, 50, 30, 15, 5});
  }

  @Test
  void percentilesInterpolateInsideBuckets() {
    Histogram h = sample();
    assertThat(h.percentile(0.5)).isCloseTo(20.0, within(1e-9));
    assertThat(h.percentile(0.8)).isCloseTo(40.0, within(1e-9));
    assertThat(h.percentile(0.9)).isCloseTo(66.66666666666666, within(1e-9));
    assertThat(h.percentile(0.95)).isCloseTo(80.0, within(1e-9));
  }

  @Test
  void overflowBucketIsTreatedAsItsLowerBound() {
    assertThat(sample().percentile(0.99)).isEqualTo(80.0);
  }

  @Test
  void countAboveInterpolatesAndHandlesEdges() {
    Histogram h = sample();
    assertThat(h.countAbove(30)).isCloseTo(35.0, within(1e-9));
    assertThat(h.countAbove(40)).isCloseTo(20.0, within(1e-9));
    assertThat(h.countAbove(5)).isCloseTo(100.0, within(1e-9));
    assertThat(h.countAbove(100)).isCloseTo(5.0, within(1e-9));
  }

  @Test
  void emptyHistogramHasNoPercentile() {
    Histogram h = Histogram.empty(BOUNDS);
    assertThat(h.total()).isZero();
    assertThat(h.percentile(0.95)).isNaN();
    assertThat(h.countAbove(10)).isZero();
  }

  @Test
  void mergeAddsCounts() {
    Histogram merged = sample().plus(sample());
    assertThat(merged.total()).isEqualTo(200);
    assertThat(merged.percentile(0.5)).isCloseTo(20.0, within(1e-9));
  }

  @Test
  void mergeRejectsDifferentBuckets() {
    Histogram other = Histogram.of(new double[] {1, 2}, new long[] {0, 1, 0});
    assertThatThrownBy(() -> sample().plus(other)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsInconsistentShapes() {
    assertThatThrownBy(() -> Histogram.of(BOUNDS, new long[] {1, 2}))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Histogram.of(new double[] {5, 5}, new long[] {0, 0, 0}))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
