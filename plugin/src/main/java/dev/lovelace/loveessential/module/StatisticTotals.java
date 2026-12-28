package dev.lovelace.loveessential.module;

import java.util.function.LongSupplier;
import java.util.function.ToLongBiFunction;
import org.bukkit.Material;
import org.bukkit.Statistic;

/**
 * The block and item totals of one player, summed a slice at a time. They take one server read per
 * material and statistic (about four thousand), which in one go held the main thread for up to
 * 200 ms on Soulshale.
 */
final class StatisticTotals {
  private static final Statistic[] STATISTICS = {
    Statistic.MINE_BLOCK, Statistic.USE_ITEM, Statistic.CRAFT_ITEM, Statistic.BREAK_ITEM
  };
  /** The clock is read once per this many materials. */
  private static final int CHECK_EVERY = 16;

  private final Material[][] kinds;
  private final long[] totals = new long[STATISTICS.length];
  private int group;
  private int index;

  StatisticTotals(Material[] blocks, Material[] usedBlocks, Material[] items, Material[] durable) {
    kinds = new Material[][] {blocks, usedBlocks, items, durable};
  }

  /** Sums until done or until {@code clock} passes {@code deadline}; true when done. */
  boolean step(ToLongBiFunction<Statistic, Material> read, LongSupplier clock, long deadline) {
    int since = 0;
    while (group < kinds.length) {
      if (index >= kinds[group].length) {
        group++;
        index = 0;
        continue;
      }
      totals[group] += read.applyAsLong(STATISTICS[group], kinds[group][index++]);
      if (++since == CHECK_EVERY) {
        since = 0;
        if (clock.getAsLong() - deadline >= 0) return false;
      }
    }
    return true;
  }

  long mined() {
    return totals[0];
  }

  long used() {
    return totals[1];
  }

  long crafted() {
    return totals[2];
  }

  long broken() {
    return totals[3];
  }
}
