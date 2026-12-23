package dev.canarygate.controller.api;

import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.service.RolloutService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints called by Cloud Tasks and Cloud Scheduler. Cloud Run IAM is the access control: the
 * only invokers are the operator and the tasks service account (design doc section 7).
 */
@RestController
class InternalController {

  /** A wake-up: which rollout, and the {@code seq} the task was created for. */
  record AdvanceBody(String rolloutId, long seq) {}

  private final RolloutService service;

  InternalController(RolloutService service) {
    this.service = service;
  }

  /**
   * 2xx acknowledges the task (done, or stale and ignored). 503 asks Cloud Tasks to retry, which is
   * the answer for a task that arrived before its state was committed. A thrown error becomes a
   * 500, which also retries.
   */
  @PostMapping("/internal/tasks/advance")
  ResponseEntity<Map<String, String>> advance(@RequestBody AdvanceBody body) {
    if (body.rolloutId() == null || body.rolloutId().isBlank() || body.seq() < 1) {
      throw new RolloutException.Invalid("rolloutId and a positive seq are required");
    }
    RolloutService.HandleResult result = service.handle(body.rolloutId(), body.seq());
    HttpStatus status =
        result == RolloutService.HandleResult.RETRY
            ? HttpStatus.SERVICE_UNAVAILABLE
            : HttpStatus.OK;
    return ResponseEntity.status(status).body(Map.of("result", result.name()));
  }

  /** Safety net for lost tasks; called every few minutes by Cloud Scheduler. */
  @PostMapping("/internal/sweep")
  Map<String, Integer> sweep() {
    return Map.of("reenqueued", service.sweep());
  }
}
