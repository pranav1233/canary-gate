package dev.canarygate.controller.adapters.firestore;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.OAuth2Credentials;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.testcontainers.gcloud.FirestoreEmulatorContainer;
import org.testcontainers.utility.DockerImageName;

/** One Firestore emulator per test JVM, shared by the integration tests. */
final class EmulatorSupport {

  static final String IMAGE = "gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators";

  private static FirestoreEmulatorContainer container;

  private EmulatorSupport() {}

  static synchronized FirestoreEmulatorContainer emulator() {
    if (container == null) {
      container = new FirestoreEmulatorContainer(DockerImageName.parse(IMAGE));
      container.start();
    }
    return container;
  }

  /** A client for the emulator; credentials are not needed, but the client wants some. */
  static Firestore client() {
    return FirestoreOptions.newBuilder()
        .setProjectId("canary-gate-test")
        .setHost(emulator().getEmulatorEndpoint())
        .setCredentials(OAuth2Credentials.create(new AccessToken("owner", null)))
        .build()
        .getService();
  }
}
