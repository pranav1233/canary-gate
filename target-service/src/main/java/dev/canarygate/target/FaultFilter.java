package dev.canarygate.target;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stamps every response with the serving revision and applies injected faults to /api/** requests.
 *
 * <p>The health and info endpoints are never faulted, so a faulty revision still becomes Ready and
 * is judged on live traffic, which is the situation a canary analysis has to catch.
 */
public class FaultFilter extends OncePerRequestFilter {

  static final String REVISION_HEADER = "X-Revision";

  private final FaultInjector injector;
  private final String revision;

  public FaultFilter(FaultInjector injector, String revision) {
    this.injector = injector;
    this.revision = revision;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader(REVISION_HEADER, revision);
    if (!request.getRequestURI().startsWith("/api/")) {
      chain.doFilter(request, response);
      return;
    }
    FaultInjector.Outcome outcome = injector.decide();
    if (outcome.delayMs() > 0) {
      try {
        Thread.sleep(outcome.delayMs());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        return;
      }
    }
    if (outcome.fail()) {
      response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":\"injected fault\"}");
      return;
    }
    chain.doFilter(request, response);
  }
}
