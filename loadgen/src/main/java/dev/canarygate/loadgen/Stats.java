package dev.canarygate.loadgen;

import java.util.Arrays;

/** The few statistics the report needs. */
public final class Stats {

  private Stats() {}

  /** A two-sided confidence interval. */
  public record Interval(double lo, double hi) {}

  /** Wilson score interval for x successes in n trials; z = 1.96 gives 95%. */
  public static Interval wilson(long x, long n, double z) {
    if (n <= 0) {
      return new Interval(0.0, 1.0);
    }
    double p = (double) x / n;
    double z2 = z * z;
    double denominator = 1.0 + z2 / n;
    double center = (p + z2 / (2.0 * n)) / denominator;
    double half = z * Math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n)) / denominator;
    return new Interval(Math.max(0.0, center - half), Math.min(1.0, center + half));
  }

  public static Interval wilson95(long x, long n) {
    return wilson(x, n, 1.96);
  }

  /** Nearest-rank quantile; NaN for no values. */
  public static double quantile(double[] values, double q) {
    if (values.length == 0) {
      return Double.NaN;
    }
    double[] v = values.clone();
    Arrays.sort(v);
    int index = (int) Math.min(v.length - 1, Math.max(0, Math.ceil(q * v.length) - 1));
    return v[index];
  }

  public static double mean(double[] values) {
    return values.length == 0 ? Double.NaN : Arrays.stream(values).average().orElse(Double.NaN);
  }

  public static double max(double[] values) {
    return values.length == 0 ? Double.NaN : Arrays.stream(values).max().orElse(Double.NaN);
  }
}
