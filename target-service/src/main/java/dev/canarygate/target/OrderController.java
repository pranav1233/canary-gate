package dev.canarygate.target;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The business API of the demo target. Deterministic and stateless on purpose. */
@RestController
public class OrderController {

  /** An order as returned by the API. */
  public record Order(String id, String status, long totalCents) {}

  private static final String[] STATUSES = {"NEW", "PAID", "SHIPPED", "DELIVERED"};

  private final AtomicLong created = new AtomicLong();

  @GetMapping("/api/orders/{id}")
  public Order get(@PathVariable String id) {
    int h = Math.floorMod(id.hashCode(), 1_000_000);
    return new Order(id, STATUSES[h % STATUSES.length], 1_000L + h % 50_000);
  }

  @PostMapping("/api/orders")
  @ResponseStatus(HttpStatus.CREATED)
  public Order create(@RequestBody Map<String, Object> body) {
    long n = created.incrementAndGet();
    long total = body.get("totalCents") instanceof Number number ? number.longValue() : 0L;
    return new Order("ord-" + n, "NEW", total);
  }
}
