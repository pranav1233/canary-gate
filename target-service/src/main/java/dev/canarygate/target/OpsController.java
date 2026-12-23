package dev.canarygate.target;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Health and build info. Lives outside /api so injected faults never touch it. */
@RestController
public class OpsController {

  private final FaultInjector injector;
  private final String revision;
  private final String version;

  public OpsController(
      FaultInjector injector,
      @Value("${app.revision}") String revision,
      @Value("${app.version}") String version) {
    this.injector = injector;
    this.revision = revision;
    this.version = version;
  }

  @GetMapping("/healthz")
  public String health() {
    return "ok";
  }

  @GetMapping("/info")
  public Map<String, Object> info() {
    FaultProperties f = injector.properties();
    Map<String, Object> faults = new LinkedHashMap<>();
    faults.put("errorRate", f.errorRate());
    faults.put("latencyMs", f.latencyMs());
    faults.put("latencyJitterMs", f.latencyJitterMs());
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("revision", revision);
    info.put("version", version);
    info.put("faults", faults);
    return info;
  }
}
