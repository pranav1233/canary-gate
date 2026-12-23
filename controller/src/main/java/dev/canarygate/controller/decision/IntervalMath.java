package dev.canarygate.controller.decision;

/**
 * Closed-form confidence bounds used by the decision engine (design doc 5.4).
 *
 * <p>Wilson score interval for one proportion, and Newcombe's hybrid-score interval for the
 * difference of two proportions (Newcombe 1998, method 10). Both behave sensibly at 0 successes and
 * for small samples, unlike the normal approximation.
 */
public final class IntervalMath {

  private IntervalMath() {}

  /** A two-sided interval. */
  public record Interval(double lo, double hi) {}

  /** Wilson score interval for x successes in n trials at the given z. */
  public static Interval wilson(double x, double n, double z) {
    if (n <= 0) {
      return new Interval(0.0, 1.0);
    }
    double p = x / n;
    double z2 = z * z;
    double denominator = 1.0 + z2 / n;
    double center = (p + z2 / (2.0 * n)) / denominator;
    double half = z * Math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n)) / denominator;
    return new Interval(Math.max(0.0, center - half), Math.min(1.0, center + half));
  }

  /** Lower bound of (p1 - p2) where p1 = x1/n1 and p2 = x2/n2, at the given z. */
  public static double differenceLower(double x1, double n1, double x2, double n2, double z) {
    double p1 = x1 / n1;
    double p2 = x2 / n2;
    Interval w1 = wilson(x1, n1, z);
    Interval w2 = wilson(x2, n2, z);
    return (p1 - p2) - Math.sqrt(sq(p1 - w1.lo()) + sq(w2.hi() - p2));
  }

  /** Upper bound of (p1 - p2) where p1 = x1/n1 and p2 = x2/n2, at the given z. */
  public static double differenceUpper(double x1, double n1, double x2, double n2, double z) {
    double p1 = x1 / n1;
    double p2 = x2 / n2;
    Interval w1 = wilson(x1, n1, z);
    Interval w2 = wilson(x2, n2, z);
    return (p1 - p2) + Math.sqrt(sq(w1.hi() - p1) + sq(p2 - w2.lo()));
  }

  private static double sq(double v) {
    return v * v;
  }
}
