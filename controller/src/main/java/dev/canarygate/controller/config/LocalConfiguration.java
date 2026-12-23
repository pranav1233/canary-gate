package dev.canarygate.controller.config;

import dev.canarygate.controller.adapters.sim.InMemoryRolloutStore;
import dev.canarygate.controller.adapters.sim.LocalSimDriver;
import dev.canarygate.controller.adapters.sim.SimWorld;
import dev.canarygate.controller.ports.CloudRunGateway;
import dev.canarygate.controller.ports.MetricsGateway;
import dev.canarygate.controller.ports.RolloutStore;
import dev.canarygate.controller.ports.TaskScheduler;
import dev.canarygate.controller.service.RolloutService;
import java.time.Clock;
import java.time.Instant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The {@code local} profile: the same controller over a simulated Cloud Run, Monitoring and Cloud
 * Tasks on a fast virtual clock, so a whole rollout can be tried on a laptop in seconds with no
 * Google Cloud account. Start a rollout with {@code env: {"FAULT_ERROR_RATE": "0.3"}} to watch a
 * rollback.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local")
class LocalConfiguration {

  @Bean
  SimWorld simWorld(CanaryGateProperties p) {
    SimWorld.Options options =
        SimWorld.Options.defaults(p.local().seed()).withRps(p.local().requestsPerSecond());
    return new SimWorld(options, new InMemoryRolloutStore(), Instant.now());
  }

  @Bean
  Clock clock(SimWorld world) {
    return world.clock;
  }

  @Bean
  RolloutStore rolloutStore(SimWorld world) {
    return world.store;
  }

  @Bean
  CloudRunGateway cloudRunGateway(SimWorld world) {
    return world.cloudRun;
  }

  @Bean
  MetricsGateway metricsGateway(SimWorld world) {
    return world.metrics;
  }

  @Bean
  TaskScheduler taskScheduler(SimWorld world) {
    return world.queue;
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  LocalSimDriver localSimDriver(SimWorld world, RolloutService service, CanaryGateProperties p) {
    return new LocalSimDriver(world.clock, world.queue, service, p.local().speed());
  }
}
