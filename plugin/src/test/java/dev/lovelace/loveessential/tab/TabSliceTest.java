package dev.lovelace.loveessential.tab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TabSliceTest {
  @Test
  void everyViewerIsDrawnWithinOnePeriod() {
    for (int players = 0; players <= 500; players++)
      for (int period : new int[] {2, 10, 40})
        assertTrue(TabModule.viewersPerTick(players, period) * period >= players);
    assertEquals(5, TabModule.viewersPerTick(45, 10));
    assertEquals(10, TabModule.viewersPerTick(95, 10));
  }
}
