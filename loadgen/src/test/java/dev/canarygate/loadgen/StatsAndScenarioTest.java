package dev.canarygate.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class StatsAndScenarioTest {

  @Test
  void wilsonMatchesKnownValues() {
    // 0 of 200 and 200 of 200 (same independent implementation as the controller's tests)
    var zero = Stats.wilson95(0, 200);
    assertThat(zero.lo()).isEqualTo(0.0);
    assertThat(zero.hi()).isBetween(0.0185, 0.0195);
    var all = Stats.wilson95(200, 200);
    assertThat(all.hi()).isEqualTo(1.0);
    assertThat(all.lo()).isBetween(0.981, 0.982);
    var half = Stats.wilson95(50, 100);
    assertThat(half.lo()).isBetween(0.403, 0.404);
    assertThat(half.hi()).isBetween(0.596, 0.597);
    assertThat(Stats.wilson95(0, 0)).isEqualTo(new Stats.Interval(0.0, 1.0));
  }

  @Test
  void quantilesUseTheNearestRank() {
    double[] v = {5, 1, 3, 2, 4};
    assertThat(Stats.quantile(v, 0.5)).isEqualTo(3.0);
    assertThat(Stats.quantile(v, 0.9)).isEqualTo(5.0);
    assertThat(Stats.quantile(v, 0.0)).isEqualTo(1.0);
    assertThat(Stats.quantile(new double[0], 0.5)).isNaN();
    assertThat(Stats.mean(v)).isEqualTo(3.0);
    assertThat(Stats.max(v)).isEqualTo(5.0);
  }

  @Test
  void aPlanHasTheRequestedCountsAndIsReproducible() {
    var counts = new Scenario.Counts(20, 10, 10, 10);
    List<Scenario> a = Scenario.plan(counts, 42);
    List<Scenario> b = Scenario.plan(counts, 42);
    List<Scenario> other = Scenario.plan(counts, 43);

    assertThat(a).hasSize(50).isEqualTo(b).isNotEqualTo(other);
    assertThat(a.stream().filter(s -> s.kind() == Scenario.Kind.HEALTHY)).hasSize(20);
    assertThat(a.stream().filter(s -> s.kind() == Scenario.Kind.HARD_LIMIT)).hasSize(10);
    assertThat(a)
        .extracting(Scenario::index)
        .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, 50).boxed().toList());
    assertThat(a.stream().map(Scenario::kind).distinct()).hasSize(4);
  }

  @Test
  void everyScenarioSetsBothFaultKnobsSoNothingLeaksBetweenReleases() {
    for (Scenario s : Scenario.plan(new Scenario.Counts(5, 5, 5, 5), 1)) {
      assertThat(s.env()).containsKeys("FAULT_ERROR_RATE", "FAULT_LATENCY_MS");
      boolean faulty =
          !s.env().get("FAULT_ERROR_RATE").equals("0")
              || !s.env().get("FAULT_LATENCY_MS").equals("0");
      assertThat(faulty).as(s.name()).isEqualTo(s.kind().bad());
    }
  }

  @Test
  void runRecordsRoundTripThroughCsvIncludingBlanks() {
    var full =
        new RunRecord(
            3,
            "errors +25pp",
            Scenario.Kind.HARD_LIMIT,
            "demo-target-1",
            "r-1",
            "demo-target-1-r-1",
            "ROLLED_BACK",
            "HARD_LIMIT_ERROR_RATE",
            Instant.parse("2026-01-01T00:00:00Z"),
            Instant.parse("2026-01-01T00:10:00Z"),
            600.0,
            540.5,
            6000,
            270,
            70,
            0,
            false,
            "");
    assertThat(RunRecord.fromCsv(full.toCsv())).isEqualTo(full);

    var failed =
        new RunRecord(
            4,
            "healthy",
            Scenario.Kind.HEALTHY,
            "demo-target-1",
            "",
            "",
            "NOT_RUN",
            "",
            Instant.parse("2026-01-01T00:00:00Z"),
            null,
            Double.NaN,
            Double.NaN,
            0,
            0,
            0,
            0,
            true,
            "could not start, with a, comma");
    var back = RunRecord.fromCsv(failed.toCsv());
    assertThat(back.infraFailure()).isTrue();
    assertThat(back.seconds()).isNaN();
    assertThat(back.note()).doesNotContain(",").contains("comma");
    assertThatThrownBy(() -> RunRecord.fromCsv("a,b")).isInstanceOf(IllegalArgumentException.class);
  }
}
