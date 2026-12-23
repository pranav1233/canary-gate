package dev.canarygate.controller.api;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.canarygate.controller.adapters.sim.SimWorld;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The HTTP surface over the real service on a simulated world. */
@Timeout(60)
class ApiTest {

  SimWorld world;
  MockMvc mvc;

  @BeforeEach
  void setUp() {
    world = new SimWorld(SimWorld.Options.defaults(4));
    var service = world.service();
    mvc =
        MockMvcBuilders.standaloneSetup(
                new RolloutController(service),
                new InternalController(service),
                new HealthController())
            .setControllerAdvice(new ApiExceptionHandler())
            .build();
  }

  String startRollout(String body) throws Exception {
    MvcResult r =
        mvc.perform(post("/api/v1/rollouts").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
    return JsonPath.read(r.getResponse().getContentAsString(), "$.id");
  }

  static final String START = "{\"service\":\"demo-target\",\"image\":\"img:2\"}";

  @Test
  void startingARolloutReturns201WithItsLocationAndInitialState() throws Exception {
    mvc.perform(post("/api/v1/rollouts").contentType(MediaType.APPLICATION_JSON).content(START))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", startsWith("/api/v1/rollouts/r-")))
        .andExpect(jsonPath("$.state").value("DEPLOYING"))
        .andExpect(jsonPath("$.seq").value(1))
        .andExpect(jsonPath("$.stableRevision").value(SimWorld.STABLE))
        .andExpect(jsonPath("$.image").value("img:2"));
  }

  @Test
  void aRolloutCanBeReadListedAndItsDecisionsInspected() throws Exception {
    String id =
        startRollout(
            "{\"service\":\"demo-target\",\"image\":\"img:2\",\"env\":{\"FAULT_ERROR_RATE\":\"0.3\"}}");
    world.run(Duration.ofHours(1));

    mvc.perform(get("/api/v1/rollouts/" + id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("ROLLED_BACK"))
        .andExpect(jsonPath("$.finishReason").value("HARD_LIMIT_ERROR_RATE"));
    mvc.perform(get("/api/v1/rollouts"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(1)))
        .andExpect(jsonPath("$[0].id").value(id));
    mvc.perform(get("/api/v1/rollouts/" + id + "/decisions"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[-1:].verdict").value("ROLLBACK"))
        .andExpect(jsonPath("$[-1:].reason").value("HARD_LIMIT_ERROR_RATE"))
        .andExpect(jsonPath("$[-1:].canary.errors").exists());
  }

  @Test
  void domainErrorsMapToTheRightStatuses() throws Exception {
    mvc.perform(get("/api/v1/rollouts/r-nope")).andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/rollouts/r-nope/decisions")).andExpect(status().isNotFound());
    mvc.perform(post("/api/v1/rollouts/r-nope/abort")).andExpect(status().isNotFound());

    mvc.perform(
            post("/api/v1/rollouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"service\":\"payments\",\"image\":\"img:2\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").exists());
    mvc.perform(
            post("/api/v1/rollouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"service\":\"demo-target\",\"image\":\"\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/rollouts").contentType(MediaType.APPLICATION_JSON).content("not json"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/rollouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"service\":\"demo-target\",\"image\":\"i\",\"config\":{\"nope\":1}}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aSecondRolloutOnTheSameServiceIsRefusedWith409() throws Exception {
    startRollout(START);
    mvc.perform(post("/api/v1/rollouts").contentType(MediaType.APPLICATION_JSON).content(START))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").exists());
  }

  @Test
  void pauseResumeAndAbort() throws Exception {
    String id = startRollout(START);

    mvc.perform(post("/api/v1/rollouts/" + id + "/pause"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(true));
    mvc.perform(post("/api/v1/rollouts/" + id + "/pause"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(true)); // idempotent
    mvc.perform(post("/api/v1/rollouts/" + id + "/resume"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(false));

    mvc.perform(post("/api/v1/rollouts/" + id + "/abort"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("ROLLING_BACK"));
    world.run(Duration.ofHours(1));
    mvc.perform(get("/api/v1/rollouts/" + id))
        .andExpect(jsonPath("$.state").value("ROLLED_BACK"))
        .andExpect(jsonPath("$.finishReason").value("USER_ABORT"));

    // a finished rollout cannot be changed
    mvc.perform(post("/api/v1/rollouts/" + id + "/pause")).andExpect(status().isConflict());
    mvc.perform(post("/api/v1/rollouts/" + id + "/abort")).andExpect(status().isConflict());
  }

  // ------------------------------------------------------------------------- task endpoint

  String advance(String id, long seq) {
    return "{\"rolloutId\":\"" + id + "\",\"seq\":" + seq + "}";
  }

  @Test
  void aCurrentTaskIsProcessedAStaleOneAcknowledgedAnEarlyOneRetried() throws Exception {
    String id = startRollout(START);

    mvc.perform(
            post("/internal/tasks/advance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(advance(id, 2)))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.result").value("RETRY"));

    mvc.perform(
            post("/internal/tasks/advance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(advance(id, 1)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("PROCESSED"));
    // the same delivery again is now stale: acknowledged, nothing happens
    mvc.perform(
            post("/internal/tasks/advance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(advance(id, 1)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("NOOP"));
    mvc.perform(
            post("/internal/tasks/advance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(advance("r-nope", 1)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("NOOP"));
  }

  @Test
  void aMalformedTaskIsRejected() throws Exception {
    mvc.perform(
            post("/internal/tasks/advance").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/internal/tasks/advance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(advance("r-1", 0)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theSweeperReportsHowManyRolloutsItRescued() throws Exception {
    startRollout(START);
    mvc.perform(post("/internal/sweep"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reenqueued").value(0));

    world.queue.dropAll(); // every task is lost
    // past the 5-minute sweep grace, inside the 10-minute deploy deadline
    world.clock.advance(Duration.ofMinutes(6));
    mvc.perform(post("/internal/sweep"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reenqueued").value(1));
    world.run(Duration.ofHours(2));
    mvc.perform(get("/api/v1/rollouts")).andExpect(jsonPath("$[0].state").value("COMPLETED"));
  }

  @Test
  void healthzAnswers() throws Exception {
    mvc.perform(get("/healthz"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ok"));
  }
}
