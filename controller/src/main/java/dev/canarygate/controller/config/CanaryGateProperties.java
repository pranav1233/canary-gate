package dev.canarygate.controller.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Deployment settings. Rollout parameters (steps, thresholds) are not here: they are the defaults
 * in {@code RolloutConfig}, overridable per rollout in the start request.
 *
 * @param project Google Cloud project id
 * @param location region of Cloud Run, Cloud Tasks and the services
 * @param services the only Cloud Run services a rollout may target
 */
@ConfigurationProperties(prefix = "canarygate")
public record CanaryGateProperties(
    String project,
    @DefaultValue("us-central1") String location,
    @DefaultValue("demo-target") List<String> services,
    @DefaultValue Tasks tasks,
    @DefaultValue Local local) {

  /**
   * Cloud Tasks wake-ups.
   *
   * @param queue queue id
   * @param targetUrl full URL of this controller's task endpoint
   * @param audience audience of the OIDC token: the controller's base URL
   * @param invokerServiceAccount identity on the OIDC token; needs run.invoker on the controller
   * @param dispatchDeadlineSeconds how long Cloud Tasks waits for one delivery
   */
  public record Tasks(
      @DefaultValue("rollout-wakeups") String queue,
      String targetUrl,
      String audience,
      String invokerServiceAccount,
      @DefaultValue("300") int dispatchDeadlineSeconds) {}

  /**
   * Settings of the {@code local} profile only.
   *
   * @param speed virtual seconds that pass per real second
   * @param requestsPerSecond simulated traffic to the service
   * @param seed seed of the simulated metrics
   */
  public record Local(
      @DefaultValue("60") double speed,
      @DefaultValue("10") double requestsPerSecond,
      @DefaultValue("1") long seed) {}
}
