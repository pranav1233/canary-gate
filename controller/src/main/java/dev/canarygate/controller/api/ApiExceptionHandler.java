package dev.canarygate.controller.api;

import dev.canarygate.controller.domain.RolloutException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain errors to HTTP statuses. Anything unexpected stays a 500, so Cloud Tasks retries. */
@RestControllerAdvice
class ApiExceptionHandler {

  @ExceptionHandler(RolloutException.NotFound.class)
  ResponseEntity<Map<String, String>> notFound(RolloutException e) {
    return error(HttpStatus.NOT_FOUND, e);
  }

  @ExceptionHandler({RolloutException.Conflict.class, RolloutException.IllegalTransition.class})
  ResponseEntity<Map<String, String>> conflict(RolloutException e) {
    return error(HttpStatus.CONFLICT, e);
  }

  @ExceptionHandler(RolloutException.Invalid.class)
  ResponseEntity<Map<String, String>> invalid(RolloutException e) {
    return error(HttpStatus.BAD_REQUEST, e);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException e) {
    return ResponseEntity.badRequest()
        .body(Map.of("error", "request body is missing or not valid JSON"));
  }

  private static ResponseEntity<Map<String, String>> error(HttpStatus status, RolloutException e) {
    return ResponseEntity.status(status).body(Map.of("error", String.valueOf(e.getMessage())));
  }
}
