package dev.lovelace.loveessential.calamity.event;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

/**
 * Reward tables of meteorites and rifts, free of Bukkit so parsing and rolling are testable. A table is a list of entries from
 * {@code calamities.yml}; each entry is rolled on its own, so one event can pay several things.
 */
public final class EventLoot {
  private EventLoot() {}

  public enum Kind {
    /** A vanilla item with optional enchantments. */
    ITEM,
    /** A basic gem of LoveClaims (the plugin answers, nothing here knows its items). */
    GEM,
    /** Experience points. */
    XP
  }

  /**
   * One line of a table. {@code chance} is for a lone player; every further participant adds {@code perParticipant}.
   * {@code weight} is used only by {@link #pick}: how often this line wins against the others of its pool.
   */
  public record Entry(
      Kind kind, String id, int min, int max, double chance, double perParticipant, double weight,
      Map<String, Integer> enchants) {}

  /** What a roll produced. */
  public record Drop(Entry entry, int amount) {}

  /**
   * Reads a table. A broken entry (unknown kind, no id, bad number) is skipped and reported through {@code warn}, never thrown:
   * one typo in an owner's list must not stop the rewards of every other line.
   */
  public static List<Entry> parse(List<? extends Map<?, ?>> raw, Consumer<String> warn) {
    var out = new ArrayList<Entry>();
    if (raw == null) return out;
    int index = 0;
    for (Map<?, ?> row : raw) {
      index++;
      try {
        Kind kind = Kind.valueOf(String.valueOf(row.get("kind")).trim().toUpperCase(Locale.ROOT));
        String id = row.get("id") == null ? "" : String.valueOf(row.get("id")).trim();
        if (id.isEmpty() && kind != Kind.XP) throw new IllegalArgumentException("no id");
        int min = Math.max(1, number(row.get("min"), 1).intValue());
        int max = Math.max(min, number(row.get("max"), min).intValue());
        double chance = Math.clamp(number(row.get("chance"), 1).doubleValue(), 0, 1);
        double per = Math.clamp(number(row.get("per-participant"), 0).doubleValue(), 0, 1);
        double weight = Math.max(0, number(row.get("weight"), 1).doubleValue());
        var enchants = new LinkedHashMap<String, Integer>();
        if (row.get("enchants") instanceof Map<?, ?> map)
          for (var e : map.entrySet())
            enchants.put(String.valueOf(e.getKey()).toLowerCase(Locale.ROOT), Math.clamp(number(e.getValue(), 1).intValue(), 1, 10));
        out.add(new Entry(kind, id, min, max, chance, per, weight, Map.copyOf(enchants)));
      } catch (RuntimeException e) {
        warn.accept("loot entry " + index + " skipped: " + e.getMessage());
      }
    }
    return out;
  }

  private static Number number(Object value, Number fallback) {
    if (value == null) return fallback;
    if (value instanceof Number n) return n;
    return Double.parseDouble(String.valueOf(value));
  }

  /**
   * Rolls every entry once. {@code multiplier} raises all chances (quiet events pay more); the result of a chance never passes 1.
   */
  public static List<Drop> roll(List<Entry> table, int participants, double multiplier, RandomGenerator random) {
    var out = new ArrayList<Drop>();
    for (Entry entry : table) {
      double grown = entry.chance() + entry.perParticipant() * Math.max(0, participants - 1);
      double chance = Math.clamp(grown * Math.max(0, multiplier), 0, 1);
      if (random.nextDouble() >= chance) continue;
      int amount = entry.min() + random.nextInt(entry.max() - entry.min() + 1);
      out.add(new Drop(entry, amount));
    }
    return out;
  }

  /** One line of a weighted pool, as in a vanilla chest; {@code null} when the pool is empty or weighs nothing. */
  public static Drop pick(List<Entry> pool, RandomGenerator random) {
    double total = 0;
    for (Entry entry : pool) total += entry.weight();
    if (total <= 0) return null;
    double left = random.nextDouble() * total;
    for (Entry entry : pool) {
      left -= entry.weight();
      if (left < 0) return new Drop(entry, entry.min() + random.nextInt(entry.max() - entry.min() + 1));
    }
    return null;
  }
}
