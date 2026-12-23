package dev.canarygate.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FaultFilterTest {

  private static MockMvc mvc(FaultProperties faults) {
    FaultInjector injector = new FaultInjector(faults);
    return MockMvcBuilders.standaloneSetup(
            new OrderController(), new OpsController(injector, "rev-7", "1.2.3"))
        .addFilters(new FaultFilter(injector, "rev-7"))
        .build();
  }

  @Test
  void healthyRevisionServesApiAndStampsRevision() throws Exception {
    mvc(FaultProperties.none())
        .perform(get("/api/orders/abc"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Revision", "rev-7"))
        .andExpect(jsonPath("$.id").value("abc"));
  }

  @Test
  void orderResponseIsDeterministic() throws Exception {
    MockMvc mvc = mvc(FaultProperties.none());
    String first =
        mvc.perform(get("/api/orders/o-1")).andReturn().getResponse().getContentAsString();
    String second =
        mvc.perform(get("/api/orders/o-1")).andReturn().getResponse().getContentAsString();
    assertThat(first).isEqualTo(second);
  }

  @Test
  void createReturns201() throws Exception {
    mvc(FaultProperties.none())
        .perform(
            post("/api/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"totalCents\": 1250}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.totalCents").value(1250))
        .andExpect(jsonPath("$.status").value("NEW"));
  }

  @Test
  void injectedErrorsReturn500WithRevisionHeader() throws Exception {
    mvc(new FaultProperties(1.0, 0, 0, null))
        .perform(get("/api/orders/abc"))
        .andExpect(status().isInternalServerError())
        .andExpect(header().string("X-Revision", "rev-7"))
        .andExpect(jsonPath("$.error").value("injected fault"));
  }

  @Test
  void healthAndInfoAreNeverFaulted() throws Exception {
    MockMvc mvc = mvc(new FaultProperties(1.0, 0, 0, null));
    mvc.perform(get("/healthz")).andExpect(status().isOk());
    mvc.perform(get("/info"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revision").value("rev-7"))
        .andExpect(jsonPath("$.version").value("1.2.3"))
        .andExpect(jsonPath("$.faults.errorRate").value(1.0));
  }

  @Test
  void injectedLatencyDelaysApiRequests() throws Exception {
    MockMvc mvc = mvc(new FaultProperties(0.0, 120, 0, null));
    long start = System.nanoTime();
    mvc.perform(get("/api/orders/abc")).andExpect(status().isOk());
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
    assertThat(elapsedMs).isGreaterThanOrEqualTo(120);

    long startHealth = System.nanoTime();
    mvc.perform(get("/healthz")).andExpect(status().isOk());
    assertThat((System.nanoTime() - startHealth) / 1_000_000).isLessThan(100);
  }
}
