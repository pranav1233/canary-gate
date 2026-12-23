package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.ports.CloudRunGateway;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A simulated Cloud Run service: revisions with fault profiles, an absolute traffic split, and a
 * history of every split so the simulated metrics know who served what, when. Test and local-run
 * infrastructure only.
 */
public class SimCloudRun implements CloudRunGateway {

  /** How a revision behaves under traffic. Mirrors the demo target's fault settings. */
  public record Profile(double errorRate, double medianLatencyMs, boolean failsToStart) {}

  private record Revision(Profile profile, Instant createdAt, long startupSeconds) {}

  private record Split(Instant at, Map<String, Integer> traffic) {}

  private final Clock clock;
  private final Profile baseline;
  private final long startupSeconds;
  private final Map<String, Revision> revisions = new LinkedHashMap<>();
  private final List<Split> history = new ArrayList<>();
  private Map<String, Integer> traffic = new LinkedHashMap<>();
  private int failNextCalls;
  private int failNextSetTraffic;

  public SimCloudRun(Clock clock, String stableRevision, Profile baseline, long startupSeconds) {
    this.clock = clock;
    this.baseline = baseline;
    this.startupSeconds = startupSeconds;
    revisions.put(stableRevision, new Revision(baseline, clock.instant().minusSeconds(86_400), 0));
    traffic.put(stableRevision, 100);
    history.add(new Split(clock.instant().minusSeconds(86_400), Map.copyOf(traffic)));
  }

  /** Makes the next {@code n} calls of any kind fail, like a Cloud Run API outage. */
  public synchronized void failNextCalls(int n) {
    this.failNextCalls = n;
  }

  /** Makes the next {@code n} traffic updates fail, to test retries of a shift or a rollback. */
  public synchronized void failNextSetTraffic(int n) {
    this.failNextSetTraffic = n;
  }

  /** Simulates someone changing the split outside the controller. */
  public synchronized void externalSetTraffic(Map<String, Integer> split) {
    apply(split);
  }

  private void maybeFail() {
    if (failNextCalls > 0) {
      failNextCalls--;
      throw new IllegalStateException("simulated Cloud Run API failure");
    }
  }

  @Override
  public synchronized ServiceView describe(String service) {
    maybeFail();
    return new ServiceView(new LinkedHashMap<>(traffic));
  }

  @Override
  public synchronized RevisionStatus revisionStatus(String service, String revision) {
    maybeFail();
    Revision r = revisions.get(revision);
    if (r == null) {
      return RevisionStatus.ABSENT;
    }
    if (clock.instant().isBefore(r.createdAt().plusSeconds(r.startupSeconds()))) {
      return RevisionStatus.PENDING;
    }
    return r.profile().failsToStart() ? RevisionStatus.FAILED : RevisionStatus.READY;
  }

  @Override
  public synchronized void deployCanary(String service, CanarySpec spec) {
    maybeFail();
    if (revisions.containsKey(spec.revisionName())) {
      return;
    }
    revisions.put(
        spec.revisionName(),
        new Revision(profileFrom(spec.env()), clock.instant(), startupSeconds));
  }

  @Override
  public synchronized boolean setTraffic(String service, Map<String, Integer> desired) {
    maybeFail();
    if (failNextSetTraffic > 0) {
      failNextSetTraffic--;
      throw new IllegalStateException("simulated traffic update failure");
    }
    if (!revisions.keySet().containsAll(desired.keySet())) {
      throw new IllegalArgumentException("unknown revision in " + desired);
    }
    if (!traffic.equals(desired)) {
      apply(desired);
    }
    return true;
  }

  private void apply(Map<String, Integer> split) {
    Map<String, Integer> copy = new LinkedHashMap<>(split);
    copy.values().removeIf(v -> v == 0);
    traffic = copy;
    history.add(new Split(clock.instant(), Map.copyOf(copy)));
  }

  private Profile profileFrom(Map<String, String> env) {
    double errorRate = Double.parseDouble(env.getOrDefault("FAULT_ERROR_RATE", "0"));
    double added = Double.parseDouble(env.getOrDefault("FAULT_LATENCY_MS", "0"));
    boolean fails = Boolean.parseBoolean(env.getOrDefault("SIM_FAIL_STARTUP", "false"));
    return new Profile(baseline.errorRate() + errorRate, baseline.medianLatencyMs() + added, fails);
  }

  // ------------------------------------------------------------------ for SimMetrics and reports

  public synchronized Profile profileOf(String revision) {
    Revision r = revisions.get(revision);
    return r == null ? baseline : r.profile();
  }

  /** Average fraction of traffic the revision received over [from, to), from the split history. */
  public synchronized double trafficShare(String revision, Instant from, Instant to) {
    double weighted = 0;
    for (int i = 0; i < history.size(); i++) {
      Instant segStart = history.get(i).at();
      Instant segEnd = i + 1 < history.size() ? history.get(i + 1).at() : Instant.MAX;
      Instant a = segStart.isAfter(from) ? segStart : from;
      Instant b = segEnd.isBefore(to) ? segEnd : to;
      if (b.isAfter(a)) {
        double percent = history.get(i).traffic().getOrDefault(revision, 0);
        weighted += percent / 100.0 * Duration.between(a, b).toMillis();
      }
    }
    return weighted / Duration.between(from, to).toMillis();
  }

  /** The first instant the revision was given any traffic, or null if it never was. */
  public synchronized Instant firstTrafficAt(String revision) {
    for (Split s : history) {
      if (s.traffic().getOrDefault(revision, 0) > 0) {
        return s.at();
      }
    }
    return null;
  }

  public synchronized Map<String, Integer> currentTraffic() {
    return new LinkedHashMap<>(traffic);
  }

  public synchronized int splitChanges() {
    return history.size();
  }
}
