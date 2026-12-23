package dev.canarygate.loadgen;

import java.time.Instant;

/**
 * The measured outcome of one rollout in the evaluation: one row of {@code results.csv}.
 *
 * @param seconds elapsed from the rollout's creation to its end, by the controller's own timestamps
 * @param secondsSinceFirstCanary elapsed from the first request the canary served to the end of the
 *     rollout, by the client's records; NaN if the canary never served a request
 * @param totalRequests requests sent during the rollout (client-saturated ones are not counted)
 * @param canaryRequests requests answered by the canary revision, by the {@code X-Revision} header
 * @param canary5xx server errors among those
 * @param infraFailure the run could not be judged (could not start, controller unreachable, timed
 *     out); such runs are listed in the report and left out of the percentages
 */
public record RunRecord(
    int run,
    String scenario,
    Scenario.Kind kind,
    String service,
    String rolloutId,
    String canaryRevision,
    String state,
    String finishReason,
    Instant startedAt,
    Instant finishedAt,
    double seconds,
    double secondsSinceFirstCanary,
    long totalRequests,
    long canaryRequests,
    long canary5xx,
    long clientSaturated,
    boolean infraFailure,
    String note) {

  public static final String CSV_HEADER =
      "run,scenario,kind,service,rollout_id,canary_revision,state,finish_reason,started_at,"
          + "finished_at,seconds,seconds_since_first_canary,total_requests,canary_requests,"
          + "canary_5xx,client_saturated,infra_failure,note";

  /** Share of requests during the rollout that the canary served. */
  public double exposure() {
    return totalRequests == 0 ? Double.NaN : (double) canaryRequests / totalRequests;
  }

  public boolean rolledBack() {
    return "ROLLED_BACK".equals(state);
  }

  public boolean completed() {
    return "COMPLETED".equals(state);
  }

  public String toCsv() {
    return String.join(
        ",",
        String.valueOf(run),
        clean(scenario),
        kind.name(),
        clean(service),
        clean(rolloutId),
        clean(canaryRevision),
        clean(state),
        clean(finishReason),
        startedAt == null ? "" : startedAt.toString(),
        finishedAt == null ? "" : finishedAt.toString(),
        num(seconds),
        num(secondsSinceFirstCanary),
        String.valueOf(totalRequests),
        String.valueOf(canaryRequests),
        String.valueOf(canary5xx),
        String.valueOf(clientSaturated),
        String.valueOf(infraFailure),
        clean(note));
  }

  public static RunRecord fromCsv(String line) {
    String[] f = line.split(",", -1);
    if (f.length != 18) {
      throw new IllegalArgumentException("expected 18 fields, got " + f.length + ": " + line);
    }
    return new RunRecord(
        Integer.parseInt(f[0]),
        f[1],
        Scenario.Kind.valueOf(f[2]),
        f[3],
        f[4],
        f[5],
        f[6],
        f[7],
        f[8].isEmpty() ? null : Instant.parse(f[8]),
        f[9].isEmpty() ? null : Instant.parse(f[9]),
        parse(f[10]),
        parse(f[11]),
        Long.parseLong(f[12]),
        Long.parseLong(f[13]),
        Long.parseLong(f[14]),
        Long.parseLong(f[15]),
        Boolean.parseBoolean(f[16]),
        f[17]);
  }

  private static String clean(String s) {
    return s == null ? "" : s.replace(',', ';').replace('\n', ' ').replace('\r', ' ');
  }

  private static String num(double v) {
    return Double.isNaN(v) ? "" : String.format(java.util.Locale.ROOT, "%.3f", v);
  }

  private static double parse(String s) {
    return s.isEmpty() ? Double.NaN : Double.parseDouble(s);
  }
}
