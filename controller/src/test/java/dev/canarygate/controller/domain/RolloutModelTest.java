package dev.canarygate.controller.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RolloutModelTest {

  @Test
  void rolloutSurvivesPersistenceRoundTrip() {
    Instant now = Instant.parse("2026-03-04T05:06:07Z");
    Rollout original =
        Rollout.start(
                "r-9",
                "svc",
                "svc-stable",
                "svc-r-9",
                "img:3",
                Map.of("FAULT_ERROR_RATE", "0.1"),
                RolloutConfig.defaults(),
                now)
            .toBuilder()
            .state(RolloutState.OBSERVING)
            .stepIndex(2)
            .stepStartedAt(now.plusSeconds(5))
            .nextWakeAt(now.plusSeconds(65))
            .metricFailures(2)
            .paused(true)
            .build();
    Rollout copy = Rollout.fromMap(original.toMap());
    assertThat(copy).isEqualTo(original);
  }

  @Test
  void terminalRolloutRoundTripsWithNullWakeUp() {
    Instant now = Instant.parse("2026-03-04T05:06:07Z");
    Rollout done =
        Rollout.start("r-9", "svc", "a", "b", "img", Map.of(), RolloutConfig.defaults(), now)
            .toBuilder()
            .state(RolloutState.ROLLED_BACK)
            .nextWakeAt(null)
            .finishedAt(now)
            .finishReason("TIMEOUT_INCONCLUSIVE")
            .rollbackCause("TIMEOUT_INCONCLUSIVE")
            .build();
    assertThat(Rollout.fromMap(done.toMap())).isEqualTo(done);
    assertThat(done.toMap()).containsEntry("active", false);
  }

  @Test
  void configRoundTripsAndAcceptsOverrides() {
    RolloutConfig c = RolloutConfig.defaults();
    assertThat(RolloutConfig.fromMap(c.toMap())).isEqualTo(c);
    RolloutConfig fast =
        c.withOverrides(
            Map.of("ingestionLagSeconds", 30, "errorMargin", 0.05, "steps", List.of(10, 100)));
    assertThat(fast.ingestionLagSeconds()).isEqualTo(30);
    assertThat(fast.errorMargin()).isEqualTo(0.05);
    assertThat(fast.steps()).containsExactly(10, 100);
  }

  @Test
  void unknownOverrideKeysAreRejected() {
    assertThatThrownBy(() -> RolloutConfig.defaults().withOverrides(Map.of("typo", 1)))
        .isInstanceOf(RolloutException.Invalid.class);
  }

  @Test
  void invalidConfigurationIsRejected() {
    RolloutConfig c = RolloutConfig.defaults();
    assertThatThrownBy(() -> c.withOverrides(Map.of("steps", List.of(25, 5, 100))))
        .isInstanceOf(RolloutException.Invalid.class);
    assertThatThrownBy(() -> c.withOverrides(Map.of("steps", List.of(5, 50))))
        .isInstanceOf(RolloutException.Invalid.class);
    assertThatThrownBy(() -> c.withOverrides(Map.of("steps", List.of(100))))
        .isInstanceOf(RolloutException.Invalid.class);
    assertThatThrownBy(() -> c.withOverrides(Map.of("errorMargin", 0.0)))
        .isInstanceOf(RolloutException.Invalid.class);
    assertThatThrownBy(() -> c.withOverrides(Map.of("maxWindowSeconds", 10)))
        .isInstanceOf(RolloutException.Invalid.class);
  }

  @Test
  void defaultsMatchTheDesignDocument() {
    RolloutConfig c = RolloutConfig.defaults();
    assertThat(c.steps()).containsExactly(5, 25, 50, 100);
    assertThat(c.ingestionLagSeconds()).isEqualTo(300);
    assertThat(c.minSamples()).isEqualTo(100);
    assertThat(c.errorMargin()).isEqualTo(0.02);
    assertThat(c.zRollback()).isEqualTo(3.09);
    assertThat(c.zPromote()).isEqualTo(1.645);
    assertThat(c.hardErrorRate()).isEqualTo(0.10);
    assertThat(c.hardP95Ms()).isEqualTo(2000.0);
    assertThat(c.stepTimeoutSeconds()).isEqualTo(1200);
  }
}
