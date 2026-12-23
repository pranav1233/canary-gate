package dev.canarygate.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class FaultInjectorTest {

  @Test
  void noFaultsConfiguredNeverFailsOrDelays() {
    FaultInjector injector = new FaultInjector(FaultProperties.none());
    for (int i = 0; i < 1_000; i++) {
      FaultInjector.Outcome outcome = injector.decide();
      assertThat(outcome.fail()).isFalse();
      assertThat(outcome.delayMs()).isZero();
    }
  }

  @Test
  void errorRateOneAlwaysFails() {
    FaultInjector injector = new FaultInjector(new FaultProperties(1.0, 0, 0, null));
    for (int i = 0; i < 100; i++) {
      assertThat(injector.decide().fail()).isTrue();
    }
  }

  @Test
  void observedErrorRateTracksConfiguredRate() {
    FaultInjector injector = new FaultInjector(new FaultProperties(0.25, 0, 0, 42L));
    int n = 40_000;
    int failures = 0;
    for (int i = 0; i < n; i++) {
      if (injector.decide().fail()) {
        failures++;
      }
    }
    assertThat((double) failures / n).isBetween(0.24, 0.26);
  }

  @Test
  void sameSeedGivesSameSequence() {
    FaultInjector a = new FaultInjector(new FaultProperties(0.5, 10, 20, 7L));
    FaultInjector b = new FaultInjector(new FaultProperties(0.5, 10, 20, 7L));
    for (int i = 0; i < 200; i++) {
      assertThat(a.decide()).isEqualTo(b.decide());
    }
  }

  @Test
  void delayStaysWithinFixedPlusJitter() {
    FaultInjector injector = new FaultInjector(new FaultProperties(0.0, 100, 50, 1L));
    for (int i = 0; i < 1_000; i++) {
      assertThat(injector.decide().delayMs()).isBetween(100L, 150L);
    }
  }

  @Test
  void rejectsInvalidConfiguration() {
    assertThatThrownBy(() -> new FaultProperties(1.5, 0, 0, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FaultProperties(-0.1, 0, 0, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FaultProperties(0.0, -1, 0, null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
