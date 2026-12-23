package dev.canarygate.target;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Demo release target: a small API whose faults are configured per revision through env vars. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class TargetApplication {

  public static void main(String[] args) {
    SpringApplication.run(TargetApplication.class, args);
  }
}
