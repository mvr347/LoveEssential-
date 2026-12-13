package dev.lovelace.loveessential.calamity.event;

import dev.lovelace.loveessential.calamity.CalamityRules;
import java.util.random.RandomGenerator;

/**
 * Numbers and phase rules behind meteorites and rifts, free of Bukkit so every limit is testable. The
 * owner's hard ranges live here as clamps, so an out-of-range config value can never lift a limit
 * (validation rejects it earlier, the clamps are the second belt).
 */
public final class EventRules {
  private EventRules() {}

  public enum Flavour {
    QUIET,
    LOUD
  }

  public enum MeteorStage {
    INCOMING,
    FALLING,
    HOT,
    COOLED,
    ENDING
  }

  public enum RiftStage {
    INCOMING,
    OPEN,
    SEALED,
    CLOSING,
    ENDING
  }

  // ---------------------------------------------------------------- hard limits (owner, 2026-12-10)

  public static final int CHECK_TICKS_MIN = 20, CHECK_TICKS_MAX = 40;
  public static final double FX_RADIUS_MIN = 35, FX_RADIUS_MAX = 50;
  public static final int ACTIVE_MIN = 1, ACTIVE_MAX = 2;
  public static final int CRATER_MIN = 3, CRATER_MAX = 10;
  public static final int DEGRADE_MIN = 3, DEGRADE_MAX = 4;
  public static final int WAVE_MIN = 3, WAVE_MAX = 12;
  public static final int MOB_CAP_MIN = 6, MOB_CAP_MAX = 20;
  public static final int RAID_MIN = 8, RAID_MAX = 12;
  public static final int RIFT_LENGTH_MIN = 5, RIFT_LENGTH_MAX = 32;
  public static final int SEAL_SECONDS_MIN = 10, SEAL_SECONDS_MAX = 15;
  public static final int ANNOUNCE_DELAY_MIN = 60, ANNOUNCE_DELAY_MAX = 120;

  public static int checkTicks(int value) {
    return Math.clamp(value, CHECK_TICKS_MIN, CHECK_TICKS_MAX);
  }

  public static double fxRadius(double value) {
    return Math.clamp(value, FX_RADIUS_MIN, FX_RADIUS_MAX);
  }

  public static int maxActive(int value) {
    return Math.clamp(value, ACTIVE_MIN, ACTIVE_MAX);
  }

  public static int craterRadius(int value) {
    return Math.clamp(value, CRATER_MIN, CRATER_MAX);
  }

  public static int degradeRadius(int value) {
    return Math.clamp(value, DEGRADE_MIN, DEGRADE_MAX);
  }

  public static int mobCap(int value) {
    return Math.clamp(value, MOB_CAP_MIN, MOB_CAP_MAX);
  }

  // ---------------------------------------------------------------- when events start

  /** Loud events need a crowd; quiet ones do not care. */
  public static boolean loudAllowed(int online, int minOnline) {
    return online >= Math.max(1, minOnline);
  }

  /** More players than the minimum make loud events a little more frequent, at most twice as often. */
  public static double loudRateScale(int online, int minOnline) {
    if (!loudAllowed(online, minOnline)) return 0;
    return Math.min(2.0, 1 + 0.1 * (online - Math.max(1, minOnline)));
  }

  /**
   * Chance that an event with an average of {@code perHour} occurrences per real hour starts in a
   * check of {@code checkMillis}: {@code 1 - exp(-rate * dt)}. Written as a rate so changing the check
   * length does not silently change how often events happen.
   */
  public static double chancePerCheck(double perHour, long checkMillis) {
    if (!(perHour > 0) || checkMillis <= 0) return 0;
    return Math.clamp(1 - Math.exp(-perHour * checkMillis / 3_600_000.0), 0, 1);
  }

  /** Whether another event of a kind fits under the server-wide limit. */
  public static boolean canStart(int active, int limit) {
    return active < maxActive(limit);
  }

  /** A chained event rolls its chance and still has to fit the active limit. */
  public static boolean chain(double chance, int active, int limit, RandomGenerator random) {
    return canStart(active, limit) && CalamityRules.roll(chance, random);
  }

  // ---------------------------------------------------------------- loot

  /**
   * Chance that a roll gives netherite scrap: it grows with the number of distinct players who took
   * part (the first one gives the base), stops at {@code cap}, and is then multiplied (quiet events
   * and late rifts pay more) without ever passing 1.
   */
  public static double scrapChance(
      double base, double perPlayer, double cap, int participants, double multiplier) {
    double grown = base + Math.max(0, perPlayer) * Math.max(0, participants - 1);
    double capped = Math.min(Math.clamp(cap, 0, 1), Math.max(0, grown));
    return Math.clamp(capped * Math.max(0, multiplier), 0, 1);
  }

  /** Quiet events have more loot. */
  public static double flavourLoot(Flavour flavour, double quietMultiplier) {
    return flavour == Flavour.QUIET ? Math.max(1, quietMultiplier) : 1;
  }

  /** An unsealed rift pays more over its last third, so leaving it open is a real choice. */
  public static double riftLateLoot(long ageMillis, long lifetimeMillis, double lateBonus) {
    if (lifetimeMillis <= 0) return 1;
    return ageMillis * 3 >= lifetimeMillis * 2 ? 1 + Math.max(0, lateBonus) : 1;
  }

  // ---------------------------------------------------------------- mobs

  /** Mobs of one wave: scales with the crowd between {@code min} and {@code max}; the last wave is always full. */
  public static int waveSize(int min, int max, double scale, boolean last) {
    int lo = Math.clamp(min, WAVE_MIN, WAVE_MAX);
    int hi = Math.clamp(max, lo, WAVE_MAX);
    if (last) return hi;
    return Math.clamp(Math.round(lo + (hi - lo) * Math.clamp(scale, 0, 1)), lo, hi);
  }

  /** Raiders for the whole raid: 8..12, more with defenders, fewer for a lone player (never below 4). */
  public static int raiders(int min, int max, int participants, int online, int fullAt) {
    int lo = Math.clamp(min, RAID_MIN, RAID_MAX);
    int hi = Math.clamp(max, lo, RAID_MAX);
    int base = Math.min(hi, lo + Math.max(0, participants) / 2);
    int scaled = (int) Math.round(base * CalamityRules.onlineScale(Math.max(1, online), fullAt));
    return Math.clamp(scaled, 4, hi);
  }

  /** How many of {@code remaining} planned mobs may appear now without passing the at-once cap. */
  public static int topUp(int alive, int cap, int remaining) {
    return Math.max(0, Math.min(Math.max(0, remaining), mobCap(cap) - Math.max(0, alive)));
  }

  // ---------------------------------------------------------------- lifecycle

  /** Meteorite stage by its age; the hot core waits for the crater to be armed, a cooled core ends sooner once looted. */
  public static MeteorStage meteorStage(
      long age, long warnMs, long fallMs, long lifetimeMs, long cooledAge, long endAge) {
    if (age >= lifetimeMs || endAge >= 0 && age >= endAge) return MeteorStage.ENDING;
    if (age < warnMs) return MeteorStage.INCOMING;
    if (age < warnMs + fallMs) return MeteorStage.FALLING;
    return cooledAge >= 0 && age >= cooledAge ? MeteorStage.COOLED : MeteorStage.HOT;
  }

  /**
   * Rift stage by its age. Sealed rifts disappear {@code lingerMs} after sealing; an unsealed one
   * closes after {@code lifetimeMs} with a last wave ({@code closingMs} long).
   */
  public static RiftStage riftStage(
      long age, long warnMs, long lifetimeMs, long closingMs, long sealedAge, long lingerMs) {
    if (sealedAge >= 0) return age - sealedAge >= lingerMs ? RiftStage.ENDING : RiftStage.SEALED;
    if (age < warnMs) return RiftStage.INCOMING;
    long open = age - warnMs;
    if (open >= lifetimeMs + closingMs) return RiftStage.ENDING;
    return open >= lifetimeMs ? RiftStage.CLOSING : RiftStage.OPEN;
  }

  /** Delay to the next wave, between the two bounds in seconds. */
  public static long waveDelayMillis(int minSeconds, int maxSeconds, RandomGenerator random) {
    int lo = Math.max(5, minSeconds), hi = Math.max(lo, maxSeconds);
    return 1000L * (lo + random.nextInt(hi - lo + 1));
  }

  /** Time to seal with water: 10..15 s. */
  public static long sealMillis(int seconds) {
    return 1000L * Math.clamp(seconds, SEAL_SECONDS_MIN, SEAL_SECONDS_MAX);
  }

  /** Delay between a player finding a quiet event and the server hearing of it: 1..2 minutes. */
  public static long announceDelayMillis(int minSeconds, int maxSeconds, RandomGenerator random) {
    int lo = Math.clamp(minSeconds, ANNOUNCE_DELAY_MIN, ANNOUNCE_DELAY_MAX);
    int hi = Math.clamp(maxSeconds, lo, ANNOUNCE_DELAY_MAX);
    return 1000L * (lo + random.nextInt(hi - lo + 1));
  }

  /**
   * Progress of sealing with water: grows while enough of the rift is wet, melts at half speed when
   * it dries, so a single splash cannot be abandoned and still count.
   */
  public static final class SealMeter {
    private final long needed;
    private long progress;

    public SealMeter(long neededMillis) {
      this.needed = Math.max(1, neededMillis);
    }

    public void advance(long deltaMillis, boolean wet) {
      long d = Math.max(0, deltaMillis);
      progress = wet ? Math.min(needed, progress + d) : Math.max(0, progress - d / 2);
    }

    public boolean done() {
      return progress >= needed;
    }

    public long progress() {
      return progress;
    }
  }

  // ---------------------------------------------------------------- players and places

  /** An observation counts for {@code hours} after it was made. */
  public static boolean observationValid(long observedAt, long now, double hours) {
    return observedAt > 0 && now >= observedAt && now - observedAt <= hours * 3_600_000.0;
  }

  /**
   * Coarse coordinate for a hint: shifted by a per-event {@code offset} (within half a grid cell)
   * and snapped to the grid, so the hint is near the truth but never exact.
   */
  public static int approximate(double coordinate, int grid, double offset) {
    int cell = Math.max(10, grid);
    double shift = Math.clamp(offset, -cell / 2.0, cell / 2.0);
    return (int) (Math.round((coordinate + shift) / cell) * (long) cell);
  }

  /** What a block turns into when a rift slowly eats the land around it; null when it stays. */
  public static String degrade(String material) {
    return switch (material) {
      case "GRASS_BLOCK", "PODZOL", "MYCELIUM", "DIRT_PATH" -> "DIRT";
      case "DIRT", "COARSE_DIRT", "ROOTED_DIRT" -> "STONE";
      default -> null;
    };
  }
}
