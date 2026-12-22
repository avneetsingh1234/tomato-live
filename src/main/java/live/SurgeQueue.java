package live;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Read once per worker transaction. Zone supply is an estimate, never a reservation. */
@Service
class SurgeQueue {
  private final JdbcTemplate db;
  private final double degrees;
  private final double boostSeconds;

  SurgeQueue(
      JdbcTemplate db,
      @Value("${SURGE_CELL_DEGREES:0.02}") double degrees,
      @Value("${SURGE_MAX_BOOST_SECONDS:10}") double boostSeconds) {
    if (!Double.isFinite(degrees)
        || degrees < 0.0001
        || degrees > 180
        || !Double.isFinite(boostSeconds)
        || boostSeconds < 0
        || boostSeconds > 60)
      throw new IllegalArgumentException("Invalid surge cell size or priority boost");
    this.db = db;
    this.degrees = degrees;
    this.boostSeconds = boostSeconds;
  }

  record Zone(int row, int col) {}

  record Job(String id, double ready, double due, Zone zone) {}

  private Zone zone(double lat, double lng) {
    return new Zone((int) Math.floor(lat / degrees), (int) Math.floor(lng / degrees));
  }

  private static final class Pressure {
    int waiting, slots;

    double shortage() {
      return Math.max(0, waiting - slots) / (waiting + 1.0);
    }
  }

  List<String> next(double now) {
    var due =
        db.query(
            """
            select j.order_id,o.changed,j.due,p.lat,p.lng from jobs j
            join orders o on o.id=j.order_id join actors p on p.id=o.restaurant_id
            where j.due<=? order by j.due,j.rowid limit 100
            """,
            (r, i) ->
                new Job(
                    r.getString(1),
                    r.getDouble(2),
                    r.getDouble(3),
                    zone(r.getDouble(4), r.getDouble(5))),
            now);
    if (boostSeconds == 0 || due.size() < 2) return due.stream().limit(20).map(Job::id).toList();

    var zones = new HashMap<Zone, Pressure>();
    for (var job : due) zones.computeIfAbsent(job.zone, k -> new Pressure());
    if (zones.size() > 1) {
      // Include retries on backoff. Exclude reservations that are still actionable.
      db.query(
          """
          select p.lat,p.lng,count(*) from jobs j
          join orders o on o.id=j.order_id join actors p on p.id=o.restaurant_id
          where not exists(select 1 from offers f where f.order_id=j.order_id
              and f.state='open' and f.expires>?)
          group by p.id
          """,
          r -> {
            var pressure = zones.get(zone(r.getDouble(1), r.getDouble(2)));
            if (pressure != null) pressure.waiting += r.getInt(3);
          },
          now);
      db.query(
          """
          select r.lat,r.lng,min(2,r.capacity)
            -(select count(*) from orders where rider_id=r.id and status='READY')
            -(select count(*) from offers where rider_id=r.id and state='open' and expires>?)
          from actors r where r.role='rider' and r.seen>?
            and not exists(select 1 from orders where rider_id=r.id and status='PICKED_UP')
          """,
          r -> {
            var pressure = zones.get(zone(r.getDouble(1), r.getDouble(2)));
            if (pressure != null) pressure.slots += Math.max(0, r.getInt(3));
          },
          now,
          now - 60);
    }
    // Earlier effective READY times win. The bounded credit cannot outrank
    // an order that became ready more than boostSeconds earlier.
    var oldestDue = due.stream().limit(4).map(Job::id).toList();
    due.sort(
        Comparator.comparingDouble((Job j) -> j.ready - boostSeconds * zones.get(j.zone).shortage())
            .thenComparingDouble(Job::due)
            .thenComparing(Job::id));
    var selected = new LinkedHashSet<String>();
    due.stream().limit(16).map(Job::id).forEach(selected::add);
    selected.addAll(oldestDue);
    due.stream().limit(20).map(Job::id).forEach(selected::add);
    return selected.stream().limit(20).toList();
  }
}
