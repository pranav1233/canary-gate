package dev.canarygate.target;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Fault settings for one revision. They come from environment variables (FAULT_ERROR_RATE,
 * FAULT_LATENCY_MS, FAULT_LATENCY_JITTER_MS, FAULT_SEED), so a "bad release" is simply a new Cloud
 * Run revision deployed with different values.
 *
 * @param errorRate probability in [0, 1] that an /api request fails with HTTP 500
 * @param latencyMs fixed delay added to every /api request
 * @param latencyJitterMs extra uniformly random delay in [0, jitter] added on top
 * @param seed when present, makes the random decisions reproducible (used by tests and evaluation)
 */
@ConfigurationProperties(prefix = "fault")
public record FaultProperties(double errorRate, long latencyMs, long latencyJitterMs, Long seed) {

  public FaultProperties {
    if (errorRate < 0.0 || errorRate > 1.0) {
      throw new IllegalArgumentException("fault.error-rate must be within [0, 1]: " + errorRate);
    }
    if (latencyMs < 0 || latencyJitterMs < 0) {
      throw new IllegalArgumentException("fault latency values must not be negative");
    }
  }

  public static FaultProperties none() {
    return new FaultProperties(0.0, 0, 0, null);
  }
}
