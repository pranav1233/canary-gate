package dev.canarygate.controller.decision;

import java.util.LinkedHashMap;
import java.util.Map;

/** Outcome of one statistical comparison, with the numbers that produced it. */
public record TestResult(Status status, Map<String, Object> numbers) {

  /** REGRESSED: confidently worse than the margin. OK: confidently within it. */
  public enum Status {
    OK,
    UNCERTAIN,
    REGRESSED
  }

  public TestResult {
    numbers = new LinkedHashMap<>(numbers);
  }

  Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>(numbers);
    m.put("status", status.name());
    return m;
  }
}
