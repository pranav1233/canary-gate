package dev.canarygate.controller.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One rollout. Immutable: every transition produces a new value that is written with a
 * compare-and-set on {@link #seq()}. The record is exactly what is persisted (see {@link #toMap}).
 *
 * @param seq concurrency token. Incremented on every write; tasks carry the value they expect.
 * @param paused when true, nothing that increases canary exposure may happen
 * @param stepIndex index into {@code config.steps()} of the current (or next) traffic step
 * @param stepStartedAt when the current step's split was applied (null before the first shift)
 * @param stateEnteredAt when the current state was entered (drives per-state deadlines)
 * @param nextWakeAt when the task for the current {@code seq} is due (null when terminal)
 * @param metricFailures consecutive failed metric reads
 * @param deadline the rollout is rolled back if still active after this instant
 * @param rollbackCause why the rollout is rolling back or was rolled back
 */
public record Rollout(
    String id,
    String service,
    RolloutState state,
    long seq,
    boolean paused,
    String stableRevision,
    String canaryRevision,
    String image,
    Map<String, String> env,
    RolloutConfig config,
    int stepIndex,
    Instant stepStartedAt,
    Instant stateEnteredAt,
    Instant nextWakeAt,
    int metricFailures,
    Instant deadline,
    String rollbackCause,
    Instant createdAt,
    Instant updatedAt,
    Instant finishedAt,
    String finishReason) {

  public Rollout {
    env = Map.copyOf(env);
  }

  public int currentPercent() {
    return config.steps().get(stepIndex);
  }

  public boolean isLastStep() {
    return stepIndex == config.steps().size() - 1;
  }

  public Builder toBuilder() {
    return new Builder(this);
  }

  /** Builds a brand-new rollout in DEPLOYING with seq 1. */
  public static Rollout start(
      String id,
      String service,
      String stableRevision,
      String canaryRevision,
      String image,
      Map<String, String> env,
      RolloutConfig config,
      Instant now) {
    return new Rollout(
        id,
        service,
        RolloutState.DEPLOYING,
        1L,
        false,
        stableRevision,
        canaryRevision,
        image,
        env,
        config,
        0,
        null,
        now,
        now,
        0,
        now.plusSeconds(config.rolloutDeadlineSeconds()),
        null,
        now,
        now,
        null,
        null);
  }

  /** JSON-friendly view, also the persisted form. Instants are ISO-8601 strings. */
  public Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", id);
    m.put("service", service);
    m.put("state", state.name());
    m.put("seq", seq);
    m.put("paused", paused);
    m.put("stableRevision", stableRevision);
    m.put("canaryRevision", canaryRevision);
    m.put("image", image);
    m.put("env", new LinkedHashMap<>(env));
    m.put("currentPercent", currentPercent());
    m.put("stepIndex", stepIndex);
    m.put("stepStartedAt", iso(stepStartedAt));
    m.put("stateEnteredAt", iso(stateEnteredAt));
    m.put("nextWakeAt", iso(nextWakeAt));
    m.put("metricFailures", metricFailures);
    m.put("deadline", iso(deadline));
    m.put("rollbackCause", rollbackCause);
    m.put("createdAt", iso(createdAt));
    m.put("updatedAt", iso(updatedAt));
    m.put("finishedAt", iso(finishedAt));
    m.put("finishReason", finishReason);
    m.put("active", !state.isTerminal());
    m.put("config", config.toMap());
    return m;
  }

  @SuppressWarnings("unchecked")
  public static Rollout fromMap(Map<String, Object> m) {
    Map<String, String> env = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : ((Map<String, Object>) m.get("env")).entrySet()) {
      env.put(e.getKey(), String.valueOf(e.getValue()));
    }
    return new Rollout(
        (String) m.get("id"),
        (String) m.get("service"),
        RolloutState.valueOf((String) m.get("state")),
        ((Number) m.get("seq")).longValue(),
        Boolean.TRUE.equals(m.get("paused")),
        (String) m.get("stableRevision"),
        (String) m.get("canaryRevision"),
        (String) m.get("image"),
        env,
        RolloutConfig.fromMap((Map<String, Object>) m.get("config")),
        ((Number) m.get("stepIndex")).intValue(),
        parse(m.get("stepStartedAt")),
        parse(m.get("stateEnteredAt")),
        parse(m.get("nextWakeAt")),
        ((Number) m.get("metricFailures")).intValue(),
        parse(m.get("deadline")),
        (String) m.get("rollbackCause"),
        parse(m.get("createdAt")),
        parse(m.get("updatedAt")),
        parse(m.get("finishedAt")),
        (String) m.get("finishReason"));
  }

  static String iso(Instant t) {
    return t == null ? null : t.toString();
  }

  static Instant parse(Object o) {
    return o == null ? null : Instant.parse((String) o);
  }

  /** Mutable copy used only inside {@link StateMachine}. */
  public static final class Builder {
    private final Rollout base;
    private RolloutState state;
    private long seq;
    private boolean paused;
    private int stepIndex;
    private Instant stepStartedAt;
    private Instant stateEnteredAt;
    private Instant nextWakeAt;
    private int metricFailures;
    private String rollbackCause;
    private Instant updatedAt;
    private Instant finishedAt;
    private String finishReason;

    private Builder(Rollout r) {
      this.base = r;
      this.state = r.state;
      this.seq = r.seq;
      this.paused = r.paused;
      this.stepIndex = r.stepIndex;
      this.stepStartedAt = r.stepStartedAt;
      this.stateEnteredAt = r.stateEnteredAt;
      this.nextWakeAt = r.nextWakeAt;
      this.metricFailures = r.metricFailures;
      this.rollbackCause = r.rollbackCause;
      this.updatedAt = r.updatedAt;
      this.finishedAt = r.finishedAt;
      this.finishReason = r.finishReason;
    }

    public Builder state(RolloutState v) {
      this.state = v;
      return this;
    }

    public Builder seq(long v) {
      this.seq = v;
      return this;
    }

    public Builder paused(boolean v) {
      this.paused = v;
      return this;
    }

    public Builder stepIndex(int v) {
      this.stepIndex = v;
      return this;
    }

    public Builder stepStartedAt(Instant v) {
      this.stepStartedAt = v;
      return this;
    }

    public Builder stateEnteredAt(Instant v) {
      this.stateEnteredAt = v;
      return this;
    }

    public Builder nextWakeAt(Instant v) {
      this.nextWakeAt = v;
      return this;
    }

    public Builder metricFailures(int v) {
      this.metricFailures = v;
      return this;
    }

    public Builder rollbackCause(String v) {
      this.rollbackCause = v;
      return this;
    }

    public Builder updatedAt(Instant v) {
      this.updatedAt = v;
      return this;
    }

    public Builder finishedAt(Instant v) {
      this.finishedAt = v;
      return this;
    }

    public Builder finishReason(String v) {
      this.finishReason = v;
      return this;
    }

    public Rollout build() {
      return new Rollout(
          base.id,
          base.service,
          state,
          seq,
          paused,
          base.stableRevision,
          base.canaryRevision,
          base.image,
          base.env,
          base.config,
          stepIndex,
          stepStartedAt,
          stateEnteredAt,
          nextWakeAt,
          metricFailures,
          base.deadline,
          rollbackCause,
          base.createdAt,
          updatedAt,
          finishedAt,
          finishReason);
    }
  }
}
