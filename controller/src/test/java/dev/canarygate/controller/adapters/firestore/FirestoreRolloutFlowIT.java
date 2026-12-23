package dev.canarygate.controller.adapters.firestore;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.cloud.firestore.Firestore;
import dev.canarygate.controller.adapters.sim.SimWorld;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutState;
import dev.canarygate.controller.service.RolloutService;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Whole rollouts through the real service with state in the Firestore emulator. Cloud Run, Cloud
 * Monitoring and Cloud Tasks are the simulated stand-ins, on a virtual clock.
 */
@Timeout(600)
class FirestoreRolloutFlowIT {

  static final Duration LONG = Duration.ofHours(3);
  static Firestore db;

  @BeforeAll
  static void connect() {
    db = EmulatorSupport.client();
  }

  @AfterAll
  static void close() throws Exception {
    db.close();
  }

  static SimWorld world(long seed) {
    return world(SimWorld.Options.defaults(seed));
  }

  static SimWorld world(SimWorld.Options options) {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    return new SimWorld(
        options, new FirestoreRolloutStore(db, "rollouts_" + suffix, "locks_" + suffix));
  }

  @Test
  void aHealthyReleaseCompletesAndEveryDecisionIsPersisted() {
    SimWorld w = world(1);
    Rollout r = w.start("img:2", Map.of());
    w.run(LONG);

    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(end.finishReason()).isEqualTo("PROMOTED");
    assertThat(w.cloudRun.splitChanges()).isEqualTo(5);
    assertThat(w.store.listActive()).isEmpty();
    // what the log saw is what was stored, one for one
    assertThat(w.store.listDecisions(r.id())).hasSameSizeAs(w.decisions).isNotEmpty();
  }

  @Test
  void aBadReleaseIsRolledBackAndTheServiceIsFreedForTheNextRollout() {
    SimWorld w = world(2);
    Rollout r = w.start("img:2", Map.of("FAULT_ERROR_RATE", "0.3"));
    w.run(LONG);

    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    assertThat(end.finishReason()).isEqualTo("HARD_LIMIT_ERROR_RATE");
    assertThat(w.cloudRun.currentTraffic()).containsOnlyKeys(end.stableRevision());

    Rollout next = w.start("img:3", Map.of());
    w.run(LONG);
    assertThat(w.rollout(next.id()).state()).isEqualTo(RolloutState.COMPLETED);
  }

  @Test
  void duplicateAndLateDeliveriesDoNotAdvanceTheRolloutTwice() {
    SimWorld clean = world(SimWorld.Options.defaults(7));
    Rollout a = clean.start("img:2", Map.of());
    clean.run(LONG);

    SimWorld noisy = world(SimWorld.Options.defaults(7).withDuplicates(0.4, 0.3));
    Rollout b = noisy.start("img:2", Map.of());
    noisy.run(LONG);

    assertThat(noisy.queue.duplicatesInjected()).isPositive();
    assertThat(noisy.rollout(b.id()).state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(noisy.rollout(b.id()).seq()).isEqualTo(clean.rollout(a.id()).seq());
    assertThat(noisy.cloudRun.splitChanges()).isEqualTo(clean.cloudRun.splitChanges());
  }

  @Test
  void aControllerRestartMidRolloutResumesFromFirestore() {
    SimWorld w = world(9);
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(12));
    assertThat(w.rollout(r.id()).state().isTerminal()).isFalse();

    w.restartController(RolloutService.NO_CHECKPOINTS);
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(w.cloudRun.splitChanges()).isEqualTo(5);
  }

  @Test
  void aCrashBetweenTheSideEffectAndTheCommitIsRepairedByTheRedelivery() {
    for (String boundary : new String[] {"AFTER_SIDE_EFFECT", "AFTER_ENQUEUE", "AFTER_COMMIT"}) {
      AtomicInteger seen = new AtomicInteger();
      SimWorld[] holder = new SimWorld[1];
      RolloutService.Checkpoint crash =
          name -> {
            if (name.equals(boundary) && seen.incrementAndGet() == 3) {
              holder[0].restartController(RolloutService.NO_CHECKPOINTS);
              throw new IllegalStateException("simulated crash at " + boundary);
            }
          };
      SimWorld w = world(SimWorld.Options.defaults(21).withCheckpoint(crash));
      holder[0] = w;
      Rollout r = w.start("img:2", Map.of("FAULT_ERROR_RATE", "0.3"));
      w.run(LONG);

      assertThat(seen.get())
          .as(boundary + " was reached often enough to crash")
          .isGreaterThanOrEqualTo(3);
      assertThat(w.rollout(r.id()).state()).as(boundary).isEqualTo(RolloutState.ROLLED_BACK);
      assertThat(w.cloudRun.splitChanges()).as(boundary).isEqualTo(3);
      assertThat(w.store.listActive()).as(boundary).isEmpty();
    }
  }
}
