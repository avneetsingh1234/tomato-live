package live;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class Routes {
  private final JdbcTemplate db;
  private final double pickups, drops, detour;

  Routes(
      JdbcTemplate db,
      @Value("${BATCH_PICKUP_KM:1}") double pickups,
      @Value("${BATCH_DROPOFF_KM:2}") double drops,
      @Value("${BATCH_DETOUR_KM:1.5}") double detour) {
    this.db = db;
    this.pickups = pickups;
    this.drops = drops;
    this.detour = detour;
  }

  record Point(double lat, double lng) {
    double to(Point p) {
      return Dispatch.km(lat, lng, p.lat, p.lng);
    }
  }

  record Trip(String id, Point pickup, Point drop, boolean collected) {
    double solo(Point start) {
      return collected ? start.to(drop) : start.to(pickup) + pickup.to(drop);
    }
  }

  record Stop(String orderId, String action, Point location, int etaSeconds) {}

  record Plan(List<Stop> stops, double distanceKm, double maxDetourKm) {}

  private static final String SELECT =
      """
      select o.id,p.lat,p.lng,o.lat,o.lng,o.status
      from orders o join actors p on p.id=o.restaurant_id where
      """;

  List<Trip> trips(String where, Object... args) {
    return db.query(
        SELECT + where + " order by o.created,o.id",
        (r, i) ->
            new Trip(
                r.getString(1),
                new Point(r.getDouble(2), r.getDouble(3)),
                new Point(r.getDouble(4), r.getDouble(5)),
                r.getString(6).equals("PICKED_UP")),
        args);
  }

  Trip request(String oid) {
    return trips("o.id=?", oid).getFirst();
  }

  // Called under the worker's immediate transaction. Reservations matter even before acceptance.
  boolean eligible(String rider, Point start, Trip next, double now) {
    var load =
        trips(
            """
            (o.rider_id=? and o.status in ('READY','PICKED_UP')) or
            o.id in (select order_id from offers where rider_id=? and state='open' and expires>?)
            """,
            rider,
            rider,
            now);
    return compatible(load, start, next);
  }

  boolean canAccept(String rider, String oid) {
    var load = trips("o.rider_id=? and o.status in ('READY','PICKED_UP')", rider);
    if (load.isEmpty()) return true;
    var start =
        db.queryForObject(
            "select lat,lng from actors where id=?",
            (r, i) -> new Point(r.getDouble(1), r.getDouble(2)),
            rider);
    return compatible(load, start, request(oid));
  }

  private boolean compatible(List<Trip> load, Point start, Trip next) {
    if (load.isEmpty()) return true;
    if (load.size() != 1) return false;
    Trip first = load.getFirst();
    return !first.collected
        && first.pickup.to(next.pickup) <= pickups
        && first.drop.to(next.drop) <= drops
        && plans(start, List.of(first, next)).stream().anyMatch(p -> p.maxDetourKm <= detour);
  }

  // Explore both pickup orders and both drop orders. Skip pickups already recorded.
  List<Plan> plans(Point start, List<Trip> trips) {
    var choices = new ArrayList<Plan>();
    var orders = trips.size() == 2 ? List.of(trips, trips.reversed()) : List.of(trips);
    for (var pick : orders)
      for (var drop : orders) {
        var stops = new ArrayList<Stop>();
        Point here = start;
        double km = 0, extra = 0;
        int service = 0;
        for (var t : pick)
          if (!t.collected) {
            km += here.to(t.pickup);
            here = t.pickup;
            service += 120;
            stops.add(new Stop(t.id, "PICKUP", here, service + (int) Math.ceil(180 * km)));
          }
        for (var t : drop) {
          km += here.to(t.drop);
          here = t.drop;
          extra = Math.max(extra, km - t.solo(start));
          stops.add(
              new Stop(t.id, "DELIVER", here, Math.max(1, service + (int) Math.ceil(180 * km))));
        }
        choices.add(new Plan(stops, km, extra));
      }
    return choices;
  }

  Plan active(String rider, Point start) {
    var load = trips("o.rider_id=? and o.status in ('READY','PICKED_UP')", rider);
    // Existing assignments must still have an ETA if movement makes every plan exceed the bound.
    return plans(start, load).stream()
        .min(
            Comparator.comparing((Plan p) -> p.maxDetourKm > detour)
                .thenComparingDouble(Plan::distanceKm)
                .thenComparingDouble(Plan::maxDetourKm))
        .orElseThrow();
  }
}
