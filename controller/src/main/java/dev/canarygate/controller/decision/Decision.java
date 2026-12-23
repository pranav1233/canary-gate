package dev.canarygate.controller.decision;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The result of one evaluation, with every number that produced it. Logged as one JSON line and
 * stored under {@code rollouts/{id}/decisions/{seq}}.
 *
 * @param canary null when the metrics could not be read
 * @param errorTest null when the sample-size gate stopped the evaluation before statistics ran
 * @param metricFailures consecutive failed metric reads including this evaluation
 */
public record Decision(
    Verdict verdict,
    Reason reason,
    Instant windowStart,
    Instant windowEnd,
    WindowStats canary,
    WindowStats stable,
    TestResult errorTest,
    TestResult latencyTest,
    int metricFailures,
    long stepElapsedSeconds,
    long stepTimeoutSeconds,
    boolean paused,
    String detail) {

  public Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("verdict", verdict.name());
    m.put("reason", reason.name());
    Map<String, Object> window = new LinkedHashMap<>();
    window.put("start", windowStart == null ? null : windowStart.toString());
    window.put("end", windowEnd == null ? null : windowEnd.toString());
    m.put("window", window);
    m.put("canary", canary == null ? null : canary.toMap());
    m.put("stable", stable == null ? null : stable.toMap());
    m.put("errorTest", errorTest == null ? null : errorTest.toMap());
    m.put("latencyTest", latencyTest == null ? null : latencyTest.toMap());
    m.put("metricFailures", metricFailures);
    m.put("stepElapsedSeconds", stepElapsedSeconds);
    m.put("stepTimeoutSeconds", stepTimeoutSeconds);
    m.put("paused", paused);
    m.put("detail", detail);
    return m;
  }
}
