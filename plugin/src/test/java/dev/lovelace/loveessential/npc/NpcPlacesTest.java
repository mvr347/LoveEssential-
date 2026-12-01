package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lovelace.loveessential.api.Position;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class NpcPlacesTest {
  private static final UUID WORLD = UUID.randomUUID();

  private static NpcPlaces.Slot slot(int from, int to, double x) {
    return new NpcPlaces.Slot(from, to, new Position(WORLD, x, 64, 0, 90, 0));
  }

  @Test
  void placesSurviveFormatAndParse() {
    var slots = List.of(slot(6, 12, 10.5), slot(12, 20, -3.25));
    var back = NpcPlaces.parse(NpcPlaces.format(slots));
    assertEquals(2, back.size());
    assertEquals(6, back.get(0).from());
    assertEquals(20, back.get(1).to());
    assertEquals(-3.25, back.get(1).at().x(), 0.001);
    assertEquals(WORLD, back.get(0).at().world());
  }

  @Test
  void theActivePlaceFollowsTheGameClock() {
    var slots = List.of(slot(6, 12, 1), slot(12, 20, 2), slot(20, 6, 3));
    // tick 0 is 6:00, noon is tick 6000, sunset (18:00) is tick 12000, midnight is tick 18000
    assertEquals(Optional.of(0), NpcPlaces.active(slots, 0));
    assertEquals(Optional.of(0), NpcPlaces.active(slots, 5999));
    assertEquals(Optional.of(1), NpcPlaces.active(slots, 6000));
    assertEquals(Optional.of(1), NpcPlaces.active(slots, 13999));
    assertEquals(Optional.of(2), NpcPlaces.active(slots, 14000)); // 20:00 starts the night place, which wraps midnight
    assertEquals(Optional.of(2), NpcPlaces.active(slots, 23999));
    assertEquals(Optional.of(0), NpcPlaces.active(slots, 24000)); // the day counter wraps
  }

  @Test
  void gapsHaveNoPlaceAndAllDayCoversEverything() {
    var gap = List.of(slot(8, 10, 1));
    assertTrue(NpcPlaces.active(gap, 0).isEmpty());
    assertEquals(Optional.of(0), NpcPlaces.active(gap, 2500));
    var all = List.of(slot(0, 24, 1));
    for (long t : new long[] {0, 6000, 12000, 18000, 23999}) assertEquals(Optional.of(0), NpcPlaces.active(all, t));
  }

  @Test
  void badInputIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> slot(-1, 5, 0));
    assertThrows(IllegalArgumentException.class, () -> slot(5, 25, 0));
    assertFalse(NpcPlaces.valid("garbage"));
    assertFalse(NpcPlaces.valid("6-12@not-a-uuid,1,2,3,0,0"));
    var many = new StringBuilder();
    for (int i = 0; i <= NpcPlaces.MAX; i++) many.append(i == 0 ? "" : ";").append("6-12@" + WORLD + ",1,2,3,0,0");
    assertFalse(NpcPlaces.valid(many.toString()));
    assertTrue(NpcPlaces.valid(""));
  }
}
