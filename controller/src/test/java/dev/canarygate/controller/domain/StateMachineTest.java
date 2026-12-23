package dev.canarygate.controller.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class StateMachineTest {

  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  static final Instant NOW = T0.plusSeconds(100);

  static Rollout rollout(RolloutState state, int stepIndex) {
    Rollout base =
        Rollout.start(
            "r-1", "svc", "svc-stable", "svc-r-1", "img:2", Map.of(), RolloutConfig.defaults(), T0);
    return base.toBuilder()
        .state(state)
        .stepIndex(stepIndex)
        .stepStartedAt(T0)
        .nextWakeAt(state.isTerminal() ? null : T0)
        .rollbackCause(state == RolloutState.ROLLING_BACK ? "CAUSE" : null)
        .build();
  }

  /** Every event the machine knows, as fresh instances. */
  static Map<String, Supplier<Event>> allEvents() {
    Map<String, Supplier<Event>> events = new java.util.LinkedHashMap<>();
    events.put("DeployReady", Event.DeployReady::new);
    events.put("DeployFailed", () -> new Event.DeployFailed("X"));
    events.put("ShiftApplied", Event.ShiftApplied::new);
    events.put("ShiftFailed", () -> new Event.ShiftFailed("X"));
    events.put("Promote", Event.Promote::new);
    events.put("Rollback", () -> new Event.Rollback("X"));
    events.put("RollbackApplied", Event.RollbackApplied::new);
    events.put("Stop", () -> new Event.Stop("X"));
    events.put("Stay", () -> new Event.Stay(NOW.plusSeconds(60), 0));
    events.put("Pause", Event.Pause::new);
    events.put("Resume", Event.Resume::new);
    return events;
  }

  static Map<RolloutState, Set<String>> legal() {
    Map<RolloutState, Set<String>> m = new EnumMap<>(RolloutState.class);
    m.put(
        RolloutState.DEPLOYING,
        Set.of("DeployReady", "DeployFailed", "Stop", "Stay", "Pause", "Resume"));
    m.put(
        RolloutState.SHIFTING,
        Set.of("ShiftApplied", "ShiftFailed", "Stop", "Stay", "Pause", "Resume"));
    m.put(RolloutState.OBSERVING, Set.of("Promote", "Rollback", "Stop", "Stay", "Pause", "Resume"));
    m.put(RolloutState.ROLLING_BACK, Set.of("RollbackApplied", "Stay"));
    m.put(RolloutState.COMPLETED, Set.of());
    m.put(RolloutState.ROLLED_BACK, Set.of());
    return m;
  }

  @ParameterizedTest
  @EnumSource(RolloutState.class)
  void fullStateByEventMatrix(RolloutState state) {
    Rollout r = rollout(state, 0);
    for (var e : allEvents().entrySet()) {
      boolean allowed = legal().get(state).contains(e.getKey());
      if (allowed) {
        Rollout next = StateMachine.apply(r, e.getValue().get(), NOW);
        assertThat(next.seq())
            .as("%s + %s increments seq", state, e.getKey())
            .isEqualTo(r.seq() + 1);
        assertThat(next.updatedAt()).isEqualTo(NOW);
      } else {
        assertThatThrownBy(() -> StateMachine.apply(r, e.getValue().get(), NOW))
            .as("%s + %s must be rejected", state, e.getKey())
            .isInstanceOf(RolloutException.IllegalTransition.class);
      }
    }
  }

  @Test
  void deployReadyStartsTheFirstStepImmediately() {
    Rollout next =
        StateMachine.apply(rollout(RolloutState.DEPLOYING, 0), new Event.DeployReady(), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.SHIFTING);
    assertThat(next.stepIndex()).isZero();
    assertThat(next.nextWakeAt()).isEqualTo(NOW);
  }

  @Test
  void shiftAppliedStartsObservingAndSchedulesTheFirstEvaluationAfterSettleAndLag() {
    Rollout next =
        StateMachine.apply(rollout(RolloutState.SHIFTING, 0), new Event.ShiftApplied(), NOW);
    RolloutConfig c = next.config();
    assertThat(next.state()).isEqualTo(RolloutState.OBSERVING);
    assertThat(next.stepStartedAt()).isEqualTo(NOW);
    assertThat(next.nextWakeAt())
        .isEqualTo(NOW.plusSeconds(c.settleSeconds() + c.ingestionLagSeconds()));
  }

  @Test
  void shiftingTheLastStepCompletesTheRollout() {
    Rollout last = rollout(RolloutState.SHIFTING, 3);
    assertThat(last.currentPercent()).isEqualTo(100);
    Rollout next = StateMachine.apply(last, new Event.ShiftApplied(), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(next.nextWakeAt()).isNull();
    assertThat(next.finishedAt()).isEqualTo(NOW);
    assertThat(next.finishReason()).isEqualTo("PROMOTED");
  }

  @Test
  void promoteMovesToTheNextStep() {
    Rollout next = StateMachine.apply(rollout(RolloutState.OBSERVING, 0), new Event.Promote(), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.SHIFTING);
    assertThat(next.stepIndex()).isEqualTo(1);
    assertThat(next.currentPercent()).isEqualTo(25);
  }

  @Test
  void rollbackRecordsItsCauseAndIsImmediate() {
    Rollout next =
        StateMachine.apply(rollout(RolloutState.OBSERVING, 1), new Event.Rollback("HARD"), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.ROLLING_BACK);
    assertThat(next.rollbackCause()).isEqualTo("HARD");
    assertThat(next.nextWakeAt()).isEqualTo(NOW);
  }

  @Test
  void rollbackAppliedBecomesTheTerminalReason() {
    Rollout next =
        StateMachine.apply(rollout(RolloutState.ROLLING_BACK, 1), new Event.RollbackApplied(), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(next.finishReason()).isEqualTo("CAUSE");
    assertThat(next.finishedAt()).isEqualTo(NOW);
    assertThat(next.nextWakeAt()).isNull();
  }

  @ParameterizedTest
  @EnumSource(
      value = RolloutState.class,
      names = {"DEPLOYING", "SHIFTING", "OBSERVING"})
  void stopAlwaysLeadsToRollback(RolloutState state) {
    Rollout next = StateMachine.apply(rollout(state, 1), new Event.Stop("USER_ABORT"), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.ROLLING_BACK);
    assertThat(next.rollbackCause()).isEqualTo("USER_ABORT");
  }

  @Test
  void stayKeepsTheStateAndRecordsTheWakeUpAndFailureCount() {
    Instant wake = NOW.plusSeconds(75);
    Rollout next =
        StateMachine.apply(rollout(RolloutState.OBSERVING, 1), new Event.Stay(wake, 2), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.OBSERVING);
    assertThat(next.stepIndex()).isEqualTo(1);
    assertThat(next.nextWakeAt()).isEqualTo(wake);
    assertThat(next.metricFailures()).isEqualTo(2);
  }

  @Test
  void pauseAndResumeOnlyToggleTheFlag() {
    Rollout r = rollout(RolloutState.OBSERVING, 1);
    Rollout paused = StateMachine.apply(r, new Event.Pause(), NOW);
    assertThat(paused.paused()).isTrue();
    assertThat(paused.state()).isEqualTo(RolloutState.OBSERVING);
    assertThat(paused.nextWakeAt()).isEqualTo(r.nextWakeAt());
    assertThat(StateMachine.apply(paused, new Event.Resume(), NOW).paused()).isFalse();
  }

  @Test
  void aPausedRolloutCanStillBeStopped() {
    Rollout paused = StateMachine.apply(rollout(RolloutState.OBSERVING, 1), new Event.Pause(), NOW);
    Rollout next = StateMachine.apply(paused, new Event.Stop("USER_ABORT"), NOW);
    assertThat(next.state()).isEqualTo(RolloutState.ROLLING_BACK);
  }

  @Test
  void aWalkThroughAHealthyRolloutVisitsEveryStepAndEndsCompleted() {
    Rollout r = Rollout.start("r-2", "svc", "s", "c", "i", Map.of(), RolloutConfig.defaults(), T0);
    List<RolloutState> visited = new java.util.ArrayList<>(List.of(r.state()));
    r = StateMachine.apply(r, new Event.DeployReady(), NOW);
    visited.add(r.state());
    for (int step = 0; step < 3; step++) {
      r = StateMachine.apply(r, new Event.ShiftApplied(), NOW);
      visited.add(r.state());
      r = StateMachine.apply(r, new Event.Promote(), NOW);
      visited.add(r.state());
    }
    r = StateMachine.apply(r, new Event.ShiftApplied(), NOW);
    visited.add(r.state());
    assertThat(r.state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(visited)
        .containsExactly(
            RolloutState.DEPLOYING,
            RolloutState.SHIFTING,
            RolloutState.OBSERVING,
            RolloutState.SHIFTING,
            RolloutState.OBSERVING,
            RolloutState.SHIFTING,
            RolloutState.OBSERVING,
            RolloutState.SHIFTING,
            RolloutState.COMPLETED);
    assertThat(r.seq()).isEqualTo(1 + 8);
  }
}
