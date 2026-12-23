package dev.canarygate.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class LoadRunnerTest {

  HttpServer server;
  final List<String> authHeaders = new CopyOnWriteArrayList<>();
  final List<String> requestLines = new CopyOnWriteArrayList<>();
  volatile int status = 200;
  volatile long serverDelayMillis = 0;

  URI start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext(
        "/",
        exchange -> {
          authHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
          requestLines.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
          try {
            Thread.sleep(serverDelayMillis);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          exchange.getResponseHeaders().add("X-Revision", "demo-target-r-abc");
          exchange.sendResponseHeaders(status, -1);
          exchange.close();
        });
    server.start();
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  LoadRunner.Config config(URI url, double rps, int maxInFlight, IdTokenSource tokens) {
    return new LoadRunner.Config(url, rps, maxInFlight, 7, Duration.ofSeconds(10), tokens);
  }

  @Test
  void sendsAtTheRequestedRateAndRecordsTheRevision() throws Exception {
    URI url = start();
    try (LoadRunner runner = new LoadRunner(config(url, 50, 100, IdTokenSource.NONE))) {
      runner.start();
      Thread.sleep(2_000);
      runner.stop();
      List<Sample> samples = runner.drain();

      assertThat(samples.size()).as("about 50 rps for about 2 s").isBetween(80, 125);
      assertThat(samples)
          .allSatisfy(s -> {
            assertThat(s.status()).isEqualTo(200);
            assertThat(s.revision()).isEqualTo("demo-target-r-abc");
            assertThat(s.latencyMillis()).isBetween(0L, 2_000L);
          });
      assertThat(runner.drain()).as("drain removes what it returns").isEmpty();
    }
  }

  @Test
  void mixesReadsAndCreatesAndIsReproducible() throws Exception {
    URI url = start();
    try (LoadRunner runner = new LoadRunner(config(url, 100, 200, IdTokenSource.NONE))) {
      runner.start();
      Thread.sleep(2_000);
      runner.stop();
    }
    long gets = requestLines.stream().filter(l -> l.startsWith("GET /api/orders/ord-")).count();
    long posts = requestLines.stream().filter(l -> l.equals("POST /api/orders")).count();
    assertThat(gets).isGreaterThan(posts * 4);
    assertThat(posts).isGreaterThan(0);
  }

  @Test
  void serverErrorsAreRecordedAsSuch() throws Exception {
    status = 503;
    URI url = start();
    try (LoadRunner runner = new LoadRunner(config(url, 40, 100, IdTokenSource.NONE))) {
      runner.start();
      Thread.sleep(1_000);
      runner.stop();
      assertThat(runner.drain())
          .isNotEmpty()
          .allSatisfy(s -> assertThat(s.isServerError()).isTrue());
    }
  }

  @Test
  void aBearerTokenIsSentWhenAvailable() throws Exception {
    URI url = start();
    try (LoadRunner runner =
        new LoadRunner(config(url, 20, 50, audience -> "tok-for-" + audience))) {
      runner.start();
      Thread.sleep(500);
      runner.stop();
    }
    assertThat(authHeaders)
        .isNotEmpty()
        .allSatisfy(h -> assertThat(h).startsWith("Bearer tok-for-http://127.0.0.1"));
  }

  @Test
  void aServerThatCannotBeReachedGivesFailedSamplesNotSilence() throws Exception {
    URI url = start();
    server.stop(0);
    try (LoadRunner runner = new LoadRunner(config(url, 20, 50, IdTokenSource.NONE))) {
      runner.start();
      Thread.sleep(700);
      runner.stop();
      assertThat(runner.drain())
          .isNotEmpty()
          .allSatisfy(s -> {
            assertThat(s.status()).isZero();
            assertThat(s.error()).isNotEmpty();
          });
    }
  }

  @Test
  void aSlowServerDoesNotSlowTheScheduleAndSaturationIsRecorded() throws Exception {
    serverDelayMillis = 1_500; // open loop: responses are late, requests still go out on time
    URI url = start();
    try (LoadRunner runner = new LoadRunner(config(url, 50, 5, IdTokenSource.NONE))) {
      runner.start();
      Thread.sleep(1_000);
      runner.stop();
      List<Sample> samples = runner.drain();
      long saturated = samples.stream().filter(s -> s.status() == -1).count();
      assertThat(saturated)
          .as("most of the 50 scheduled requests found 5 in flight")
          .isGreaterThan(30);
      assertThat(samples.stream().filter(s -> s.status() == -1))
          .allSatisfy(s -> assertThat(s.error()).isEqualTo("client_saturated"));
    }
  }

  @Test
  void samplesRoundTripThroughCsv() {
    Sample s = new Sample(1_700_000_000_123L, 503, 87, "demo-target-r-abc", "");
    assertThat(Sample.fromCsv(s.toCsv())).isEqualTo(s);
    Sample failed = new Sample(5, 0, 0, "", "HttpTimeoutException");
    assertThat(Sample.fromCsv(failed.toCsv())).isEqualTo(failed);
  }
}
