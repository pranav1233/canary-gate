package dev.canarygate.loadgen;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Steady, open-loop traffic: requests are sent on a fixed schedule whether or not earlier ones have
 * finished, so a slow server cannot make the load generator quietly send less (which would hide a
 * latency regression). Each request is recorded with the revision that served it.
 */
public final class LoadRunner implements Traffic {

  /** How to generate load. {@code maxInFlight} protects this machine, not the server. */
  public record Config(
      URI baseUrl,
      double requestsPerSecond,
      int maxInFlight,
      long seed,
      Duration requestTimeout,
      IdTokenSource tokens) {

    public Config {
      if (requestsPerSecond <= 0 || maxInFlight < 1) {
        throw new IllegalArgumentException("rate and maxInFlight must be positive");
      }
    }
  }

  private final Config config;
  private final HttpClient http;
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
  private final AtomicInteger inFlight = new AtomicInteger();
  private volatile boolean running;
  private Thread scheduler;

  public LoadRunner(Config config) {
    this.config = config;
    this.http =
        HttpClient.newBuilder().executor(workers).connectTimeout(Duration.ofSeconds(10)).build();
  }

  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    scheduler = Thread.ofPlatform().name("load-scheduler").start(this::schedule);
  }

  @Override
  public List<Sample> drain() {
    List<Sample> out = new ArrayList<>();
    for (Sample s; (s = samples.poll()) != null; ) {
      out.add(s);
    }
    return out;
  }

  private void schedule() {
    Random random = new Random(config.seed());
    long origin = System.nanoTime();
    long wallOrigin = System.currentTimeMillis();
    long intervalNanos = (long) (1_000_000_000L / config.requestsPerSecond());
    for (long i = 0; running; i++) {
      long dueNanos = origin + i * intervalNanos;
      long wait;
      while ((wait = dueNanos - System.nanoTime()) > 0 && running) {
        LockSupport.parkNanos(Math.min(wait, 5_000_000L));
      }
      if (!running) {
        return;
      }
      long dueMillis = wallOrigin + (dueNanos - origin) / 1_000_000L;
      int kind = random.nextInt(100);
      int orderId = random.nextInt(1_000_000);
      if (inFlight.get() >= config.maxInFlight()) {
        samples.add(new Sample(dueMillis, -1, 0, "", "client_saturated"));
        continue;
      }
      inFlight.incrementAndGet();
      workers.submit(() -> send(dueMillis, kind, orderId));
    }
  }

  private void send(long dueMillis, int kind, int orderId) {
    long began = System.nanoTime();
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder().timeout(config.requestTimeout());
      if (kind < 90) {
        b.uri(config.baseUrl().resolve("/api/orders/ord-" + orderId)).GET();
      } else {
        b.uri(config.baseUrl().resolve("/api/orders"))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"totalCents\":" + (100 + orderId % 9000) + "}"));
      }
      String token = config.tokens().token(config.baseUrl().toString());
      if (token != null) {
        b.header("Authorization", "Bearer " + token);
      }
      HttpResponse<Void> r = http.send(b.build(), HttpResponse.BodyHandlers.discarding());
      long ms = (System.nanoTime() - began) / 1_000_000L;
      samples.add(
          new Sample(
              dueMillis, r.statusCode(), ms, r.headers().firstValue("X-Revision").orElse(""), ""));
    } catch (IOException e) {
      samples.add(new Sample(dueMillis, 0, 0, "", shortReason(e)));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      samples.add(new Sample(dueMillis, 0, 0, "", "interrupted"));
    } finally {
      inFlight.decrementAndGet();
    }
  }

  private static String shortReason(Exception e) {
    String name = e.getClass().getSimpleName();
    return name.isEmpty() ? "io_error" : name;
  }

  @Override
  public void stop() {
    running = false;
    try {
      if (scheduler != null) {
        scheduler.join(5_000);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (inFlight.get() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    stop();
    workers.shutdownNow();
  }
}
