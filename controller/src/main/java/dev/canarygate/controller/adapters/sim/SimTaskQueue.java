package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.ports.TaskScheduler;
import dev.canarygate.controller.service.RolloutService.HandleResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * A stand-in for Cloud Tasks that reproduces the behaviour the controller must survive:
 * at-least-once delivery (duplicates and late copies), retry with backoff on non-2xx, and
 * de-duplication by name.
 *
 * <p>Test and local-run infrastructure only. It is the one place a "timer" exists, and it is driven
 * by an explicit loop on a {@link ManualClock}; production code uses Cloud Tasks.
 */
public class SimTaskQueue implements TaskScheduler {

  /** A queued delivery. */
  public record Task(String name, String rolloutId, long seq, Instant runAt, long order) {}

  private final PriorityQueue<Task> queue =
      new PriorityQueue<>((a, b) -> {
        int c = a.runAt().compareTo(b.runAt());
        return c != 0 ? c : Long.compare(a.order(), b.order());
      });
  private final Set<String> names = new HashSet<>();
  private final List<Task> delivered = new ArrayList<>();
  private final Random random;
  private final double duplicateProbability;
  private final double lateCopyProbability;
  private long order;
  private int deliveries;
  private int duplicatesInjected;
  private int lateCopiesInjected;
  private int retries;

  public SimTaskQueue(long seed, double duplicateProbability, double lateCopyProbability) {
    this.random = new Random(seed);
    this.duplicateProbability = duplicateProbability;
    this.lateCopyProbability = lateCopyProbability;
  }

  public SimTaskQueue() {
    this(0, 0.0, 0.0);
  }

  @Override
  public synchronized void enqueue(String rolloutId, long seq, String origin, Instant runAt) {
    String name = rolloutId + "-" + seq + "-" + origin;
    if (!names.add(name)) {
      return; // ALREADY_EXISTS is swallowed, exactly like the Cloud Tasks adapter
    }
    queue.add(new Task(name, rolloutId, seq, runAt, order++));
  }

  /**
   * Delivers tasks in time order, advancing the clock to each task's due time, until the queue is
   * empty or the next task is after {@code stopAt}.
   */
  public void runUntilIdle(
      ManualClock clock, Instant stopAt, BiFunction<String, Long, HandleResult> handler) {
    while (true) {
      Task task;
      synchronized (this) {
        task = queue.peek();
        if (task == null || task.runAt().isAfter(stopAt)) {
          return;
        }
        queue.poll();
      }
      clock.advanceTo(task.runAt());
      deliver(clock, task, handler);
    }
  }

  private void deliver(
      ManualClock clock, Task task, BiFunction<String, Long, HandleResult> handler) {
    HandleResult result;
    try {
      result = handler.apply(task.rolloutId(), task.seq());
    } catch (RuntimeException e) {
      result = HandleResult.RETRY; // a thrown error is an HTTP 5xx
    }
    synchronized (this) {
      deliveries++;
      delivered.add(task);
      if (result == HandleResult.RETRY) {
        retries++;
        queue.add(
            new Task(
                task.name(),
                task.rolloutId(),
                task.seq(),
                clock.instant().plusSeconds(10),
                order++));
        return;
      }
      if (random.nextDouble() < duplicateProbability) {
        duplicatesInjected++;
        queue.add(new Task(task.name(), task.rolloutId(), task.seq(), clock.instant(), order++));
      }
      if (!delivered.isEmpty() && random.nextDouble() < lateCopyProbability) {
        // A very late redelivery of an older task, as Cloud Tasks may do.
        Task old = delivered.get(random.nextInt(delivered.size()));
        lateCopiesInjected++;
        queue.add(
            new Task(
                old.name(),
                old.rolloutId(),
                old.seq(),
                clock.instant().plusSeconds(1 + random.nextInt(600)),
                order++));
      }
    }
  }

  /** Test helper: loses every queued task, as if the queue had been purged. */
  public synchronized void dropAll() {
    queue.clear();
  }

  public synchronized int pending() {
    return queue.size();
  }

  public synchronized boolean isIdle() {
    return queue.isEmpty();
  }

  public synchronized Instant nextRunAt() {
    Task t = queue.peek();
    return t == null ? null : t.runAt();
  }

  public synchronized int deliveries() {
    return deliveries;
  }

  public synchronized int duplicatesInjected() {
    return duplicatesInjected;
  }

  public synchronized int lateCopiesInjected() {
    return lateCopiesInjected;
  }

  public synchronized int retries() {
    return retries;
  }

  /** Test helper: forgets which names exist, as if the dedupe window had passed. */
  public synchronized void clearNames() {
    names.clear();
  }
}
