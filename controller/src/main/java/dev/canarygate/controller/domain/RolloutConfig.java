package dev.canarygate.controller.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * All tunable parameters of a rollout. A snapshot is stored with each rollout when it starts, so
 * changing defaults never alters a rollout in flight. Defaults and rationale: design doc 5.5.
 */
public record RolloutConfig(
    List<Integer> steps,
    int settleSeconds,
    int ingestionLagSeconds,
    int freshnessSlackSeconds,
    int minWindowSeconds,
    int maxWindowSeconds,
    int evalIntervalSeconds,
    int minSamples,
    int stepTimeoutSeconds,
    double errorMargin,
    double latencyMarginRel,
    double latencyMarginAbsMs,
    double zRollback,
    double zPromote,
    double hardErrorRate,
    double hardP95Ms,
    int hardMinSamples,
    int maxMetricFailures,
    int deployDeadlineSeconds,
    int shiftDeadlineSeconds,
    int rolloutDeadlineSeconds,
    int pollSeconds,
    int rollbackRetrySeconds,
    int sweepGraceSeconds) {

  public RolloutConfig {
    steps = List.copyOf(steps);
    if (steps.isEmpty()) {
      throw new RolloutException.Invalid("steps must not be empty");
    }
    int previous = 0;
    for (int step : steps) {
      if (step <= previous || step > 100) {
        throw new RolloutException.Invalid("steps must be strictly increasing within (0, 100]");
      }
      previous = step;
    }
    if (steps.get(steps.size() - 1) != 100) {
      throw new RolloutException.Invalid("the last step must be 100");
    }
    if (steps.size() < 2) {
      throw new RolloutException.Invalid("at least one canary step before 100 is required");
    }
    if (settleSeconds < 0) {
      throw new RolloutException.Invalid("settleSeconds must not be negative");
    }
    requirePositive(ingestionLagSeconds, "ingestionLagSeconds");
    requirePositive(freshnessSlackSeconds, "freshnessSlackSeconds");
    requirePositive(deployDeadlineSeconds, "deployDeadlineSeconds");
    requirePositive(shiftDeadlineSeconds, "shiftDeadlineSeconds");
    requirePositive(rolloutDeadlineSeconds, "rolloutDeadlineSeconds");
    requirePositive(pollSeconds, "pollSeconds");
    requirePositive(rollbackRetrySeconds, "rollbackRetrySeconds");
    requirePositive(sweepGraceSeconds, "sweepGraceSeconds");
    requirePositive(hardMinSamples, "hardMinSamples");
    requirePositive(minWindowSeconds, "minWindowSeconds");
    if (maxWindowSeconds < minWindowSeconds) {
      throw new RolloutException.Invalid("maxWindowSeconds must be >= minWindowSeconds");
    }
    requirePositive(evalIntervalSeconds, "evalIntervalSeconds");
    requirePositive(minSamples, "minSamples");
    requirePositive(stepTimeoutSeconds, "stepTimeoutSeconds");
    requirePositive(maxMetricFailures, "maxMetricFailures");
    if (errorMargin <= 0 || errorMargin >= 1) {
      throw new RolloutException.Invalid("errorMargin must be within (0, 1)");
    }
    if (latencyMarginRel <= 0 || latencyMarginAbsMs < 0) {
      throw new RolloutException.Invalid("latency margins must be positive");
    }
    if (zRollback <= 0 || zPromote <= 0) {
      throw new RolloutException.Invalid("z values must be positive");
    }
    if (hardErrorRate <= 0 || hardErrorRate > 1 || hardP95Ms <= 0) {
      throw new RolloutException.Invalid("hard limits must be positive");
    }
  }

  private static void requirePositive(int value, String name) {
    if (value <= 0) {
      throw new RolloutException.Invalid(name + " must be positive");
    }
  }

  /** The documented defaults (design doc 5.5). */
  public static RolloutConfig defaults() {
    return new RolloutConfig(
        List.of(5, 25, 50, 100),
        60,
        300,
        120,
        180,
        900,
        60,
        100,
        1200,
        0.02,
        0.20,
        25.0,
        3.09,
        1.645,
        0.10,
        2000.0,
        50,
        3,
        600,
        300,
        5400,
        15,
        60,
        300);
  }

  /** Returns a copy with the given overrides applied. Unknown keys are rejected. */
  public RolloutConfig withOverrides(Map<String, ?> overrides) {
    if (overrides == null || overrides.isEmpty()) {
      return this;
    }
    Map<String, Object> merged = toMap();
    for (Map.Entry<String, ?> e : overrides.entrySet()) {
      if (!merged.containsKey(e.getKey())) {
        throw new RolloutException.Invalid("unknown config key: " + e.getKey());
      }
      merged.put(e.getKey(), e.getValue());
    }
    return fromMap(merged);
  }

  public Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("steps", new ArrayList<>(steps));
    m.put("settleSeconds", settleSeconds);
    m.put("ingestionLagSeconds", ingestionLagSeconds);
    m.put("freshnessSlackSeconds", freshnessSlackSeconds);
    m.put("minWindowSeconds", minWindowSeconds);
    m.put("maxWindowSeconds", maxWindowSeconds);
    m.put("evalIntervalSeconds", evalIntervalSeconds);
    m.put("minSamples", minSamples);
    m.put("stepTimeoutSeconds", stepTimeoutSeconds);
    m.put("errorMargin", errorMargin);
    m.put("latencyMarginRel", latencyMarginRel);
    m.put("latencyMarginAbsMs", latencyMarginAbsMs);
    m.put("zRollback", zRollback);
    m.put("zPromote", zPromote);
    m.put("hardErrorRate", hardErrorRate);
    m.put("hardP95Ms", hardP95Ms);
    m.put("hardMinSamples", hardMinSamples);
    m.put("maxMetricFailures", maxMetricFailures);
    m.put("deployDeadlineSeconds", deployDeadlineSeconds);
    m.put("shiftDeadlineSeconds", shiftDeadlineSeconds);
    m.put("rolloutDeadlineSeconds", rolloutDeadlineSeconds);
    m.put("pollSeconds", pollSeconds);
    m.put("rollbackRetrySeconds", rollbackRetrySeconds);
    m.put("sweepGraceSeconds", sweepGraceSeconds);
    return m;
  }

  public static RolloutConfig fromMap(Map<String, ?> m) {
    List<Integer> steps = new ArrayList<>();
    for (Object o : (List<?>) m.get("steps")) {
      steps.add(((Number) o).intValue());
    }
    return new RolloutConfig(
        steps,
        i(m, "settleSeconds"),
        i(m, "ingestionLagSeconds"),
        i(m, "freshnessSlackSeconds"),
        i(m, "minWindowSeconds"),
        i(m, "maxWindowSeconds"),
        i(m, "evalIntervalSeconds"),
        i(m, "minSamples"),
        i(m, "stepTimeoutSeconds"),
        d(m, "errorMargin"),
        d(m, "latencyMarginRel"),
        d(m, "latencyMarginAbsMs"),
        d(m, "zRollback"),
        d(m, "zPromote"),
        d(m, "hardErrorRate"),
        d(m, "hardP95Ms"),
        i(m, "hardMinSamples"),
        i(m, "maxMetricFailures"),
        i(m, "deployDeadlineSeconds"),
        i(m, "shiftDeadlineSeconds"),
        i(m, "rolloutDeadlineSeconds"),
        i(m, "pollSeconds"),
        i(m, "rollbackRetrySeconds"),
        i(m, "sweepGraceSeconds"));
  }

  private static int i(Map<String, ?> m, String key) {
    return ((Number) m.get(key)).intValue();
  }

  private static double d(Map<String, ?> m, String key) {
    return ((Number) m.get(key)).doubleValue();
  }
}
