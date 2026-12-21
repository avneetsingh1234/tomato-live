package live;

import static java.lang.Math.*;
import static live.Tomato.*;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Dispatch {
  final JdbcTemplate db;

  @Value("${RADIUS_KM:5}")
  double radius;

  final Routes routes;

  Dispatch(JdbcTemplate db, Routes routes) {
    this.routes = routes;
    this.db = db;
  }

  static double km(double a, double b, double x, double y) {
    double h =
        pow(sin(toRadians(a - x) / 2), 2)
            + cos(toRadians(a)) * cos(toRadians(x)) * pow(sin(toRadians(b - y) / 2), 2);
    return 12742 * asin(sqrt(min(1, h)));
  }

  static double num(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).doubleValue();
  }

  @Scheduled(fixedDelay = 150)
  @Transactional
  public void tick() {
    double t = now();
    for (String oid :
        db.queryForList(
            "select order_id from jobs where due<=? order by due limit 20", String.class, t))
      offer(oid, t);
  }

  record Candidate(String rider, double last, Routes.Point point, double distance) {}

  void offer(String oid, double t) {
    db.update(
        "update offers set state='expired' where order_id=? and state='open' and expires<=?",
        oid,
        t);
    var trip = routes.request(oid);
    double a = trip.pickup().lat(),
        b = trip.pickup().lng(),
        dy = radius / 110,
        dx = abs(a) + dy >= 90 ? 180 : dy / cos(toRadians(abs(a) + dy));
    if (abs(b) + dx >= 180) dx = 360;
    var list =
        db.queryForList(
            """
select r.id,r.lat,r.lng,coalesce((select max(expires) from offers where order_id=? and rider_id=r.id),0) as tried
from geo g cross join actors r on r.k=g.k
where g.x2>=? and g.x1<=? and g.y2>=? and g.y1<=? and r.seen>?
and (select count(*) from orders where rider_id=r.id and status in ('READY','PICKED_UP'))+
(select count(*) from offers where rider_id=r.id and state='open' and expires>?)<r.capacity
""",
            oid,
            b - dx,
            b + dx,
            a - dy,
            a + dy,
            t - 60,
            t);
    var best =
        list.stream()
            .map(
                r ->
                    new Candidate(
                        (String) r.get("id"),
                        num(r, "tried"),
                        new Routes.Point(num(r, "lat"), num(r, "lng")),
                        km(a, b, num(r, "lat"), num(r, "lng"))))
            .filter(c -> c.distance <= radius)
            .sorted(
                Comparator.comparingDouble(Candidate::last)
                    .thenComparingDouble(Candidate::distance))
            .filter(c -> routes.eligible(c.rider, c.point, trip, t))
            .findFirst();
    double due = t + 1;
    if (best.isPresent()) {
      due = now() + 30;
      db.update("insert into offers values(?,?,?,?,'open')", id(), oid, best.get().rider, due);
    }
    db.update("update jobs set due=? where order_id=?", due, oid);
  }
}
