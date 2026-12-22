package live;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    properties = {
      "DB=target/surge-${random.uuid}.db",
      "JWT_SECRET=${random.uuid}",
      "WEBHOOK_SECRET=${random.uuid}",
      "SURGE_CELL_DEGREES=0.02",
      "SURGE_MAX_BOOST_SECONDS=10",
      "RADIUS_KM=5"
    })
@Transactional
class SurgeQueueTest {
  @Autowired JdbcTemplate db;
  @Autowired SurgeQueue queue;
  @Autowired Dispatch dispatch;
  double t;

  void actor(String id, String role, double lat, int cap, double seen) {
    db.update(
        "insert into actors(id,role,lat,lng,capacity,seen) values(?,?,?,0,?,?)",
        id,
        role,
        lat,
        cap,
        seen);
  }

  void job(String id, String restaurant, double age) {
    db.update(
        "insert into orders values(?,'c',?,100,0,0,'READY',1,null,?,?,?,?)",
        id,
        restaurant,
        t - age,
        t - age,
        id,
        id);
    db.update("insert into jobs values(?,?)", id, t - age);
  }

  @BeforeEach
  void seed() {
    t = Tomato.now();
    actor("c", "customer", 0, 0, t);
    actor("quiet", "restaurant", .015, 0, t);
    actor("busy", "restaurant", .025, 0, t);
    actor("shared", "rider", .018, 1, t);
    job("normal", "quiet", 3);
    job("rush", "busy", 2);
    job("later", "busy", 1);
  }

  @Test
  void contestedSupplyChangesWinnerWithoutChangingEligibility() {
    assertEquals("normal", new SurgeQueue(db, .02, 0).next(t).getFirst());
    actor("offline", "rider", .025, 2, t - 60);
    actor("distant", "rider", .1, 2, t);
    assertEquals("rush", queue.next(t).getFirst());
    dispatch.tick();
    assertEquals(
        "rush",
        db.queryForObject("select order_id from offers where rider_id='shared'", String.class));
    assertEquals(1, db.queryForObject("select count(*) from offers", Integer.class));
  }

  @Test
  void localSupplyAndReservationsChangePriority() {
    actor("extra", "rider", .026, 5, t);
    assertEquals("normal", queue.next(t).getFirst());
    job("reserved", "busy", 1);
    db.update("update jobs set due=? where order_id='reserved'", t + 30);
    db.update("insert into offers values('offer','reserved','extra',?,'open')", t + 30);
    assertEquals("rush", queue.next(t).getFirst());
    assertFalse(queue.next(t).contains("reserved"));
    db.update("update actors set lat=.019 where id='extra'");
    assertEquals("rush", queue.next(t).getFirst());
  }

  @Test
  void pickedUpRiderOffersNoAdditionalSlots() {
    actor("extra", "rider", .026, 2, t);
    job("active", "busy", 1);
    db.update("delete from jobs where order_id='active'");
    db.update("update orders set status='PICKED_UP',rider_id='extra' where id='active'");
    assertEquals("rush", queue.next(t).getFirst());
  }

  @Test
  void ageOverridesSurge() {
    db.update("update orders set changed=? where id='normal'", t - 15);
    assertEquals("normal", queue.next(t).getFirst());
  }

  @Test
  void busyBacklogStillProcessesOldestDueJob() {
    for (int i = 0; i < 120; i++) job("b" + i, "busy", 1);
    var batch = queue.next(t);
    assertEquals(20, batch.size());
    assertEquals(20, batch.stream().distinct().count());
    assertTrue(batch.contains("normal"));
  }

  @Test
  void nearestEligibleRiderStillWins() {
    actor("close", "rider", .024, 1, t);
    dispatch.tick();
    assertEquals(
        "close",
        db.queryForObject("select rider_id from offers where order_id='rush'", String.class));
  }
}
