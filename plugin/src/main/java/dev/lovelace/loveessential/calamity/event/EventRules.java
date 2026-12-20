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
  public static final int WAVE_MIN = 3, WAVE_MAX = 20;
  public static final int MOB_CAP_MIN = 6, MOB_CAP_MAX = 32;
  public static final int RAID_MIN = 8, RAID_MAX = 24;
  public static final int RIFT_LENGTH_MIN = 5, RIFT_LENGTH_MAX = 44;
  public static final int COOL_SECONDS_MIN = 8, COOL_SECONDS_MAX = 30;
  public static final int RIFT_DEPTH_MIN = 3, RIFT_DEPTH_MAX = 12;
  public static final int GUARDS_MIN = 1, GUARDS_MAX = 4;
  public static final int CORE_HITS_MIN = 3, CORE_HITS_MAX = 16;
  public static final int SCORCH_MAX = 14;
  public static final int MEGA_LENGTH_MAX = 88, MEGA_DEPTH_MAX = 16;
  public static final int MEGA_BODY_MIN = 6, MEGA_BODY_MAX = 12;
  public static final int WARDENS_MIN = 1, WARDENS_MAX = 3;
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

  /** Time a meteorite must stay wet enough to cool: 8..30 s. */
  public static long coolMillis(int seconds) {
    return 1000L * Math.clamp(seconds, COOL_SECONDS_MIN, COOL_SECONDS_MAX);
  }

  public static int guards(int value) {
    return Math.clamp(value, GUARDS_MIN, GUARDS_MAX);
  }

  public static int coreHits(int value) {
    return Math.clamp(value, CORE_HITS_MIN, CORE_HITS_MAX);
  }

  public static int wardens(int value) {
    return Math.clamp(value, WARDENS_MIN, WARDENS_MAX);
  }

  public static int megaBody(int value) {
    return Math.clamp(value, MEGA_BODY_MIN, MEGA_BODY_MAX);
  }

  public static int scorchRadius(int value) {
    return Math.clamp(value, 0, SCORCH_MAX);
  }

  /** Delay between a player finding a quiet event and the server hearing of it: 1..2 minutes. */
  public static long announceDelayMillis(int minSeconds, int maxSeconds, RandomGenerator random) {
    int lo = Math.clamp(minSeconds, ANNOUNCE_DELAY_MIN, ANNOUNCE_DELAY_MAX);
    int hi = Math.clamp(maxSeconds, lo, ANNOUNCE_DELAY_MAX);
    return 1000L * (lo + random.nextInt(hi - lo + 1));
  }

  /**
   * Progress of a task that needs a condition held for a while (cooling a meteorite): grows while the
   * condition holds, melts at half speed when it stops, so a single splash cannot be abandoned and
   * still count.
   */
  public static final class ProgressMeter {
    private final long needed;
    private long progress;

    public ProgressMeter(long neededMillis) {
      this.needed = Math.max(1, neededMillis);
    }

    public void advance(long deltaMillis, boolean holds) {
      long d = Math.max(0, deltaMillis);
      progress = holds ? Math.min(needed, progress + d) : Math.max(0, progress - d / 2);
    }

    public boolean done() {
      return progress >= needed;
    }

    public long progress() {
      return progress;
    }

    /** 0..1 for a progress bar. */
    public double fraction() {
      return (double) progress / needed;
    }
  }

  /**
   * Whether enough of a meteorite is wet to count as cooling. One block of water touches only a few
   * blocks of the body, so a fraction of the whole body has to be wet, never a single contact.
   */
  public static boolean wetEnough(int wetBlocks, int bodyBlocks, double fraction) {
    if (bodyBlocks <= 0) return false;
    return wetBlocks >= Math.max(3, Math.ceil(bodyBlocks * Math.clamp(fraction, 0.02, 0.6)));
  }

  /**
   * 2026-12-15: the blocks of a meteorite body that can touch water: those with a neighbour that is not part of the body and is open
   * ({@code open} says whether a position holds air or water). The buried half and the interior are never in it, so the cooling share is
   * counted against what the water can reach.
   */
  public static java.util.List<int[]> shell(java.util.List<int[]> body, java.util.Set<Long> inside, java.util.function.Predicate<int[]> open) {
    var out = new java.util.ArrayList<int[]>();
    int[][] sides = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    for (int[] b : body)
      for (int[] d : sides) {
        int[] at = {b[0] + d[0], b[1] + d[1], b[2] + d[2]};
        if (!inside.contains(blockKey(at[0], at[1], at[2])) && open.test(at)) {
          out.add(b);
          break;
        }
      }
    return out;
  }

  public static long blockKey(int x, int y, int z) {
    return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
  }

  /**
   * Hits the core takes before it splits: only counted when {@code cooldownMillis} passed since the
   * last counted one, so instant-break tools cannot empty it in a tick. Returns the new hit count.
   */
  public static int coreHit(int hits, long now, long lastHit, long cooldownMillis) {
    return now - lastHit >= cooldownMillis ? hits + 1 : hits;
  }

  // ---------------------------------------------------------------- rift shape

  /**
   * Depth of the rift at one column. The middle is deeper than the ends, on top of that comes smooth
   * pseudo-noise and now and then a pit, so the floor is never an even slope.
   *
   * @param seed per-rift seed
   * @param along position along the rift, 0 at the ends and 1 in the middle
   * @param i column index along the rift
   * @param k column index across the rift
   */
  public static int riftDepth(int seed, double along, int i, int k) {
    double base = 4 + 3 * Math.clamp(along, 0, 1);
    double smooth = (noise(seed, Math.floorDiv(i, 3), Math.floorDiv(k, 2)) - 0.5) * 5;
    double fine = (noise(seed + 17, i, k) - 0.5) * 2;
    boolean pit = noise(seed + 91, Math.floorDiv(i, 4), Math.floorDiv(k, 3)) > 0.86;
    double depth = base + smooth + fine + (pit ? 4 : 0);
    return Math.clamp(Math.round(depth), RIFT_DEPTH_MIN, RIFT_DEPTH_MAX);
  }

  /** Stable value in [0, 1) for a lattice point. */
  static double noise(int seed, int x, int z) {
    long h = seed * 0x9E3779B97F4A7C15L + x * 0xC2B2AE3D27D4EB4FL + z * 0x165667B19E3779F9L;
    h ^= h >>> 33;
    h *= 0xFF51AFD7ED558CCDL;
    h ^= h >>> 33;
    return (h >>> 11) / (double) (1L << 53);
  }

  /** Chance that a ground column at {@code distance} from the rift edge is scorched: full at the edge, none past {@code radius}. */
  public static double scorchChance(double distance, int radius) {
    if (radius <= 0 || distance > radius) return 0;
    return Math.clamp(1 - Math.max(0, distance - 1) / (radius + 1.0), 0.05, 1);
  }

  /** Natural ground that scorching may turn black; anything else (ores, buildings, wood, water) is left alone. */
  public static boolean scorchable(String material) {
    return switch (material) {
      case "GRASS_BLOCK", "DIRT", "COARSE_DIRT", "ROOTED_DIRT", "PODZOL", "MYCELIUM", "DIRT_PATH",
          "SAND", "RED_SAND", "GRAVEL", "STONE", "ANDESITE", "DIORITE", "GRANITE", "DEEPSLATE",
          "SNOW_BLOCK", "MUD", "CLAY", "TUFF", "SANDSTONE", "RED_SANDSTONE", "TERRACOTTA" -> true;
      default -> false;
    };
  }

  /**
   * 2026-12-15: half width of the strip a mega rift digs when it grows. It is {@code base} at the root and fades to 1 at the tip, with a
   * block of noise, so the new part is a tapering crack and not a rectangle.
   */
  public static int growthHalfWidth(int step, int length, int base, RandomGenerator random) {
    double fade = 1 - Math.clamp(step / (double) (length + 1), 0, 1);
    int half = (int) Math.round(1 + (base - 1) * fade) + random.nextInt(3) - 1;
    return Math.clamp(half, 1, Math.max(1, base));
  }

  // ---------------------------------------------------------------- mega events and the ritual

  /** Night of the Minecraft day (the meteorite ritual wants it); the rift ritual wants the day. */
  public static boolean isNight(long worldTime) {
    long t = Math.floorMod(worldTime, 24_000L);
    return t >= 13_000 && t < 23_000;
  }

  /**
   * Why a summoning cannot start now, as the last part of a lang key, or null when it can. Everything is checked before anything is
   * taken from the player, so a refused ritual costs nothing.
   */
  public static String ritualProblem(
      boolean atAltar,
      long now,
      long lastRitual,
      long cooldownMillis,
      int helpers,
      int helpersNeeded,
      boolean wantsNight,
      long worldTime,
      boolean fitsLimit) {
    if (!atAltar) return "ritual-no-altar";
    if (lastRitual > 0 && now - lastRitual < cooldownMillis) return "ritual-cooldown";
    if (!fitsLimit) return "ritual-limit";
    if (helpers < helpersNeeded) return "ritual-helpers";
    if (wantsNight != isNight(worldTime)) return wantsNight ? "ritual-night" : "ritual-day";
    return null;
  }

  /** The next wedge of a breaking mega meteorite: how many body blocks go this phase (more on the last, which splits it). */
  public static int phaseBlocks(int bodyBlocks, int phase, int phases) {
    if (bodyBlocks <= 0 || phases <= 0) return 0;
    if (phase >= phases) return Math.max(1, bodyBlocks * 6 / 10);
    return Math.max(1, bodyBlocks / (phases + 2));
  }

  // ---------------------------------------------------------------- raiders

  /** A weighted pick of a raider type from {@code weights}; unknown or non-positive weights never win. */
  public static String pickWeighted(java.util.Map<String, Integer> weights, RandomGenerator random) {
    int total = 0;
    for (int w : weights.values()) total += Math.max(0, w);
    if (total <= 0) return null;
    int roll = random.nextInt(total);
    for (var entry : weights.entrySet()) {
      roll -= Math.max(0, entry.getValue());
      if (roll < 0) return entry.getKey();
    }
    return null;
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

  /** Length of one glow of the meteorite core and of the whole pulse, milliseconds: two seconds of light, then three of dark. */
  public static final long CORE_GLOW_MS = 2000, CORE_PULSE_MS = 5000;

  /** Whether the core of a meteorite glows at event age {@code ageMillis}; it shines for a while and then goes dark again. */
  public static boolean corePulse(long ageMillis) {
    return Math.floorMod(ageMillis, CORE_PULSE_MS) < CORE_GLOW_MS;
  }
}
