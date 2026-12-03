package dev.lovelace.loveessential.travel;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.loveessential.api.Position;
import java.util.*;
import org.junit.jupiter.api.Test;

class WaystoneTest {
  @Test
  void validatesDirectedRoutesAndImmutableCopies() {
    var pos = new Position(UUID.randomUUID(), 0, 64, 0, 90, 0);
    var routes = new ArrayList<Waystone.Route>();
    routes.add(new Waystone.Route("2", 50, 3, 30, ""));
    var n = new Waystone("1", "Спавн", pos, pos, "wood", "", routes);
    routes.clear();
    assertEquals(1, n.routes().size());
    assertThrows(UnsupportedOperationException.class, () -> n.routes().clear());
    assertThrows(IllegalArgumentException.class, () -> new Waystone.Route("2", -1, 0, 0, ""));
    assertThrows(IllegalArgumentException.class, () -> new Waystone.Route("2", 0, 301, 0, ""));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Waystone("1", "", pos, pos, "stone", "", List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Waystone(
                "1",
                "A",
                pos,
                pos,
                "stone",
                "",
                List.of(n.routes().getFirst(), n.routes().getFirst())));
  }

  @Test
  void particlesAndRadiusDefaultToTheModuleAndSurviveCopies() {
    var pos = new Position(UUID.randomUUID(), 0, 64, 0, 90, 0);
    var n = new Waystone("1", "Спавн", pos, pos, "wood", "", List.of());
    assertEquals("", n.particles());
    assertEquals(0, n.radius());
    var tuned = n.withExtras("on", 12.5).withDiscovery("near", 0, false).withAppearance("Новое", "wood", "", 1, pos);
    assertEquals("on", tuned.particles());
    assertEquals(12.5, tuned.radius());
    assertEquals("on", tuned.withRoutes(List.of()).withArrival(pos).withAnchor(pos).particles());
    assertThrows(IllegalArgumentException.class, () -> n.withExtras("maybe", 0));
    assertThrows(IllegalArgumentException.class, () -> n.withExtras("", 33));
    assertThrows(IllegalArgumentException.class, () -> n.withExtras("", -1));
  }
}
