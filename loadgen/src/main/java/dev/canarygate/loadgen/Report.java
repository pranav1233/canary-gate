package dev.canarygate.loadgen;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Turns {@code results.csv} into the four measures the project reports. Everything here is computed
 * from the recorded rows and nothing is estimated, so the same data always gives the same report.
 */
public final class Report {

  private Report() {}

  public static String render(List<RunRecord> all, Map<String, String> facts) {
    List<RunRecord> judged = all.stream().filter(r -> !r.infraFailure()).toList();
    List<RunRecord> failed = all.stream().filter(RunRecord::infraFailure).toList();
    List<RunRecord> bad = judged.stream().filter(r -> r.kind().bad()).toList();
    List<RunRecord> healthy =
        judged.stream().filter(r -> r.kind() == Scenario.Kind.HEALTHY).toList();

    StringBuilder sb = new StringBuilder();
    sb.append("# Evaluation results\n\n");
    sb.append("Measured against real Cloud Run, Cloud Monitoring and Cloud Tasks. Computed from ")
        .append(
            "`results.csv` by `loadgen report`; nothing here is estimated or edited by hand.\n\n");
    if (!facts.isEmpty()) {
      sb.append("| | |\n|---|---|\n");
      facts.forEach((k, v) -> sb.append("| ").append(k).append(" | ").append(v).append(" |\n"));
      sb.append("\n");
    }
    sb.append(
        String.format(
            Locale.ROOT,
            "%d rollouts recorded: %d judged (%d healthy, %d with an injected fault), %d could not be "
                + "judged and are listed below, not counted.\n\n",
            all.size(),
            judged.size(),
            healthy.size(),
            bad.size(),
            failed.size()));

    sb.append("## The four measures\n\n");
    long badRolledBack = bad.stream().filter(RunRecord::rolledBack).count();
    long healthyRolledBack = healthy.stream().filter(RunRecord::rolledBack).count();
    sb.append(line("Bad releases rolled back", badRolledBack, bad.size()));
    sb.append(line("Healthy releases wrongly rolled back", healthyRolledBack, healthy.size()));

    double[] times =
        bad.stream().filter(RunRecord::rolledBack).mapToDouble(RunRecord::seconds).toArray();
    double[] sinceFirst =
        bad.stream()
            .filter(RunRecord::rolledBack)
            .mapToDouble(RunRecord::secondsSinceFirstCanary)
            .filter(d -> !Double.isNaN(d))
            .toArray();
    sb.append("- **Time to rollback** (rolled-back bad releases): ");
    sb.append(
        times.length == 0
            ? "no data.\n"
            : String.format(
                Locale.ROOT,
                "from rollout start: median %s, p90 %s, max %s; from the first request the bad "
                    + "version served: median %s, p90 %s.\n",
                minutes(Stats.quantile(times, 0.5)),
                minutes(Stats.quantile(times, 0.9)),
                minutes(Stats.max(times)),
                minutes(Stats.quantile(sinceFirst, 0.5)),
                minutes(Stats.quantile(sinceFirst, 0.9))));

    double[] exposureRolled =
        bad.stream()
            .filter(RunRecord::rolledBack)
            .mapToDouble(RunRecord::exposure)
            .filter(d -> !Double.isNaN(d))
            .toArray();
    double[] exposureAll =
        bad.stream().mapToDouble(RunRecord::exposure).filter(d -> !Double.isNaN(d)).toArray();
    sb.append(
            "- **Share of traffic exposed to the bad version** (requests answered by it, as a share of ")
        .append("all requests, from rollout start to the end of the rollout): ");
    sb.append(
        exposureRolled.length == 0
            ? "no data.\n"
            : String.format(
                Locale.ROOT,
                "rolled-back bad releases: median %s, mean %s, p90 %s, max %s. Counting promoted bad "
                    + "releases too: mean %s over %d runs.\n",
                pct(Stats.quantile(exposureRolled, 0.5)),
                pct(Stats.mean(exposureRolled)),
                pct(Stats.quantile(exposureRolled, 0.9)),
                pct(Stats.max(exposureRolled)),
                pct(Stats.mean(exposureAll)),
                exposureAll.length));

    sb.append("\n## By scenario\n\n");
    sb.append(
        "| Scenario | Kind | Runs | Rolled back | 95% CI | Promoted | Median time | Median exposure | Finish reasons |\n");
    sb.append("|---|---|---:|---:|---|---:|---:|---:|---|\n");
    Map<String, List<RunRecord>> byScenario = new LinkedHashMap<>();
    judged.stream()
        .sorted(
            java.util.Comparator.comparing((RunRecord r) -> r.kind().ordinal())
                .thenComparing(RunRecord::scenario))
        .forEach(r -> byScenario.computeIfAbsent(r.scenario(), k -> new ArrayList<>()).add(r));
    for (var e : byScenario.entrySet()) {
      List<RunRecord> rs = e.getValue();
      long rolled = rs.stream().filter(RunRecord::rolledBack).count();
      long promoted = rs.stream().filter(RunRecord::completed).count();
      var ci = Stats.wilson95(rolled, rs.size());
      double[] t = rs.stream().mapToDouble(RunRecord::seconds).toArray();
      double[] x =
          rs.stream().mapToDouble(RunRecord::exposure).filter(d -> !Double.isNaN(d)).toArray();
      Map<String, Long> reasons =
          rs.stream()
              .collect(
                  Collectors.groupingBy(
                      RunRecord::finishReason, TreeMap::new, Collectors.counting()));
      sb.append(
          String.format(
              Locale.ROOT,
              "| %s | %s | %d | %d (%.0f%%) | %.0f–%.0f%% | %d | %s | %s | %s |\n",
              e.getKey(),
              rs.get(0).kind(),
              rs.size(),
              rolled,
              100.0 * rolled / rs.size(),
              100 * ci.lo(),
              100 * ci.hi(),
              promoted,
              minutes(Stats.quantile(t, 0.5)),
              pct(Stats.quantile(x, 0.5)),
              reasons));
    }

    sb.append("\n## Rollouts that could not be judged\n\n");
    if (failed.isEmpty()) {
      sb.append("None.\n");
    } else {
      failed.forEach(r ->
          sb.append("- run ")
              .append(r.run())
              .append(" (")
              .append(r.scenario())
              .append(", ")
              .append(r.service())
              .append("): ")
              .append(r.note())
              .append("\n"));
    }

    sb.append("\n## Definitions\n\n");
    sb.append(
        "- *Bad release*: a release with an injected fault (errors or added latency). *Healthy*: none.\n");
    sb.append(
        "- *Time*: from the controller's creation of the rollout to the moment it finished, by its own timestamps.\n");
    sb.append(
        "- *Exposure*: requests whose `X-Revision` response header names the canary revision, divided by all requests sent by the load generator in that window. Requests that got no answer count in the denominator.\n");
    sb.append("- *CI*: 95% Wilson score interval.\n");
    return sb.toString();
  }

  private static String line(String label, long k, long n) {
    if (n == 0) {
      return "- **" + label + "**: no data.\n";
    }
    var ci = Stats.wilson95(k, n);
    return String.format(
        Locale.ROOT,
        "- **%s**: %d / %d = **%.1f%%** (95%% CI %.1f–%.1f%%)\n",
        label,
        k,
        n,
        100.0 * k / n,
        100 * ci.lo(),
        100 * ci.hi());
  }

  static String minutes(double seconds) {
    return Double.isNaN(seconds) ? "–" : String.format(Locale.ROOT, "%.1f min", seconds / 60.0);
  }

  static String pct(double share) {
    return Double.isNaN(share) ? "–" : String.format(Locale.ROOT, "%.1f%%", 100 * share);
  }
}
