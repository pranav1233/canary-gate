package dev.canarygate.target;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** Boots the real application context to prove the environment-variable binding works. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {"FAULT_ERROR_RATE=0.15", "FAULT_LATENCY_MS=250", "K_REVISION=demo-target-abc"})
class ConfigBindingTest {

  @Autowired FaultInjector injector;

  @Test
  void faultsAreBoundFromEnvironmentStyleProperties() {
    FaultProperties p = injector.properties();
    assertThat(p.errorRate()).isEqualTo(0.15);
    assertThat(p.latencyMs()).isEqualTo(250);
    assertThat(p.latencyJitterMs()).isZero();
    assertThat(p.seed()).isNull();
  }
}
