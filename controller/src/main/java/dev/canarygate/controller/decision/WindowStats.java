package dev.canarygate.controller.decision;

import java.util.LinkedHashMap;
import java.util.Map;

/** What one revision did during the evaluation window. */
public record WindowStats(String revision, long requests, long errors, Histogram latency) {

  public double errorRate() {
    return requests == 0 ? 0.0 : (double) errors / requests;
  }

  public double p95Ms() {
    return latency.percentile(0.95);
  }

  Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("revision", revision);
    m.put("n", requests);
    m.put("errors", errors);
    m.put("p95Ms", round(p95Ms()));
    return m;
  }

  static double round(double v) {
    return Double.isNaN(v) ? Double.NaN : Math.round(v * 1000.0) / 1000.0;
  }
}
