package dev.canarygate.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The evaluation harness on a virtual clock, against a stand-in controller. */
@Timeout(60)
class EvaluationTest {

  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  /** A clock that moves only when someone sleeps. */
  static final class FakeTime implements Evaluation.TimeSource {
    private Instant now = T0;

    @Override
    public synchronized Instant now() {
      return now;
    }

    @Override
    public synchronized void sleep(Duration d) {
      now = now.plus(d);
    }
  }

  /**
   * A controller whose rollouts finish after a fixed time, by the kind of fault in the environment:
   * big faults are rolled back after 10 minutes, subtle ones slip through and are promoted after
   * 33, healthy releases are promoted after 33. It also refuses a second active rollout per
   * service.
   */
  static final class FakeController implements ControllerApi {
    record Rollout(
        String id,
        String service,
        Instant created,
        Instant finished,
        String state,
        String reason) {}

    final FakeTime time;
    final List<Rollout> rollouts = new ArrayList<>();
    final List<String> abortCalls = new ArrayList<>();
    int failStartsFor = 0; // the first n starts fail with an IOException
    boolean neverFinishes = false;

    FakeController(FakeTime time) {
      this.time = time;
    }

    @Override
    public synchronized JsonObject start(String service, String image, Map<String, String> env)
        throws IOException {
      if (failStartsFor > 0) {
        failStartsFor--;
        throw new IOException("POST /api/v1/rollouts -> 503");
      }
      Instant now = time.now();
      for (Rollout r : rollouts) {
        if (r.service().equals(service) && now.isBefore(r.finished())) {
          throw new IOException("409 service already has an active rollout");
        }
      }
      double errors = Double.parseDouble(env.get("FAULT_ERROR_RATE"));
      double latency = Double.parseDouble(env.get("FAULT_LATENCY_MS"));
      String state;
      String reason;
      long minutes;
      if (errors >= 0.25) {
        state = "ROLLED_BACK";
        reason = "HARD_LIMIT_ERROR_RATE";
        minutes = 10;
      } else if (errors >= 0.06 || latency >= 200) {
        state = "ROLLED_BACK";
        reason = "STATISTICAL_REGRESSION";
        minutes = 12;
      } else {
        state = "COMPLETED"; // healthy, or too subtle to catch
        reason = "PROMOTED";
        minutes = 33;
      }
      Instant finished =
          neverFinishes ? now.plus(Duration.ofDays(365)) : now.plus(Duration.ofMinutes(minutes));
      Rollout r = new Rollout("r-" + (rollouts.size() + 1), service, now, finished, state, reason);
      rollouts.add(r);
      return json(r, now);
    }

    JsonObject json(Rollout r, Instant now) {
      JsonObject o = new JsonObject();
      boolean done = !now.isBefore(r.finished());
      o.addProperty("id", r.id());
      o.addProperty("service", r.service());
      o.addProperty("canaryRevision", r.service() + "-" + r.id());
      o.addProperty("state", done ? r.state() : "OBSERVING");
      o.addProperty("createdAt", r.created().toString());
      if (done) {
        o.addProperty("finishedAt", r.finished().toString());
        o.addProperty("finishReason", r.reason());
      }
      return o;
    }

    @Override
    public synchronized JsonObject get(String id) {
      Rollout r = rollouts.stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
      return json(r, time.now());
    }

    @Override
    public JsonArray decisions(String id) {
      return new JsonArray();
    }

    @Override
    public synchronized JsonObject abort(String id) {
      abortCalls.add(id);
      int i = 0;
      for (; i < rollouts.size(); i++) {
        if (rollouts.get(i).id().equals(id)) {
          break;
        }
      }
      Rollout r = rollouts.get(i);
      Rollout aborted =
          new Rollout(
              r.id(),
              r.service(),
              r.created(),
              time.now().plusSeconds(60),
              "ROLLED_BACK",
              "USER_ABORT");
      rollouts.set(i, aborted);
      return json(aborted, time.now());
    }

    /** The canary running for a service at an instant, once it has traffic (a minute in). */
    synchronized String canaryAt(String service, Instant t) {
      for (Rollout r : rollouts) {
        if (r.service().equals(service)
            && !t.isBefore(r.created().plusSeconds(60))
            && t.isBefore(r.finished())) {
          return service + "-" + r.id();
        }
      }
      return null;
    }
  }

  /** One request per second; while a canary is live, every twentieth goes to it (5%). */
  static final class FakeTraffic implements Traffic {
    final String service;
    final FakeController controller;
    final FakeTime time;
    Instant last = T0;
    long counter;
    boolean started;

    FakeTraffic(String service, FakeController controller, FakeTime time) {
      this.service = service;
      this.controller = controller;
      this.time = time;
    }

    @Override
    public void start() {
      started = true;
      last = time.now();
    }

    @Override
    public List<Sample> drain() {
      List<Sample> out = new ArrayList<>();
      Instant now = time.now();
      for (Instant t = last; t.isBefore(now); t = t.plusSeconds(1)) {
        String canary = controller.canaryAt(service, t);
        boolean toCanary = canary != null && counter++ % 20 == 0;
        out.add(new Sample(t.toEpochMilli(), 200, 40, toCanary ? canary : service + "-stable", ""));
      }
      last = now;
      return out;
    }

    @Override
    public void stop() {}

    @Override
    public void close() {}
  }

  Evaluation evaluation(
      Path dir, FakeController controller, FakeTime time, List<String> services, Duration timeout) {
    Map<String, Traffic> traffic = new HashMap<>();
    for (String s : services) {
      traffic.put(s, new FakeTraffic(s, controller, time));
    }
    return new Evaluation(
        new Evaluation.Settings(services, "img:candidate", dir, Duration.ofSeconds(10), timeout, 2),
        controller,
        traffic::get,
        time);
  }

  @Test
  void everyScenarioRunsOnceWithItsRawDataAndTheMeasuresAreComputed(@TempDir Path dir)
      throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    List<Scenario> plan = Scenario.plan(new Scenario.Counts(3, 2, 2, 2), 5);

    List<RunRecord> results =
        evaluation(dir, controller, time, List.of("demo-target"), Duration.ofHours(3)).run(plan);

    assertThat(results).hasSize(9);
    assertThat(results)
        .extracting(RunRecord::run)
        .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9);
    assertThat(results.stream().filter(r -> r.kind() == Scenario.Kind.HEALTHY))
        .allSatisfy(r -> assertThat(r.state()).isEqualTo("COMPLETED"));
    assertThat(results.stream().filter(r -> r.kind() == Scenario.Kind.HARD_LIMIT))
        .allSatisfy(r -> {
          assertThat(r.state()).isEqualTo("ROLLED_BACK");
          assertThat(r.finishReason()).isEqualTo("HARD_LIMIT_ERROR_RATE");
          assertThat(r.seconds()).isEqualTo(600.0);
          // the canary served 1 request in 20 for 9 of the 10 minutes
          assertThat(r.exposure()).isBetween(0.040, 0.052);
          assertThat(r.secondsSinceFirstCanary()).isBetween(535.0, 545.0);
        });

    // raw data for every run, and a results file that reads back identically
    for (RunRecord r : results) {
      Path raw = dir.resolve("runs").resolve("run-%03d".formatted(r.run()));
      assertThat(raw.resolve("requests.csv")).exists();
      assertThat(raw.resolve("rollout.json")).exists();
      assertThat(raw.resolve("decisions.json")).exists();
    }
    assertThat(Evaluation.readResults(dir.resolve("results.csv")))
        .containsExactlyInAnyOrderElementsOf(results);
  }

  @Test
  void aPromotedBadReleaseIsFollowedByAResetBeforeTheNextRun(@TempDir Path dir) throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    List<Scenario> plan =
        Scenario.plan(new Scenario.Counts(1, 0, 0, 2), 9); // both subtle ones slip through

    List<RunRecord> results =
        evaluation(dir, controller, time, List.of("demo-target"), Duration.ofHours(3)).run(plan);

    assertThat(results).hasSize(3);
    long missed = results.stream().filter(r -> r.kind().bad() && r.completed()).count();
    assertThat(missed).isEqualTo(2);
    // 3 planned rollouts plus one reset after each promoted bad release
    assertThat(controller.rollouts).hasSize(3 + 2);
    // resets are saved but are not rows in the results
    try (var dirs = Files.list(dir.resolve("runs"))) {
      assertThat(
              dirs.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("reset-")).count())
          .isEqualTo(2);
    }
  }

  @Test
  void aSecondRunWithTheSameOutputResumesWithoutRepeatingFinishedRollouts(@TempDir Path dir)
      throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    List<Scenario> plan = Scenario.plan(new Scenario.Counts(2, 2, 0, 0), 3);

    evaluation(dir, controller, time, List.of("demo-target"), Duration.ofHours(3)).run(plan);
    int started = controller.rollouts.size();
    List<RunRecord> again =
        evaluation(dir, controller, time, List.of("demo-target"), Duration.ofHours(3)).run(plan);

    assertThat(controller.rollouts).hasSize(started);
    assertThat(again).hasSize(4);
  }

  @Test
  void aRolloutThatCannotBeStartedIsRecordedNotDropped(@TempDir Path dir) throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    controller.failStartsFor = 1;
    List<Scenario> plan = Scenario.plan(new Scenario.Counts(2, 1, 0, 0), 3);

    List<RunRecord> results =
        evaluation(dir, controller, time, List.of("demo-target"), Duration.ofHours(3)).run(plan);

    assertThat(results).hasSize(3);
    List<RunRecord> failed = results.stream().filter(RunRecord::infraFailure).toList();
    assertThat(failed).hasSize(1);
    assertThat(failed.get(0).state()).isEqualTo("NOT_RUN");
    assertThat(failed.get(0).note()).contains("could not start");
    assertThat(Report.render(results, Map.of())).contains("could not start");
  }

  @Test
  void aRolloutThatOverrunsItsTimeLimitIsAbortedAndNotCounted(@TempDir Path dir) throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    controller.neverFinishes = true;
    List<Scenario> plan = Scenario.plan(new Scenario.Counts(1, 0, 0, 0), 3);

    List<RunRecord> results =
        evaluation(dir, controller, time, List.of("demo-target"), Duration.ofMinutes(30)).run(plan);

    assertThat(results).hasSize(1);
    assertThat(controller.abortCalls).hasSize(1);
    assertThat(results.get(0).state()).isEqualTo("TIMEOUT");
    assertThat(results.get(0).infraFailure()).isTrue();
  }

  @Test
  void severalServicesShareTheWorkAndEachScenarioRunsExactlyOnce(@TempDir Path dir)
      throws Exception {
    FakeTime time = new FakeTime();
    FakeController controller = new FakeController(time);
    List<Scenario> plan = Scenario.plan(new Scenario.Counts(4, 3, 2, 0), 11);

    List<RunRecord> results =
        evaluation(dir, controller, time, List.of("t1", "t2", "t3"), Duration.ofHours(24))
            .run(plan);

    assertThat(results)
        .extracting(RunRecord::run)
        .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9);
    assertThat(results).allSatisfy(r -> assertThat(r.infraFailure()).isFalse());
    assertThat(results.stream().map(RunRecord::service).distinct().count()).isGreaterThan(1);
    assertThat(results.stream().map(RunRecord::rolloutId).distinct()).hasSize(9);
  }
}
