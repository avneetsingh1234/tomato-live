package live;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// All database access finishes before any provider I/O.
@Component
class SupportAccess {
  private final Tracking tracking;
  private final JdbcTemplate db;
  private final SupportLimits limits = new SupportLimits();

  SupportAccess(Tracking tracking, JdbcTemplate db) {
    this.tracking = tracking;
    this.db = db;
  }

  @Transactional(readOnly = true)
  public SupportTools authorize(String id) {
    var api = tracking.api;
    var order = api.order(id);
    Tomato.allow(Tomato.role("customer") && api.owns(order, "customer_id"));
    limits.consume(Tomato.user().getSubject());
    var snapshot = tracking.lookupOrder(id);
    var timeline = db.queryForList(
        "select event,occurred from order_events where order_id=? order by seq", id);
    return new SupportTools(snapshot, timeline, Tomato.now());
  }
}

// A request-scoped capability. No method accepts an identifier or SQL.
record SupportTools(Map<String,Object> order, List<Map<String,Object>> timeline, double asOf) {
  static final List<String> NAMES = List.of("getOrderStatus", "getRiderLocation",
      "calculateETA", "classifyDelayReason", "getOrderTimeline");

  String getOrderStatus() { return (String) order.get("status"); }
  Object getRiderLocation() { return order.get("rider_location"); }
  Integer calculateETA() { return (Integer) order.get("eta_seconds"); }
  List<Map<String,Object>> getOrderTimeline() { return timeline; }

  record Delay(String code, String legacy, String description) {}

  Delay classifyDelayReason() {
    double elapsed = asOf - Dispatch.num(order,"changed");
    boolean assigned = order.get("rider_id") != null;
    var unknown = new Delay("UNKNOWN","UNKNOWN","There is insufficient information to assess delay.");
    if (elapsed < 0 || getOrderStatus() == null) return unknown;
    return switch (getOrderStatus()) {
      case "PLACED" -> Dispatch.num(order,"paid") == 0
          ? new Delay("PAYMENT_PENDING","AWAITING_PAYMENT","Payment has not been recorded.")
          : new Delay("RESTAURANT_CONFIRMATION_PENDING","AWAITING_RESTAURANT",
              "Payment is recorded and the restaurant has not accepted yet.");
      case "ACCEPTED" -> elapsed > 900
          ? new Delay("PREPARATION_DELAY","LONG_PREPARATION","Preparation has exceeded 15 minutes.")
          : new Delay("NO_DELAY","PREPARING","The restaurant has accepted the order.");
      case "READY", "PICKED_UP" -> {
        boolean ready = "READY".equals(getOrderStatus());
        if (ready && !assigned) yield new Delay("RIDER_UNAVAILABLE","SEARCHING_FOR_RIDER",
            "No rider has been assigned yet.");
        if (!assigned || order.get("online") == null) yield unknown;
        if (Boolean.FALSE.equals(order.get("online"))) yield new Delay("RIDER_OFFLINE",
            "STALE_LOCATION","No rider location update has arrived for at least 60 seconds.");
        if (ready) yield elapsed > 600
            ? new Delay("PICKUP_DELAY","LONG_PICKUP","Pickup has been pending for over 10 minutes.")
            : new Delay("NO_DELAY","AWAITING_PICKUP","A rider is assigned and pickup is pending.");
        yield elapsed > 1800
            ? new Delay("DELIVERY_DELAY","LONG_TRANSIT","Transit has exceeded 30 minutes.")
            : new Delay("NO_DELAY","IN_TRANSIT","The rider has picked up your order.");
      }
      case "CANCELLED","DELIVERED" -> new Delay("NO_DELAY","CLOSED","This order is closed.");
      default -> unknown;
    };
  }

  // Minimize provider data. Exact positions and timestamps stay inside the application.
  Object invoke(String name) {
    return switch (name) {
      case "getOrderStatus" -> Map.of("status",getOrderStatus());
      case "getRiderLocation" -> Map.of("location",getRiderLocation() == null ? "unavailable"
          : Boolean.TRUE.equals(order.get("online")) ? "recent" : "stale");
      case "calculateETA" -> Collections.singletonMap("eta_seconds",calculateETA());
      case "classifyDelayReason" -> Map.of("delay_classification",classifyDelayReason().code());
      case "getOrderTimeline" -> Map.of("events",getOrderTimeline().stream()
          .map(row -> row.get("event")).toList());
      default -> throw new IllegalArgumentException("Unknown tool");
    };
  }
}
