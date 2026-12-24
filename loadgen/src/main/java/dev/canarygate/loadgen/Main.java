package dev.canarygate.loadgen;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Command line entry point.
 *
 * <pre>
 *   loadgen run    --url URL [--rps 10] [--duration 60] [--out requests.csv] [--impersonate SA | --adc]
 *   loadgen eval   --controller URL --targets name=url[,name=url...] --image IMAGE --out DIR
 *                  [--rps 10] [--healthy 20] [--hard 10] [--statistical 10] [--subtle 10]
 *                  [--seed 42] [--impersonate SA | --adc] [--poll-seconds 10] [--timeout-minutes 180]
 *                  [--plan] [--no-auth]
 *   loadgen report --dir DIR
 * </pre>
 */
public final class Main {

  private Main() {}

  public static void main(String[] argv) throws Exception {
    if (argv.length == 0) {
      usage();
      System.exit(2);
    }
    Args args = Args.parse(List.of(argv).subList(1, argv.length));
    switch (argv[0]) {
      case "run" -> run(args);
      case "eval" -> eval(args);
      case "report" -> report(args);
      default -> {
        usage();
        System.exit(2);
      }
    }
  }

  // ------------------------------------------------------------------------------------ run

  private static void run(Args a) throws Exception {
    URI url = URI.create(a.required("url"));
    double rps = a.number("rps", 10);
    long seconds = (long) a.number("duration", 60);
    IdTokenSource tokens = trafficTokens(a);
    LoadRunner.Config config =
        new LoadRunner.Config(
            url, rps, 500, (long) a.number("seed", 1), Duration.ofSeconds(30), tokens);
    Path out = Path.of(a.get("out", "requests.csv"));
    try (LoadRunner runner = new LoadRunner(config)) {
      runner.start();
      System.out.printf("sending %.1f requests/s to %s for %d s%n", rps, url, seconds);
      Thread.sleep(Duration.ofSeconds(seconds));
      runner.stop();
      List<Sample> samples = runner.drain();
      try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
        w.println(Sample.CSV_HEADER);
        samples.forEach(s -> w.println(s.toCsv()));
      }
      long errors = samples.stream().filter(s -> s.isServerError() || s.status() == 0).count();
      System.out.printf("%d requests, %d failed, written to %s%n", samples.size(), errors, out);
    }
  }

  // ----------------------------------------------------------------------------------- eval

  /** Minutes per rollout by kind, from the offline simulation. An estimate, not a measurement. */
  private static double estimatedMinutes(Scenario.Kind kind) {
    return switch (kind) {
      case HEALTHY -> 33;
      case HARD_LIMIT -> 10;
      case STATISTICAL -> 12;
      case SUBTLE -> 17;
    };
  }

  private static void eval(Args a) throws Exception {
    Scenario.Counts counts =
        new Scenario.Counts(
            (int) a.number("healthy", 20),
            (int) a.number("hard", 10),
            (int) a.number("statistical", 10),
            (int) a.number("subtle", 10));
    long seed = (long) a.number("seed", 42);
    List<Scenario> plan = Scenario.plan(counts, seed);

    Map<String, String> targets = new LinkedHashMap<>();
    for (String pair : a.required("targets").split(",")) {
      String[] kv = pair.split("=", 2);
      if (kv.length != 2) {
        throw new IllegalArgumentException("--targets expects name=url[,name=url]: " + pair);
      }
      targets.put(kv[0], kv[1]);
    }
    double rps = a.number("rps", 10);
    double serviceMinutes = plan.stream().mapToDouble(s -> estimatedMinutes(s.kind())).sum();
    System.out.printf(
        "plan: %d rollouts (%d healthy, %d hard-limit, %d statistical, %d subtle), seed %d%n",
        plan.size(),
        counts.healthy(),
        counts.hardLimit(),
        counts.statistical(),
        counts.subtle(),
        seed);
    System.out.printf(
        "estimate (from the offline simulation, real runs add deploy and ingestion delay): "
            + "%.1f service-hours, about %.1f hours on %d target(s), about %.2f million requests at %.0f rps%n",
        serviceMinutes / 60,
        serviceMinutes / 60 / targets.size(),
        targets.size(),
        serviceMinutes * 60 * rps / 1e6,
        rps);
    if (a.flag("plan")) {
      return;
    }

    Path out = Path.of(a.required("out"));
    Files.createDirectories(out);
    writePlan(out.resolve("plan.csv"), plan);

    // --adc: this process's own identity (a Cloud Run Job); otherwise the operator's, through
    // gcloud.
    IdTokenSource controllerTokens =
        a.flag("no-auth")
            ? IdTokenSource.NONE
            : a.flag("adc") ? IdTokenSource.adc() : IdTokenSource.gcloud();
    IdTokenSource targetTokens = trafficTokens(a);
    ControllerApi api = ControllerApi.http(URI.create(a.required("controller")), controllerTokens);

    List<String> names = new ArrayList<>(targets.keySet());
    Evaluation.Settings settings =
        new Evaluation.Settings(
            names,
            a.required("image"),
            out,
            Duration.ofSeconds((long) a.number("poll-seconds", 10)),
            Duration.ofMinutes((long) a.number("timeout-minutes", 180)),
            2);
    Evaluation evaluation =
        new Evaluation(
            settings,
            api,
            service ->
                new LoadRunner(
                    new LoadRunner.Config(
                        URI.create(targets.get(service)),
                        rps,
                        500,
                        seed + names.indexOf(service),
                        Duration.ofSeconds(30),
                        targetTokens)),
            Evaluation.TimeSource.SYSTEM);

    Instant began = Instant.now();
    List<RunRecord> results = evaluation.run(plan);
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("Started", began.toString());
    facts.put("Finished", Instant.now().toString());
    facts.put("Seed", String.valueOf(seed));
    facts.put("Target services", String.join(", ", names));
    facts.put("Load per service", rps + " requests/s");
    facts.put("Image", a.required("image"));
    Files.writeString(
        out.resolve("report.md"), Report.render(results, facts), StandardCharsets.UTF_8);
    System.out.println("report written to " + out.resolve("report.md"));
  }

  private static void writePlan(Path file, List<Scenario> plan) throws IOException {
    try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
      w.println("run,scenario,kind,fault_error_rate,fault_latency_ms");
      for (Scenario s : plan) {
        w.printf(
            "%d,%s,%s,%s,%s%n",
            s.index(),
            s.name(),
            s.kind(),
            s.env().get("FAULT_ERROR_RATE"),
            s.env().get("FAULT_LATENCY_MS"));
      }
    }
  }

  // --------------------------------------------------------------------------------- report

  private static void report(Args a) throws IOException {
    Path dir = Path.of(a.required("dir"));
    List<RunRecord> results = Evaluation.readResults(dir.resolve("results.csv"));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("Source", dir.resolve("results.csv").toString());
    String text = Report.render(results, facts);
    Files.writeString(dir.resolve("report.md"), text, StandardCharsets.UTF_8);
    System.out.print(text);
  }

  /** Who the traffic is sent as: the process itself, an impersonated account, or nobody. */
  private static IdTokenSource trafficTokens(Args a) throws Exception {
    if (a.flag("adc")) {
      return IdTokenSource.adc();
    }
    return a.has("impersonate")
        ? IdTokenSource.impersonating(a.get("impersonate"))
        : IdTokenSource.NONE;
  }

  private static void usage() {
    System.err.println(
        "usage:\n"
            + "  loadgen run    --url URL [--rps 10] [--duration 60] [--out requests.csv] [--impersonate SA]\n"
            + "  loadgen eval   --controller URL --targets name=url[,...] --image IMAGE --out DIR [--plan] ...\n"
            + "  loadgen report --dir DIR");
  }

  /** Minimal {@code --key value} / {@code --flag} parser. */
  static final class Args {
    private final Map<String, String> values = new LinkedHashMap<>();

    static Args parse(List<String> tokens) {
      Args a = new Args();
      for (int i = 0; i < tokens.size(); i++) {
        String t = tokens.get(i);
        if (!t.startsWith("--")) {
          throw new IllegalArgumentException("unexpected argument " + t);
        }
        String key = t.substring(2);
        boolean hasValue = i + 1 < tokens.size() && !tokens.get(i + 1).startsWith("--");
        a.values.put(key, hasValue ? tokens.get(++i) : "true");
      }
      return a;
    }

    boolean has(String k) {
      return values.containsKey(k);
    }

    boolean flag(String k) {
      return "true".equals(values.get(k));
    }

    String get(String k) {
      return values.get(k);
    }

    String get(String k, String fallback) {
      return values.getOrDefault(k, fallback);
    }

    String required(String k) {
      String v = values.get(k);
      if (v == null) {
        throw new IllegalArgumentException("missing --" + k);
      }
      return v;
    }

    double number(String k, double fallback) {
      return values.containsKey(k) ? Double.parseDouble(values.get(k)) : fallback;
    }
  }
}
