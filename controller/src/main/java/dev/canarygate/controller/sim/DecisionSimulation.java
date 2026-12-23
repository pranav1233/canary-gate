package dev.canarygate.controller.sim;

import dev.canarygate.controller.adapters.sim.SimWorld;
import dev.canarygate.controller.decision.IntervalMath;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutState;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Offline simulation of the decision rule: many rollouts of healthy and faulty releases, run
 * through the real {@code RolloutService} against a simulated Cloud Run, Monitoring and Cloud Tasks
 * on a virtual clock.
 *
 * <p>This is NOT the evaluation. It exercises the decision logic against synthetic metrics that
 * this project wrote, so it can show how the rule behaves and help choose parameters. It cannot
 * show how real Cloud Monitoring behaves (ingestion delay, bucket layout, noise). The measured
 * evaluation runs against real Cloud Run and is reported separately.
 *
 * <p>Usage: {@code DecisionSimulation [--runs N] [--seed S] [--out DIR]}
 */
public final class DecisionSimulation {

  /** A class of release: its injected fault and the traffic it is judged under. */
  record Scenario(String name, String kind, Map<String, String> env, double rps) {}

  /** The outcome of one simulated rollout. */
  record Result(
      String scenario,
      String kind,
      int run,
      long seed,
      String outcome,
      String reason,
      double secondsFromStart,
      double secondsFromFirstCanaryTraffic,
      double canaryShare) {}

  static final Duration HORIZON = Duration.ofHours(4);

  static List<Scenario> scenarios() {
    List<Scenario> s = new ArrayList<>();
    s.add(new Scenario("healthy", "healthy", Map.of(), 10));
    s.add(new Scenario("errors +25pp", "bad", Map.of("FAULT_ERROR_RATE", "0.25"), 10));
    s.add(new Scenario("errors +12pp", "bad", Map.of("FAULT_ERROR_RATE", "0.12"), 10));
    s.add(new Scenario("errors +8pp", "bad", Map.of("FAULT_ERROR_RATE", "0.08"), 10));
    s.add(new Scenario("errors +5pp", "bad", Map.of("FAULT_ERROR_RATE", "0.05"), 10));
    s.add(new Scenario("errors +3pp", "bad", Map.of("FAULT_ERROR_RATE", "0.03"), 10));
    s.add(new Scenario("latency +500ms", "bad", Map.of("FAULT_LATENCY_MS", "500"), 10));
    s.add(new Scenario("latency +150ms", "bad", Map.of("FAULT_LATENCY_MS", "150"), 10));
    s.add(new Scenario("latency +60ms", "bad", Map.of("FAULT_LATENCY_MS", "60"), 10));
    s.add(
        new Scenario(
            "errors +1pp (inside margin)", "tolerated", Map.of("FAULT_ERROR_RATE", "0.01"), 10));
    s.add(new Scenario("healthy, low traffic (0.5 rps)", "low-traffic", Map.of(), 0.5));
    return s;
  }

  /**
   * The repository's docs directory, found from either the repository root or the controller
   * module, so that the report never lands outside the repository.
   */
  private static Path defaultOutputDirectory() {
    for (String candidate : new String[] {"docs", "../docs"}) {
      if (Files.exists(Path.of(candidate, "design.md"))) {
        return Path.of(candidate);
      }
    }
    throw new IllegalStateException(
        "docs/design.md not found from the working directory; pass --out DIRECTORY");
  }

  public static void main(String[] args) throws IOException {
    int runs = 100;
    long baseSeed = 1;
    Path out = defaultOutputDirectory();
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--runs" -> runs = Integer.parseInt(args[++i]);
        case "--seed" -> baseSeed = Long.parseLong(args[++i]);
        case "--out" -> out = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    List<Result> results = new ArrayList<>();
    for (Scenario sc : scenarios()) {
      for (int run = 0; run < runs; run++) {
        results.add(runOne(sc, run, baseSeed + run));
      }
    }
    Files.createDirectories(out);
    writeCsv(out.resolve("simulation-data.csv"), results);
    String report = report(results, runs, baseSeed);
    Files.writeString(out.resolve("simulation.md"), report, StandardCharsets.UTF_8);
    System.out.print(report);
  }

  static Result runOne(Scenario sc, int run, long seed) {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(seed).withRps(sc.rps()));
    Rollout started = w.start("image:candidate", sc.env());
    w.run(HORIZON);
    Rollout end = w.rollout(started.id());
    String outcome = end.state().name();
    double fromStart = Double.NaN;
    double fromFirst = Double.NaN;
    double share = Double.NaN;
    if (end.finishedAt() != null) {
      fromStart = Duration.between(end.createdAt(), end.finishedAt()).toMillis() / 1000.0;
      var first = w.cloudRun.firstTrafficAt(end.canaryRevision());
      if (first != null) {
        fromFirst = Duration.between(first, end.finishedAt()).toMillis() / 1000.0;
        share = w.canaryExposure(end, end.finishedAt());
      }
    }
    return new Result(
        sc.name(),
        sc.kind(),
        run,
        seed,
        outcome,
        String.valueOf(end.finishReason()),
        fromStart,
        fromFirst,
        share);
  }

  // -------------------------------------------------------------------------------- reporting

  private static String report(List<Result> all, int runs, long baseSeed) {
    StringBuilder sb = new StringBuilder();
    sb.append("# Decision-rule simulation\n\n");
    sb.append(
        "> **This is a simulation, not the evaluation.** Metrics are synthetic (generated by this\n"
            + "> repository's `SimMetrics`), Cloud Run and Cloud Tasks are simulated, and time is virtual.\n"
            + "> It checks the decision rule's logic. Parameters are the design-document defaults and were\n"
            + "> not tuned against these results. Results against real Cloud Run and Cloud Monitoring are\n"
            + "> in the README.\n\n");
    sb.append(
        String.format(
            Locale.ROOT,
            "Method: %d seeded rollouts per scenario (seeds %d..%d) through the real `RolloutService`\n"
                + "with default parameters, 10 requests/s unless stated, 4 virtual hours horizon.\n"
                + "Reproduce: `mvn -pl controller exec:java -Dexec.args=\"--runs %d --seed %d\"`.\n"
                + "Raw per-run data: [`simulation-data.csv`](simulation-data.csv).\n\n",
            runs,
            baseSeed,
            baseSeed + runs - 1,
            runs,
            baseSeed));

    Map<String, List<Result>> byScenario = new LinkedHashMap<>();
    for (Result r : all) {
      byScenario.computeIfAbsent(r.scenario(), k -> new ArrayList<>()).add(r);
    }

    sb.append("## Per scenario\n\n");
    sb.append(
        "| Scenario | Kind | Runs | Rolled back | 95% CI | Completed | Median time to rollback | "
            + "Median canary share | Finish reasons |\n");
    sb.append("|---|---|---:|---:|---|---:|---:|---:|---|\n");
    for (var e : byScenario.entrySet()) {
      List<Result> rs = e.getValue();
      long rolled =
          rs.stream().filter(r -> r.outcome().equals(RolloutState.ROLLED_BACK.name())).count();
      long done =
          rs.stream().filter(r -> r.outcome().equals(RolloutState.COMPLETED.name())).count();
      var ci = IntervalMath.wilson(rolled, rs.size(), 1.96);
      double[] times =
          rs.stream()
              .filter(r -> r.outcome().equals(RolloutState.ROLLED_BACK.name()))
              .mapToDouble(Result::secondsFromStart)
              .toArray();
      double[] shares =
          rs.stream()
              .filter(r -> r.outcome().equals(RolloutState.ROLLED_BACK.name()))
              .mapToDouble(Result::canaryShare)
              .toArray();
      Map<String, Integer> reasons = new TreeMap<>();
      rs.forEach(r -> reasons.merge(r.reason(), 1, Integer::sum));
      sb.append(
          String.format(
              Locale.ROOT,
              "| %s | %s | %d | %d (%.1f%%) | %.1f–%.1f%% | %d | %s | %s | %s |\n",
              e.getKey(),
              rs.get(0).kind(),
              rs.size(),
              rolled,
              100.0 * rolled / rs.size(),
              100 * ci.lo(),
              100 * ci.hi(),
              done,
              times.length == 0 ? "–" : minutes(percentile(times, 0.5)),
              shares.length == 0
                  ? "–"
                  : String.format(Locale.ROOT, "%.1f%%", 100 * percentile(shares, 0.5)),
              reasons.toString()));
    }

    // Headline figures, by the four measures in the project brief.
    sb.append("\n## The four measures\n\n");
    List<Result> bad = all.stream().filter(r -> r.kind().equals("bad")).toList();
    List<Result> healthy = all.stream().filter(r -> r.kind().equals("healthy")).toList();
    sb.append(
        row(
            "Bad releases rolled back",
            bad.stream().filter(r -> r.outcome().equals("ROLLED_BACK")).count(),
            bad.size()));
    sb.append(
        row(
            "Healthy releases wrongly rolled back",
            healthy.stream().filter(r -> r.outcome().equals("ROLLED_BACK")).count(),
            healthy.size()));
    double[] allTimes =
        bad.stream()
            .filter(r -> r.outcome().equals("ROLLED_BACK"))
            .mapToDouble(Result::secondsFromStart)
            .toArray();
    double[] allShares =
        bad.stream()
            .filter(r -> r.outcome().equals("ROLLED_BACK"))
            .mapToDouble(Result::canaryShare)
            .toArray();
    if (allTimes.length > 0) {
      sb.append(
          String.format(
              Locale.ROOT,
              "\n- Time to rollback (rollout start to stable at 100%%, rolled-back bad releases): "
                  + "median %s, p90 %s, max %s.\n",
              minutes(percentile(allTimes, 0.5)),
              minutes(percentile(allTimes, 0.9)),
              minutes(Arrays.stream(allTimes).max().orElse(Double.NaN))));
      sb.append(
          String.format(
              Locale.ROOT,
              "- Share of requests served by the bad version (first canary traffic to rollback): "
                  + "median %.1f%%, p90 %.1f%%, max %.1f%%.\n",
              100 * percentile(allShares, 0.5),
              100 * percentile(allShares, 0.9),
              100 * Arrays.stream(allShares).max().orElse(Double.NaN)));
    }
    sb.append(
        "\nThe pooled bad-release figure depends on the mix of scenarios above (it includes the "
            + "deliberately subtle ones); read the per-scenario table for what each fault costs.\n");
    sb.append(
        "\nTwo rows are reported separately and are not counted as healthy or bad:\n\n"
            + "- **errors +1pp (inside margin).** A real but small regression, below the 2pp margin. To "
            + "promote, the rule must show the difference is below the margin, which at this traffic "
            + "often needs more samples than the step timeout allows. When it cannot, the step ends in "
            + "`TIMEOUT_INCONCLUSIVE` and rolls back. That is the fail-safe preferring a rollback to a "
            + "promotion it cannot justify; it is a statistical-power limit, not a decision that 1pp is "
            + "bad.\n"
            + "- **healthy, low traffic.** Never promoted on too little data, and rolled back at the "
            + "timeout (`TIMEOUT_INSUFFICIENT_DATA`), as designed. A healthy release that cannot be "
            + "judged is not counted as a wrong rollback of a judged release, but it is a real cost of "
            + "the fail-safe and is listed here so it is not hidden.\n");
    return sb.toString();
  }

  private static String row(String label, long k, int n) {
    var ci = IntervalMath.wilson(k, n, 1.96);
    return String.format(
        Locale.ROOT,
        "- %s: **%d / %d = %.1f%%** (95%% Wilson CI %.1f–%.1f%%)\n",
        label,
        k,
        n,
        100.0 * k / n,
        100 * ci.lo(),
        100 * ci.hi());
  }

  static double percentile(double[] values, double q) {
    double[] v = values.clone();
    Arrays.sort(v);
    int idx = (int) Math.min(v.length - 1, Math.ceil(q * v.length) - 1);
    return v[Math.max(0, idx)];
  }

  static String minutes(double seconds) {
    if (Double.isNaN(seconds)) {
      return "–";
    }
    return String.format(Locale.ROOT, "%.1f min", seconds / 60.0);
  }

  private static void writeCsv(Path file, List<Result> results) throws IOException {
    try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
      w.println(
          "scenario,kind,run,seed,outcome,reason,seconds_from_start,seconds_from_first_canary_traffic,canary_share");
      for (Result r : results) {
        w.printf(
            Locale.ROOT,
            "\"%s\",%s,%d,%d,%s,%s,%s,%s,%s%n",
            r.scenario(),
            r.kind(),
            r.run(),
            r.seed(),
            r.outcome(),
            r.reason(),
            num(r.secondsFromStart()),
            num(r.secondsFromFirstCanaryTraffic()),
            num(r.canaryShare()));
      }
    }
  }

  private static String num(double v) {
    return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.4f", v);
  }
}
