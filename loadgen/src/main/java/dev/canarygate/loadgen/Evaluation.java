package dev.canarygate.loadgen;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * Runs the planned rollouts against a real controller and records what happened.
 *
 * <p>One worker per target service, each with its own steady traffic, so several rollouts can run
 * at once on separate services. Every rollout gets its own directory of raw data (per-request CSV,
 * the rollout JSON and every decision record), and one row in {@code results.csv} that is appended
 * as soon as the run ends, so a crashed evaluation loses nothing and can be resumed.
 *
 * <p>If a bad release is promoted, the target would be left serving the bad version and would
 * contaminate the next run, so a healthy "reset" rollout is run first. Resets are saved with the
 * raw data but are not counted in any result.
 */
public final class Evaluation {

  /** Where time comes from: the system clock in a real run, a virtual clock in tests. */
  public interface TimeSource {
    Instant now();

    void sleep(Duration d) throws InterruptedException;

    TimeSource SYSTEM =
        new TimeSource() {
          @Override
          public Instant now() {
            return Instant.now();
          }

          @Override
          public void sleep(Duration d) throws InterruptedException {
            Thread.sleep(d);
          }
        };
  }

  /** Settings of one evaluation run. */
  public record Settings(
      List<String> services,
      String image,
      Path outDir,
      Duration pollInterval,
      Duration rolloutTimeout,
      int maxResetAttempts) {}

  private static final Set<String> TERMINAL = Set.of("COMPLETED", "ROLLED_BACK");

  private final Settings settings;
  private final ControllerApi api;
  private final Function<String, Traffic> trafficFor;
  private final TimeSource time;
  private final Path resultsFile;

  public Evaluation(
      Settings settings, ControllerApi api, Function<String, Traffic> trafficFor, TimeSource time) {
    this.settings = settings;
    this.api = api;
    this.trafficFor = trafficFor;
    this.time = time;
    this.resultsFile = settings.outDir().resolve("results.csv");
  }

  /** Runs every scenario not already in {@code results.csv}; returns all results. */
  public List<RunRecord> run(List<Scenario> plan) throws IOException, InterruptedException {
    Files.createDirectories(settings.outDir().resolve("runs"));
    List<RunRecord> done = new ArrayList<>(readResults(resultsFile));
    Set<Integer> finished = new HashSet<>();
    done.forEach(r -> finished.add(r.run()));
    ConcurrentLinkedQueue<Scenario> queue = new ConcurrentLinkedQueue<>();
    plan.stream().filter(s -> !finished.contains(s.index())).forEach(queue::add);
    if (done.isEmpty()) {
      Files.writeString(resultsFile, RunRecord.CSV_HEADER + "\n", StandardCharsets.UTF_8);
    }

    ExecutorService pool = Executors.newFixedThreadPool(settings.services().size());
    List<Future<List<RunRecord>>> futures = new ArrayList<>();
    for (String service : settings.services()) {
      futures.add(pool.submit(() -> worker(service, queue)));
    }
    try {
      for (Future<List<RunRecord>> f : futures) {
        done.addAll(f.get());
      }
    } catch (java.util.concurrent.ExecutionException e) {
      throw new IOException("evaluation worker failed: " + e.getCause(), e.getCause());
    } finally {
      pool.shutdownNow();
    }
    done.sort(java.util.Comparator.comparingInt(RunRecord::run));
    return done;
  }

  private List<RunRecord> worker(String service, ConcurrentLinkedQueue<Scenario> queue)
      throws IOException, InterruptedException {
    List<RunRecord> mine = new ArrayList<>();
    try (Traffic traffic = trafficFor.apply(service)) {
      traffic.start();
      for (Scenario s; (s = queue.poll()) != null; ) {
        RunRecord r = execute(s, service, traffic, "run-%03d".formatted(s.index()));
        record(r);
        mine.add(r);
        if (s.kind().bad() && r.completed()) {
          if (!reset(service, traffic)) {
            throw new IOException(
                "could not restore a healthy "
                    + service
                    + " after a promoted bad release; stopping");
          }
        }
      }
    }
    return mine;
  }

  private boolean reset(String service, Traffic traffic) throws IOException, InterruptedException {
    for (int attempt = 1; attempt <= settings.maxResetAttempts(); attempt++) {
      Scenario healthy = new Scenario(0, "reset", Scenario.Kind.HEALTHY, Scenario.faults("0", "0"));
      RunRecord r =
          execute(
              healthy,
              service,
              traffic,
              "reset-%s-%s".formatted(service, time.now().toEpochMilli()));
      if (r.completed()) {
        return true;
      }
    }
    return false;
  }

  /** One rollout, start to finish, with its raw data saved. */
  RunRecord execute(Scenario sc, String service, Traffic traffic, String dirName)
      throws IOException, InterruptedException {
    traffic.drain(); // forget anything from before this rollout
    Instant began = time.now();
    JsonObject last;
    try {
      last = api.start(service, settings.image(), sc.env());
    } catch (IOException e) {
      return failed(sc, service, began, "could not start rollout: " + e.getMessage());
    }
    String id = last.get("id").getAsString();
    String canary = last.get("canaryRevision").getAsString();

    boolean timedOut = false;
    int consecutiveErrors = 0;
    while (!TERMINAL.contains(last.get("state").getAsString())) {
      time.sleep(settings.pollInterval());
      try {
        last = api.get(id);
        consecutiveErrors = 0;
      } catch (IOException e) {
        if (++consecutiveErrors >= 20) {
          return failed(sc, service, began, "controller unreachable while polling " + id);
        }
        continue;
      }
      if (!timedOut
          && !TERMINAL.contains(last.get("state").getAsString())
          && time.now().isAfter(began.plus(settings.rolloutTimeout()))) {
        timedOut = true;
        try {
          api.abort(id); // stop it and let it wind down; the run is not counted
        } catch (IOException ignored) {
          // keep polling; the rollout deadline in the controller will end it
        }
      }
    }
    List<Sample> samples = traffic.drain();

    Instant start = Instant.parse(last.get("createdAt").getAsString());
    Instant end = Instant.parse(last.get("finishedAt").getAsString());
    long total = 0;
    long canaryRequests = 0;
    long canary5xx = 0;
    long saturated = 0;
    long firstCanary = Long.MAX_VALUE;
    for (Sample s : samples) {
      if (s.epochMillis() < start.toEpochMilli() || s.epochMillis() > end.toEpochMilli()) {
        continue;
      }
      if (s.status() == -1) {
        saturated++;
        continue;
      }
      total++;
      if (canary.equals(s.revision())) {
        canaryRequests++;
        firstCanary = Math.min(firstCanary, s.epochMillis());
        if (s.isServerError()) {
          canary5xx++;
        }
      }
    }
    double seconds = Duration.between(start, end).toMillis() / 1000.0;
    double sinceFirst =
        firstCanary == Long.MAX_VALUE ? Double.NaN : (end.toEpochMilli() - firstCanary) / 1000.0;
    String reason =
        last.has("finishReason") && !last.get("finishReason").isJsonNull()
            ? last.get("finishReason").getAsString()
            : "";
    RunRecord record =
        new RunRecord(
            sc.index(),
            sc.name(),
            sc.kind(),
            service,
            id,
            canary,
            timedOut ? "TIMEOUT" : last.get("state").getAsString(),
            reason,
            start,
            end,
            seconds,
            sinceFirst,
            total,
            canaryRequests,
            canary5xx,
            saturated,
            timedOut,
            timedOut ? "exceeded " + settings.rolloutTimeout() + " and was aborted" : "");
    saveRaw(dirName, samples, last, id);
    return record;
  }

  private RunRecord failed(Scenario sc, String service, Instant at, String note) {
    return new RunRecord(
        sc.index(),
        sc.name(),
        sc.kind(),
        service,
        "",
        "",
        "NOT_RUN",
        "",
        at,
        null,
        Double.NaN,
        Double.NaN,
        0,
        0,
        0,
        0,
        true,
        note);
  }

  private void saveRaw(String dirName, List<Sample> samples, JsonObject rollout, String id)
      throws IOException {
    Path dir = Files.createDirectories(settings.outDir().resolve("runs").resolve(dirName));
    try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(dir.resolve("requests.csv")))) {
      w.println(Sample.CSV_HEADER);
      samples.forEach(s -> w.println(s.toCsv()));
    }
    var gson = new GsonBuilder().setPrettyPrinting().create();
    Files.writeString(dir.resolve("rollout.json"), gson.toJson(rollout), StandardCharsets.UTF_8);
    try {
      Files.writeString(
          dir.resolve("decisions.json"), gson.toJson(api.decisions(id)), StandardCharsets.UTF_8);
    } catch (IOException e) {
      Files.writeString(
          dir.resolve("decisions.json"),
          "\"could not be read: " + e.getMessage().replace('"', '\'') + "\"");
    }
  }

  private synchronized void record(RunRecord r) throws IOException {
    Files.writeString(
        resultsFile, r.toCsv() + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
  }

  /** Rows already in a results file; empty if there is none. */
  public static List<RunRecord> readResults(Path file) throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    List<RunRecord> out = new ArrayList<>();
    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    for (String line : lines.stream().skip(1).filter(l -> !l.isBlank()).toList()) {
      out.add(RunRecord.fromCsv(line));
    }
    return out;
  }

  /** Exposed for the report's "what was planned" line. */
  static Map<Scenario.Kind, Long> countByKind(List<Scenario> plan) {
    return plan.stream()
        .collect(
            java.util.stream.Collectors.groupingBy(
                Scenario::kind, java.util.stream.Collectors.counting()));
  }
}
