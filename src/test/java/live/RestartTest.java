package live;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

class RestartTest {
  private ConfigurableApplicationContext start(Path file) {
    return SpringApplication.run(Tomato.class, "--server.port=0", "--server.address=127.0.0.1",
        "--DB=" + file, "--JWT_SECRET=" + UUID.randomUUID(), "--WEBHOOK_SECRET=" + UUID.randomUUID(),
        "--ENABLE_EVAL=false", "--spring.main.banner-mode=off");
  }

  @Test
  void persistedRetryRecoversAfterApplicationRestart(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("recovery.db");
    try (var before = start(file)) {
      var db = before.getBean(JdbcTemplate.class);
      for (String role : new String[]{"restaurant","customer","rider"})
        db.update("insert into actors(id,role,capacity,lat,lng,seen) values(?,?,1,0,0,?)",
            role, role, Tomato.now());
      db.update("""
          insert into orders values('o','customer','restaurant',499,0,0,'READY',1,null,0,0,'k','p')
          """);
      double future = Tomato.now() + 300;
      db.update("insert into offers values('old','o','rider',?,'open')",future);
      db.update("insert into jobs values('o',?)", future);
      assertEquals(1,db.queryForObject("select count(*) from jobs", Integer.class));
    }
    // Advance deadlines while no worker exists, avoiding any race with shutdown.
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      assertEquals(1, statement.executeUpdate("update offers set expires=0 where state='open'"));
      assertEquals(1, statement.executeUpdate("update jobs set due=0"));
    }
    try (var after = start(file)) {
      var db = after.getBean(JdbcTemplate.class);
      long deadline = System.nanoTime() + 10_000_000_000L;
      while (System.nanoTime() < deadline && db.queryForObject(
          "select count(*) from offers where state='open' and offer_id!='old'",Integer.class)==0)
        Thread.sleep(100);
      assertEquals("expired",db.queryForObject(
          "select state from offers where offer_id='old'",String.class));
      assertEquals("rider",db.queryForObject(
          "select rider_id from offers where order_id='o' and state='open'",String.class));
      assertTrue(db.queryForObject("select due from jobs where order_id='o'",Double.class)>Tomato.now());
    }
  }
}
