package dev.canarygate.controller.decision;

import dev.canarygate.controller.domain.RolloutConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Turns one canary-vs-stable observation into PROMOTE, WAIT or ROLLBACK.
 *
 * <p>A pure function: no clock, no I/O. The gates run in the order of design doc 5.3, and the first
 * one that applies decides. Rolling back is possible below the minimum sample size (hard limits
 * only); promoting always needs full evidence.
 */
public final class DecisionEngine {

  private static final double TAIL_FRACTION = 0.05;

  private DecisionEngine() {}

  /**
   * @param windowStart/windowEnd the evaluation window, already shifted back by the ingestion lag
   * @param snapshot null when the metrics were not read (read failed, or window too short)
   * @param metricsError non-null when reading the metrics failed
   */
  public record Input(
      RolloutConfig config,
      Instant now,
      Instant stepStartedAt,
      int priorMetricFailures,
      boolean paused,
      Instant windowStart,
      Instant windowEnd,
      MetricsSnapshot snapshot,
      String metricsError) {}

  public static Decision evaluate(Input in) {
    RolloutConfig c = in.config();
    long elapsed = Duration.between(in.stepStartedAt(), in.now()).toSeconds();
    // A paused rollout is exempt from the step timeout; the rollout deadline still applies.
    boolean timedOut = elapsed >= c.stepTimeoutSeconds() && !in.paused();
    Context ctx = new Context(in, elapsed, timedOut);

    // Gate 1: can the metrics be read at all? Never promote blind.
    if (in.metricsError() != null) {
      int failures = in.priorMetricFailures() + 1;
      if (failures >= c.maxMetricFailures()) {
        return ctx.finish(
            Verdict.ROLLBACK,
            Reason.METRICS_UNAVAILABLE,
            null,
            null,
            failures,
            "metrics unreadable " + failures + " times in a row: " + in.metricsError());
      }
      return ctx.waitOrTimeout(
          Reason.METRICS_UNAVAILABLE, null, failures, "metrics read failed: " + in.metricsError());
    }

    MetricsSnapshot s = in.snapshot();
    if (s == null) {
      return ctx.waitOrTimeout(
          Reason.WINDOW_TOO_SHORT, null, 0, "evaluation window is shorter than one period");
    }

    // Gate 2: has the metrics pipeline caught up to the end of the window?
    if (s.stableLastPoint() == null
        || s.stableLastPoint().isBefore(in.windowEnd().minusSeconds(c.freshnessSlackSeconds()))) {
      return ctx.waitOrTimeout(
          Reason.METRICS_STALE,
          s,
          0,
          "newest stable data point is " + s.stableLastPoint() + ", window ends " + in.windowEnd());
    }

    WindowStats canary = s.canary();
    WindowStats stable = s.stable();

    // Gate 3: hard safety ceilings, which do not depend on the stable revision.
    if (canary.requests() >= c.hardMinSamples()) {
      if (canary.errorRate() >= c.hardErrorRate()) {
        return ctx.finish(
            Verdict.ROLLBACK,
            Reason.HARD_LIMIT_ERROR_RATE,
            s,
            null,
            0,
            "canary error rate " + canary.errorRate() + " >= ceiling " + c.hardErrorRate());
      }
      double p95 = canary.p95Ms();
      if (!Double.isNaN(p95) && p95 >= c.hardP95Ms()) {
        return ctx.finish(
            Verdict.ROLLBACK,
            Reason.HARD_LIMIT_P95,
            s,
            null,
            0,
            "canary p95 " + p95 + " ms >= ceiling " + c.hardP95Ms() + " ms");
      }
    }

    // Gate 4: enough data to let the statistics speak?
    if (canary.requests() < c.minSamples() || stable.requests() < c.minSamples()) {
      return ctx.waitOrTimeout(
          Reason.INSUFFICIENT_SAMPLE,
          s,
          0,
          "canary n="
              + canary.requests()
              + ", stable n="
              + stable.requests()
              + ", need "
              + c.minSamples());
    }

    // Gate 5: statistical comparison against the tolerated margin.
    TestResult errorTest = errorTest(canary, stable, c);
    TestResult latencyTest = latencyTest(canary, stable, c);
    if (errorTest.status() == TestResult.Status.REGRESSED
        || latencyTest.status() == TestResult.Status.REGRESSED) {
      return ctx.finish(
          Verdict.ROLLBACK,
          Reason.STATISTICAL_REGRESSION,
          s,
          new TestResult[] {errorTest, latencyTest},
          0,
          "confident the canary is worse than the margin");
    }

    // Gate 6: promote only when both metrics are confidently within the margin.
    if (errorTest.status() == TestResult.Status.OK
        && latencyTest.status() == TestResult.Status.OK) {
      long windowSeconds = Duration.between(in.windowStart(), in.windowEnd()).toSeconds();
      if (windowSeconds < c.minWindowSeconds()) {
        return ctx.waitOrTimeout(
            Reason.WINDOW_TOO_SHORT,
            s,
            0,
            "window " + windowSeconds + " s < required soak " + c.minWindowSeconds() + " s",
            new TestResult[] {errorTest, latencyTest});
      }
      if (in.paused()) {
        return ctx.finish(
            Verdict.WAIT,
            Reason.PAUSED,
            s,
            new TestResult[] {errorTest, latencyTest},
            0,
            "promotion is held while the rollout is paused");
      }
      return ctx.finish(
          Verdict.PROMOTE,
          Reason.WITHIN_MARGIN,
          s,
          new TestResult[] {errorTest, latencyTest},
          0,
          "both metrics are confidently within the margin");
    }

    // Gate 7: not conclusive yet.
    return ctx.waitOrTimeout(
        Reason.INCONCLUSIVE,
        s,
        0,
        "neither confidently within nor beyond the margin",
        new TestResult[] {errorTest, latencyTest});
  }

  /** Error rate: Newcombe interval for the difference canary - stable against the margin. */
  static TestResult errorTest(WindowStats canary, WindowStats stable, RolloutConfig c) {
    double nc = canary.requests();
    double ns = stable.requests();
    double diff = canary.errorRate() - stable.errorRate();
    double lo =
        IntervalMath.differenceLower(canary.errors(), nc, stable.errors(), ns, c.zRollback());
    double hi =
        IntervalMath.differenceUpper(canary.errors(), nc, stable.errors(), ns, c.zPromote());
    TestResult.Status status = classify(lo, hi, c.errorMargin());
    Map<String, Object> n = new LinkedHashMap<>();
    n.put("diff", num(diff));
    n.put("lo", num(lo));
    n.put("hi", num(hi));
    n.put("margin", c.errorMargin());
    return new TestResult(status, n);
  }

  /**
   * p95 latency: tolerated latency tau is the stable p95 plus the margin. If the canary's true p95
   * is at most tau, at most 5% of its requests are slower than tau, which is a one-proportion
   * question answered with Wilson bounds.
   */
  static TestResult latencyTest(WindowStats canary, WindowStats stable, RolloutConfig c) {
    double p95Stable = stable.p95Ms();
    long nLatency = canary.latency().total();
    Map<String, Object> n = new LinkedHashMap<>();
    if (Double.isNaN(p95Stable) || nLatency == 0) {
      n.put("note", "no latency data");
      return new TestResult(TestResult.Status.UNCERTAIN, n);
    }
    double tau =
        Math.max(p95Stable * (1.0 + c.latencyMarginRel()), p95Stable + c.latencyMarginAbsMs());
    double k = canary.latency().countAbove(tau);
    double lo = IntervalMath.wilson(k, nLatency, c.zRollback()).lo();
    double hi = IntervalMath.wilson(k, nLatency, c.zPromote()).hi();
    TestResult.Status status;
    if (lo > TAIL_FRACTION) {
      status = TestResult.Status.REGRESSED;
    } else if (hi < TAIL_FRACTION) {
      status = TestResult.Status.OK;
    } else {
      status = TestResult.Status.UNCERTAIN;
    }
    n.put("p95StableMs", num(p95Stable));
    n.put("tauMs", num(tau));
    n.put("k", num(k));
    n.put("n", nLatency);
    n.put("q", num(k / nLatency));
    n.put("lo", num(lo));
    n.put("hi", num(hi));
    return new TestResult(status, n);
  }

  private static TestResult.Status classify(double lo, double hi, double margin) {
    if (lo > margin) {
      return TestResult.Status.REGRESSED;
    }
    if (hi < margin) {
      return TestResult.Status.OK;
    }
    return TestResult.Status.UNCERTAIN;
  }

  private static Object num(double v) {
    return Double.isNaN(v) || Double.isInfinite(v) ? null : Math.round(v * 1e6) / 1e6;
  }

  /** Carries the per-call values so the gate code stays readable. */
  private record Context(Input in, long elapsed, boolean timedOut) {

    Decision finish(
        Verdict verdict,
        Reason reason,
        MetricsSnapshot s,
        TestResult[] tests,
        int failures,
        String detail) {
      return new Decision(
          verdict,
          reason,
          in.windowStart(),
          in.windowEnd(),
          s == null ? null : s.canary(),
          s == null ? null : s.stable(),
          tests == null ? null : tests[0],
          tests == null ? null : tests[1],
          failures,
          elapsed,
          in.config().stepTimeoutSeconds(),
          in.paused(),
          detail);
    }

    Decision waitOrTimeout(Reason reason, MetricsSnapshot s, int failures, String detail) {
      return waitOrTimeout(reason, s, failures, detail, null);
    }

    Decision waitOrTimeout(
        Reason reason, MetricsSnapshot s, int failures, String detail, TestResult[] tests) {
      if (timedOut) {
        Reason timeoutReason =
            reason == Reason.INCONCLUSIVE
                ? Reason.TIMEOUT_INCONCLUSIVE
                : Reason.TIMEOUT_INSUFFICIENT_DATA;
        return finish(
            Verdict.ROLLBACK,
            timeoutReason,
            s,
            tests,
            failures,
            "step timed out after " + elapsed + " s while waiting (" + reason + "): " + detail);
      }
      return finish(Verdict.WAIT, reason, s, tests, failures, detail);
    }
  }
}
