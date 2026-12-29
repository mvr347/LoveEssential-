package dev.lovelace.loveessential.tab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PlayerValuesTest {
  @Test
  void readsOnlyTheSourcesThatOwnTheKeyAndKeepsPrecedence() {
    var computed = new AtomicInteger();
    var values =
        new PlayerValues(
            List.of(
                PlayerValues.Source.of(
                    () -> {
                      computed.incrementAndGet();
                      return Map.of("secrets", "2");
                    },
                    "secrets"),
                PlayerValues.Source.of(() -> Map.of("nickname", "Fox")),
                PlayerValues.Source.of(() -> Map.of("nickname", "old", "world", "w"))));

    assertEquals("Fox", values.get("nickname"));
    assertEquals("w", values.getOrDefault("world", ""));
    assertNull(values.get("green"));
    assertEquals(0, computed.get());
    assertEquals("2", values.get("secrets"));
    assertEquals(1, computed.get());
    assertEquals(Map.of("secrets", "2", "nickname", "Fox", "world", "w"), Map.copyOf(values));
  }
}
