package dev.canarygate.controller.adapters.sim;

import dev.canarygate.controller.service.RolloutService;
import java.time.Duration;
import java.time.Instant;

/**
 * Runs the simulated world for the {@code local} profile: a daemon thread that moves the virtual
 * clock forward faster than real time and delivers due tasks to the service.
 *
 * <p>This is the one place besides tests where a thread sleeps. It stands in for Cloud Tasks and is
 * never part of the {@code gcp} profile.
 */
public final class LocalSimDriver implements AutoCloseable {

  private static final long TICK_MILLIS = 50;

  private final ManualClock clock;
  private final SimTaskQueue queue;
  private final RolloutService service;
  private final double speed;
  private volatile boolean running;
  private Thread thread;

  public LocalSimDriver(
      ManualClock clock, SimTaskQueue queue, RolloutService service, double speed) {
    this.clock = clock;
    this.queue = queue;
    this.service = service;
    this.speed = speed;
  }

  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    thread = Thread.ofPlatform().daemon().name("local-sim-driver").start(this::loop);
  }

  private void loop() {
    while (running) {
      try {
        Thread.sleep(TICK_MILLIS);
        Instant stopAt = clock.instant().plus(Duration.ofMillis(Math.round(speed * TICK_MILLIS)));
        queue.runUntilIdle(clock, stopAt, service::handle);
        clock.advanceTo(stopAt);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Override
  public synchronized void close() {
    running = false;
    if (thread != null) {
      thread.interrupt();
    }
  }
}
