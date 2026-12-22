package live;

import jakarta.servlet.http.*;
import java.lang.annotation.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@interface Limited {
  RateLimits.Action value();
}

@Component
class RateLimits implements WebMvcConfigurer, HandlerInterceptor {
  enum Action {
    ORDER,
    LOCATION,
    ACCEPT,
    SUPPORT,
    EVAL
  }

  private final Map<Action, Pool> pools;

  RateLimits(
      @Value("${RATE_ORDER_PER_MINUTE:360}") int orders,
      @Value("${RATE_LOCATION_PER_MINUTE:30}") int locations,
      @Value("${RATE_ACCEPT_PER_MINUTE:60}") int accepts,
      @Value("${RATE_SUPPORT_PER_MINUTE:30}") int support,
      @Value("${RATE_EVAL_PER_MINUTE:60}") int eval,
      @Value("${RATE_MAX_KEYS:10000}") int keys) {
    pools =
        Map.of(
            Action.ORDER,
            new Pool(orders, keys, System::nanoTime),
            Action.LOCATION,
            new Pool(locations, keys, System::nanoTime),
            Action.ACCEPT,
            new Pool(accepts, keys, System::nanoTime),
            Action.SUPPORT,
            new Pool(support, keys, System::nanoTime),
            Action.EVAL,
            new Pool(eval, keys, System::nanoTime));
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(this);
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws java.io.IOException {
    if (!(handler instanceof HandlerMethod method)) return true;
    var limit = method.getMethodAnnotation(Limited.class);
    if (limit == null) return true;
    Action action = limit.value();
    String key = action == Action.EVAL ? request.getRemoteAddr() : Tomato.user().getSubject();
    long wait = pools.get(action).take(key);
    if (wait == 0) return true;
    response.setStatus(429);
    response.setHeader("Retry-After", Long.toString(wait));
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"Rate limit exceeded\"}");
    return false;
  }

  static final class Pool {
    // One token costs MINUTE units. Each elapsed nanosecond adds 'rate' units.
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);

    private record Balance(long units, long updated) {}

    private final LinkedHashMap<String, Balance> balances = new LinkedHashMap<>();
    private final int rate, capacity;
    private final LongSupplier clock;

    Pool(int rate, int capacity, LongSupplier clock) {
      if (rate < 1 || rate > 1000000 || capacity < 1 || capacity > 1000000)
        throw new IllegalArgumentException(
            "Rate limits and key capacity must be between 1 and 1000000");
      this.rate = rate;
      this.capacity = capacity;
      this.clock = clock;
    }

    // Entries are ordered by last successful debit. After one minute even an empty bucket is full.
    synchronized long take(String key) {
      long now = clock.getAsLong();
      while (!balances.isEmpty() && now - balances.firstEntry().getValue().updated >= MINUTE)
        balances.pollFirstEntry();
      Balance old = balances.get(key);
      if (old == null && balances.size() >= capacity) {
        long age = now - balances.firstEntry().getValue().updated;
        return Math.ceilDiv(MINUTE - age, 1_000_000_000L);
      }
      long full = rate * MINUTE;
      long available = old == null ? full : Math.min(full, old.units + (now - old.updated) * rate);
      if (available < MINUTE) return Math.ceilDiv(MINUTE - available, rate * 1_000_000_000L);
      balances.putLast(key, new Balance(available - MINUTE, now));
      return 0;
    }
  }
}
