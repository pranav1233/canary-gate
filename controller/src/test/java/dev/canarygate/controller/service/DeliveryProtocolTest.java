package dev.canarygate.controller.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.canarygate.controller.adapters.sim.InMemoryRolloutStore;
import dev.canarygate.controller.adapters.sim.SimWorld;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutState;
import dev.canarygate.controller.service.RolloutService.HandleResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The delivery guarantees of design doc 4.4: duplicate, late and early deliveries never advance a
 * rollout twice, and a crash at any boundary resumes to the same outcome.
 */
@Timeout(120)
class DeliveryProtocolTest {

  static final Duration LONG = Duration.ofHours(3);

  /** (seq, verdict) of every stored decision, in order. */
  static List<String> decisionTrail(SimWorld w, String id) {
    return w.store.listDecisions(id).stream()
        .map(d -> d.get("seq") + ":" + d.get("verdict") + ":" + d.get("reason"))
        .toList();
  }

  @Test
  void duplicateAndLateDeliveriesProduceExactlyTheSameRolloutAsCleanDelivery() {
    SimWorld clean = new SimWorld(SimWorld.Options.defaults(11));
    Rollout cleanRollout = clean.start("img:2", Map.of());
    clean.run(LONG);

    SimWorld noisy = new SimWorld(SimWorld.Options.defaults(11).withDuplicates(0.4, 0.3));
    Rollout noisyRollout = noisy.start("img:2", Map.of());
    noisy.run(LONG);

    assertThat(noisy.queue.duplicatesInjected()).isGreaterThan(10);
    assertThat(noisy.queue.lateCopiesInjected()).isGreaterThan(10);

    Rollout a = clean.rollout(cleanRollout.id());
    Rollout b = noisy.rollout(noisyRollout.id());
    assertThat(b.state()).isEqualTo(RolloutState.COMPLETED).isEqualTo(a.state());
    // Same evaluations in the same order: a duplicate never produced an extra or different
    // decision.
    assertThat(
            noisy.store.listDecisions(noisyRollout.id()).stream()
                .map(d -> d.get("seq") + ":" + d.get("verdict") + ":" + d.get("reason")))
        .containsExactlyElementsOf(decisionTrail(clean, cleanRollout.id()));
    assertThat(b.seq()).as("no transition was applied twice").isEqualTo(a.seq());
    // Traffic was shifted exactly once per step despite the duplicate deliveries.
    assertThat(noisy.cloudRun.splitChanges()).isEqualTo(clean.cloudRun.splitChanges());
  }

  @Test
  void duplicatesDuringARollbackDoNotRollBackTwiceOrChangeTheOutcome() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(5).withDuplicates(0.5, 0.4));
    Rollout r = w.start("img:2", Map.of("FAULT_ERROR_RATE", "0.3"));
    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.ROLLED_BACK);
    // initial split, 5% shift, rollback
    assertThat(w.cloudRun.splitChanges()).isEqualTo(3);
  }

  @Test
  void concurrentDeliveriesOfTheSameTaskAdvanceTheRolloutExactlyOnce() throws Exception {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(3));
    Rollout r = w.start("img:2", Map.of());

    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<HandleResult>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      results.add(
          pool.submit(() -> {
            go.await();
            return w.service().handle(r.id(), r.seq());
          }));
    }
    go.countDown();
    int processed = 0;
    for (Future<HandleResult> f : results) {
      if (f.get() == HandleResult.PROCESSED) {
        processed++;
      }
    }
    pool.shutdown();

    assertThat(processed).as("exactly one delivery wins the compare-and-set").isEqualTo(1);
    assertThat(w.rollout(r.id()).seq()).isEqualTo(r.seq() + 1);
    // and the rollout still finishes correctly afterwards
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
  }

  @Test
  void concurrentDeliveriesDuringShiftingApplyTheSplitOnce() throws Exception {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(3));
    Rollout r = w.start("img:2", Map.of());
    // Drive the first deliveries by hand (the queue is not run), so the rollout rests in SHIFTING.
    for (int i = 0; i < 20 && w.rollout(r.id()).state() != RolloutState.SHIFTING; i++) {
      w.clock.advanceTo(w.clock.instant().plusSeconds(15));
      w.service().handle(r.id(), w.rollout(r.id()).seq());
    }
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.SHIFTING);
    Rollout shifting = w.rollout(r.id());
    int before = w.cloudRun.splitChanges();

    ExecutorService pool = Executors.newFixedThreadPool(8);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<HandleResult>> results = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      results.add(
          pool.submit(() -> {
            go.await();
            return w.service().handle(r.id(), shifting.seq());
          }));
    }
    go.countDown();
    int processed = 0;
    for (Future<HandleResult> f : results) {
      if (f.get() == HandleResult.PROCESSED) {
        processed++;
      }
    }
    pool.shutdown();
    assertThat(processed).isEqualTo(1);
    assertThat(w.cloudRun.splitChanges()).as("split asserted idempotently").isEqualTo(before + 1);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.OBSERVING);
  }

  @Test
  void staleDeliveriesAreAcknowledgedWithoutEffect() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(3));
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(10));
    Rollout mid = w.rollout(r.id());
    assertThat(mid.seq()).isGreaterThan(3);

    for (long old = 1; old < mid.seq(); old++) {
      assertThat(w.service().handle(r.id(), old)).isEqualTo(HandleResult.NOOP);
    }
    assertThat(w.rollout(r.id())).isEqualTo(mid);

    w.run(LONG);
    Rollout end = w.rollout(r.id());
    assertThat(end.state()).isEqualTo(RolloutState.COMPLETED);
    // old tasks after completion are ignored too
    assertThat(w.service().handle(r.id(), 1)).isEqualTo(HandleResult.NOOP);
    assertThat(w.service().handle(r.id(), end.seq())).isEqualTo(HandleResult.NOOP);
    assertThat(w.rollout(r.id())).isEqualTo(end);
  }

  @Test
  void earlyDeliveriesAskForARetryAndChangeNothing() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(3));
    Rollout r = w.start("img:2", Map.of());
    assertThat(w.service().handle(r.id(), r.seq() + 1)).isEqualTo(HandleResult.RETRY);
    assertThat(w.service().handle(r.id(), r.seq() + 50)).isEqualTo(HandleResult.RETRY);
    assertThat(w.rollout(r.id())).isEqualTo(r);
  }

  @Test
  void tasksForUnknownRolloutsAreIgnored() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(3));
    assertThat(w.service().handle("r-nope", 1)).isEqualTo(HandleResult.NOOP);
  }

  // ---------------------------------------------------------------- crashes and restarts

  /**
   * Crashes the controller exactly once, at the n-th time the named boundary is reached, then
   * restarts it as a brand-new process over the same durable state. The task queue keeps its tasks,
   * like Cloud Tasks does, and retries the failed delivery.
   */
  private static Rollout runWithCrash(
      String boundary, int occurrence, Map<String, String> env, SimWorld[] out) {
    return runWithCrash(boundary, occurrence, env, out, new AtomicInteger());
  }

  private static Rollout runWithCrash(
      String boundary,
      int occurrence,
      Map<String, String> env,
      SimWorld[] out,
      AtomicInteger crashes) {
    AtomicInteger seen = new AtomicInteger();
    SimWorld[] holder = new SimWorld[1];
    RolloutService.Checkpoint crashOnce =
        name -> {
          if (name.equals(boundary) && seen.incrementAndGet() == occurrence) {
            crashes.incrementAndGet();
            // the process dies here; a fresh one (without the crash hook) takes over
            holder[0].restartController(RolloutService.NO_CHECKPOINTS);
            throw new IllegalStateException("simulated crash at " + boundary);
          }
        };
    SimWorld w = new SimWorld(SimWorld.Options.defaults(21).withCheckpoint(crashOnce));
    holder[0] = w;
    out[0] = w;
    Rollout r = w.start("img:2", env);
    w.run(LONG);
    return w.rollout(r.id());
  }

  private static final List<String> BOUNDARIES =
      List.of("AFTER_SIDE_EFFECT", "AFTER_ENQUEUE", "AFTER_COMMIT");

  /** How many times a clean run of this rollout reaches each boundary. */
  private static Map<String, Integer> boundaryHits(Map<String, String> env) {
    Map<String, Integer> hits = new java.util.HashMap<>();
    SimWorld w =
        new SimWorld(
            SimWorld.Options.defaults(21)
                .withCheckpoint(name -> hits.merge(name, 1, Integer::sum)));
    w.start("img:2", env);
    w.run(LONG);
    return hits;
  }

  @Test
  void crashAtEveryBoundaryOfAHealthyRolloutStillCompletesWithEveryShiftAppliedOnce() {
    Map<String, Integer> hits = boundaryHits(Map.of());
    AtomicInteger crashes = new AtomicInteger();
    int runs = 0;
    for (String boundary : BOUNDARIES) {
      assertThat(hits.getOrDefault(boundary, 0)).as(boundary + " is reached").isGreaterThan(10);
      for (int occurrence = 1; occurrence <= hits.get(boundary); occurrence++) {
        runs++;
        SimWorld[] world = new SimWorld[1];
        Rollout end = runWithCrash(boundary, occurrence, Map.of(), world, crashes);
        String label = boundary + " #" + occurrence;
        assertThat(end.state()).as(label).isEqualTo(RolloutState.COMPLETED);
        assertThat(world[0].cloudRun.splitChanges()).as(label).isEqualTo(5);
        assertThat(((InMemoryRolloutStore) world[0].store).lockCount()).as(label).isZero();
        assertUniqueDecisionSeqs(world[0], end.id(), label);
      }
    }
    assertThat(crashes.get()).as("every run really crashed once").isEqualTo(runs);
  }

  @Test
  void crashAtEveryBoundaryOfABadRolloutStillRollsBackExactlyOnce() {
    Map<String, String> env = Map.of("FAULT_ERROR_RATE", "0.3");
    Map<String, Integer> hits = boundaryHits(env);
    AtomicInteger crashes = new AtomicInteger();
    int runs = 0;
    for (String boundary : BOUNDARIES) {
      assertThat(hits.getOrDefault(boundary, 0)).as(boundary + " is reached").isGreaterThan(5);
      for (int occurrence = 1; occurrence <= hits.get(boundary); occurrence++) {
        runs++;
        SimWorld[] world = new SimWorld[1];
        Rollout end = runWithCrash(boundary, occurrence, env, world, crashes);
        String label = boundary + " #" + occurrence;
        assertThat(end.state()).as(label).isEqualTo(RolloutState.ROLLED_BACK);
        assertThat(world[0].cloudRun.currentTraffic())
            .as(label)
            .containsOnlyKeys(end.stableRevision());
        // initial split, 5% shift, rollback: no shift or rollback was applied twice
        assertThat(world[0].cloudRun.splitChanges()).as(label).isEqualTo(3);
        assertThat(((InMemoryRolloutStore) world[0].store).lockCount()).as(label).isZero();
        assertUniqueDecisionSeqs(world[0], end.id(), label);
      }
    }
    assertThat(crashes.get()).as("every run really crashed once").isEqualTo(runs);
  }

  @Test
  void restartingTheControllerMidRolloutResumesFromDurableState() {
    SimWorld w = new SimWorld(SimWorld.Options.defaults(9));
    Rollout r = w.start("img:2", Map.of());
    w.run(Duration.ofMinutes(12));
    Rollout before = w.rollout(r.id());
    assertThat(before.state().isTerminal()).isFalse();

    w.restartController(RolloutService.NO_CHECKPOINTS); // all process memory is gone
    w.run(LONG);
    assertThat(w.rollout(r.id()).state()).isEqualTo(RolloutState.COMPLETED);
    assertThat(w.cloudRun.splitChanges()).isEqualTo(5);
  }

  private static void assertUniqueDecisionSeqs(SimWorld w, String id, String label) {
    Set<Object> seen = new HashSet<>();
    for (Map<String, Object> d : w.store.listDecisions(id)) {
      assertThat(seen.add(d.get("seq")))
          .as(label + ": decision seq %s stored twice", d.get("seq"))
          .isTrue();
    }
  }
}
