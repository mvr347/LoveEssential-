package dev.lovelace.loveessential.travel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lovelace.loveessential.api.Position;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WaystoneDiscoveryTest {
  private static final Position AT = new Position(UUID.randomUUID(), 0, 64, 0, 0, 0);

  private static Waystone stone(String activation, long cost, boolean hidden) {
    return new Waystone("1", "A", AT, AT, "stone", "", List.of(), 1, activation, cost, hidden);
  }

  @Test
  void legacyStonesHaveNoOwnModeAndAreNotHidden() {
    var legacy = new Waystone("1", "A", AT, AT, "stone", "", List.of());
    assertEquals("", legacy.activation());
    assertEquals(0, legacy.activationCost());
    assertFalse(legacy.hidden());
  }

  @Test
  void discoverySettingsSurviveOtherEdits() {
    var n = stone("paid", 250, true).withArrival(AT).withRoutes(List.of());
    assertEquals("paid", n.activation());
    assertEquals(250, n.activationCost());
    assertTrue(n.hidden());
    var moved = n.withAppearance("B", "stone", "", 1, AT);
    assertEquals("paid", moved.activation());
    assertTrue(moved.hidden());
  }

  @Test
  void unknownModesAndBadPricesAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> stone("teleport", 0, false));
    assertThrows(IllegalArgumentException.class, () -> stone("paid", -1, false));
    assertThrows(IllegalArgumentException.class, () -> stone("paid", 2_000_000_000L, false));
    for (String mode : List.of("", "open", "near", "click", "paid", "near-click")) stone(mode, 0, false);
  }
}
