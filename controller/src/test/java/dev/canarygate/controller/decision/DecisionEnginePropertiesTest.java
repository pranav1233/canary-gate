package dev.canarygate.controller.decision;

import static org.assertj.core.api.Assertions.assertThat;

import dev.canarygate.controller.domain.RolloutConfig;
import java.time.Instant;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

/** Safety properties that must hold for every input, not only hand-picked ones. */
class DecisionEnginePropertiesTest {

  private static final RolloutConfig CFG = RolloutConfig.defaults();
  private static final double[] BOUNDS = {10, 20, 40, 80, 160, 320};
  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

  /** One randomly generated evaluation. */
  record Case(
      long nc,
      long ec,
      long ns,
      long es,
      long[] canaryBuckets,
      long[] stableBuckets,
      long elapsed,
      boolean paused,
      boolean fresh,
      boolean unreadable,
      int priorFailures,
      long windowSeconds) {}

  @Provide
  Arbitrary<Case> cases() {
    Arbitrary<long[]> buckets =
        Arbitraries.longs().between(0, 800).array(long[].class).ofSize(BOUNDS.length + 1);
    var counts =
        Combinators.combine(
                Arbitraries.longs().between(0, 6000),
                Arbitraries.longs().between(0, 6000),
                Arbitraries.doubles().between(0, 1),
                Arbitraries.doubles().between(0, 0.3))
            .as(Tuple::of);
    var rest =
        Combinators.combine(
                Arbitraries.longs().between(0, 2400),
                Arbitraries.of(true, false),
                Arbitraries.of(true, true, true, false),
                Arbitraries.of(true, false, false, false),
                Arbitraries.integers().between(0, 3),
                Arbitraries.longs().between(0, 900))
            .as(Tuple::of);
    return Combinators.combine(counts, buckets, buckets, rest)
        .as((c, cb, sb, r) -> {
          long nc = c.get1();
          long ns = c.get2();
          long ec = Math.round(nc * c.get4());
          long es = Math.round(ns * c.get3() * 0.05);
          return new Case(
              nc, ec, ns, es, cb, sb, r.get1(), r.get2(), r.get3(), r.get4(), r.get5(), r.get6());
        });
  }

  private static Decision run(Case c) {
    Instant start = START.plusSeconds(60);
    Instant end = start.plusSeconds(Math.max(60, c.windowSeconds() / 60 * 60));
    Instant now = START.plusSeconds(c.elapsed());
    if (c.unreadable()) {
      return DecisionEngine.evaluate(
          new DecisionEngine.Input(
              CFG, now, START, c.priorFailures(), c.paused(), start, end, null, "boom"));
    }
    MetricsSnapshot snap =
        new MetricsSnapshot(
            start,
            end,
            new WindowStats("c", c.nc(), c.ec(), Histogram.of(BOUNDS, c.canaryBuckets())),
            new WindowStats("s", c.ns(), c.es(), Histogram.of(BOUNDS, c.stableBuckets())),
            c.fresh() ? end : end.minusSeconds(1000));
    return DecisionEngine.evaluate(
        new DecisionEngine.Input(
            CFG, now, START, c.priorFailures(), c.paused(), start, end, snap, null));
  }

  @Property(tries = 3000)
  void neverPromotesWithTooLittleData(@ForAll("cases") Case c) {
    if (c.nc() < CFG.minSamples() || c.ns() < CFG.minSamples()) {
      assertThat(run(c).verdict()).isNotEqualTo(Verdict.PROMOTE);
    }
  }

  @Property(tries = 3000)
  void neverPromotesWhenMetricsCannotBeRead(@ForAll("cases") Case c) {
    if (c.unreadable()) {
      assertThat(run(c).verdict()).isNotEqualTo(Verdict.PROMOTE);
    }
  }

  @Property(tries = 3000)
  void neverPromotesOnStaleData(@ForAll("cases") Case c) {
    if (!c.fresh()) {
      assertThat(run(c).verdict()).isNotEqualTo(Verdict.PROMOTE);
    }
  }

  @Property(tries = 3000)
  void neverPromotesWhilePaused(@ForAll("cases") Case c) {
    if (c.paused()) {
      assertThat(run(c).verdict()).isNotEqualTo(Verdict.PROMOTE);
    }
  }

  @Property(tries = 3000)
  void neverWaitsForeverPastTheStepTimeout(@ForAll("cases") Case c) {
    if (!c.paused() && c.elapsed() >= CFG.stepTimeoutSeconds()) {
      assertThat(run(c).verdict()).isNotEqualTo(Verdict.WAIT);
    }
  }

  @Property(tries = 3000)
  void alwaysRollsBackAboveTheHardErrorCeiling(@ForAll("cases") Case c) {
    boolean readable = !c.unreadable() && c.fresh();
    boolean longEnough = c.windowSeconds() >= 60;
    if (readable
        && longEnough
        && c.nc() >= CFG.hardMinSamples()
        && c.nc() > 0
        && (double) c.ec() / c.nc() >= CFG.hardErrorRate()) {
      assertThat(run(c).verdict()).isEqualTo(Verdict.ROLLBACK);
    }
  }

  @Property(tries = 3000)
  void everyDecisionExplainsItself(@ForAll("cases") Case c) {
    Decision d = run(c);
    assertThat(d.reason()).isNotNull();
    assertThat(d.detail()).isNotBlank();
    assertThat(d.toMap()).containsKeys("verdict", "reason", "window");
  }
}
