package dev.canarygate.controller.config;

import dev.canarygate.controller.domain.RolloutConfig;
import dev.canarygate.controller.ports.CloudRunGateway;
import dev.canarygate.controller.ports.MetricsGateway;
import dev.canarygate.controller.ports.RolloutStore;
import dev.canarygate.controller.ports.TaskScheduler;
import dev.canarygate.controller.service.RolloutService;
import dev.canarygate.controller.service.Slf4jDecisionLog;
import java.time.Clock;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The rollout service itself, wired to whichever adapters the active profile provides. */
@Configuration(proxyBeanMethods = false)
class ServiceConfiguration {

  @Bean
  RolloutService rolloutService(
      RolloutStore store,
      CloudRunGateway cloudRun,
      MetricsGateway metrics,
      TaskScheduler scheduler,
      Clock clock,
      CanaryGateProperties properties) {
    return new RolloutService(
        store,
        cloudRun,
        metrics,
        scheduler,
        clock,
        Set.copyOf(properties.services()),
        RolloutConfig.defaults(),
        RolloutService.randomIds(),
        new Slf4jDecisionLog(),
        RolloutService.NO_CHECKPOINTS);
  }
}
