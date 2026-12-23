package dev.canarygate.controller.ports;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Durable rollout state. The only place state lives; the controller process holds none. */
public interface RolloutStore {

  Optional<Rollout> get(String id);

  /**
   * Stores a new rollout and takes the per-service lock in one atomic step.
   *
   * @throws dev.canarygate.controller.domain.RolloutException.Conflict if a rollout is already
   *     active for the service
   */
  void create(Rollout rollout);

  /**
   * Optimistic write: stores {@code next} only if the stored {@code seq} equals {@code
   * expected.seq()}. A decision, when present, is stored in the same atomic step under its own
   * {@code seq}. A terminal {@code next} releases the per-service lock in that same step.
   *
   * @return false if another writer got there first (nothing was written)
   */
  boolean compareAndSet(Rollout expected, Rollout next, Decision decision);

  /** Rollouts that are not in a terminal state. At most one per service. */
  List<Rollout> listActive();

  /** Most recently created first. */
  List<Rollout> listRecent(int limit);

  /** Stored decisions for a rollout in evaluation order, as JSON-friendly maps. */
  List<Map<String, Object>> listDecisions(String rolloutId);
}
