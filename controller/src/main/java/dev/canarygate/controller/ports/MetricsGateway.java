package dev.canarygate.controller.ports;

import dev.canarygate.controller.decision.MetricsSnapshot;
import java.time.Instant;

/** Reads request counts and latency distributions per revision from Cloud Monitoring. */
public interface MetricsGateway {

  /** Metrics could not be read. The caller treats this as "unknown", never as "healthy". */
  class MetricsUnavailableException extends RuntimeException {
    public MetricsUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }

    public MetricsUnavailableException(String message) {
      super(message);
    }
  }

  /**
   * Canary and stable over exactly the same window {@code [start, end)}.
   *
   * @throws MetricsUnavailableException on any failure to read or interpret the data
   */
  MetricsSnapshot read(
      String service, String canaryRevision, String stableRevision, Instant start, Instant end);
}
