package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.decision.Histogram;
import dev.canarygate.controller.decision.MetricsSnapshot;
import dev.canarygate.controller.decision.WindowStats;
import dev.canarygate.controller.ports.MetricsGateway;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Random;

/**
 * Simulated Cloud Monitoring. For every revision and every whole minute it generates request
 * counts, errors and a bucketed latency distribution from the traffic split history and the
 * revision's fault profile.
 *
 * <p>Each (revision, minute) is generated from its own seeded random source, so re-reading a window
 * returns identical numbers, like real metrics. A configurable visibility lag hides recent minutes,
 * which is how delayed ingestion is simulated. Test and local-run infrastructure only.
 */
public class SimMetrics implements MetricsGateway {

  /** Same shape as Cloud Monitoring's exponential buckets: scale 1 ms, growth factor 1.4. */
  public static final double[] BOUNDS = exponentialBounds(1.0, 1.4, 40);

  private static final double SIGMA = 0.35;

  private final Clock clock;
  private final SimCloudRun cloudRun;
  private final double requestsPerSecond;
  private final long seed;
  private volatile int visibilityLagSeconds = 150;
  private volatile int failNextReads;

  public SimMetrics(Clock clock, SimCloudRun cloudRun, double requestsPerSecond, long seed) {
    this.clock = clock;
    this.cloudRun = cloudRun;
    this.requestsPerSecond = requestsPerSecond;
    this.seed = seed;
  }

  /** Metrics become visible this many seconds after the minute ends (delayed ingestion). */
  public void setVisibilityLagSeconds(int seconds) {
    this.visibilityLagSeconds = seconds;
  }

  public void failNextReads(int n) {
    this.failNextReads = n;
  }

  @Override
  public synchronized MetricsSnapshot read(
      String service, String canaryRevision, String stableRevision, Instant start, Instant end) {
    if (failNextReads > 0) {
      failNextReads--;
      throw new MetricsUnavailableException("simulated Monitoring API failure");
    }
    Instant visibleUntil = clock.instant().minusSeconds(visibilityLagSeconds);
    long stableLastPoint = -1;
    Acc canary = new Acc();
    Acc stable = new Acc();
    for (Instant minute = start; minute.isBefore(end); minute = minute.plusSeconds(60)) {
      Instant minuteEnd = minute.plusSeconds(60);
      if (minuteEnd.isAfter(visibleUntil)) {
        break; // not ingested yet
      }
      canary.add(generate(canaryRevision, minute));
      Acc s = generate(stableRevision, minute);
      stable.add(s);
      if (s.requests > 0) {
        stableLastPoint = minuteEnd.getEpochSecond();
      }
    }
    return new MetricsSnapshot(
        start,
        end,
        canary.toStats(canaryRevision),
        stable.toStats(stableRevision),
        stableLastPoint < 0 ? null : Instant.ofEpochSecond(stableLastPoint));
  }

  private Acc generate(String revision, Instant minute) {
    double share = cloudRun.trafficShare(revision, minute, minute.plusSeconds(60));
    SimCloudRun.Profile profile = cloudRun.profileOf(revision);
    Random rng = new Random(seed * 31 + revision.hashCode() * 17L + minute.getEpochSecond());
    int total = (int) Math.round(requestsPerSecond * 60);
    Acc acc = new Acc();
    double mu = Math.log(profile.medianLatencyMs());
    for (int i = 0; i < total; i++) {
      if (rng.nextDouble() >= share) {
        continue;
      }
      acc.requests++;
      if (rng.nextDouble() < profile.errorRate()) {
        acc.errors++;
      }
      double latency = Math.exp(mu + SIGMA * rng.nextGaussian());
      acc.counts[bucketOf(latency)]++;
    }
    return acc;
  }

  private static int bucketOf(double value) {
    if (value < BOUNDS[0]) {
      return 0;
    }
    for (int i = 1; i < BOUNDS.length; i++) {
      if (value < BOUNDS[i]) {
        return i;
      }
    }
    return BOUNDS.length;
  }

  public static double[] exponentialBounds(double scale, double growth, int finiteBuckets) {
    double[] bounds = new double[finiteBuckets + 1];
    for (int i = 0; i <= finiteBuckets; i++) {
      bounds[i] = scale * Math.pow(growth, i);
    }
    return bounds;
  }

  private static final class Acc {
    long requests;
    long errors;
    final long[] counts = new long[BOUNDS.length + 1];

    void add(Acc other) {
      requests += other.requests;
      errors += other.errors;
      for (int i = 0; i < counts.length; i++) {
        counts[i] += other.counts[i];
      }
    }

    WindowStats toStats(String revision) {
      return new WindowStats(revision, requests, errors, Histogram.of(BOUNDS, counts));
    }
  }

  /** Expected requests per minute at 100% traffic, for tests that need the arithmetic. */
  public double requestsPerMinute() {
    return requestsPerSecond * 60;
  }

  static Duration minute() {
    return Duration.ofMinutes(1);
  }
}
