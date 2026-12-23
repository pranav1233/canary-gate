package dev.canarygate.target;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.springframework.stereotype.Component;

/**
 * Decides, per request, how long to delay and whether to fail. Pure apart from its random source.
 */
@Component
public class FaultInjector {

  /** The fault to apply to one request. */
  public record Outcome(long delayMs, boolean fail) {}

  private final FaultProperties properties;
  private final RandomGenerator seeded;

  public FaultInjector(FaultProperties properties) {
    this.properties = properties;
    this.seeded = properties.seed() == null ? null : new Random(properties.seed());
  }

  public Outcome decide() {
    RandomGenerator random = seeded != null ? seeded : ThreadLocalRandom.current();
    long jitter = 0;
    if (properties.latencyJitterMs() > 0) {
      jitter = nextLong(random, properties.latencyJitterMs());
    }
    boolean fail = properties.errorRate() > 0.0 && nextDouble(random) < properties.errorRate();
    return new Outcome(properties.latencyMs() + jitter, fail);
  }

  public FaultProperties properties() {
    return properties;
  }

  // java.util.Random is thread-safe, so the shared seeded generator may be called concurrently.
  private static long nextLong(RandomGenerator random, long boundInclusive) {
    return random.nextLong(boundInclusive + 1);
  }

  private static double nextDouble(RandomGenerator random) {
    return random.nextDouble();
  }
}
