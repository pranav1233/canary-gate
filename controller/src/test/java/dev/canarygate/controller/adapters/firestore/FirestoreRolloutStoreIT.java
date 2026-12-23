package dev.canarygate.controller.adapters.firestore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.cloud.firestore.Firestore;
import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.decision.Reason;
import dev.canarygate.controller.decision.Verdict;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutConfig;
import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.domain.RolloutState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The store contract, against the real Firestore emulator. */
@Timeout(120)
class FirestoreRolloutStoreIT {

  static Firestore db;
  FirestoreRolloutStore store;

  @BeforeAll
  static void connect() {
    db = EmulatorSupport.client();
  }

  @AfterAll
  static void close() throws Exception {
    db.close();
  }

  @BeforeEach
  void freshCollections() {
    // unique collection names isolate each test from the others
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    store = new FirestoreRolloutStore(db, "rollouts_" + suffix, "locks_" + suffix);
  }

  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  static Rollout rollout(String id, String service) {
    return Rollout.start(
        id,
        service,
        "demo-target-stable-0001",
        id + "-canary",
        "img:2",
        Map.of("FAULT_ERROR_RATE", "0.05"),
        RolloutConfig.defaults(),
        T0);
  }

  static Decision decision() {
    return new Decision(
        Verdict.WAIT,
        Reason.INSUFFICIENT_SAMPLE,
        T0,
        T0.plusSeconds(60),
        null,
        null,
        null,
        null,
        0,
        61,
        1200,
        false,
        "not enough data yet");
  }

  @Test
  void aStoredRolloutReadsBackIdentically() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    assertThat(store.get("r-1")).contains(r);
    assertThat(store.get("r-missing")).isEmpty();
  }

  @Test
  void aSecondActiveRolloutForTheSameServiceIsRefused() {
    store.create(rollout("r-1", "svc"));
    assertThatThrownBy(() -> store.create(rollout("r-2", "svc")))
        .isInstanceOf(RolloutException.Conflict.class);
    assertThat(store.get("r-2")).as("nothing was written by the refused create").isEmpty();
    store.create(rollout("r-3", "other-service"));
  }

  @Test
  void compareAndSetWritesOnlyWhenSeqMatches() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    Rollout next = r.toBuilder().seq(r.seq() + 1).state(RolloutState.SHIFTING).build();

    assertThat(store.compareAndSet(r, next, null)).isTrue();
    assertThat(store.get("r-1")).contains(next);

    // the same expected seq again: somebody else already advanced it
    Rollout other = r.toBuilder().seq(r.seq() + 1).paused(true).build();
    assertThat(store.compareAndSet(r, other, null)).isFalse();
    assertThat(store.get("r-1")).contains(next);
  }

  @Test
  void aDecisionIsStoredWithTheWriteAndOnlyWithIt() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    Rollout next = r.toBuilder().seq(2).build();
    assertThat(store.compareAndSet(r, next, decision())).isTrue();
    // a losing writer's decision must not be stored
    assertThat(store.compareAndSet(r, r.toBuilder().seq(2).build(), decision())).isFalse();

    List<Map<String, Object>> decisions = store.listDecisions("r-1");
    assertThat(decisions).hasSize(1);
    assertThat(decisions.get(0)).containsEntry("verdict", "WAIT").containsEntry("seq", 1L);
    assertThat(decisions.get(0)).containsEntry("reason", "INSUFFICIENT_SAMPLE");
  }

  @Test
  void decisionsComeBackInEvaluationOrder() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    Rollout cur = r;
    for (int i = 0; i < 12; i++) {
      Rollout next = cur.toBuilder().seq(cur.seq() + 1).build();
      assertThat(store.compareAndSet(cur, next, decision())).isTrue();
      cur = next;
    }
    List<Long> seqs = store.listDecisions("r-1").stream().map(d -> (Long) d.get("seq")).toList();
    assertThat(seqs).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L);
  }

  @Test
  void aTerminalWriteReleasesTheServiceLockInTheSameStep() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    Rollout done =
        r.toBuilder()
            .seq(2)
            .state(RolloutState.ROLLED_BACK)
            .finishedAt(T0.plusSeconds(600))
            .finishReason("HARD_LIMIT_ERROR_RATE")
            .build();
    assertThat(store.compareAndSet(r, done, null)).isTrue();

    assertThat(store.listActive()).isEmpty();
    store.create(rollout("r-2", "svc")); // the service is free again
    assertThat(store.listActive()).extracting(Rollout::id).containsExactly("r-2");
  }

  @Test
  void aNonTerminalWriteKeepsTheLock() {
    Rollout r = rollout("r-1", "svc");
    store.create(r);
    assertThat(store.compareAndSet(r, r.toBuilder().seq(2).build(), null)).isTrue();
    assertThatThrownBy(() -> store.create(rollout("r-2", "svc")))
        .isInstanceOf(RolloutException.Conflict.class);
  }

  @Test
  void listsActiveAndRecent() {
    Rollout a = rollout("r-a", "svc-a");
    Rollout b =
        Rollout.start(
            "r-b",
            "svc-b",
            "s",
            "c",
            "img",
            Map.of(),
            RolloutConfig.defaults(),
            T0.plusSeconds(60));
    Rollout c =
        Rollout.start(
            "r-c",
            "svc-c",
            "s",
            "c",
            "img",
            Map.of(),
            RolloutConfig.defaults(),
            T0.plusSeconds(120));
    store.create(a);
    store.create(b);
    store.create(c);
    store.compareAndSet(
        c,
        c.toBuilder()
            .seq(2)
            .state(RolloutState.COMPLETED)
            .finishedAt(T0.plusSeconds(500))
            .finishReason("PROMOTED")
            .build(),
        null);

    assertThat(store.listActive()).extracting(Rollout::id).containsExactlyInAnyOrder("r-a", "r-b");
    assertThat(store.listRecent(10)).extracting(Rollout::id).containsExactly("r-c", "r-b", "r-a");
    assertThat(store.listRecent(2)).extracting(Rollout::id).containsExactly("r-c", "r-b");
  }

  @Test
  void ofManyConcurrentWritersExactlyOneWinsTheCompareAndSet() throws Exception {
    Rollout r = rollout("r-1", "svc");
    store.create(r);

    int writers = 12;
    ExecutorService pool = Executors.newFixedThreadPool(writers);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Boolean>> results = new ArrayList<>();
    for (int i = 0; i < writers; i++) {
      Rollout mine = r.toBuilder().seq(2).metricFailures(i).build();
      results.add(
          pool.submit(() -> {
            go.await();
            try {
              return store.compareAndSet(r, mine, null);
            } catch (RuntimeException contention) {
              // a transaction that Firestore aborted under contention did not write either
              return false;
            }
          }));
    }
    go.countDown();
    int winners = 0;
    for (Future<Boolean> f : results) {
      if (f.get()) {
        winners++;
      }
    }
    pool.shutdown();
    assertThat(winners).isEqualTo(1);
    assertThat(store.get("r-1").orElseThrow().seq()).isEqualTo(2);
  }

  @Test
  void ofManyConcurrentCreatesForOneServiceExactlyOneSucceeds() throws Exception {
    int writers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(writers);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Boolean>> results = new ArrayList<>();
    for (int i = 0; i < writers; i++) {
      String id = "r-" + i;
      results.add(
          pool.submit(() -> {
            go.await();
            try {
              store.create(rollout(id, "svc"));
              return true;
            } catch (RuntimeException refused) {
              return false;
            }
          }));
    }
    go.countDown();
    int created = 0;
    for (Future<Boolean> f : results) {
      if (f.get()) {
        created++;
      }
    }
    pool.shutdown();
    assertThat(created).isEqualTo(1);
    assertThat(store.listActive()).hasSize(1);
  }
}
