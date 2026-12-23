package dev.canarygate.controller.service;

import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes each decision as a single JSON line on the {@code decision} logger. The logback config
 * emits that logger's message unadorned, so Cloud Logging parses the line as a structured entry.
 */
public final class Slf4jDecisionLog implements DecisionLog {

  private static final Logger LOG = LoggerFactory.getLogger("decision");

  @Override
  public void record(Rollout rollout, Decision decision) {
    Map<String, Object> line = new LinkedHashMap<>();
    line.put("severity", decision.verdict().name().equals("ROLLBACK") ? "WARNING" : "INFO");
    line.put("event", "decision");
    line.put("rolloutId", rollout.id());
    line.put("service", rollout.service());
    line.put("seq", rollout.seq());
    line.put("state", rollout.state().name());
    line.put("percent", rollout.currentPercent());
    line.putAll(decision.toMap());
    LOG.info(Json.write(line));
  }
}
