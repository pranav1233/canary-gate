package dev.canarygate.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.auth.oauth2.IdToken;
import com.google.auth.oauth2.IdTokenProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * The evaluation runs for hours and Google ID tokens last one hour, so the cache has to replace a
 * token that is expiring and keep reusing one that is not. These tests use a fake provider that
 * mints unsigned tokens with a chosen expiry.
 */
class IdTokenSourceTest {

  private static final String AUDIENCE = "https://target.example";

  /** A provider that numbers its tokens and lets the test choose when each one expires. */
  private static final class FakeProvider implements IdTokenProvider {
    final AtomicInteger issued = new AtomicInteger();
    private final IntFunction<Instant> expiryOfToken;

    FakeProvider(IntFunction<Instant> expiryOfToken) {
      this.expiryOfToken = expiryOfToken;
    }

    @Override
    public IdToken idTokenWithAudience(String targetAudience, List<Option> options)
        throws IOException {
      int n = issued.incrementAndGet();
      String header = b64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
      String payload =
          b64(
              "{\"aud\":\""
                  + targetAudience
                  + "\",\"jti\":\"token-"
                  + n
                  + "\",\"iat\":"
                  + Instant.now().getEpochSecond()
                  + ",\"exp\":"
                  + expiryOfToken.apply(n).getEpochSecond()
                  + "}");
      return IdToken.create(header + "." + payload + "." + b64("unsigned"));
    }

    private static String b64(String json) {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
  }

  @Test
  void aTokenWithTimeLeftIsFetchedOnceAndReused() throws IOException {
    FakeProvider provider = new FakeProvider(n -> Instant.now().plusSeconds(3600));
    IdTokenSource source = IdTokenSource.fromProvider(provider);

    String first = source.token(AUDIENCE);
    String second = source.token(AUDIENCE);
    String third = source.token(AUDIENCE);

    assertThat(provider.issued).hasValue(1);
    assertThat(second).isEqualTo(first);
    assertThat(third).isEqualTo(first);
  }

  @Test
  void aTokenThatIsAboutToExpireIsReplacedAndTheReplacementIsThenReused() throws IOException {
    // The first token has 30 seconds left, which is inside the library's refresh margin; every
    // later one lasts an hour.
    FakeProvider provider = new FakeProvider(n -> Instant.now().plusSeconds(n == 1 ? 30 : 3600));
    IdTokenSource source = IdTokenSource.fromProvider(provider);

    String first = source.token(AUDIENCE);
    String second = source.token(AUDIENCE);
    String third = source.token(AUDIENCE);

    assertThat(second).isNotEqualTo(first);
    assertThat(third).isEqualTo(second);
    assertThat(provider.issued).hasValue(2);
  }

  @Test
  void anAlreadyExpiredTokenIsNeverServedFromTheCache() throws IOException {
    FakeProvider provider = new FakeProvider(n -> Instant.now().minusSeconds(60));
    IdTokenSource source = IdTokenSource.fromProvider(provider);

    source.token(AUDIENCE);
    source.token(AUDIENCE);
    source.token(AUDIENCE);

    assertThat(provider.issued.get()).isGreaterThanOrEqualTo(3);
  }

  @Test
  void eachAudienceGetsItsOwnToken() throws IOException {
    FakeProvider provider = new FakeProvider(n -> Instant.now().plusSeconds(3600));
    IdTokenSource source = IdTokenSource.fromProvider(provider);

    String a = source.token("https://a.example");
    String b = source.token("https://b.example");

    assertThat(a).isNotEqualTo(b);
    assertThat(provider.issued).hasValue(2);
  }
}
