package dev.canarygate.controller.domain;

import java.time.Instant;

/** Everything that can change a rollout. Fed to {@link StateMachine#apply}. */
public sealed interface Event {

  /** DEPLOYING: the canary revision is Ready (and still has 0% traffic). */
  record DeployReady() implements Event {}

  /** DEPLOYING: the canary revision failed to start or took too long. */
  record DeployFailed(String cause) implements Event {}

  /** SHIFTING: the split for the current step is confirmed. */
  record ShiftApplied() implements Event {}

  /** SHIFTING: the split could not be applied within the deadline. */
  record ShiftFailed(String cause) implements Event {}

  /** OBSERVING: the verdict is PROMOTE, so move to the next step. */
  record Promote() implements Event {}

  /** OBSERVING: the verdict is ROLLBACK. */
  record Rollback(String cause) implements Event {}

  /** ROLLING_BACK: stable is confirmed at 100%. */
  record RollbackApplied() implements Event {}

  /** Any non-terminal state except ROLLING_BACK: start rolling back (abort, drift, deadline). */
  record Stop(String cause) implements Event {}

  /** Stay in the current state and wake again later (WAIT verdict, polling, retry). */
  record Stay(Instant wakeAt, int metricFailures) implements Event {}

  /** API: freeze promotion. Rollback is never blocked by this. */
  record Pause() implements Event {}

  /** API: allow promotion again. */
  record Resume() implements Event {}
}
