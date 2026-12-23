package dev.canarygate.controller.domain;

/** The phases of a rollout. See docs/design.md section 4 for the transition table. */
public enum RolloutState {
  /** Creating the canary revision at 0% traffic and waiting for it to become Ready. */
  DEPLOYING,
  /** Applying the traffic split for the current step. */
  SHIFTING,
  /** Split applied; evaluating canary against stable until a verdict is reached. */
  OBSERVING,
  /** Restoring 100% traffic to the stable revision. */
  ROLLING_BACK,
  /** Terminal: the canary serves 100% of traffic. */
  COMPLETED,
  /** Terminal: the stable revision serves 100% of traffic again. */
  ROLLED_BACK;

  public boolean isTerminal() {
    return this == COMPLETED || this == ROLLED_BACK;
  }
}
