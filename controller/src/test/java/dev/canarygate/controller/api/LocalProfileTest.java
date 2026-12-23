package dev.canarygate.controller.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * The whole application as it runs on a laptop: Spring wiring, properties, the local simulators on
 * a fast virtual clock, real HTTP. A rollout that would take about half an hour finishes in
 * seconds.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"canarygate.local.speed=3000"})
@ActiveProfiles("local")
@Timeout(120)
class LocalProfileTest {

  @Value("${local.server.port}")
  int port;

  final HttpClient http = HttpClient.newHttpClient();

  HttpResponse<String> send(String method, String path, String body) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    if (body == null) {
      b.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      b.header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  String awaitFinished(String id) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(90));
    while (Instant.now().isBefore(deadline)) {
      String state = JsonPath.read(send("GET", "/api/v1/rollouts/" + id, null).body(), "$.state");
      if (state.equals("COMPLETED") || state.equals("ROLLED_BACK")) {
        return state;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("rollout " + id + " did not finish");
  }

  @Test
  void aHealthyAndThenAFaultyReleaseRunThroughTheRealApplication() throws Exception {
    assertThat(send("GET", "/healthz", null).statusCode()).isEqualTo(200);

    HttpResponse<String> healthy =
        send("POST", "/api/v1/rollouts", "{\"service\":\"demo-target\",\"image\":\"img:good\"}");
    assertThat(healthy.statusCode()).isEqualTo(201);
    String goodId = JsonPath.read(healthy.body(), "$.id");
    assertThat(awaitFinished(goodId)).isEqualTo("COMPLETED");

    HttpResponse<String> faulty =
        send(
            "POST",
            "/api/v1/rollouts",
            "{\"service\":\"demo-target\",\"image\":\"img:bad\",\"env\":{\"FAULT_ERROR_RATE\":\"0.3\"}}");
    assertThat(faulty.statusCode()).isEqualTo(201);
    String badId = JsonPath.read(faulty.body(), "$.id");
    assertThat(awaitFinished(badId)).isEqualTo("ROLLED_BACK");

    String decisions = send("GET", "/api/v1/rollouts/" + badId + "/decisions", null).body();
    assertThat((String) JsonPath.read(decisions, "$[-1].verdict")).isEqualTo("ROLLBACK");
    assertThat((String) JsonPath.read(decisions, "$[-1].reason"))
        .isEqualTo("HARD_LIMIT_ERROR_RATE");
  }
}
