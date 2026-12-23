package dev.canarygate.controller.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class DecisionSimulationTest {

  @Test
  void aSeedReproducesTheSameRunExactly() {
    var scenario =
        new DecisionSimulation.Scenario("errors", "bad", Map.of("FAULT_ERROR_RATE", "0.08"), 10);
    var first = DecisionSimulation.runOne(scenario, 0, 42);
    var second = DecisionSimulation.runOne(scenario, 0, 42);
    assertThat(second).isEqualTo(first);
  }

  @Test
  void differentSeedsSeeDifferentData() {
    var scenario =
        new DecisionSimulation.Scenario("errors", "bad", Map.of("FAULT_ERROR_RATE", "0.03"), 10);
    long distinct =
        java.util.stream.LongStream.range(1, 15)
            .mapToObj(seed -> DecisionSimulation.runOne(scenario, 0, seed).secondsFromStart())
            .distinct()
            .count();
    assertThat(distinct).isGreaterThan(1);
  }

  @Test
  void percentileIsTheNearestRank() {
    assertThat(DecisionSimulation.percentile(new double[] {5, 1, 3, 2, 4}, 0.5)).isEqualTo(3.0);
    assertThat(DecisionSimulation.percentile(new double[] {5, 1, 3, 2, 4}, 0.9)).isEqualTo(5.0);
  }
}
