package dev.canarygate.loadgen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** One release to roll out: a kind of fault (or none) expressed as environment for the target. */
public record Scenario(int index, String name, Kind kind, Map<String, String> env) {

  /** What the release is supposed to be. */
  public enum Kind {
    /** No fault. A rollback is a mistake. */
    HEALTHY(false),
    /** 25 percentage points more errors: above the hard ceiling. */
    HARD_LIMIT(true),
    /** Clearly bad, but below the hard ceilings: needs the statistical test. */
    STATISTICAL(true),
    /** Barely above the margin: expected to be the hardest to catch. */
    SUBTLE(true);

    private final boolean bad;

    Kind(boolean bad) {
      this.bad = bad;
    }

    public boolean bad() {
      return bad;
    }
  }

  /** How many of each kind to run. */
  public record Counts(int healthy, int hardLimit, int statistical, int subtle) {
    public int total() {
      return healthy + hardLimit + statistical + subtle;
    }
  }

  /**
   * The fault knobs of the demo target, always set explicitly so no state leaks between releases.
   */
  static Map<String, String> faults(String errorRate, String latencyMs) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("FAULT_ERROR_RATE", errorRate);
    env.put("FAULT_LATENCY_MS", latencyMs);
    return env;
  }

  /** A shuffled, reproducible plan: the same seed always gives the same order. */
  public static List<Scenario> plan(Counts counts, long seed) {
    List<Scenario> all = new ArrayList<>();
    for (int i = 0; i < counts.healthy(); i++) {
      all.add(new Scenario(0, "healthy", Kind.HEALTHY, faults("0", "0")));
    }
    for (int i = 0; i < counts.hardLimit(); i++) {
      all.add(new Scenario(0, "errors +25pp", Kind.HARD_LIMIT, faults("0.25", "0")));
    }
    for (int i = 0; i < counts.statistical(); i++) {
      all.add(
          i % 2 == 0
              ? new Scenario(0, "errors +6pp", Kind.STATISTICAL, faults("0.06", "0"))
              : new Scenario(0, "latency +200ms", Kind.STATISTICAL, faults("0", "200")));
    }
    for (int i = 0; i < counts.subtle(); i++) {
      all.add(
          i % 2 == 0
              ? new Scenario(0, "errors +3pp", Kind.SUBTLE, faults("0.03", "0"))
              : new Scenario(0, "latency +60ms", Kind.SUBTLE, faults("0", "60")));
    }
    Collections.shuffle(all, new Random(seed));
    List<Scenario> numbered = new ArrayList<>();
    for (int i = 0; i < all.size(); i++) {
      Scenario s = all.get(i);
      numbered.add(new Scenario(i + 1, s.name(), s.kind(), s.env()));
    }
    return numbered;
  }
}
