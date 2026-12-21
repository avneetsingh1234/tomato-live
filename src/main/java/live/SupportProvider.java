package live;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class SupportProvider {
  private final HttpClient client = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
  private final ObjectMapper json;
  private final String endpoint, model, key;
  private final int timeout;

  record Plan(String focus, List<String> calls) {}

  SupportProvider(ObjectMapper mapper,
      @Value("${SUPPORT_AI_URL:}") String endpoint,
      @Value("${SUPPORT_AI_MODEL:}") String model,
      @Value("${SUPPORT_AI_KEY:}") String key,
      @Value("${SUPPORT_AI_TIMEOUT_MS:4000}") String timeout) {
    this.json = mapper.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    this.endpoint = endpoint;
    this.model = model;
    this.key = key;
    this.timeout = timeoutMillis(timeout);
  }

  private static int timeoutMillis(String value) {
    try {
      return Math.clamp(Integer.parseInt(value), 100, 8000);
    } catch (NumberFormatException invalid) {
      return 4000;
    }
  }

  Optional<Plan> plan(SupportTools tools, boolean why) {
    if (key.isBlank() || endpoint.isBlank() || model.isBlank()) return Optional.empty();
    // Include response body reads and all model turns in one wall-clock budget.
    var task = new FutureTask<>(() -> converse(tools, why));
    Thread.startVirtualThread(task);
    try {
      return Optional.of(task.get(timeout, TimeUnit.MILLISECONDS));
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException ex) {
      // Never return or log provider responses, headers or configuration.
    } finally {
      task.cancel(true);
    }
    return Optional.empty();
  }

  private Plan converse(SupportTools tools, boolean why) throws Exception {
    URI uri = URI.create(endpoint);
    require(uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null);
    require("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
        && Set.of("localhost","127.0.0.1","[::1]").contains(uri.getHost())));
    var definitions = SupportTools.NAMES.stream().map(name -> Map.of("type","function",
        "function",Map.of("name",name,"parameters",Map.of("type","object",
            "properties", Map.of(),"additionalProperties",false)))).toList();
    List<Object> messages = new ArrayList<>();
    messages.add(Map.of("role","system","content","""
        Use only the supplied read-only tools for the current order. Call getOrderStatus and
        classifyDelayReason together, plus relevant optional tools. All arguments must be {}.
        Then return ONLY a JSON object with three strings: status and delay_classification
        copied exactly from the tools, and focus. Choose focus from status, delay, location,
        eta or timeline. For location, eta or timeline call the corresponding tool first.
        No prose or other keys. At most two batches of tool calls.
        """));
    messages.add(Map.of("role","user","content",why ? "Why is my order late?" : "Where is my order?"));
    var names = new LinkedHashSet<String>();
    var ids = new HashSet<String>();
    for (int round = 0; round < 3; round++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      var payload = Map.of("model",model,"messages",messages,"tools",definitions,
          "tool_choice",round == 0 ? "required" : round == 2 ? "none" : "auto");
      var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeout))
          .header("Authorization","Bearer " + key).header("Content-Type","application/json")
          .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
      var response = client.send(request,HttpResponse.BodyHandlers.ofInputStream());
      JsonNode message;
      try (var body = response.body()) {
        require(response.statusCode() == 200);
        byte[] bytes = body.readNBytes(65537);
        require(bytes.length <= 65536);
        message = json.readTree(bytes).at("/choices/0/message");
      }
      require("assistant".equals(message.path("role").asText()));
      var calls = message.path("tool_calls");
      if (calls.isMissingNode() || calls.isNull() || (calls.isArray() && calls.isEmpty())) {
        require(names.containsAll(List.of("getOrderStatus","classifyDelayReason")));
        var finalJson = json.readTree(message.path("content").textValue());
        require(finalJson.isObject() && finalJson.size() == 3
            && tools.getOrderStatus().equals(finalJson.path("status").textValue())
            && tools.classifyDelayReason().code().equals(finalJson.path("delay_classification").textValue()));
        String focus = finalJson.path("focus").textValue();
        String required = switch (focus) {
          case "status" -> "getOrderStatus";
          case "delay" -> "classifyDelayReason";
          case "location" -> "getRiderLocation";
          case "eta" -> "calculateETA";
          case "timeline" -> "getOrderTimeline";
          default -> throw new IllegalArgumentException();
        };
        require(names.contains(required));
        return new Plan(focus,List.copyOf(names));
      }
      require(round < 2 && calls.isArray() && calls.size() + names.size() <= SupportTools.NAMES.size());
      messages.add(Map.of("role","assistant","tool_calls",calls));
      for (var call : calls) {
        var fn = call.path("function");
        String name = fn.path("name").textValue(), id = call.path("id").textValue();
        require("function".equals(call.path("type").textValue()) && id != null && !id.isBlank()
            && ids.add(id) && SupportTools.NAMES.contains(name) && names.add(name));
        var args = json.readTree(fn.path("arguments").textValue());
        require(args.isObject() && args.isEmpty());
        messages.add(Map.of("role","tool","tool_call_id",id,
            "content",json.writeValueAsString(tools.invoke(name))));
      }
    }
    throw new IllegalStateException();
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("Invalid support protocol");
  }
}
