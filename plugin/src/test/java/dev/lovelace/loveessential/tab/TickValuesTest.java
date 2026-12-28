package dev.lovelace.loveessential.tab;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TickValuesTest {
  @Test
  void buildsOncePerPlayerPerTick() {
    var tick = new AtomicInteger(1);
    var built = new AtomicInteger();
    var values =
        new TickValues(tick::get, id -> Map.of("n", Integer.toString(built.incrementAndGet())));
    var id = UUID.randomUUID();

    assertEquals("1", values.apply(id).get("n"));
    assertEquals("1", values.apply(id).get("n"));
    assertEquals("2", values.apply(UUID.randomUUID()).get("n"));
    tick.set(2);
    assertEquals("3", values.apply(id).get("n"));
  }
}
