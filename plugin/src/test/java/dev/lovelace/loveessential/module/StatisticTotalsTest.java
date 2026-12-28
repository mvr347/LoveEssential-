package dev.lovelace.loveessential.module;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

class StatisticTotalsTest {
  @Test
  void slicesAddUpToTheSameTotals() {
    var many = Collections.nCopies(50, Material.STONE).toArray(Material[]::new);
    var totals = new StatisticTotals(many, new Material[0], many, new Material[] {Material.STONE});
    var clock = new AtomicLong();
    int slices = 1;
    // Every read takes one tick of the clock and a slice may take ten.
    while (!totals.step((s, m) -> {
      clock.incrementAndGet();
      return 2;
    }, clock::get, clock.get() + 10)) slices++;
    assertTrue(slices > 1);
    assertEquals(100, totals.mined());
    assertEquals(0, totals.used());
    assertEquals(100, totals.crafted());
    assertEquals(2, totals.broken());
  }
}
