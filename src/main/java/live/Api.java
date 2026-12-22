package live;

import static live.Dispatch.*;
import static live.Tomato.*;
import static org.springframework.http.HttpStatus.*;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class Api {
  final JdbcTemplate db;
  final SecretKeySpec key;
  final ObjectMapper json;

  @Value("${ENABLE_EVAL:false}")
  boolean eval;

  @Value("${WEBHOOK_SECRET}")
  String secret;

  final Routes routes;

  Api(JdbcTemplate db, SecretKeySpec key, ObjectMapper json, Routes routes) {
    this.routes = routes;
    this.db = db;
    this.key = key;
    this.json = json;
  }

  record Point(
      @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
      @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

  record Seed(
      @Min(0) @Max(500) int riders,
      @Min(0) @Max(500) int restaurants,
      @Min(0) @Max(500) int customers,
      @NotNull @Valid Point near,
      @Min(1) @Max(10) @com.fasterxml.jackson.annotation.JsonProperty("rider_capacity")
          Integer riderCapacity) {}

  @io.swagger.v3.oas.annotations.security.SecurityRequirements
  @Limited(RateLimits.Action.EVAL)
  @PostMapping("/eval/actors")
  @Transactional(rollbackFor = Exception.class)
  public Object actors(@Valid @RequestBody Seed s) throws Exception {
    check(eval, NOT_FOUND, "Disabled");
    var out = new HashMap<String, List<Object>>();
    for (String role : List.of("customer", "restaurant", "rider")) {
      var list = new ArrayList<Object>();
      out.put(role + "s", list);
      int n =
          switch (role) {
            case "customer" -> s.customers;
            case "restaurant" -> s.restaurants;
            default -> s.riders;
          };
      for (int i = 0; i < n; i++) {
        String aid = id();
        int cap = role.equals("rider") ? Objects.requireNonNullElse(s.riderCapacity, 2) : 0;
        db.update(
            "insert into actors(id,role,capacity,lat,lng,seen) values(?,?,?,?,?,?)",
            aid,
            role,
            cap,
            s.near.lat,
            s.near.lng,
            now());
        var token =
            new SignedJWT(
                new JWSHeader(JWSAlgorithm.HS256),
                new JWTClaimsSet.Builder()
                    .subject(aid)
                    .claim("role", role)
                    .expirationTime(Date.from(Instant.now().plusSeconds(86400)))
                    .build());
        token.sign(new MACSigner(key));
        var actor = new HashMap<String, Object>();
        actor.put("id", aid);
        actor.put("token", token.serialize());
        if (cap > 0) actor.put("capacity", cap);
        list.add(actor);
      }
    }
    return out;
  }

  public static class IntegerAmount extends JsonDeserializer<Long> {
    @Override
    public Long deserialize(com.fasterxml.jackson.core.JsonParser parser, DeserializationContext ctx)
        throws java.io.IOException {
      if (!parser.hasToken(com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT))
        return ctx.reportInputMismatch(Long.class, "Expected integer minor units");
      return parser.getLongValue();
    }
  }

  record Create(
      @NotBlank @com.fasterxml.jackson.annotation.JsonProperty("restaurant_id") String restaurantId,
      @Positive @NotNull @JsonAlias("amount")
          @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = IntegerAmount.class)
          Long total,
      @Valid @JsonAlias({"dropoff", "delivery_location"}) Point delivery) {}

  Map<String, Object> order(String oid) {
    var rows =
        db.queryForList(
            "select id,customer_id,restaurant_id,status,total,paid,rider_id,lat,lng,created,changed"
                + " from orders where id=?",
            oid);
    check(!rows.isEmpty(), NOT_FOUND, "Unknown order");
    return rows.getFirst();
  }

  boolean owns(Map<String, Object> o, String field) {
    return user().getSubject().equals(o.get(field));
  }

  @GetMapping("/orders/{oid}")
  public Map<String, Object> get(@PathVariable String oid) {
    var o = order(oid);
    allow(owns(o, "customer_id") || owns(o, "restaurant_id") || owns(o, "rider_id"));
    return o;
  }

  @Limited(RateLimits.Action.ORDER)
  @PostMapping("/orders")
  @Transactional
  public Object create(
      @RequestHeader("Idempotency-Key") String k, @Valid @RequestBody Create body) {
    check(role("customer"), FORBIDDEN, "Customer required");
    check(!k.isBlank() && k.length() <= 200, BAD_REQUEST, "Invalid key");
    String cid = user().getSubject();
    var prior =
        db.queryForList("select id,payload from orders where customer_id=? and ikey=?", cid, k);
    if (!prior.isEmpty()) {
      var p = prior.getFirst();
      check(body.toString().equals(p.get("payload")), CONFLICT, "Key reused with different body");
      return order((String) p.get("id"));
    }
    check(
        db.queryForObject(
                "select count(*) from actors where role='restaurant' and id=?",
                Integer.class,
                body.restaurantId)
            == 1,
        BAD_REQUEST,
        "Unknown restaurant");
    var loc = db.queryForMap("select lat,lng from actors where id=?", cid);
    var d = body.delivery == null ? new Point(num(loc, "lat"), num(loc, "lng")) : body.delivery;
    String oid = id();
    double t = now();
    db.update(
        "insert into orders values(?,?,?,?,?,?,'PLACED',0,null,?,?,?,?)",
        oid,
        cid,
        body.restaurantId,
        body.total,
        d.lat,
        d.lng,
        t,
        t,
        k,
        body.toString());
    return order(oid);
  }

  enum Status {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED
  }

  record Change(@NotNull Status status) {}

  @PostMapping("/orders/{oid}/status")
  @Transactional
  public Object change(@PathVariable String oid, @Valid @RequestBody Change body) {
    var o = get(oid);
    String from = (String) o.get("status");
    boolean kitchen = owns(o, "restaurant_id");
    boolean legal =
        switch (body.status) {
          case ACCEPTED -> {
            allow(kitchen);
            yield from.equals("PLACED") && num(o, "paid") == 1;
          }
          case READY -> {
            allow(kitchen);
            yield from.equals("ACCEPTED");
          }
          case PICKED_UP -> {
            allow(owns(o, "rider_id"));
            yield from.equals("READY") && o.get("rider_id") != null;
          }
          case DELIVERED -> {
            allow(owns(o, "rider_id"));
            yield from.equals("PICKED_UP");
          }
          case CANCELLED -> {
            allow(kitchen || owns(o, "customer_id"));
            yield from.equals("PLACED")
                || ((kitchen || role("admin")) && Set.of("ACCEPTED", "READY").contains(from));
          }
          default -> false;
        };
    check(legal, CONFLICT, "Illegal transition or unpaid order");
    db.update("update orders set status=?,changed=? where id=?", body.status.name(), now(), oid);
    if (body.status == Status.READY) db.update("insert into jobs values(?,?)", oid, now());
    if (body.status == Status.CANCELLED) {
      db.update("delete from jobs where order_id=?", oid);
      db.update(
          "update offers set state='cancelled' where order_id=? and state in ('open','accepted')",
          oid);
    }
    return order(oid);
  }

  void rider(String rid) {
    allow(role("rider") && rid.equals(user().getSubject()));
  }

  @Limited(RateLimits.Action.LOCATION)
  @PostMapping("/riders/{rid}/location")
  public Object ping(@PathVariable String rid, @Valid @RequestBody Point p) {
    rider(rid);
    check(
        db.update(
                "update actors set lat=?,lng=?,seen=? where id=? and role='rider'",
                p.lat,
                p.lng,
                now(),
                rid)
            == 1,
        NOT_FOUND,
        "Unknown rider");
    return Map.of("ok", true);
  }

  @GetMapping("/riders/{rid}/offers")
  public Object offers(@PathVariable String rid) {
    rider(rid);
    return Map.of(
        "offers",
        db.queryForList(
            "select offer_id,order_id from offers where rider_id=? and state='open' and expires>?",
            rid,
            now()));
  }

  @Limited(RateLimits.Action.ACCEPT)
  @PostMapping("/riders/{rid}/offers/{offer}/accept")
  @Transactional
  public Object accept(@PathVariable String rid, @PathVariable String offer) {
    rider(rid);
    double t = now();
    check(
        db.update(
                """
update offers set state='accepted' where rider_id=? and offer_id=? and state='open' and expires>?
and exists(select 1 from actors where id=? and seen>? and capacity>
(select count(*) from orders where rider_id=? and status in ('READY','PICKED_UP')))
""",
                rid,
                offer,
                t,
                rid,
                t - 60,
                rid)
            == 1,
        CONFLICT,
        "Unavailable offer or rider");
    String oid =
        db.queryForObject("select order_id from offers where offer_id=?", String.class, offer);
    check(routes.canAccept(rid, oid), CONFLICT, "Route no longer compatible");
    check(
        db.update(
                "update orders set rider_id=?,changed=? where id=? and rider_id is null and"
                    + " status='READY'",
                rid,
                t,
                oid)
            == 1,
        CONFLICT,
        "Already assigned");
    db.update("delete from jobs where order_id=?", oid);
    return order(oid);
  }

  @io.swagger.v3.oas.annotations.security.SecurityRequirements
  @PostMapping("/payments/webhook")
  @Transactional
  public Object pay(@RequestHeader("X-Signature") String sig, @RequestBody byte[] raw)
      throws Exception {
    var m =
        java.util.regex.Pattern.compile("t=([0-9]{1,12}),\\s*v1=([a-fA-F0-9]{64})").matcher(sig);
    check(
        m.matches() && Math.abs(now() - Long.parseLong(m.group(1))) <= 300,
        UNAUTHORIZED,
        "Bad signature or timestamp");
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((m.group(1) + ".").getBytes(StandardCharsets.US_ASCII));
    check(
        MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(m.group(2))),
        UNAUTHORIZED,
        "Bad signature");
    JsonNode event;
    try {
      event = json.readTree(raw);
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException();
    }
    var data = event.path("data");
    String eid = event.path("id").asText("");
    check(
        !eid.isBlank()
            && event.path("id").isTextual()
            && event.path("type").asText().equals("payment.succeeded")
            && data.path("amount").isIntegralNumber()
            && data.path("amount").canConvertToLong(),
        BAD_REQUEST,
        "Invalid event");
    String oid = data.path("order_id").asText();
    order(oid);
    check(
        db.update("insert or ignore into payments values(?,?)", eid, oid) == 1,
        CONFLICT,
        "Duplicate payment");
    check(
        db.update(
                "update orders set paid=1 where id=? and total=? and status='PLACED'",
                oid,
                data.path("amount").asLong())
            == 1,
        CONFLICT,
        "Invalid amount or state");
    return Map.of("ok", true);
  }
}
