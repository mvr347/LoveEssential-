package dev.lovelace.loveessential.calamity.event;

import java.util.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

/** Parsed {@code calamities.events} section: every value clamped to the owner's hard ranges. */
public final class EventSettings {
  private final ConfigurationSection c;

  public final boolean enabled;
  public final int minOnlineLoud;
  public final int checkTicks;
  public final double fxRadius;
  public final int maxMeteors;
  public final int maxRifts;
  public final int mobCap;
  public final List<String> riftMobs;

  public EventSettings(ConfigurationSection section) {
    c = section == null ? new MemoryConfiguration() : section;
    enabled = c.getBoolean("enabled", true);
    minOnlineLoud = Math.max(1, c.getInt("min-online-loud", 5));
    checkTicks = EventRules.checkTicks(c.getInt("check-interval-ticks", 30));
    fxRadius = EventRules.fxRadius(c.getDouble("effect-radius", 40));
    maxMeteors = EventRules.maxActive(c.getInt("meteor.max-active", 2));
    maxRifts = EventRules.maxActive(c.getInt("rift.max-active", 2));
    mobCap = EventRules.mobCap(c.getInt("mob-cap", 8));
    var mobs = c.getStringList("rift.mobs");
    riftMobs = mobs.isEmpty() ? List.of("ZOMBIE", "SKELETON", "SPIDER", "HUSK") : List.copyOf(mobs);
  }

  public double d(String path, double fallback) {
    return c.getDouble(path, fallback);
  }

  public int i(String path, int fallback) {
    return c.getInt(path, fallback);
  }

  /**
   * Meteorologist setting: reads {@code meteorologist.<key>}, and when the live file only has the old
   * {@code astrologer.<key>} (Bukkit fills only absent keys, so defaults must not hide it) reads that.
   */
  public double dm(String key, double fallback) {
    return c.isSet("meteorologist." + key) ? c.getDouble("meteorologist." + key, fallback) : c.getDouble("astrologer." + key, c.getDouble("meteorologist." + key, fallback));
  }

  public int im(String key, int fallback) {
    return c.isSet("meteorologist." + key) ? c.getInt("meteorologist." + key, fallback) : c.getInt("astrologer." + key, c.getInt("meteorologist." + key, fallback));
  }

  public boolean b(String path, boolean fallback) {
    return c.getBoolean(path, fallback);
  }

  public String s(String path, String fallback) {
    return c.getString(path, fallback);
  }

  /** Raw map entries of a list in the config ({@code loot.meteor-extra}); an absent key is an empty table. */
  public List<? extends java.util.Map<?, ?>> maps(String path) {
    return c.getMapList(path);
  }

  /** A list of strings, or {@code fallback} when the key is absent or empty. */
  public List<String> list(String path, List<String> fallback) {
    var value = c.getStringList(path);
    return value.isEmpty() ? fallback : value;
  }

  /** Average starts per real hour for a kind and flavour, for example {@code rate("meteor", true)}. */
  public double rate(String kind, boolean loud) {
    return c.getDouble("rates." + (loud ? "loud-" : "quiet-") + kind + "-per-hour", loud ? 0.3 : 0.1);
  }

  /** Throws {@code errors.config} for values outside the owner's hard ranges. */
  public static void validate(ConfigurationSection calamities) {
    var c = calamities.getConfigurationSection("events");
    if (c == null) return;
    range(c, "min-online-loud", 1, 1000);
    range(c, "check-interval-ticks", EventRules.CHECK_TICKS_MIN, EventRules.CHECK_TICKS_MAX);
    range(c, "spawn-check-seconds", 10, 3600);
    range(c, "effect-radius", EventRules.FX_RADIUS_MIN, EventRules.FX_RADIUS_MAX);
    range(c, "announce-radius", 20, 500);
    range(c, "discover-radius", 5, 64);
    range(c, "quiet-announce-min-seconds", EventRules.ANNOUNCE_DELAY_MIN, EventRules.ANNOUNCE_DELAY_MAX);
    range(c, "quiet-announce-max-seconds", EventRules.ANNOUNCE_DELAY_MIN, EventRules.ANNOUNCE_DELAY_MAX);
    range(c, "mob-cap", EventRules.MOB_CAP_MIN, EventRules.MOB_CAP_MAX);
    range(c, "global-mob-cap", 8, 64);
    range(c, "site.min-distance", 20, 200);
    range(c, "site.max-distance", 30, 300);
    range(c, "site.player-clearance", 8, 64);
    range(c, "site.loud-min-distance", 40, 1000);
    range(c, "site.event-gap", 32, 500);
    for (String key :
        List.of(
            "loud-meteor-per-hour", "loud-rift-per-hour", "quiet-meteor-per-hour", "quiet-rift-per-hour"))
      range(c, "rates." + key, 0, 20);
    range(c, "chain.rift-after-meteor", 0, 1);
    range(c, "chain.meteor-near-rift", 0, 1);
    range(c, "meteor.max-active", EventRules.ACTIVE_MIN, EventRules.ACTIVE_MAX);
    range(c, "meteor.crater-radius", EventRules.CRATER_MIN, EventRules.CRATER_MAX);
    range(c, "meteor.body-radius", 2, 8);
    range(c, "meteor.warn-seconds", 10, 300);
    range(c, "meteor.lifetime-minutes", 5, 120);
    range(c, "meteor.heat-radius", 2, 12);
    range(c, "meteor.heat-damage", 0, 10);
    range(c, "meteor.ignite-chance", 0, 0.3);
    range(c, "meteor.ignite-radius", 1, EventRules.DEGRADE_MAX);
    range(c, "meteor.cool-seconds", EventRules.COOL_SECONDS_MIN, EventRules.COOL_SECONDS_MAX);
    range(c, "meteor.cool-wet-fraction", 0.02, 0.6);
    range(c, "meteor.raid-delay-seconds", 2, 3600);
    for (String name : List.of("pillager", "vindicator", "ravager", "illusioner")) range(c, "meteor.raid-mix." + name, 0, 1000);
    range(c, "meteor.raid-duration-seconds", 60, 1800);
    range(c, "meteor.raiders-min", EventRules.RAID_MIN, EventRules.RAID_MAX);
    range(c, "meteor.raiders-max", EventRules.RAID_MIN, EventRules.RAID_MAX);
    range(c, "meteor.raid-chance-loud", 0, 1);
    range(c, "meteor.raid-chance-quiet", 0, 1);
    range(c, "rift.max-active", EventRules.ACTIVE_MIN, EventRules.ACTIVE_MAX);
    range(c, "rift.length-min", EventRules.RIFT_LENGTH_MIN, EventRules.RIFT_LENGTH_MAX);
    range(c, "rift.length-max", EventRules.RIFT_LENGTH_MIN, EventRules.RIFT_LENGTH_MAX);
    range(c, "rift.waves-minutes-min", 1, 30);
    range(c, "rift.waves-minutes-max", 1, 30);
    range(c, "rift.lifetime-minutes-min", 3, 30);
    range(c, "rift.lifetime-minutes-max", 3, 30);
    range(c, "rift.wave-seconds-min", 10, 300);
    range(c, "rift.wave-seconds-max", 10, 300);
    range(c, "rift.core-hits", EventRules.CORE_HITS_MIN, EventRules.CORE_HITS_MAX);
    range(c, "rift.guards", EventRules.GUARDS_MIN, EventRules.GUARDS_MAX);
    range(c, "rift.core-hit-cooldown-ms", 100, 5000);
    range(c, "rift.wave-size-min", EventRules.WAVE_MIN, EventRules.WAVE_MAX);
    range(c, "rift.wave-size-max", EventRules.WAVE_MIN, EventRules.WAVE_MAX);
    range(c, "rift.scorch-radius", 0, EventRules.SCORCH_MAX);
    range(c, "rift.darkness-ticks", 0, 400);
    // Meteorologist games (2026-12-14): limits keep a typo from making a game unwinnable or endless.
    range(c, "meteorologist.games-hours", 1, 168);
    range(c, "meteorologist.game-cooldown-minutes", 0, 1440);
    range(c, "meteorologist.telescope.half-width", 0.03, 0.4);
    range(c, "meteorologist.telescope.min-half-width", 0.03, 0.4);
    range(c, "meteorologist.telescope.friction", 0.5, 0.97);
    range(c, "meteorologist.telescope.impulse", 0.002, 0.05);
    range(c, "meteorologist.telescope.limit-ticks", 100, 2400);
    range(c, "meteorologist.telescope.rounds-per-stage", 1, 5);
    range(c, "meteorologist.stars.count", 1, 7);
    range(c, "meteorologist.stars.window-ticks", 6, 200);
    range(c, "meteorologist.stars.min-window", 4, 200);
    range(c, "meteorologist.device.rounds", 1, 12);
    range(c, "meteorologist.device.misses", 1, 6);
    range(c, "meteorologist.points.count", 1, 6);
    range(c, "meteorologist.points.limit-ticks", 600, 24000);
    range(c, "meteorologist.points.min-distance", 10, 200);
    range(c, "meteorologist.points.max-distance", 11, 400);
    range(c, "mega.max-active", 0, 2);
    range(c, "mega.warn-seconds", 5, 300);
    range(c, "mega.meteor.body-radius", EventRules.MEGA_BODY_MIN, EventRules.MEGA_BODY_MAX);
    range(c, "mega.meteor.crater-radius", EventRules.CRATER_MIN, EventRules.CRATER_MAX);
    range(c, "mega.meteor.phases", 2, 10);
    range(c, "mega.meteor.phase-seconds", 15, 300);
    range(c, "mega.meteor.first-phase-seconds", 10, 600);
    range(c, "mega.meteor.raid-delay-seconds", 2, 3600);
    range(c, "mega.meteor.phase-raiders", 0, 12);
    range(c, "mega.meteor.lifetime-minutes", 5, 120);
    range(c, "mega.rift.length-min", 20, EventRules.MEGA_LENGTH_MAX);
    range(c, "mega.rift.length-max", 20, EventRules.MEGA_LENGTH_MAX);
    range(c, "mega.rift.scorch-radius", 0, EventRules.SCORCH_MAX);
    range(c, "mega.rift.core-hits", EventRules.CORE_HITS_MIN, EventRules.CORE_HITS_MAX);
    range(c, "mega.rift.guards", EventRules.GUARDS_MIN, EventRules.GUARDS_MAX);
    range(c, "mega.rift.wardens", EventRules.WARDENS_MIN, EventRules.WARDENS_MAX);
    range(c, "mega.rift.growths", 1, 20);
    range(c, "mega.rift.grow-chance", 0, 1);
    range(c, "mega.rift.eruption-seconds-min", 8, 300);
    range(c, "mega.rift.eruption-seconds-max", 8, 300);
    range(c, "mega.rift.lifetime-minutes", 5, 90);
    range(c, "ritual.cooldown-minutes", 0, 1440);
    range(c, "ritual.radius", 3, 30);
    range(c, "ritual.min-players", 1, 10);
    for (String pair : List.of("mega.rift.length", "mega.rift.eruption-seconds"))
      if (c.getDouble(pair + "-min", 0) > c.getDouble(pair + "-max", Double.MAX_VALUE))
        throw new IllegalArgumentException("errors.config");
    for (String pair : List.of("meteor.raiders", "rift.wave-size", "rift.length", "rift.waves-minutes",
        "rift.lifetime-minutes"))
      if (c.getDouble(pair + "-min", 0) > c.getDouble(pair + "-max", Double.MAX_VALUE))
        throw new IllegalArgumentException("errors.config");
    if (c.getDouble("quiet-announce-min-seconds", 60) > c.getDouble("quiet-announce-max-seconds", 120)
        || c.getDouble("site.min-distance", 25) >= c.getDouble("site.max-distance", 45))
      throw new IllegalArgumentException("errors.config");
    for (String name : c.getStringList("rift.mobs"))
      try {
        var type = org.bukkit.entity.EntityType.valueOf(name.toUpperCase(Locale.ROOT));
        if (!type.isAlive() || !type.isSpawnable()) throw new IllegalArgumentException();
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("errors.config", e);
      }
  }

  private static void range(ConfigurationSection c, String path, double min, double max) {
    if (!c.contains(path)) return;
    if (!(c.get(path) instanceof Number n)
        || !Double.isFinite(n.doubleValue())
        || n.doubleValue() < min
        || n.doubleValue() > max) throw new IllegalArgumentException("errors.config");
  }
}
