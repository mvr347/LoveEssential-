package dev.lovelace.loveessential.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PortalRingTest {
  @Test
  void theRingHasTwelveDistinctFramesFacingInwards() {
    var ring = PortalBlast.ring();
    assertEquals(12, ring.stream().map(s -> s.dx() + ":" + s.dz()).distinct().count());
    for (var slot : ring) {
      int side = Math.abs(slot.dx()) == 2 ? Integer.signum(slot.dx()) : 0;
      assertEquals(-side, slot.facing().getModX());
      assertEquals(side == 0 ? -Integer.signum(slot.dz()) : 0, slot.facing().getModZ());
    }
  }
}
