package dev.canarygate.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReportTest {

  static RunRecord run(
      int n,
      String scenario,
      Scenario.Kind kind,
      String state,
      String reason,
      double seconds,
      long total,
      long canary) {
    return new RunRecord(
        n,
        scenario,
        kind,
        "svc",
        "r-" + n,
        "svc-r-" + n,
        state,
        reason,
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-01-01T01:00:00Z"),
        seconds,
        seconds - 60,
        total,
        canary,
        0,
        0,
        false,
        "");
  }

  @Test
  void theFourMeasuresAreComputedFromTheRows() {
    List<RunRecord> rows = new ArrayList<>();
    // 4 healthy: one wrongly rolled back
    rows.add(run(1, "healthy", Scenario.Kind.HEALTHY, "COMPLETED", "PROMOTED", 1900, 1000, 100));
    rows.add(run(2, "healthy", Scenario.Kind.HEALTHY, "COMPLETED", "PROMOTED", 2000, 1000, 100));
    rows.add(run(3, "healthy", Scenario.Kind.HEALTHY, "COMPLETED", "PROMOTED", 2100, 1000, 100));
    rows.add(
        run(
            4,
            "healthy",
            Scenario.Kind.HEALTHY,
            "ROLLED_BACK",
            "STATISTICAL_REGRESSION",
            900,
            1000,
            40));
    // 5 bad: four rolled back, one slipped through
    rows.add(
        run(
            5,
            "errors +25pp",
            Scenario.Kind.HARD_LIMIT,
            "ROLLED_BACK",
            "HARD_LIMIT_ERROR_RATE",
            600,
            1000,
            40));
    rows.add(
        run(
            6,
            "errors +25pp",
            Scenario.Kind.HARD_LIMIT,
            "ROLLED_BACK",
            "HARD_LIMIT_ERROR_RATE",
            660,
            1000,
            50));
    rows.add(
        run(
            7,
            "errors +6pp",
            Scenario.Kind.STATISTICAL,
            "ROLLED_BACK",
            "STATISTICAL_REGRESSION",
            900,
            1000,
            60));
    rows.add(
        run(
            8,
            "errors +6pp",
            Scenario.Kind.STATISTICAL,
            "ROLLED_BACK",
            "STATISTICAL_REGRESSION",
            1200,
            1000,
            50));
    rows.add(run(9, "errors +3pp", Scenario.Kind.SUBTLE, "COMPLETED", "PROMOTED", 2000, 1000, 400));

    String report = Report.render(rows, Map.of("Seed", "42"));

    assertThat(report).contains("Bad releases rolled back**: 4 / 5 = **80.0%**");
    assertThat(report).contains("Healthy releases wrongly rolled back**: 1 / 4 = **25.0%**");
    // rolled-back bad releases took 600, 660, 900 and 1200 s: median (nearest rank) 660 s = 11.0
    // min
    assertThat(report).contains("median 11.0 min").contains("max 20.0 min");
    // their exposure was 4.0%, 5.0%, 6.0%, 5.0%: median 5.0%
    assertThat(report).contains("median 5.0%");
    assertThat(report).contains("| Seed | 42 |");
    assertThat(report).contains("errors +25pp").contains("HARD_LIMIT_ERROR_RATE=2");
  }

  @Test
  void runsThatCouldNotBeJudgedAreListedAndNotCounted() {
    List<RunRecord> rows = new ArrayList<>();
    rows.add(run(1, "healthy", Scenario.Kind.HEALTHY, "COMPLETED", "PROMOTED", 2000, 1000, 100));
    rows.add(
        new RunRecord(
            2,
            "errors +25pp",
            Scenario.Kind.HARD_LIMIT,
            "svc",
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
            "controller unreachable"));

    String report = Report.render(rows, Map.of());

    assertThat(report).contains("1 could not be judged");
    assertThat(report).contains("run 2 (errors +25pp, svc): controller unreachable");
    assertThat(report).contains("Bad releases rolled back**: no data");
  }

  @Test
  void anEmptyResultSetStillRenders() {
    assertThat(Report.render(List.of(), Map.of()))
        .contains("0 rollouts recorded")
        .contains("no data");
  }
}
