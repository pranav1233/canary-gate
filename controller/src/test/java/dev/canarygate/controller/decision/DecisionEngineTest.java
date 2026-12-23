package dev.canarygate.controller.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.canarygate.controller.domain.RolloutConfig;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class DecisionEngineTest {

  static final double[] BOUNDS = {10, 20, 40, 80, 160, 320};
  static final Instant STEP_START = Instant.parse("2026-01-01T00:00:00Z");
  static final RolloutConfig CFG = RolloutConfig.defaults();

  /** n requests shaped 50/30/15/5 percent over [10,20), [20,40), [40,80), [80,160): p95 = 80 ms. */
  static Histogram healthy(long n) {
    long b2 = n * 30 / 100;
    long b3 = n * 15 / 100;
    long b4 = n * 5 / 100;
    long b1 = n - b2 - b3 - b4;
    return Histogram.of(BOUNDS, new long[] {0, b1, b2, b3, b4, 0, 0});
  }

  static Histogram allSlow(long n) {
    return Histogram.of(BOUNDS, new long[] {0, 0, 0, 0, 0, 0, n});
  }

  static WindowStats stats(String rev, long n, long errors, Histogram h) {
    return new WindowStats(rev, n, errors, h);
  }

  /** Evaluation input with a 240 s window (60..300 s into the step), fresh data. */
  static DecisionEngine.Input input(WindowStats canary, WindowStats stable) {
    return input(canary, stable, 600, false, 0, true);
  }

  static DecisionEngine.Input input(
      WindowStats canary,
      WindowStats stable,
      long elapsedSeconds,
      boolean paused,
      int priorFailures,
      boolean fresh) {
    Instant start = STEP_START.plusSeconds(60);
    Instant end = STEP_START.plusSeconds(300);
    Instant now = STEP_START.plusSeconds(elapsedSeconds);
    Instant lastPoint = fresh ? end : end.minusSeconds(400);
    MetricsSnapshot snap = new MetricsSnapshot(start, end, canary, stable, lastPoint);
    return new DecisionEngine.Input(
        CFG, now, STEP_START, priorFailures, paused, start, end, snap, null);
  }

  static DecisionEngine.Input unavailable(long elapsedSeconds, int priorFailures) {
    Instant start = STEP_START.plusSeconds(60);
    Instant end = STEP_START.plusSeconds(300);
    return new DecisionEngine.Input(
        CFG,
        STEP_START.plusSeconds(elapsedSeconds),
        STEP_START,
        priorFailures,
        false,
        start,
        end,
        null,
        "monitoring is down");
  }

  @Test
  void promotesWhenBothMetricsAreConfidentlyWithinTheMargin() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 1000, 0, healthy(1000)), stats("s", 2000, 0, healthy(2000))));
    assertThat(d.verdict()).isEqualTo(Verdict.PROMOTE);
    assertThat(d.reason()).isEqualTo(Reason.WITHIN_MARGIN);
    assertThat(d.errorTest().status()).isEqualTo(TestResult.Status.OK);
    assertThat(d.latencyTest().status()).isEqualTo(TestResult.Status.OK);
    // Reference values from the independent implementation.
    assertThat((Double) d.latencyTest().numbers().get("hi")).isCloseTo(0.045179, within(1e-6));
    assertThat((Double) d.latencyTest().numbers().get("tauMs")).isCloseTo(105.0, within(1e-9));
  }

  @Test
  void waitsWhenLatencyEvidenceIsNotYetConclusive() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 200, 0, healthy(200)), stats("s", 2000, 0, healthy(2000))));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.INCONCLUSIVE);
    assertThat(d.errorTest().status()).isEqualTo(TestResult.Status.OK);
    assertThat(d.latencyTest().status()).isEqualTo(TestResult.Status.UNCERTAIN);
    assertThat((Double) d.latencyTest().numbers().get("lo")).isCloseTo(0.01129, within(1e-5));
    assertThat((Double) d.latencyTest().numbers().get("hi")).isCloseTo(0.06254, within(1e-5));
  }

  @Test
  void zeroErrorsNeedAboutOneHundredThirtyFourRequestsToBeOkAtTwoPointMargin() {
    // Design doc 5.4: with 0 canary errors, n >= 134 is needed for the error test to be OK.
    WindowStats stable = stats("s", 2527, 0, healthy(2527));
    TestResult below = DecisionEngine.errorTest(stats("c", 132, 0, healthy(132)), stable, CFG);
    TestResult above = DecisionEngine.errorTest(stats("c", 134, 0, healthy(134)), stable, CFG);
    assertThat(below.status()).isEqualTo(TestResult.Status.UNCERTAIN);
    assertThat(above.status()).isEqualTo(TestResult.Status.OK);
  }

  @Test
  void refusesToJudgeBelowMinimumSampleSize() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 99, 0, healthy(99)), stats("s", 5000, 0, healthy(5000))));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.INSUFFICIENT_SAMPLE);
    assertThat(d.errorTest()).isNull();
  }

  @Test
  void stableBaselineMustAlsoHaveEnoughData() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 500, 0, healthy(500)), stats("s", 99, 0, healthy(99))));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.INSUFFICIENT_SAMPLE);
  }

  @Test
  void hardErrorCeilingRollsBackEvenBelowTheMinimumSampleSize() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 60, 8, healthy(60)), stats("s", 5000, 0, healthy(5000))));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.HARD_LIMIT_ERROR_RATE);
  }

  @Test
  void hardCeilingIgnoresTinySamples() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 49, 20, healthy(49)), stats("s", 5000, 0, healthy(5000))));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.INSUFFICIENT_SAMPLE);
  }

  @Test
  void hardCeilingAppliesEvenWhenStableIsJustAsBad() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 500, 100, healthy(500)), stats("s", 5000, 1000, healthy(5000))));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.HARD_LIMIT_ERROR_RATE);
  }

  @Test
  void hardP95CeilingRollsBack() {
    double[] bounds = {100, 1000, 2000, 4000, 8000};
    Histogram slow = Histogram.of(bounds, new long[] {0, 0, 0, 500, 0, 0});
    Histogram fine = Histogram.of(bounds, new long[] {0, 5000, 0, 0, 0, 0});
    Decision d =
        DecisionEngine.evaluate(input(stats("c", 500, 0, slow), stats("s", 5000, 0, fine)));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.HARD_LIMIT_P95);
  }

  @Test
  void statisticalErrorRegressionRollsBackBeforeAnyCeilingIsReached() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 400, 30, healthy(400)), stats("s", 2000, 2, healthy(2000))));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.STATISTICAL_REGRESSION);
    assertThat(d.errorTest().status()).isEqualTo(TestResult.Status.REGRESSED);
    assertThat((Double) d.errorTest().numbers().get("lo")).isCloseTo(0.041997, within(1e-6));
  }

  @Test
  void statisticalLatencyRegressionRollsBack() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 300, 0, allSlow(300)), stats("s", 2000, 0, healthy(2000))));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.STATISTICAL_REGRESSION);
    assertThat(d.latencyTest().status()).isEqualTo(TestResult.Status.REGRESSED);
    assertThat((Double) d.latencyTest().numbers().get("lo")).isCloseTo(0.969155, within(1e-6));
  }

  @Test
  void mildErrorIncreaseBelowTheMarginIsToleratedAndEventuallyPromoted() {
    // 1% vs 0.1% errors: a regression, but smaller than the 2 pp margin.
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 3000, 30, healthy(3000)), stats("s", 6000, 6, healthy(6000))));
    assertThat(d.errorTest().status()).isEqualTo(TestResult.Status.OK);
    assertThat(d.verdict()).isEqualTo(Verdict.PROMOTE);
  }

  @Test
  void unreadableMetricsWaitThenRollBackAfterConsecutiveFailures() {
    Decision first = DecisionEngine.evaluate(unavailable(400, 0));
    assertThat(first.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(first.reason()).isEqualTo(Reason.METRICS_UNAVAILABLE);
    assertThat(first.metricFailures()).isEqualTo(1);

    Decision third = DecisionEngine.evaluate(unavailable(400, 2));
    assertThat(third.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(third.reason()).isEqualTo(Reason.METRICS_UNAVAILABLE);
  }

  @Test
  void staleMetricsNeverPromote() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 1000, 0, healthy(1000)),
                stats("s", 2000, 0, healthy(2000)),
                600,
                false,
                0,
                false));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.METRICS_STALE);
  }

  @Test
  void missingStablePointCountsAsStale() {
    MetricsSnapshot snap =
        new MetricsSnapshot(
            STEP_START.plusSeconds(60),
            STEP_START.plusSeconds(300),
            stats("c", 1000, 0, healthy(1000)),
            stats("s", 2000, 0, healthy(2000)),
            null);
    Decision d =
        DecisionEngine.evaluate(
            new DecisionEngine.Input(
                CFG,
                STEP_START.plusSeconds(600),
                STEP_START,
                0,
                false,
                snap.windowStart(),
                snap.windowEnd(),
                snap,
                null));
    assertThat(d.reason()).isEqualTo(Reason.METRICS_STALE);
  }

  @Test
  void aWindowShorterThanOnePeriodWaits() {
    DecisionEngine.Input in =
        new DecisionEngine.Input(
            CFG,
            STEP_START.plusSeconds(100),
            STEP_START,
            0,
            false,
            STEP_START.plusSeconds(60),
            STEP_START.plusSeconds(60),
            null,
            null);
    Decision d = DecisionEngine.evaluate(in);
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.WINDOW_TOO_SHORT);
  }

  @Test
  void promotionNeedsTheFullSoakWindow() {
    // 120 s window < 180 s minimum even though the numbers are perfect.
    MetricsSnapshot snap =
        new MetricsSnapshot(
            STEP_START.plusSeconds(60),
            STEP_START.plusSeconds(180),
            stats("c", 1000, 0, healthy(1000)),
            stats("s", 2000, 0, healthy(2000)),
            STEP_START.plusSeconds(180));
    Decision d =
        DecisionEngine.evaluate(
            new DecisionEngine.Input(
                CFG,
                STEP_START.plusSeconds(600),
                STEP_START,
                0,
                false,
                snap.windowStart(),
                snap.windowEnd(),
                snap,
                null));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.WINDOW_TOO_SHORT);
  }

  @Test
  void pausedRolloutNeverPromotes() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 1000, 0, healthy(1000)),
                stats("s", 2000, 0, healthy(2000)),
                600,
                true,
                0,
                true));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
    assertThat(d.reason()).isEqualTo(Reason.PAUSED);
  }

  @Test
  void pausedRolloutStillRollsBackOnBadData() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 400, 30, healthy(400)),
                stats("s", 2000, 2, healthy(2000)),
                600,
                true,
                0,
                true));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
  }

  @Test
  void stepTimeoutWithTooLittleDataRollsBack() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 40, 0, healthy(40)),
                stats("s", 2000, 0, healthy(2000)),
                1200,
                false,
                0,
                true));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.TIMEOUT_INSUFFICIENT_DATA);
  }

  @Test
  void stepTimeoutWhileInconclusiveRollsBack() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 200, 0, healthy(200)),
                stats("s", 2000, 0, healthy(2000)),
                1200,
                false,
                0,
                true));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.TIMEOUT_INCONCLUSIVE);
  }

  @Test
  void stepTimeoutWhileMetricsAreUnreadableRollsBack() {
    Decision d = DecisionEngine.evaluate(unavailable(1300, 0));
    assertThat(d.verdict()).isEqualTo(Verdict.ROLLBACK);
    assertThat(d.reason()).isEqualTo(Reason.TIMEOUT_INSUFFICIENT_DATA);
  }

  @Test
  void pausedRolloutIsExemptFromTheStepTimeout() {
    Decision d =
        DecisionEngine.evaluate(
            input(
                stats("c", 40, 0, healthy(40)),
                stats("s", 2000, 0, healthy(2000)),
                1200,
                true,
                0,
                true));
    assertThat(d.verdict()).isEqualTo(Verdict.WAIT);
  }

  @Test
  void decisionRecordCarriesTheNumbersThatProducedIt() {
    Decision d =
        DecisionEngine.evaluate(
            input(stats("c", 1000, 2, healthy(1000)), stats("s", 2000, 3, healthy(2000))));
    var map = d.toMap();
    assertThat(map)
        .containsKeys(
            "verdict",
            "reason",
            "window",
            "canary",
            "stable",
            "errorTest",
            "latencyTest",
            "stepElapsedSeconds",
            "stepTimeoutSeconds",
            "paused",
            "detail");
    @SuppressWarnings("unchecked")
    var canary = (java.util.Map<String, Object>) map.get("canary");
    assertThat(canary).containsEntry("n", 1000L).containsEntry("errors", 2L);
  }
}
