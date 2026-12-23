package dev.canarygate.controller.service;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.decision.DecisionEngine;
import dev.canarygate.controller.decision.MetricsSnapshot;
import dev.canarygate.controller.domain.Event;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutConfig;
import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.domain.RolloutState;
import dev.canarygate.controller.domain.StateMachine;
import dev.canarygate.controller.ports.CloudRunGateway;
import dev.canarygate.controller.ports.CloudRunGateway.CanarySpec;
import dev.canarygate.controller.ports.CloudRunGateway.RevisionStatus;
import dev.canarygate.controller.ports.MetricsGateway;
import dev.canarygate.controller.ports.RolloutStore;
import dev.canarygate.controller.ports.TaskScheduler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates rollouts. Holds no state: every call reads the rollout from the store, does at most
 * one thing, and writes the result back with a compare-and-set on {@code seq}.
 *
 * <p>The delivery protocol (design doc 4.4) in {@link #handle}: a task is only a wake-up carrying
 * {@code (rolloutId, seq)}. Stale tasks are acknowledged and ignored, early tasks are retried, and
 * the task whose seq matches does the one action the current state asks for. The next task is
 * enqueued before the commit, so a crash between the two cannot leave a committed state without a
 * task; a duplicate loses the compare-and-set and does nothing.
 */
public class RolloutService {

  private static final Logger LOG = LoggerFactory.getLogger(RolloutService.class);

  /** What the task endpoint should answer. */
  public enum HandleResult {
    /** The task did its work and committed a transition. */
    PROCESSED,
    /** The task was stale, a duplicate, or irrelevant: acknowledge it. */
    NOOP,
    /** The task arrived before its state was committed: answer non-2xx so it is retried. */
    RETRY
  }

  /** A request to start a rollout. {@code config} holds optional parameter overrides. */
  public record StartRequest(
      String service, String image, Map<String, String> env, Map<String, Object> config) {}

  /** Test seam: called at the boundaries where a process could crash. No-op in production. */
  @FunctionalInterface
  public interface Checkpoint {
    void reach(String name);
  }

  public static final Checkpoint NO_CHECKPOINTS = name -> {};

  private record Step(Event event, Decision decision) {}

  private final RolloutStore store;
  private final CloudRunGateway cloudRun;
  private final MetricsGateway metrics;
  private final TaskScheduler scheduler;
  private final Clock clock;
  private final Set<String> allowedServices;
  private final RolloutConfig defaultConfig;
  private final Supplier<String> idGenerator;
  private final DecisionLog decisionLog;
  private final Checkpoint checkpoint;

  public RolloutService(
      RolloutStore store,
      CloudRunGateway cloudRun,
      MetricsGateway metrics,
      TaskScheduler scheduler,
      Clock clock,
      Set<String> allowedServices,
      RolloutConfig defaultConfig,
      Supplier<String> idGenerator,
      DecisionLog decisionLog,
      Checkpoint checkpoint) {
    this.store = store;
    this.cloudRun = cloudRun;
    this.metrics = metrics;
    this.scheduler = scheduler;
    this.clock = clock;
    this.allowedServices = Set.copyOf(allowedServices);
    this.defaultConfig = defaultConfig;
    this.idGenerator = idGenerator;
    this.decisionLog = decisionLog;
    this.checkpoint = checkpoint;
  }

  public static Supplier<String> randomIds() {
    java.security.SecureRandom random = new java.security.SecureRandom();
    return () -> {
      byte[] bytes = new byte[4];
      random.nextBytes(bytes);
      return "r-" + HexFormat.of().formatHex(bytes);
    };
  }

  // ---------------------------------------------------------------- API operations

  public Rollout start(StartRequest request) {
    if (request.service() == null || !allowedServices.contains(request.service())) {
      throw new RolloutException.Invalid("service is not in the allowlist: " + request.service());
    }
    if (request.image() == null || request.image().isBlank()) {
      throw new RolloutException.Invalid("image is required");
    }
    RolloutConfig config = defaultConfig.withOverrides(request.config());
    Map<String, String> env = request.env() == null ? Map.of() : request.env();

    Map<String, Integer> traffic = cloudRun.describe(request.service()).traffic();
    if (traffic.size() != 1 || !Integer.valueOf(100).equals(traffic.values().iterator().next())) {
      throw new RolloutException.Conflict(
          "service must be serving 100% from one revision before a rollout, but traffic is "
              + traffic);
    }
    String stable = traffic.keySet().iterator().next();
    String id = idGenerator.get();
    Instant now = clock.instant();
    Rollout rollout =
        Rollout.start(
            id,
            request.service(),
            stable,
            request.service() + "-" + id,
            request.image(),
            env,
            config,
            now);

    store.create(rollout); // atomically takes the per-service lock
    try {
      scheduler.enqueue(id, rollout.seq(), "api", now);
    } catch (RuntimeException e) {
      // The rollout exists and is active, so the sweeper re-enqueues it. Do not fail the request.
      LOG.error("rollout {} created but its first task could not be enqueued", id, e);
    }
    LOG.info(
        "rollout {} started on {}: stable={} canary={}",
        id,
        request.service(),
        stable,
        rollout.canaryRevision());
    return rollout;
  }

  public Rollout get(String id) {
    return store.get(id).orElseThrow(() -> new RolloutException.NotFound("no rollout " + id));
  }

  public List<Rollout> list(int limit) {
    return store.listRecent(limit);
  }

  public List<Map<String, Object>> decisions(String id) {
    get(id);
    return store.listDecisions(id);
  }

  /** Abort is a rollback with cause USER_ABORT. Idempotent while already rolling back. */
  public Rollout abort(String id) {
    return apiTransition(
        id,
        r -> r.state() == RolloutState.ROLLING_BACK ? null : new Event.Stop("USER_ABORT"),
        true);
  }

  public Rollout pause(String id) {
    return apiTransition(id, r -> r.paused() ? null : new Event.Pause(), false);
  }

  public Rollout resume(String id) {
    return apiTransition(id, r -> r.paused() ? new Event.Resume() : null, false);
  }

  private Rollout apiTransition(String id, Function<Rollout, Event> eventFor, boolean immediate) {
    for (int attempt = 0; attempt < 5; attempt++) {
      Rollout r = get(id);
      if (r.state().isTerminal()) {
        throw new RolloutException.Conflict("rollout is already " + r.state());
      }
      Event event = eventFor.apply(r);
      if (event == null) {
        return r;
      }
      Instant now = clock.instant();
      Rollout next;
      try {
        next = StateMachine.apply(r, event, now);
      } catch (RolloutException.IllegalTransition e) {
        throw new RolloutException.Conflict(e.getMessage());
      }
      Instant wake = immediate || next.nextWakeAt().isBefore(now) ? now : next.nextWakeAt();
      // API tasks use their own origin so a stale handler task can never shadow them by name.
      scheduler.enqueue(next.id(), next.seq(), "api", wake);
      if (store.compareAndSet(r, next, null)) {
        LOG.info(
            "rollout {} {} via API: {} -> {}",
            id,
            event.getClass().getSimpleName(),
            r.state(),
            next.state());
        return next;
      }
    }
    throw new RolloutException.Conflict("rollout is changing too quickly, try again");
  }

  // ---------------------------------------------------------------- task handling

  /** Handles one Cloud Tasks delivery. See the class comment for the protocol. */
  public HandleResult handle(String rolloutId, long taskSeq) {
    Rollout r = store.get(rolloutId).orElse(null);
    if (r == null) {
      LOG.warn("task for unknown rollout {} ignored", rolloutId);
      return HandleResult.NOOP;
    }
    if (r.state().isTerminal()) {
      return HandleResult.NOOP;
    }
    if (taskSeq < r.seq()) {
      LOG.debug(
          "stale task for rollout {}: task seq {} < stored seq {}", rolloutId, taskSeq, r.seq());
      return HandleResult.NOOP;
    }
    if (taskSeq > r.seq()) {
      LOG.info(
          "early task for rollout {}: task seq {} > stored seq {}, retry later",
          rolloutId,
          taskSeq,
          r.seq());
      return HandleResult.RETRY;
    }

    Instant now = clock.instant();
    Step step;
    if (r.state() != RolloutState.ROLLING_BACK && now.isAfter(r.deadline())) {
      step = new Step(new Event.Stop("ROLLOUT_DEADLINE"), null);
    } else {
      step =
          switch (r.state()) {
            case DEPLOYING -> deploying(r, now);
            case SHIFTING -> shifting(r, now);
            case OBSERVING -> observing(r, now);
            case ROLLING_BACK -> rollingBack(r, now);
            default -> throw new IllegalStateException("unreachable: " + r.state());
          };
    }
    checkpoint.reach("AFTER_SIDE_EFFECT");

    Rollout next = StateMachine.apply(r, step.event(), now);
    if (!next.state().isTerminal()) {
      scheduler.enqueue(next.id(), next.seq(), "next", next.nextWakeAt());
    }
    checkpoint.reach("AFTER_ENQUEUE");

    boolean won = store.compareAndSet(r, next, step.decision());
    checkpoint.reach("AFTER_COMMIT");
    if (!won) {
      LOG.info(
          "rollout {} seq {}: another writer committed first, nothing to do", rolloutId, taskSeq);
      return HandleResult.NOOP;
    }
    if (step.decision() != null) {
      decisionLog.record(r, step.decision());
    }
    LOG.info(
        "rollout {} {} -> {} (seq {} -> {}, event {})",
        r.id(),
        r.state(),
        next.state(),
        r.seq(),
        next.seq(),
        step.event().getClass().getSimpleName());
    return HandleResult.PROCESSED;
  }

  private Step deploying(Rollout r, Instant now) {
    RolloutConfig c = r.config();
    if (!r.paused() && expired(r.stateEnteredAt(), c.deployDeadlineSeconds(), now)) {
      return new Step(new Event.DeployFailed("DEPLOY_TIMEOUT"), null);
    }
    RevisionStatus status = cloudRun.revisionStatus(r.service(), r.canaryRevision());
    return switch (status) {
      case ABSENT -> {
        cloudRun.deployCanary(
            r.service(),
            new CanarySpec(r.canaryRevision(), r.image(), r.env(), r.stableRevision()));
        yield stay(now, c.pollSeconds(), 0);
      }
      case FAILED -> new Step(new Event.DeployFailed("DEPLOY_FAILED"), null);
      // Leaving DEPLOYING leads to exposure, so a pause holds it here.
      case READY ->
          r.paused() ? stay(now, c.pollSeconds(), 0) : new Step(new Event.DeployReady(), null);
      case PENDING -> stay(now, c.pollSeconds(), 0);
    };
  }

  private Step shifting(Rollout r, Instant now) {
    RolloutConfig c = r.config();
    if (r.paused()) {
      return stay(now, c.pollSeconds(), 0);
    }
    if (expired(r.stateEnteredAt(), c.shiftDeadlineSeconds(), now)) {
      return new Step(new Event.ShiftFailed("SHIFT_TIMEOUT"), null);
    }
    boolean applied = cloudRun.setTraffic(r.service(), expectedSplit(r, r.currentPercent()));
    return applied ? new Step(new Event.ShiftApplied(), null) : stay(now, c.pollSeconds(), 0);
  }

  private Step observing(Rollout r, Instant now) {
    RolloutConfig c = r.config();
    int percent = r.currentPercent();

    // Someone changed the traffic split behind our back: stop trusting the experiment.
    try {
      Map<String, Integer> actual = cloudRun.describe(r.service()).traffic();
      if (!actual.equals(expectedSplit(r, percent))) {
        LOG.warn(
            "rollout {} drift: traffic is {} but expected {}",
            r.id(),
            actual,
            expectedSplit(r, percent));
        return new Step(new Event.Stop("DRIFT"), null);
      }
    } catch (RuntimeException e) {
      LOG.warn("rollout {}: could not check traffic drift this tick", r.id(), e);
    }

    Instant end = floorToMinute(now.minusSeconds(c.ingestionLagSeconds()));
    Instant earliest = ceilToMinute(r.stepStartedAt().plusSeconds(c.settleSeconds()));
    Instant start = max(earliest, ceilToMinute(end.minusSeconds(c.maxWindowSeconds())));

    MetricsSnapshot snapshot = null;
    String error = null;
    if (end.isAfter(start)) {
      try {
        snapshot = metrics.read(r.service(), r.canaryRevision(), r.stableRevision(), start, end);
      } catch (RuntimeException e) {
        error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        LOG.warn("rollout {}: metrics read failed", r.id(), e);
      }
    }

    Decision decision =
        DecisionEngine.evaluate(
            new DecisionEngine.Input(
                c,
                now,
                r.stepStartedAt(),
                r.metricFailures(),
                r.paused(),
                start,
                end,
                snapshot,
                error));
    Event event =
        switch (decision.verdict()) {
          case PROMOTE -> new Event.Promote();
          case ROLLBACK -> new Event.Rollback(decision.reason().name());
          case WAIT ->
              new Event.Stay(now.plusSeconds(c.evalIntervalSeconds()), decision.metricFailures());
        };
    return new Step(event, decision);
  }

  private Step rollingBack(Rollout r, Instant now) {
    RolloutConfig c = r.config();
    try {
      if (cloudRun.setTraffic(r.service(), Map.of(r.stableRevision(), 100))) {
        return new Step(new Event.RollbackApplied(), null);
      }
    } catch (RuntimeException e) {
      LOG.error(
          "rollout {}: rollback could not be applied, will retry in {} s",
          r.id(),
          c.rollbackRetrySeconds(),
          e);
    }
    return stay(now, c.rollbackRetrySeconds(), 0);
  }

  // ---------------------------------------------------------------- sweeper

  /**
   * Safety net for lost tasks: re-enqueues any active rollout whose wake-up is long overdue. Safe
   * to run at any time, because the seq check makes a redundant task a no-op.
   *
   * @return how many rollouts were re-enqueued
   */
  public int sweep() {
    Instant now = clock.instant();
    int count = 0;
    for (Rollout r : store.listActive()) {
      long grace = r.config().sweepGraceSeconds();
      if (r.nextWakeAt() != null && now.isAfter(r.nextWakeAt().plusSeconds(grace))) {
        long bucket = now.getEpochSecond() / Math.max(1, grace);
        scheduler.enqueue(r.id(), r.seq(), "sweep" + bucket, now);
        LOG.warn(
            "sweeper re-enqueued rollout {} (state {}, wake-up overdue since {})",
            r.id(),
            r.state(),
            r.nextWakeAt());
        count++;
      }
    }
    return count;
  }

  // ---------------------------------------------------------------- helpers

  private static Step stay(Instant now, int seconds, int metricFailures) {
    return new Step(new Event.Stay(now.plusSeconds(seconds), metricFailures), null);
  }

  private static boolean expired(Instant since, int seconds, Instant now) {
    return Duration.between(since, now).getSeconds() > seconds;
  }

  static Map<String, Integer> expectedSplit(Rollout r, int percent) {
    Map<String, Integer> split = new LinkedHashMap<>();
    if (percent < 100) {
      split.put(r.stableRevision(), 100 - percent);
    }
    split.put(r.canaryRevision(), percent);
    return split;
  }

  private static Instant floorToMinute(Instant t) {
    return t.truncatedTo(ChronoUnit.MINUTES);
  }

  private static Instant ceilToMinute(Instant t) {
    Instant floor = t.truncatedTo(ChronoUnit.MINUTES);
    return floor.equals(t) ? t : floor.plus(1, ChronoUnit.MINUTES);
  }

  private static Instant max(Instant a, Instant b) {
    return a.isAfter(b) ? a : b;
  }
}
