package live;

import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

import java.util.HashMap;

final class SupportLimits {
  private final HashMap<String, Integer> calls = new HashMap<>();
  private long minute;

  synchronized void consume(String caller) {
    long current = System.currentTimeMillis() / 60000;
    if (current != minute) {
      calls.clear();
      minute = current;
    }
    Tomato.check(
        calls.merge(caller, 1, Integer::sum) <= 30,
        TOO_MANY_REQUESTS,
        "Support limit reached. Retry next minute.");
  }
}
