package live;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "DB=target/rates-${random.uuid}.db",
      "JWT_SECRET=${random.uuid}",
      "WEBHOOK_SECRET=${random.uuid}",
      "ENABLE_EVAL=true",
      "SUPPORT_AI_KEY=",
      "RATE_ORDER_PER_MINUTE=1",
      "RATE_LOCATION_PER_MINUTE=1",
      "RATE_ACCEPT_PER_MINUTE=1",
      "RATE_SUPPORT_PER_MINUTE=1",
      "RATE_EVAL_PER_MINUTE=1"
    })
@AutoConfigureMockMvc
class RateLimitsTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @Test
  void simultaneousRequestsRespectBurst() throws Exception {
    var pool = new RateLimits.Pool(12, 5, () -> 0);
    var start = new CountDownLatch(1);
    try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
      var results =
          IntStream.range(0, 100)
              .mapToObj(
                  i ->
                      exec.submit(
                          () -> {
                            start.await();
                            return pool.take("same");
                          }))
              .toList();
      start.countDown();
      int accepted = 0;
      for (var f : results) if (f.get(5, TimeUnit.SECONDS) == 0) accepted++;
      assertEquals(12, accepted);
    }
  }

  @Test
  void refillAndRetryRoundUp() {
    var time = new AtomicLong();
    var pool = new RateLimits.Pool(2, 2, time::get);
    assertEquals(0, pool.take("a"));
    assertEquals(0, pool.take("a"));
    assertEquals(30, pool.take("a"));
    assertEquals(0, pool.take("b"));
    time.set(29_999_999_999L);
    assertEquals(1, pool.take("a"));
    time.incrementAndGet();
    assertEquals(0, pool.take("a"));
    assertEquals(30, pool.take("a"));
  }

  @Test
  void keysExpireWithoutResettingActiveCallers() {
    var time = new AtomicLong();
    var pool = new RateLimits.Pool(1, 2, time::get);
    assertEquals(0, pool.take("a"));
    time.set(TimeUnit.SECONDS.toNanos(20));
    assertEquals(0, pool.take("b"));
    assertEquals(40, pool.take("c"));
    assertEquals(40, pool.take("a"));
    time.set(TimeUnit.SECONDS.toNanos(60));
    assertEquals(0, pool.take("c"));
    assertEquals(20, pool.take("b"));
  }

  @Test
  void fiveSecondPingsRemainAvailable() {
    var time = new AtomicLong();
    var pool = new RateLimits.Pool(30, 1, time::get);
    for (int i = 0; i < 720; i++) {
      assertEquals(0, pool.take("rider"));
      time.addAndGet(TimeUnit.SECONDS.toNanos(5));
    }
  }

  @Test
  void zeroLimitFailsFast() {
    assertThrows(IllegalArgumentException.class, () -> new RateLimits.Pool(0, 1, System::nanoTime));
  }

  void blocked(String path, String token, String body) throws Exception {
    mvc.perform(
            post(path)
                .header("Authorization", "Bearer " + token)
                .contentType("application/json")
                .content(body))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().exists("Retry-After"))
        .andExpect(jsonPath("$.error").value("Rate limit exceeded"));
  }

  @Test
  void realRoutesHaveIndependentLimits() throws Exception {
    String seed =
        """
        {"riders":1,"customers":2,"restaurants":1,"near":{"lat":12,"lng":77}}
        """;
    String eval = "/api/eval/actors";
    var actors =
        json.readTree(
            mvc.perform(post(eval).contentType("application/json").content(seed))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray());
    mvc.perform(
            post(eval)
                .header("X-Forwarded-For", "192.0.2.1")
                .contentType("application/json")
                .content(seed))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().exists("Retry-After"));
    String customer = actors.at("/customers/0/token").asText();
    String other = actors.at("/customers/1/token").asText();
    String body =
        "{\"restaurant_id\":\"" + actors.at("/restaurants/0/id").asText() + "\",\"total\":499}";
    String orders = "/api/orders";
    String oid =
        json.readTree(
                mvc.perform(
                        post(orders)
                            .header("Authorization", "Bearer " + customer)
                            .header("Idempotency-Key", "k")
                            .contentType("application/json")
                            .content(body))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsByteArray())
            .get("id")
            .asText();
    blocked(orders, customer, body);
    mvc.perform(
            post(orders)
                .header("Authorization", "Bearer " + other)
                .header("Idempotency-Key", "k")
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk());
    String ask = "/api/support/ask",
        question = "{\"order_id\":\"" + oid + "\",\"question\":\"where is my order?\"}";
    mvc.perform(
            post(ask)
                .header("Authorization", "Bearer " + customer)
                .contentType("application/json")
                .content(question))
        .andExpect(status().isOk());
    blocked(ask, customer, question);
    String rider = actors.at("/riders/0/token").asText();
    String base = "/api/riders/" + actors.at("/riders/0/id").asText();
    String point = "{\"lat\":12,\"lng\":77}";
    mvc.perform(
            post(base + "/location")
                .header("Authorization", "Bearer " + rider)
                .contentType("application/json")
                .content(point))
        .andExpect(status().isOk());
    blocked(base + "/location", rider, point);
    mvc.perform(post(base + "/offers/x/accept").header("Authorization", "Bearer " + rider))
        .andExpect(status().isConflict());
    blocked(base + "/offers/y/accept", rider, "{}");
    for (int i = 0; i < 3; i++)
      mvc.perform(
              post("/api/payments/webhook")
                  .header("X-Signature", "invalid")
                  .contentType("application/json")
                  .content("{}"))
          .andExpect(status().isUnauthorized());
  }
}
