package dev.canarygate.controller.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.canarygate.controller.adapters.sim.InMemoryRolloutStore;
import dev.canarygate.controller.adapters.sim.SimWorld;
import dev.canarygate.controller.decision.Reason;
import dev.canarygate.controller.decision.Verdict;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutConfig;
import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.domain.RolloutState;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Full rollouts through the real RolloutService on a simulated world and a virtual clock. Each test
 * maps to a requirement in the design doc (section 9.2).
 */
@Timeout(120)
class RolloutScenariosTest {

  static final Duration LONG = Duration.ofHours(3);

  static SimWorld world() {
    return new SimWorld(SimWorld.Options.defaults(7));
  }

  static Rollout runToEnd(SimWorld w, Map<String, String> env) {
    Rollout r = w.start("img:2", env);
    w.run(LONG);
    return w.rollout(r.id());
  }

  static List<Verdict> verdicts(SimWorld w) {
    return w.decisions.stream().map(d -> d.decision().verdict()).toList();
  }

  @Test
  void healthyReleaseIsPromotedThroughEveryStepAndCompletes() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of());

    assertThat(r.state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(r.finishReason()).isEqualTo("PROMOTED");
    assertThat(w.cloudRun.currentTraffic()).containsExactly(Map.entry(r.canaryRevision(), 100));
    assertThat(verdicts(w).stream().filter(v -> v == Verdict.PROMOTE)).hasSize(3);
    assertThat(verdicts(w)).doesNotContain(Verdict.ROLLBACK);
    assertThat(((InMemoryRolloutStore) w.store).lockCount()).isZero();
    // initial split + 5 + 25 + 50 + 100: every shift applied exactly once
    assertThat(w.cloudRun.splitChanges()).isEqualTo(5);
  }

  @Test
  void healthyRolloutTakesAboutHalfAnHourOfMetricLatency() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of());
    long minutes = Duration.between(r.createdAt(), r.finishedAt()).toMinutes();
    assertThat(minutes).isBetween(25L, 45L);
  }

  @Test
  void releaseWithHeavyErrorsIsRolledBackAtTheHardCeilingWithSmallExposure() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of("FAULT_ERROR_RATE", "0.25"));

    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo(Reason.HARD_LIMIT_ERROR_RATE.name());
    assertThat(w.cloudRun.currentTraffic()).containsExactly(Map.entry(r.stableRevision(), 100));
    assertThat(w.canaryExposure(r, r.finishedAt())).isLessThan(0.06);
    assertThat(((InMemoryRolloutStore) w.store).lockCount()).isZero();
  }

  @Test
  void releaseThatIsMuchSlowerIsRolledBackStatistically() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of("FAULT_LATENCY_MS", "500"));
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo(Reason.STATISTICAL_REGRESSION.name());
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void moderateErrorReleaseIsNeverPromoted() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of("FAULT_ERROR_RATE", "0.05"));
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(verdicts(w)).doesNotContain(Verdict.PROMOTE);
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void revisionThatNeverStartsRollsBackWithoutAnyExposure() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of("SIM_FAIL_STARTUP", "true"));
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo("DEPLOY_FAILED");
    assertThat(w.cloudRun.firstTrafficAt(r.canaryRevision())).isNull();
  }

  // ------------------------------------------------------------ never promote on too little data

  @Test
  void tooLittleTrafficNeverPromotesAndRollsBackOnTimeout() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(7).withRps(0.3));
    Rollout r = runToEnd(w, Map.of());
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo(Reason.TIMEOUT_INSUFFICIENT_DATA.name());
    assertThat(verdicts(w)).doesNotContain(Verdict.PROMOTE);
    assertThat(w.decisions.stream().map(d -> d.decision().reason()))
        .contains(Reason.INSUFFICIENT_SAMPLE);
  }

  // ------------------------------------------------------------ fail safe and delayed ingestion

  @Test
  void permanentlyUnreadableMetricsNeverPromoteAndEndInRollback() {
    SimWorld w = world();
    w.metrics.failNextReads(10_000);
    Rollout r = runToEnd(w, Map.of());
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo(Reason.METRICS_UNAVAILABLE.name());
    assertThat(verdicts(w)).doesNotContain(Verdict.PROMOTE);
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void briefMetricOutageIsToleratedAndTheRolloutStillCompletes() {
    SimWorld w = world();
    w.metrics.failNextReads(2);
    Rollout r = runToEnd(w, Map.of());
    assertThat(r.state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(w.decisions.stream().map(d -> d.decision().reason()))
        .contains(Reason.METRICS_UNAVAILABLE);
  }

  @Test
  void delayedIngestionBeyondTheBufferIsNeverTreatedAsHealthy() {
    SimWorld w = world();
    w.metrics.setVisibilityLagSeconds(100_000); // data never becomes visible
    Rollout r = runToEnd(w, Map.of());
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo(Reason.TIMEOUT_INSUFFICIENT_DATA.name());
    assertThat(w.decisions.stream().map(d -> d.decision().reason())).contains(Reason.METRICS_STALE);
    assertThat(verdicts(w)).doesNotContain(Verdict.PROMOTE);
  }

  @Test
  void everyEvaluationLogsTheNumbersBehindIt() {
    SimWorld w = world();
    runToEnd(w, Map.of());
    var withData = w.decisions.stream().filter(d -> d.decision().canary() != null).toList();
    assertThat(withData).isNotEmpty();
    for (SimWorld.Recorded rec : withData) {
      Map<String, Object> m = rec.decision().toMap();
      assertThat(m).containsKeys("window", "canary", "stable", "reason", "verdict");
      assertThat(rec.decision().canary().requests()).isGreaterThanOrEqualTo(0);
    }
    // the same decisions are persisted with the rollout
    String id = w.decisions.get(0).rollout().id();
    assertThat(w.store.listDecisions(id)).hasSameSizeAs(w.decisions);
  }

  // ------------------------------------------------------------ pause, resume, abort

  @Test
  void pauseHoldsPromotionAndResumeContinues() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(3));
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.OBSERVING);

    w.service().pause(r.id());
    w.run(Duration.ofMinutes(60));
    Rollout held = w.rollout(r.id());
    assertThat(held.state()).isEqualTo(RolloutState.OBSERVING);
    assertThat(held.currentPercent()).isEqualTo(5);
    assertThat(w.decisions.stream().map(d -> d.decision().reason())).contains(Reason.PAUSED);

    w.service().resume(r.id());
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
  }

  @Test
  void pauseNeverBlocksARollback() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of("FAULT_ERROR_RATE", "0.25"));
    w.run(Duration.ofMinutes(3));
    w.service().pause(r.id());
    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void abortRollsBackImmediately() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(3));
    w.service().abort(r.id());
    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(end.finishReason()).isEqualTo("USER_ABORT");
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
    assertThat(((InMemoryRolloutStore) w.store).lockCount()).isZero();
  }

  @Test
  void abortWhileDeployingNeverShiftsTraffic() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.service().abort(r.id());
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(w.cloudRun.firstTrafficAt(r.canaryRevision())).isNull();
  }

  @Test
  void commandsOnAFinishedRolloutAreRejected() {
    SimWorld w = world();
    Rollout r = runToEnd(w, Map.of());
    assertThatThrownBy(() -> w.service().abort(r.id()))
        .isInstanceOf(RolloutException.Conflict.class);
    assertThatThrownBy(() -> w.service().pause(r.id()))
        .isInstanceOf(RolloutException.Conflict.class);
    assertThatThrownBy(() -> w.service().get("r-unknown"))
        .isInstanceOf(RolloutException.NotFound.class);
  }

  // ------------------------------------------------------------ guard rails

  @Test
  void onlyOneActiveRolloutPerService() {
    SimWorld w = world();
    Rollout first = w.start("img:2", Map.of());
    assertThatThrownBy(() -> w.start("img:3", Map.of()))
        .isInstanceOf(RolloutException.Conflict.class);
    w.run(LONG);
    assertThat(w.rollout(first.id()).state()).isEqualTo(RolloutState.COMPLETED);
    // the lock was released with the terminal transition, so the next rollout may start
    Rollout second = w.start("img:3", Map.of());
    assertThat(second.stableRevision()).isEqualTo(first.canaryRevision());
  }

  @Test
  void refusesToStartOnAServiceThatIsAlreadySplit() {
    SimWorld w = world();
    w.cloudRun.externalSetTraffic(Map.of(SimWorld.STABLE, 90, "other", 10));
    assertThatThrownBy(() -> w.start("img:2", Map.of()))
        .isInstanceOf(RolloutException.Conflict.class);
  }

  @Test
  void refusesServicesOutsideTheAllowlistAndBlankImages() {
    SimWorld w = world();
    assertThatThrownBy(() ->
            w.service()
                .start(new RolloutService.StartRequest("other-svc", "img", Map.of(), Map.of())))
        .isInstanceOf(RolloutException.Invalid.class);
    assertThatThrownBy(() ->
            w.service()
                .start(new RolloutService.StartRequest(SimWorld.SERVICE, " ", Map.of(), Map.of())))
        .isInstanceOf(RolloutException.Invalid.class);
  }

  @Test
  void manualTrafficChangesDuringARolloutAreDetectedAndRolledBack() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(3));
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.OBSERVING);
    w.cloudRun.externalSetTraffic(Map.of(r.stableRevision(), 60, r.canaryRevision(), 40));
    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(end.finishReason()).isEqualTo("DRIFT");
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void rolloutDeadlineBoundsTheTotalExposure() {
    RolloutConfig c = RolloutConfig.defaults().withOverrides(Map.of("rolloutDeadlineSeconds", 900));
    SimWorld w = new SimWorld(SimWorld.Options.defaults(7).withConfig(c));
    Rollout r = runToEnd(w, Map.of());
    assertThat(r.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(r.finishReason()).isEqualTo("ROLLOUT_DEADLINE");
  }

  @Test
  void rollbackIsRetriedThroughCloudRunOutagesUntilItSucceeds() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(3));
    w.cloudRun.failNextSetTraffic(3);
    w.service().abort(r.id());
    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(r.stableRevision());
  }

  @Test
  void transientCloudRunErrorsAreRetriedUntilTheRolloutCompletes() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.cloudRun.failNextCalls(3); // handler errors become HTTP 5xx, so Cloud Tasks retries
    w.cloudRun.failNextSetTraffic(2);
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(w.queue.retries()).isGreaterThan(0);
  }

  // ------------------------------------------------------------ lost tasks

  @Test
  void sweeperRecoversARolloutWhoseTaskWasLost() {
    SimWorld w = world();
    Rollout r = w.start("img:2", Map.of());
    w.queue.dropAll(); // the first task is lost, e.g. the queue was purged
    assertThat(w.service().sweep()).isZero(); // not overdue yet

    w.clock.advance(Duration.ofMinutes(6));
    assertThat(w.service().sweep()).isEqualTo(1);
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
  }

  @Test
  void sweepingAHealthyRolloutDoesNothing() {
    SimWorld w = world();
    w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(10));
    assertThat(w.service().sweep()).isZero();
  }
}
