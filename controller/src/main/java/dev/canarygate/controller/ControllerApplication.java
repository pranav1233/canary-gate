package dev.canarygate.controller;

import dev.canarygate.controller.config.CanaryGateProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** Entry point. Run with profile {@code gcp} on Cloud Run, or {@code local} against simulators. */
@SpringBootApplication
@EnableConfigurationProperties(CanaryGateProperties.class)
public class ControllerApplication {

  public static void main(String[] args) {
    SpringApplication.run(ControllerApplication.class, args);
  }
}
