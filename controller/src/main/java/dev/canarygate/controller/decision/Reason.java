package dev.canarygate.controller.decision;

/** Why a verdict was reached. Recorded with every decision. */
public enum Reason {
  /** PROMOTE: both metrics are confidently within the tolerated margin. */
  WITHIN_MARGIN,
  /** WAIT or ROLLBACK: metrics could not be read. */
  METRICS_UNAVAILABLE,
  /** WAIT: the metrics pipeline has not caught up to the window end. */
  METRICS_STALE,
  /** WAIT: the window is shorter than one alignment period. */
  WINDOW_TOO_SHORT,
  /** WAIT: too few requests to judge. */
  INSUFFICIENT_SAMPLE,
  /** WAIT: enough data, but neither confidently better nor worse than the margin. */
  INCONCLUSIVE,
  /** WAIT: would promote, but the rollout is paused. */
  PAUSED,
  /** ROLLBACK: canary error rate is at or above the fixed ceiling. */
  HARD_LIMIT_ERROR_RATE,
  /** ROLLBACK: canary p95 latency is at or above the fixed ceiling. */
  HARD_LIMIT_P95,
  /** ROLLBACK: confident the canary is worse than the margin. */
  STATISTICAL_REGRESSION,
  /** ROLLBACK: the step timed out with too little data. */
  TIMEOUT_INSUFFICIENT_DATA,
  /** ROLLBACK: the step timed out without a conclusive result. */
  TIMEOUT_INCONCLUSIVE
}
