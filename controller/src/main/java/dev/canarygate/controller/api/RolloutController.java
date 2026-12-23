package dev.canarygate.controller.api;

import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.service.RolloutService;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Start, inspect, pause, resume and abort rollouts. */
@RestController
@RequestMapping("/api/v1/rollouts")
class RolloutController {

  /** Body of a start request. {@code env} and {@code config} are optional. */
  record StartBody(
      String service, String image, Map<String, String> env, Map<String, Object> config) {}

  private final RolloutService service;

  RolloutController(RolloutService service) {
    this.service = service;
  }

  @PostMapping
  ResponseEntity<Map<String, Object>> start(@RequestBody StartBody body) {
    Rollout r =
        service.start(
            new RolloutService.StartRequest(
                body.service(), body.image(), body.env(), body.config()));
    return ResponseEntity.created(URI.create("/api/v1/rollouts/" + r.id())).body(r.toMap());
  }

  @GetMapping
  List<Map<String, Object>> list(@RequestParam(defaultValue = "20") int limit) {
    return service.list(Math.max(1, Math.min(limit, 100))).stream().map(Rollout::toMap).toList();
  }

  @GetMapping("/{id}")
  Map<String, Object> get(@PathVariable String id) {
    return service.get(id).toMap();
  }

  @GetMapping("/{id}/decisions")
  List<Map<String, Object>> decisions(@PathVariable String id) {
    return service.decisions(id);
  }

  @PostMapping("/{id}/pause")
  Map<String, Object> pause(@PathVariable String id) {
    return service.pause(id).toMap();
  }

  @PostMapping("/{id}/resume")
  Map<String, Object> resume(@PathVariable String id) {
    return service.resume(id).toMap();
  }

  @PostMapping("/{id}/abort")
  Map<String, Object> abort(@PathVariable String id) {
    return service.abort(id).toMap();
  }
}
