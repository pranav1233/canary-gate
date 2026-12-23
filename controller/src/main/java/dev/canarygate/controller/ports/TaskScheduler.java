package dev.canarygate.controller.ports;

import java.time.Instant;

/**
 * Schedules a wake-up for a rollout. The only clock in the system.
 *
 * <p>A task is just {@code (rolloutId, seq)}: delivery is at-least-once, so the handler decides
 * whether the task still matters by comparing {@code seq} with the stored value. The name is {@code
 * {rolloutId}-{seq}-{origin}}; creating a name twice is harmless and must not throw.
 */
public interface TaskScheduler {

  void enqueue(String rolloutId, long seq, String origin, Instant runAt);
}
