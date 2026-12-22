package live;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/support")
class SupportController {
  private final SupportService service;

  SupportController(SupportService service) {
    this.service = service;
  }

  record Ask(
      @NotBlank @com.fasterxml.jackson.annotation.JsonProperty("order_id") String orderId,
      @NotBlank @Size(max = 500) @com.fasterxml.jackson.annotation.JsonAlias("message")
          String question) {}

  @Limited(RateLimits.Action.SUPPORT)
  @PostMapping("/ask")
  public Object ask(@Valid @RequestBody Ask request) {
    return service.ask(request.orderId(), request.question());
  }
}

@Service
class SupportService {
  private final SupportAccess access;
  private final SupportProvider provider;

  SupportService(SupportAccess access, SupportProvider provider) {
    this.access = access;
    this.provider = provider;
  }

  Map<String,Object> ask(String id, String question) {
    var tools = access.authorize(id);
    boolean why = Tracking.delayIntent(question);
    var plan = provider.plan(tools,why);
    String focus = plan.map(SupportProvider.Plan::focus).orElse(why ? "delay" : "status");
    // Track local reads independently of the model's optional subset.
    var reads = new LinkedHashMap<String,Object>();
    reads.put("getOrderStatus", tools.getOrderStatus());
    var delay = tools.classifyDelayReason();
    reads.put("classifyDelayReason", delay);
    var eta = tools.calculateETA();
    var location = tools.getRiderLocation();
    var events = tools.getOrderTimeline();
    reads.put("calculateETA", eta);
    reads.put("getRiderLocation", location);
    reads.put("getOrderTimeline", events);

    // The model may choose emphasis, never customer-visible facts or arbitrary text.
    Map<String,String> facts = new LinkedHashMap<>();
    facts.put("status","Order status is " + reads.get("getOrderStatus") + ".");
    facts.put("delay",delay.description());
    if (location instanceof Map<?,?> point)
      facts.put("location","Last recorded rider coordinates are " + point.get("lat") + ", "
          + point.get("lng") + ".");
    if (eta != null) facts.put("eta","Estimated delivery in " + (int)Math.ceil(eta/60.0) + " min.");
    if (focus.equals("timeline") && !events.isEmpty())
      facts.put("timeline","Recorded events: " + String.join(", ",events.stream()
          .map(e -> String.valueOf(e.get("event"))).toList()) + ".");
    List<String> sentences = new ArrayList<>();
    if (facts.containsKey(focus)) sentences.add(facts.remove(focus));
    sentences.addAll(facts.values());
    if (why && !"CLOSED".equals(delay.legacy())) {
      if ("NO_DELAY".equals(delay.code())) sentences.add("No delay threshold has been exceeded.");
      sentences.add("No specific cause is confirmed.");
    }
    var modelCalls = plan.map(SupportProvider.Plan::calls).orElse(List.of());
    return Map.of("answer",String.join(" ",sentences),"order",tools.order(),
        "delay_reason",delay.legacy(),"delay_classification",delay.code(),
        "tools",reads.keySet(),"model_tools",modelCalls,"timeline",events,
        "response_mode",plan.isPresent() ? "llm" : "fallback");
  }
}
