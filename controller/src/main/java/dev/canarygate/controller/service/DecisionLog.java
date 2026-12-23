package dev.canarygate.controller.service;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;

/** Sink for the one-line record of every evaluation, with the numbers that produced it. */
public interface DecisionLog {

  /**
   * @param rollout the rollout as it was when the decision was made
   */
  void record(Rollout rollout, Decision decision);
}
