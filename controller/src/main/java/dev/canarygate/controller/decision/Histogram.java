package dev.canarygate.controller.decision;

import java.util.Arrays;

/**
 * A bucketed latency distribution, as Cloud Monitoring returns it (no raw samples).
 *
 * <p>{@code bounds} holds the ascending bucket boundaries b0 &lt; b1 &lt; ... &lt; bm. {@code
 * counts} has m + 2 entries: counts[0] is the underflow bucket (below b0), counts[i] covers
 * [b(i-1), b(i)), and counts[m+1] is the overflow bucket (at or above bm). Within a bucket values
 * are assumed uniformly distributed, so percentiles and tail counts are linear interpolations; the
 * overflow bucket cannot be interpolated and is treated as sitting at its lower bound.
 */
public final class Histogram {

  private final double[] bounds;
  private final long[] counts;

  private Histogram(double[] bounds, long[] counts) {
    if (bounds.length == 0) {
      throw new IllegalArgumentException("a histogram needs at least one boundary");
    }
    if (counts.length != bounds.length + 1) {
      throw new IllegalArgumentException(
          "expected " + (bounds.length + 1) + " counts for " + bounds.length + " bounds");
    }
    for (int i = 1; i < bounds.length; i++) {
      if (bounds[i] <= bounds[i - 1]) {
        throw new IllegalArgumentException("bounds must be strictly ascending");
      }
    }
    this.bounds = bounds.clone();
    this.counts = counts.clone();
  }

  public static Histogram of(double[] bounds, long[] counts) {
    return new Histogram(bounds, counts);
  }

  public static Histogram empty(double[] bounds) {
    return new Histogram(bounds, new long[bounds.length + 1]);
  }

  public double[] bounds() {
    return bounds.clone();
  }

  public long[] counts() {
    return counts.clone();
  }

  public long total() {
    long sum = 0;
    for (long c : counts) {
      sum += c;
    }
    return sum;
  }

  /** Adds another histogram with identical boundaries. */
  public Histogram plus(Histogram other) {
    if (!Arrays.equals(bounds, other.bounds)) {
      throw new IllegalArgumentException("cannot merge histograms with different bucket bounds");
    }
    long[] merged = new long[counts.length];
    for (int i = 0; i < merged.length; i++) {
      merged[i] = counts[i] + other.counts[i];
    }
    return new Histogram(bounds, merged);
  }

  /** The value below which a fraction {@code q} (0 &lt; q &lt; 1) of observations fall. */
  public double percentile(double q) {
    long total = total();
    if (total == 0) {
      return Double.NaN;
    }
    double target = q * total;
    double cumulative = 0;
    for (int i = 0; i < counts.length; i++) {
      double next = cumulative + counts[i];
      if (counts[i] > 0 && next >= target) {
        double lower = lowerBound(i);
        double upper = upperBound(i);
        if (Double.isInfinite(upper)) {
          return lower;
        }
        double fraction = (target - cumulative) / counts[i];
        return lower + fraction * (upper - lower);
      }
      cumulative = next;
    }
    return bounds[bounds.length - 1];
  }

  /** Estimated number of observations strictly above {@code x}. */
  public double countAbove(double x) {
    double above = 0;
    for (int i = 0; i < counts.length; i++) {
      double lower = lowerBound(i);
      double upper = upperBound(i);
      if (x <= lower) {
        above += counts[i];
      } else if (x < upper) {
        above += Double.isInfinite(upper) ? counts[i] : counts[i] * (upper - x) / (upper - lower);
      }
    }
    return above;
  }

  private double lowerBound(int bucket) {
    if (bucket == 0) {
      return Math.min(0.0, bounds[0]);
    }
    return bounds[bucket - 1];
  }

  private double upperBound(int bucket) {
    if (bucket == bounds.length) {
      return Double.POSITIVE_INFINITY;
    }
    return bounds[bucket];
  }
}
