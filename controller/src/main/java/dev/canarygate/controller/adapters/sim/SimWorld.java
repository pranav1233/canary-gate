package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutConfig;
import dev.canarygate.controller.ports.RolloutStore;
import dev.canarygate.controller.service.DecisionLog;
import dev.canarygate.controller.service.RolloutService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A complete simulated environment: store, Cloud Run, Monitoring, task queue and a virtual clock,
 * wired to a real {@link RolloutService}. Drives full rollouts deterministically in milliseconds.
 * Used by the integration tests, the offline decision simulation and the local run profile.
 */
public final class SimWorld {

  public static final String SERVICE = "demo-target";
  public static final String STABLE = "demo-target-stable-0001";

  /** Settings of a simulated world. */
  public record Options(
      long seed,
      double requestsPerSecond,
      SimCloudRun.Profile baseline,
      double duplicateProbability,
      double lateCopyProbability,
      RolloutConfig config,
      int startupSeconds,
      RolloutService.Checkpoint checkpoint) {

    public static Options defaults(long seed) {
      return new Options(
          seed,
          10.0,
          new SimCloudRun.Profile(0.0005, 40.0, false),
          0.0,
          0.0,
          RolloutConfig.defaults(),
          45,
          RolloutService.NO_CHECKPOINTS);
    }

    public Options withConfig(RolloutConfig c) {
      return new Options(
          seed,
          requestsPerSecond,
          baseline,
          duplicateProbability,
          lateCopyProbability,
          c,
          startupSeconds,
          checkpoint);
    }

    public Options withDuplicates(double duplicate, double lateCopy) {
      return new Options(
          seed,
          requestsPerSecond,
          baseline,
          duplicate,
          lateCopy,
          config,
          startupSeconds,
          checkpoint);
    }

    public Options withCheckpoint(RolloutService.Checkpoint cp) {
      return new Options(
          seed,
          requestsPerSecond,
          baseline,
          duplicateProbability,
          lateCopyProbability,
          config,
          startupSeconds,
          cp);
    }

    public Options withRps(double rps) {
      return new Options(
          seed,
          rps,
          baseline,
          duplicateProbability,
          lateCopyProbability,
          config,
          startupSeconds,
          checkpoint);
    }
  }

  /** A decision together with the rollout it was made for. */
  public record Recorded(Rollout rollout, Decision decision) {}

  public static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

  public final ManualClock clock;
  public final RolloutStore store;
  public final SimCloudRun cloudRun;
  public final SimMetrics metrics;
  public final SimTaskQueue queue;
  public final List<Recorded> decisions = Collections.synchronizedList(new ArrayList<>());
  private final Options options;
  private volatile RolloutService service;

  /**
   * Seeded, so two worlds with the same seed name their rollouts and revisions identically and see
   * identical simulated metrics. One supplier for the whole world, so a restarted controller never
   * reuses an id.
   */
  private final java.util.function.Supplier<String> ids;

  public SimWorld(Options options) {
    this(options, new InMemoryRolloutStore());
  }

  /** A world over a caller-supplied store, e.g. Firestore in integration tests. */
  public SimWorld(Options options, RolloutStore store) {
    this(options, store, START);
  }

  /** A world whose virtual clock starts at {@code startAt}. */
  public SimWorld(Options options, RolloutStore store, Instant startAt) {
    this.clock = new ManualClock(startAt);
    this.options = options;
    this.store = store;
    java.util.Random idRandom = new java.util.Random(options.seed() * 7919L + 13);
    this.ids = () -> "r-" + String.format("%08x", idRandom.nextInt());
    this.cloudRun = new SimCloudRun(clock, STABLE, options.baseline(), options.startupSeconds());
    this.metrics = new SimMetrics(clock, cloudRun, options.requestsPerSecond(), options.seed());
    this.queue =
        new SimTaskQueue(
            options.seed() + 1, options.duplicateProbability(), options.lateCopyProbability());
    this.service = newService(options.checkpoint());
  }

  private RolloutService newService(RolloutService.Checkpoint checkpoint) {
    DecisionLog log = (rollout, decision) -> decisions.add(new Recorded(rollout, decision));
    return new RolloutService(
        store,
        cloudRun,
        metrics,
        queue,
        clock,
        Set.of(SERVICE),
        options.config(),
        ids,
        log,
        checkpoint);
  }

  public RolloutService service() {
    return service;
  }

  /** Simulates a controller restart: a brand-new service object over the same durable state. */
  public void restartController(RolloutService.Checkpoint checkpoint) {
    this.service = newService(checkpoint);
  }

  public Rollout start(String image, Map<String, String> env) {
    return service.start(new RolloutService.StartRequest(SERVICE, image, env, Map.of()));
  }

  /** Delivers queued tasks in time order until the queue is idle or {@code limit} has passed. */
  public void run(Duration limit) {
    Instant stopAt = clock.instant().plus(limit);
    queue.runUntilIdle(clock, stopAt, (id, seq) -> service.handle(id, seq));
  }

  public Rollout rollout(String id) {
    return store.get(id).orElseThrow();
  }

  /** Canary's share of all requests between its first traffic and {@code end}. */
  public double canaryExposure(Rollout r, Instant end) {
    Instant first = cloudRun.firstTrafficAt(r.canaryRevision());
    if (first == null || !end.isAfter(first)) {
      return 0.0;
    }
    return cloudRun.trafficShare(r.canaryRevision(), first, end);
  }
}
