package dev.canarygate.loadgen;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** The slice of the controller's REST API the evaluation uses. */
public interface ControllerApi {

  JsonObject start(String service, String image, Map<String, String> env) throws IOException;

  JsonObject get(String rolloutId) throws IOException;

  JsonArray decisions(String rolloutId) throws IOException;

  /** Asks the controller to roll back; used only to stop a rollout that overran its time limit. */
  JsonObject abort(String rolloutId) throws IOException;

  /** Over HTTP, authenticated with ID tokens whose audience is the controller URL. */
  static ControllerApi http(URI baseUrl, IdTokenSource tokens) {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    Gson gson = new Gson();
    return new ControllerApi() {
      private String call(String method, String path, String body) throws IOException {
        HttpRequest.Builder b =
            HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(Duration.ofSeconds(60));
        String token = tokens.token(baseUrl.toString());
        if (token != null) {
          b.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
          b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
          b.header("Content-Type", "application/json")
              .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        try {
          HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
          if (r.statusCode() / 100 != 2) {
            throw new IOException(method + " " + path + " -> " + r.statusCode() + " " + r.body());
          }
          return r.body();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted", e);
        }
      }

      @Override
      public JsonObject start(String service, String image, Map<String, String> env)
          throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", service);
        body.put("image", image);
        body.put("env", env);
        return JsonParser.parseString(call("POST", "/api/v1/rollouts", gson.toJson(body)))
            .getAsJsonObject();
      }

      @Override
      public JsonObject get(String id) throws IOException {
        return JsonParser.parseString(call("GET", "/api/v1/rollouts/" + id, null))
            .getAsJsonObject();
      }

      @Override
      public JsonArray decisions(String id) throws IOException {
        return JsonParser.parseString(call("GET", "/api/v1/rollouts/" + id + "/decisions", null))
            .getAsJsonArray();
      }

      @Override
      public JsonObject abort(String id) throws IOException {
        return JsonParser.parseString(call("POST", "/api/v1/rollouts/" + id + "/abort", null))
            .getAsJsonObject();
      }
    };
  }
}
