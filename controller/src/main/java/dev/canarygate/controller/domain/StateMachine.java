package dev.canarygate.controller.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * The rollout transition function: {@code (rollout, event) -> rollout} or an exception. Pure, so
 * the whole state x event matrix is unit-tested. Every accepted event increments {@code seq}; the
 * caller persists the result with a compare-and-set on the previous {@code seq}.
 */
public final class StateMachine {

  private StateMachine() {}

  public static Rollout apply(Rollout r, Event event, Instant now) {
    if (r.state().isTerminal()) {
      throw illegal(r, event);
    }
    Rollout.Builder b = r.toBuilder().seq(r.seq() + 1).updatedAt(now);
    RolloutConfig cfg = r.config();

    switch (event) {
      case Event.DeployReady e -> {
        require(r, event, RolloutState.DEPLOYING);
        b.state(RolloutState.SHIFTING)
            .stepIndex(0)
            .stateEnteredAt(now)
            .nextWakeAt(now)
            .metricFailures(0);
      }
      case Event.DeployFailed e -> {
        require(r, event, RolloutState.DEPLOYING);
        beginRollback(b, e.cause(), now);
      }
      case Event.ShiftApplied e -> {
        require(r, event, RolloutState.SHIFTING);
        if (r.isLastStep()) {
          b.state(RolloutState.COMPLETED)
              .stateEnteredAt(now)
              .nextWakeAt(null)
              .finishedAt(now)
              .finishReason("PROMOTED");
        } else {
          Duration firstEvaluation =
              Duration.ofSeconds((long) cfg.settleSeconds() + cfg.ingestionLagSeconds());
          b.state(RolloutState.OBSERVING)
              .stepStartedAt(now)
              .stateEnteredAt(now)
              .nextWakeAt(now.plus(firstEvaluation))
              .metricFailures(0);
        }
      }
      case Event.ShiftFailed e -> {
        require(r, event, RolloutState.SHIFTING);
        beginRollback(b, e.cause(), now);
      }
      case Event.Promote e -> {
        require(r, event, RolloutState.OBSERVING);
        b.state(RolloutState.SHIFTING)
            .stepIndex(r.stepIndex() + 1)
            .stateEnteredAt(now)
            .nextWakeAt(now)
            .metricFailures(0);
      }
      case Event.Rollback e -> {
        require(r, event, RolloutState.OBSERVING);
        beginRollback(b, e.cause(), now);
      }
      case Event.Stop e -> {
        if (r.state() == RolloutState.ROLLING_BACK) {
          throw illegal(r, event);
        }
        beginRollback(b, e.cause(), now);
      }
      case Event.RollbackApplied e -> {
        require(r, event, RolloutState.ROLLING_BACK);
        b.state(RolloutState.ROLLED_BACK)
            .stateEnteredAt(now)
            .nextWakeAt(null)
            .finishedAt(now)
            .finishReason(r.rollbackCause());
      }
      case Event.Stay e -> b.nextWakeAt(e.wakeAt()).metricFailures(e.metricFailures());
      case Event.Pause e -> {
        require(r, event, RolloutState.DEPLOYING, RolloutState.SHIFTING, RolloutState.OBSERVING);
        b.paused(true);
      }
      case Event.Resume e -> {
        require(r, event, RolloutState.DEPLOYING, RolloutState.SHIFTING, RolloutState.OBSERVING);
        b.paused(false);
      }
    }
    return b.build();
  }

  private static void beginRollback(Rollout.Builder b, String cause, Instant now) {
    b.state(RolloutState.ROLLING_BACK)
        .rollbackCause(cause)
        .stateEnteredAt(now)
        .nextWakeAt(now)
        .metricFailures(0);
  }

  private static void require(Rollout r, Event event, RolloutState... allowed) {
    for (RolloutState s : allowed) {
      if (r.state() == s) {
        return;
      }
    }
    throw illegal(r, event);
  }

  private static RolloutException.IllegalTransition illegal(Rollout r, Event event) {
    return new RolloutException.IllegalTransition(
        "event " + event.getClass().getSimpleName() + " is not valid in state " + r.state());
  }
}
