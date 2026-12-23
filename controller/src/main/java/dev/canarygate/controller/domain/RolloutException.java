package dev.canarygate.controller.domain;

/** Domain errors that map to HTTP statuses at the API edge. */
public class RolloutException extends RuntimeException {

  /** The request conflicts with current state (maps to 409). */
  public static class Conflict extends RolloutException {
    public Conflict(String message) {
      super(message);
    }
  }

  /** The rollout does not exist (maps to 404). */
  public static class NotFound extends RolloutException {
    public NotFound(String message) {
      super(message);
    }
  }

  /** The request is malformed or violates a rule (maps to 400). */
  public static class Invalid extends RolloutException {
    public Invalid(String message) {
      super(message);
    }
  }

  /**
   * The state machine rejected an event for the current state. A programming error if it escapes.
   */
  public static class IllegalTransition extends RolloutException {
    public IllegalTransition(String message) {
      super(message);
    }
  }

  protected RolloutException(String message) {
    super(message);
  }
}
