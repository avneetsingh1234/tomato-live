package live;

import static live.Dispatch.*;
import static live.Tomato.*;

import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
public class Tracking {

  final Api api;
  final org.springframework.jdbc.core.JdbcTemplate db;

  Tracking(Api api, org.springframework.jdbc.core.JdbcTemplate db) {
    this.api = api;
    this.db = db;
  }

  Map<String, Object> lookupOrder(String oid) {
    var o = api.order(oid);
    if (o.get("rider_id") == null || Set.of("CANCELLED", "DELIVERED").contains(o.get("status")))
      return o;
    var r = db.queryForMap("select lat,lng,seen from actors where id=?", o.get("rider_id"));
    o.put("rider_location", r);
    boolean online = now() - num(r, "seen") < 60;
    o.put("online", online);
    if (online) {
      double a = num(r, "lat"), b = num(r, "lng"), x = num(o, "lat"), y = num(o, "lng");
      double seconds = km(a, b, x, y) * 180;
      if (o.get("status").equals("READY")) {
        var p = db.queryForMap("select lat,lng from actors where id=?", o.get("restaurant_id"));
        double u = num(p, "lat"), v = num(p, "lng");
        seconds = 120 + 180 * (km(a, b, u, v) + km(u, v, x, y));
      }
      o.put("eta_seconds", Math.max(1, (int) Math.ceil(seconds)));
    }
    return o;
  }

  @GetMapping(value = "/orders/{oid}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter track(@PathVariable String oid) {
    allow(api.owns(api.order(oid), "customer_id"));
    var stream = new SseEmitter(1800000L);
    var closed = new java.util.concurrent.atomic.AtomicBoolean();
    stream.onCompletion(() -> closed.set(true));
    stream.onTimeout(() -> closed.set(true));
    long expires = user().getExpiresAt().getEpochSecond();
    Thread.startVirtualThread(
        () -> {
          try {
            Map<String, Object> last = null;
            double sent = 0;
            while (!closed.get() && now() < expires) {
              var snapshot = lookupOrder(oid);
              if (!snapshot.equals(last) || now() - sent >= 10) {
                stream.send(SseEmitter.event().data(snapshot, MediaType.APPLICATION_JSON));
                sent = now();
                last = snapshot;
              }
              if (Set.of("CANCELLED", "DELIVERED").contains(snapshot.get("status"))) break;
              Thread.sleep(500);
            }
            stream.complete();
          } catch (Exception e) {
            stream.completeWithError(e);
          }
        });
    return stream;
  }

  // Nearest example intent classification using cosine similarity of binary word features.
  static boolean delayIntent(String text) {
    var words = new HashSet<>(Arrays.asList(text.toLowerCase(Locale.ROOT).split("[^a-z]+")));
    // Explicit delay words outrank the shared phrase "is my order".
    if (!Collections.disjoint(words, Set.of("late","delay","delayed","overdue"))) return true;
    String[] examples = {
      "where is my order",
      "track rider location",
      "when will it arrive",
      "why is it late",
      "what caused the delay",
      "why is my order delayed",
      "taking too long",
      "running behind"
    };
    double best = 0;
    boolean delay = false;
    for (int i = 0; i < examples.length; i++) {
      String[] tokens = examples[i].split(" ");
      double score =
          Arrays.stream(tokens).filter(words::contains).count()
              / Math.sqrt(tokens.length * words.size());
      if (score > best) {
        best = score;
        delay = i >= 3;
      }
    }
    return delay;
  }
}
