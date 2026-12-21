package live;

import static live.Tomato.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(
    properties = {
      "DB=target/dispatch-${random.uuid}.db",
      "JWT_SECRET=${random.uuid}",
      "WEBHOOK_SECRET=${random.uuid}"
    })
class DispatchTest {
  @Autowired Dispatch worker;
  @Autowired JdbcTemplate db;

  @Test
  void parallelWorkersReserveOnlyAvailableSlots() throws Exception {
    double t = now();
    for (String role : new String[] {"customer", "restaurant", "rider", "offline", "far"}) {
      db.update(
          "insert into actors(id,role,capacity,lat,lng,seen) values(?,?,2,?,0,?)",
          role,
          role.equals("offline") || role.equals("far") ? "rider" : role,
          role.equals("far") ? 2 : 0,
          role.equals("offline") ? t - 61 : t);
    }
    for (int i = 0; i < 20; i++) {
      String oid = id();
      db.update(
          "insert into orders values(?,'customer','restaurant',100,0,0,'READY',1,null,?,?,?,?)",
          oid,
          t,
          t,
          oid,
          oid);
      db.update("insert into jobs values(?,?)", oid, t);
    }
    try (var pool = Executors.newFixedThreadPool(8)) {
      var tasks = IntStream.range(0, 16).mapToObj(i -> pool.submit(worker::tick)).toList();
      for (var task : tasks) task.get(15, TimeUnit.SECONDS);
    }
    assertEquals(2, db.queryForObject("select count(*) from offers", Integer.class));
    assertEquals(
        2,
        db.queryForObject(
            "select count(distinct order_id) from offers where rider_id='rider'", Integer.class));
  }

  @Test
  void intents() {
    assertTrue(Tracking.delayIntent("why is it late?"));
    assertFalse(Tracking.delayIntent("where is my order?"));
  }
}
