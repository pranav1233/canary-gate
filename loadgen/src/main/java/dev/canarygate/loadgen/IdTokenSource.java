package dev.canarygate.loadgen;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.IdTokenCredentials;
import com.google.auth.oauth2.IdTokenProvider;
import com.google.auth.oauth2.ImpersonatedCredentials;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Supplies Google-signed ID tokens for Cloud Run services. No keys, no secrets stored. */
public interface IdTokenSource {

  /** A token for the given audience (the service URL), or null if no authentication is wanted. */
  String token(String audience) throws IOException;

  /** For local runs against an unauthenticated server. */
  IdTokenSource NONE = audience -> null;

  /**
   * The load generator's identity: the caller's Application Default Credentials impersonate a
   * service account (which needs {@code run.invoker} on the target). The caller needs {@code
   * roles/iam.serviceAccountTokenCreator} on that service account.
   */
  static IdTokenSource impersonating(String serviceAccountEmail) throws IOException {
    GoogleCredentials source = GoogleCredentials.getApplicationDefault();
    ImpersonatedCredentials impersonated =
        ImpersonatedCredentials.create(
            source,
            serviceAccountEmail,
            null,
            List.of("https://www.googleapis.com/auth/cloud-platform"),
            3600);
    return fromProvider(impersonated);
  }

  /**
   * The identity this process runs as, taken from Application Default Credentials. On a Cloud Run
   * Job that is the job's own service account, whose tokens the metadata server signs, so nothing
   * has to be configured or stored. The service account needs {@code run.invoker} on every service
   * it calls.
   */
  static IdTokenSource adc() throws IOException {
    GoogleCredentials credentials = GoogleCredentials.getApplicationDefault();
    if (!(credentials instanceof IdTokenProvider provider)) {
      throw new IOException(
          "the Application Default Credentials ("
              + credentials.getClass().getSimpleName()
              + ") cannot mint ID tokens; run this on Cloud Run or use --impersonate");
    }
    return fromProvider(provider);
  }

  /**
   * Wraps any ID-token provider with a per-audience cache that fetches a new token once the cached
   * one is expired or about to expire. A long evaluation outlives a token's one-hour lifetime, so
   * this must hold for hours, not minutes.
   */
  static IdTokenSource fromProvider(IdTokenProvider provider) {
    Map<String, IdTokenCredentials> byAudience = new ConcurrentHashMap<>();
    return audience -> {
      IdTokenCredentials c =
          byAudience.computeIfAbsent(
              audience,
              a ->
                  IdTokenCredentials.newBuilder()
                      .setIdTokenProvider(provider)
                      .setTargetAudience(a)
                      .build());
      c.refreshIfExpired(); // cached until shortly before expiry
      return c.getIdToken().getTokenValue();
    };
  }

  /**
   * The operator's own identity, through the gcloud CLI they are already logged in with. Used to
   * call the controller API, where the operator has {@code run.invoker}.
   */
  static IdTokenSource gcloud() {
    return new IdTokenSource() {
      private volatile String cached;
      private volatile Instant fetchedAt = Instant.MIN;

      @Override
      public synchronized String token(String audience) throws IOException {
        if (cached == null || Duration.between(fetchedAt, Instant.now()).toMinutes() >= 30) {
          cached = run("gcloud", "auth", "print-identity-token");
          fetchedAt = Instant.now();
        }
        return cached;
      }

      private String run(String... command) throws IOException {
        Process p = new ProcessBuilder(command).redirectErrorStream(false).start();
        try {
          String out = new String(p.getInputStream().readAllBytes()).trim();
          if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0 || out.isEmpty()) {
            throw new IOException(
                "`" + String.join(" ", command) + "` failed; is gcloud logged in?");
          }
          return out;
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted", e);
        }
      }
    };
  }
}
