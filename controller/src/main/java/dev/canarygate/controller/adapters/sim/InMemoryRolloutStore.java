package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.ports.RolloutStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Thread-safe in-memory store with the same compare-and-set and lock semantics as Firestore. */
public class InMemoryRolloutStore implements RolloutStore {

  private final Map<String, Rollout> rollouts = new LinkedHashMap<>();
  private final Map<String, List<Map<String, Object>>> decisions = new LinkedHashMap<>();
  private final Map<String, String> locks = new LinkedHashMap<>();

  @Override
  public synchronized Optional<Rollout> get(String id) {
    return Optional.ofNullable(rollouts.get(id));
  }

  @Override
  public synchronized void create(Rollout rollout) {
    String holder = locks.get(rollout.service());
    if (holder != null) {
      throw new RolloutException.Conflict(
          "service " + rollout.service() + " already has an active rollout: " + holder);
    }
    locks.put(rollout.service(), rollout.id());
    rollouts.put(rollout.id(), rollout);
  }

  @Override
  public synchronized boolean compareAndSet(Rollout expected, Rollout next, Decision decision) {
    Rollout stored = rollouts.get(expected.id());
    if (stored == null || stored.seq() != expected.seq()) {
      return false;
    }
    rollouts.put(next.id(), next);
    if (decision != null) {
      Map<String, Object> doc = new LinkedHashMap<>(decision.toMap());
      doc.put("seq", expected.seq());
      decisions.computeIfAbsent(next.id(), k -> new ArrayList<>()).add(doc);
    }
    if (next.state().isTerminal()) {
      locks.remove(next.service(), next.id());
    }
    return true;
  }

  @Override
  public synchronized List<Rollout> listActive() {
    return rollouts.values().stream().filter(r -> !r.state().isTerminal()).toList();
  }

  @Override
  public synchronized List<Rollout> listRecent(int limit) {
    return rollouts.values().stream()
        .sorted(Comparator.comparing(Rollout::createdAt).reversed())
        .limit(limit)
        .toList();
  }

  @Override
  public synchronized List<Map<String, Object>> listDecisions(String rolloutId) {
    return List.copyOf(decisions.getOrDefault(rolloutId, List.of()));
  }

  /** Test helper: the number of currently held locks. */
  public synchronized int lockCount() {
    return locks.size();
  }
}
