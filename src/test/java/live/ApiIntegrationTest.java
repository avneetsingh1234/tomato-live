package live;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {"DB=target/api-${random.uuid}.db", "JWT_SECRET=${random.uuid}",
    "ENABLE_EVAL=true", "SUPPORT_AI_KEY="})
@AutoConfigureMockMvc
class ApiIntegrationTest {
  private static final String WEBHOOK_KEY = Tomato.id();

  @org.springframework.test.context.DynamicPropertySource
  static void testSecret(org.springframework.test.context.DynamicPropertyRegistry registry) {
    registry.add("WEBHOOK_SECRET", () -> WEBHOOK_KEY);
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate db;
  @Autowired Dispatch dispatch;
  @Autowired SecretKeySpec key;
  String customer, shop, rider, rid, sid, orderBody;

  record Result(int code, JsonNode body) {}

  Result send(MockHttpServletRequestBuilder req, String token) throws Exception {
    if (token != null) req.header("Authorization", "Bearer " + token);
    var res = mvc.perform(req.contentType("application/json")).andReturn().getResponse();
    return new Result(res.getStatus(), json.readTree(res.getContentAsByteArray()));
  }

  JsonNode expect(MockHttpServletRequestBuilder req, String token, int code) throws Exception {
    var r = send(req, token);
    assertEquals(code, r.code);
    if (code >= 400) assertTrue(r.body.hasNonNull("error"));
    return r.body;
  }

  @BeforeEach
  void seed() throws Exception {
    // Remove prior actors and queue state so the scheduler sees one eligible rider.
    for (String table : List.of("jobs","offers","payments","orders","geo","actors"))
      db.update("delete from " + table);
    var actors = expect(post("/api/eval/actors").content("""
        {"customers":1,"restaurants":1,"riders":1,"rider_capacity":1,"near":{"lat":12,"lng":77}}
        """), null, 200);
    customer = actors.at("/customers/0/token").asText();
    shop = actors.at("/restaurants/0/token").asText();
    sid = actors.at("/restaurants/0/id").asText();
    rider = actors.at("/riders/0/token").asText();
    rid = actors.at("/riders/0/id").asText();
    orderBody = "{\"restaurant_id\":\"" + sid + "\",\"total\":499}";
  }

  MockHttpServletRequestBuilder create(String k, String body) {
    return post("/api/orders").header("Idempotency-Key", k).content(body);
  }

  String placed() throws Exception {
    return expect(create(Tomato.id(), orderBody), customer, 200).get("id").asText();
  }

  @ParameterizedTest
  @ValueSource(strings={"1.9","1.0","0","-1","null","true","\"5\"","\"abc\"","1e3",
      "9223372036854775808","NaN","[]","{}"})
  void invalidMoney(String amount) throws Exception {
    var error = expect(create("money", orderBody.replace("499",amount)), customer, 400);
    if (amount.equals("1.9")) assertTrue(error.has("fields") && error.get("fields").has("total"));
    assertEquals(0, count("orders"));
  }

  @Test
  void amountAliasAndIntegerBoundaries() throws Exception {
    var alias = orderBody.replace("total","amount");
    expect(create("bad",alias.replace("499","1.99")),customer,400);
    assertEquals(499,expect(create("alias",alias),customer,200).path("total").asInt());
    assertEquals(Long.MAX_VALUE,expect(create("limit",orderBody.replace("499",Long.toString(Long.MAX_VALUE))),
        customer,200).path("total").asLong());
  }

  int count(String table) {
    return db.queryForObject("select count(*) from " + table, Integer.class);
  }

  @Test
  void errorsAndOpenApi() throws Exception {
    var errors = expect(create("x","{\"total\":0}"), customer, 400).get("fields");
    assertTrue(errors.has("restaurant_id") && errors.has("total"));
    assertTrue(expect(post("/api/orders").content(orderBody), customer, 400)
        .at("/fields/Idempotency-Key").isTextual());
    var spec = expect(get("/v3/api-docs"), null, 200);
    assertTrue(spec.at("/security/0/jwt").isArray());
    var paths = spec.get("paths");
    assertEquals(11, paths.size());
    paths.fields().forEachRemaining(entry -> entry.getValue().forEach(operation -> {
      boolean publicRoute = Set.of("/api/eval/actors","/api/payments/webhook").contains(entry.getKey());
      var security = operation.has("security") ? operation.get("security") : spec.get("security");
      assertEquals(publicRoute, security.isEmpty(), entry.getKey());
    }));
  }

  String jwt(String sub, Object role, Long seconds) throws Exception {
    var claims = new JWTClaimsSet.Builder();
    if (sub != null) claims.subject(sub);
    if (role != null) claims.claim("role", role);
    if (seconds != null) claims.expirationTime(Date.from(Instant.now().plusSeconds(seconds)));
    var signed = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
    signed.sign(new MACSigner(key));
    return signed.serialize();
  }

  @Test
  void strictAuthentication() throws Exception {
    String path = "/api/orders/" + placed();
    expect(get(path), null, 401);
    for (String token : List.of("broken", "a.b.c", jwt(null,null,null), jwt(null,"admin",60L), jwt(" ","admin",60L),
        jwt("a",null,60L), jwt("a","unknown",60L), jwt("a",List.of("admin"),60L),
        jwt("a","admin",null), jwt("a","admin",-1L)))
      expect(get(path), token, 401);
    String valid = jwt("a","admin",60L);
    expect(get(path), valid, 200);
    int signature = valid.lastIndexOf('.') + 1;
    String changed = valid.substring(0,signature) + (valid.charAt(signature)=='A' ? "B" : "A")
        + valid.substring(signature+1);
    expect(get(path), changed, 401);
    expect(get(path), rider, 403);
  }

  String event(String oid, String id) {
    return "{ \"id\":\"" + id + "\", \"type\":\"payment.succeeded\", \"data\":{\"order_id\":\""
        + oid + "\",\"amount\":499} }\n";
  }

  MockHttpServletRequestBuilder webhook(String body, long offset) throws Exception {
    long t = Instant.now().getEpochSecond() + offset;
    Mac signer = Mac.getInstance("HmacSHA256");
    signer.init(new SecretKeySpec(WEBHOOK_KEY.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
    String mac = HexFormat.of().formatHex(signer.doFinal((t+"."+body).getBytes(StandardCharsets.UTF_8)));
    return post("/api/payments/webhook").header("X-Signature","t="+t+",v1="+mac).content(body);
  }

  @Test
  void paymentContract() throws Exception {
    String oid = placed(), event = event(oid,"test");
    expect(status(oid,"ACCEPTED"), shop, 409);
    expect(webhook(event,0).content(event.trim()), null,401);
    expect(webhook(event,-600),null,401);
    expect(webhook(event,600),null,401);
    expect(webhook(event.replace(":499",":499.5"),0),null,400);
    expect(webhook(event.replace(":499",":500"),0),null,409);
    assertEquals(0,count("payments"));
    expect(webhook(event,0),null,200);
    expect(webhook(event,0),null,409);
    expect(webhook(event(oid,"other"),0),null,409);
    expect(status(oid,"ACCEPTED"),shop,200);
  }

  MockHttpServletRequestBuilder status(String oid, String target) {
    return post("/api/orders/"+oid+"/status").content("{\"status\":\""+target+"\"}");
  }

  String ready() throws Exception {
    String oid = placed();
    expect(webhook(event(oid,Tomato.id()),0),null,200);
    expect(status(oid,"ACCEPTED"),shop,200);
    expect(status(oid,"READY"),shop,200);
    dispatch.tick();
    return oid;
  }

  String offer(String oid) {
    return db.queryForObject("select offer_id from offers where order_id=? and state='open'",String.class,oid);
  }

  MockHttpServletRequestBuilder accept(String id) {
    return post("/api/riders/"+rid+"/offers/"+id+"/accept");
  }

  String readyAt(double lat) throws Exception {
    orderBody = json.writeValueAsString(Map.of("restaurant_id",sid,"total",499,
        "delivery",Map.of("lat",lat,"lng",77)));
    return ready();
  }

  JsonNode stops() throws Exception {
    return expect(get("/api/riders/"+rid+"/route"),rider,200).get("stops");
  }

  @Test
  void concurrentBatchHasPrivateRouteSharedEtaAndIndependentCancellation() throws Exception {
    db.update("update actors set capacity=2 where id=?",rid);
    String far=readyAt(12.012), near=readyAt(12.004);
    String a=offer(far), b=offer(near);
    for (var result:race(()->send(accept(a),rider),()->send(accept(b),rider)))
      assertEquals(200,result.code());
    expect(get("/api/riders/"+rid+"/route"),customer,403);
    var route=stops();
    assertEquals(4,route.size());
    assertEquals(near,route.at("/2/order_id").asText());
    assertEquals(far,route.at("/3/order_id").asText());
    for (int i=2;i<4;i++) {
      String oid=route.get(i).get("order_id").asText();
      var support=expect(ask(oid,"Where is my order?"),customer,200);
      assertEquals(route.get(i).get("eta_seconds"),support.at("/order/eta_seconds"));
      assertFalse(support.toString().contains(oid.equals(near)?far:near));
    }
    expect(status(near,"CANCELLED"),shop,200);
    assertEquals(2,stops().size());
    assertEquals(far,stops().at("/1/order_id").asText());
    assertTrue(stops().at("/1/eta_seconds").asInt()<route.at("/3/eta_seconds").asInt());
    expect(status(far,"PICKED_UP"),rider,200);
    assertEquals(1,stops().size());
    expect(status(far,"DELIVERED"),rider,200);
    assertEquals(0,stops().size());
  }

  @Test
  void incompatibleReservationSkipsNearestRider() throws Exception {
    db.update("update actors set capacity=2 where id=?",rid);
    String first=readyAt(12.03);
    assertNotNull(offer(first));
    db.update("insert into actors(id,role,capacity,lat,lng,seen) values('other','rider',2,12.01,77,?)",Tomato.now());
    String second=readyAt(11.97);
    assertEquals("other",db.queryForObject("select rider_id from offers where offer_id=?",String.class,offer(second)));
  }

  @Test
  void nearbyOppositeDropsExceedDetourBudget() throws Exception {
    db.update("update actors set capacity=2 where id=?",rid);
    readyAt(12.008);
    String other=readyAt(11.992);
    assertEquals(0,db.queryForObject("select count(*) from offers where order_id=?",Integer.class,other));
  }

  @Test
  void pickupBeforeSecondAcceptanceInvalidatesBatch() throws Exception {
    db.update("update actors set capacity=2 where id=?",rid);
    String first=readyAt(12.01), second=readyAt(12.012);
    expect(accept(offer(first)),rider,200);
    expect(status(first,"PICKED_UP"),rider,200);
    expect(accept(offer(second)),rider,409);
    assertEquals(1,stops().size());
    assertEquals(first,stops().at("/0/order_id").asText());
  }

  @Test
  void allThirtySixStatePairs() throws Exception {
    Map<String,Set<String>> allowed = Map.of(
        "PLACED",Set.of("ACCEPTED","CANCELLED"),
        "ACCEPTED",Set.of("READY","CANCELLED"),
        "READY",Set.of("PICKED_UP","CANCELLED"),
        "PICKED_UP",Set.of("DELIVERED"));
    for (var from : Api.Status.values()) {
      for (var to : Api.Status.values()) {
        String oid = placed();
        // Prepare a paid fixture with the assigned rider to isolate the transition predicate.
        db.update("update orders set status=?,paid=1,rider_id=? where id=?",from.name(),rid,oid);
        boolean legal = allowed.getOrDefault(from.name(), Set.of()).contains(to.name());
        String actor = switch(to) {
          case PICKED_UP, DELIVERED -> rider;
          default -> shop;
        };
        expect(status(oid,to.name()),actor,legal ? 200 : 409);
        assertEquals(legal ? to.name() : from.name(),
            expect(get("/api/orders/"+oid),customer,200).path("status").asText());
      }
    }
  }

  @Test
  void customerCancellationAcrossEveryState() throws Exception {
    for (var state : Api.Status.values()) {
      String oid = placed();
      db.update("update orders set status=? where id=?", state.name(), oid);
      expect(status(oid,"CANCELLED"), customer, state == Api.Status.PLACED ? 200 : 409);
    }
  }

  @Test
  void cancellationOwnershipAndCleanup() throws Exception {
    String oid = placed();
    expect(status(oid,"CANCELLED"),customer,200);
    oid = ready();
    String id = offer(oid);
    expect(status(oid,"CANCELLED"),customer,409);
    expect(status(oid,"PICKED_UP"),shop,403);
    expect(status(oid,"PICKED_UP"),jwt("operator","admin",60L),409);
    expect(status(oid,"CANCELLED"),shop,200);
    expect(accept(id),rider,409);
    assertEquals(0,count("jobs"));
    String next = ready();
    expect(accept(offer(next)),rider,200);
    expect(status(next,"CANCELLED"),rider,403);
    expect(status(next,"PICKED_UP"),rider,200);
    expect(status(next,"CANCELLED"),shop,409);
    expect(status(next,"DELIVERED"),rider,200);
  }

  @SafeVarargs
  final List<Result> race(Callable<Result>... tasks) throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var gate = new CyclicBarrier(tasks.length);
      List<Future<Result>> futures = new ArrayList<>();
      for (var task : tasks) futures.add(pool.submit(() -> {
        gate.await(10, TimeUnit.SECONDS);
        return task.call();
      }));
      List<Result> results = new ArrayList<>();
      for (var future : futures) results.add(future.get(25,TimeUnit.SECONDS));
      return results;
    }
  }

  void oneWinner(List<Result> results) {
    assertEquals(List.of(200,409,409,409), results.stream().map(Result::code).sorted().toList());
  }

  @Test
  void duplicateOrders() throws Exception {
    Callable<Result> create = () -> send(create("same",orderBody),customer);
    var results = race(create,create,create,create);
    for (var r : results) assertEquals(200,r.code);
    assertEquals(1,results.stream().map(r -> r.body.get("id")).distinct().count());
    expect(create("same",orderBody.replace("499","501")),customer,409);
    assertEquals(1,count("orders"));
  }

  @Test
  void concurrentPayments() throws Exception {
    String oid = placed();
    Callable<Result> pay = () -> send(webhook(event(oid,"shared"),0),null);
    oneWinner(race(pay,pay,pay,() -> send(webhook(event(oid,"other"),0),null)));
    assertEquals(1,count("payments"));
    expect(status(oid,"ACCEPTED"),shop,200);
  }

  @Test
  void concurrentAcceptanceAndCapacity() throws Exception {
    String first = ready(), id = offer(first);
    String second = ready();
    assertEquals(1,count("offers"));
    Callable<Result> take = () -> send(accept(id),rider);
    oneWinner(race(take,take,take,take));
    retryNow();
    assertEquals(1,count("offers"));
    expect(status(first,"PICKED_UP"),rider,200);
    expect(status(first,"DELIVERED"),rider,200);
    retryNow();
    assertNotNull(offer(second));
  }

  void retryNow() {
    db.update("update jobs set due=0");
    dispatch.tick();
  }

  @Test
  void cancellationVersusAcceptance() throws Exception {
    String oid = ready(), id = offer(oid);
    var results = race(() -> send(status(oid,"CANCELLED"),shop), () -> send(accept(id),rider));
    // A restaurant can cancel an already assigned READY order before pickup.
    assertEquals(200,results.get(0).code);
    assertTrue(Set.of(200,409).contains(results.get(1).code));
    assertEquals("CANCELLED",expect(get("/api/orders/"+oid),customer,200).path("status").asText());
    assertEquals(0,count("jobs"));
    assertEquals("cancelled",db.queryForObject("select state from offers",String.class));
    assertNotNull(offer(ready()));
  }

  @Test
  void offlineRiderAndExpiry() throws Exception {
    db.update("update actors set seen=? where id=?",Tomato.now()-61,rid);
    String oid = ready();
    assertEquals(0,count("offers"));
    expect(post("/api/riders/"+rid+"/location").content("{\"lat\":12,\"lng\":77}"),rider,200);
    retryNow();
    String id = offer(oid);
    db.update("update offers set expires=0 where offer_id=?",id);
    expect(accept(id),rider,409);
    retryNow();
    String replacement = offer(oid);
    assertNotEquals(id,replacement);
    db.update("update actors set seen=? where id=?",Tomato.now()-61,rid);
    expect(accept(replacement),rider,409);
  }

  MockHttpServletRequestBuilder ask(String oid, String question) throws Exception {
    return post("/api/support/ask").content(json.writeValueAsBytes(
        Map.of("order_id",oid,"question",question)));
  }

  @Test
  void supportAccessAndMissingKey() throws Exception {
    String oid = placed();
    String query = "Where is my order?";
    expect(ask(oid,query),null,401);
    expect(ask(oid,query),shop,403);
    expect(ask(oid,query),rider,403);
    expect(ask(oid,query),jwt("another","customer",60L),403);
    expect(ask("missing",query),customer,404);
    var reply = expect(ask(oid,query),customer,200);
    assertEquals("fallback",reply.get("response_mode").asText());
    assertEquals("PAYMENT_PENDING",reply.get("delay_classification").asText());
    assertTrue(reply.get("answer").asText().contains("PLACED"));
    assertFalse(reply.get("order").has("eta_seconds"));
    assertEquals(oid,expect(ask(oid,query),jwt("operator","admin",60L),200).at("/order/id").asText());
  }

  @Test
  void supportTimelineReflectsCommittedChangesOnly() throws Exception {
    String oid = ready();
    expect(accept(offer(oid)),rider,200);
    String question = "Why is my order late?";
    var active = expect(ask(oid,question),customer,200);
    assertTrue(active.path("answer").asText().contains("No specific cause is confirmed."));
    assertEquals("AWAITING_PICKUP",active.path("delay_reason").asText());
    assertTrue(active.at("/order/eta_seconds").asInt()>0);
    assertTrue(active.path("answer").asText().contains("12.0, 77.0"));
    expect(status(oid,"DELIVERED"),rider,409);
    expect(status(oid,"PICKED_UP"),rider,200);
    expect(status(oid,"DELIVERED"),rider,200);
    var reply = expect(ask(oid,question),customer,200);
    var events = new ArrayList<String>();
    for (var event : reply.get("timeline")) {
      events.add(event.path("event").asText());
      assertTrue(event.path("occurred").asDouble() > 0);
    }
    assertEquals(List.of("PLACED","PAID","ACCEPTED","READY","RIDER_ASSIGNED","PICKED_UP","DELIVERED"),events);
    assertFalse(reply.path("order").has("rider_location"));
    assertFalse(reply.path("order").has("eta_seconds"));
    db.update("delete from order_events where order_id=?",oid);
    assertTrue(expect(ask(oid,question),customer,200).get("timeline").isEmpty());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "PLACED,0,false,0,0,PAYMENT_PENDING",
      "PLACED,1,false,0,0,RESTAURANT_CONFIRMATION_PENDING",
      "ACCEPTED,1,false,800,0,NO_DELAY",
      "ACCEPTED,1,false,901,0,PREPARATION_DELAY",
      "READY,1,false,100,0,RIDER_UNAVAILABLE",
      "READY,1,true,601,0,PICKUP_DELAY",
      "READY,1,true,700,61,RIDER_OFFLINE",
      "PICKED_UP,1,true,100,0,NO_DELAY",
      "PICKED_UP,1,true,1801,0,DELIVERY_DELAY",
      "PICKED_UP,1,true,2000,61,RIDER_OFFLINE",
      "PICKED_UP,1,false,10,0,UNKNOWN",
      "DELIVERED,1,true,5000,61,NO_DELAY",
      "CANCELLED,0,false,5000,0,NO_DELAY"})
  void groundedFallback(String status, int paid, boolean assigned, int elapsed, int stale,
                        String reason) throws Exception {
    String oid = placed();
    db.update("update orders set status=?,paid=?,rider_id=?,changed=? where id=?",
        status,paid,assigned ? rid : null,Tomato.now()-elapsed,oid);
    db.update("update actors set seen=? where id=?",Tomato.now()-stale,rid);
    var reply = expect(ask(oid,"Why is my order late?"),customer,200);
    assertEquals(reason,reply.get("delay_classification").asText());
    assertEquals(status,reply.at("/order/status").asText());
    assertTrue(reply.get("answer").asText().contains(status));
    if (stale >= 60) assertFalse(reply.get("order").has("eta_seconds"));
  }
}
