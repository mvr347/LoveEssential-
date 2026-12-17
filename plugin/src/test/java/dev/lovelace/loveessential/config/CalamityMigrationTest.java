package dev.lovelace.loveessential.config;
import static org.junit.jupiter.api.Assertions.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
class CalamityMigrationTest {
  @Test void retainsCustomRealDurationWhenConvertingLegacyGameDays() {
    var config = new YamlConfiguration();
    config.set("omen-days", 0.5);
    config.set("types.bugs.duration-days", 4.5);
    config.set("types.plague.duration-minutes", 17);
    config.set("types.plague.duration-days", 3);
    ModuleConfigs.migrateCalamityClock(config);
    assertEquals(10, config.getDouble("omen-minutes"));
    assertEquals(90, config.getDouble("types.bugs.duration-minutes"));
    assertEquals(17, config.getInt("types.plague.duration-minutes"));
    assertFalse(config.contains("omen-days"));
    assertFalse(config.contains("types.bugs.duration-days"));
    var saved = config.saveToString();
    ModuleConfigs.migrateCalamityClock(config);
    assertEquals(saved, config.saveToString());
  }

  @Test void scaleMigrationReplacesOnlyOldDefaults() {
    var config = new YamlConfiguration();
    config.set("events.meteor.crater-radius", 4);
    config.set("events.rift.length-min", 6);
    config.set("events.mob-cap", 8);
    ModuleConfigs.migrateCalamityScale(config);
    assertEquals(8, config.getInt("events.meteor.crater-radius"));
    assertEquals(6, config.getInt("events.rift.length-min"), "an owner's own value stays");
    assertEquals(24, config.getInt("events.mob-cap"), "an old server walks through both scale steps");
    config.set("events.meteor.crater-radius", 4);
    ModuleConfigs.migrateCalamityScale(config);
    assertEquals(4, config.getInt("events.meteor.crater-radius"), "runs once");
  }

  @Test void scaleVersionThreeServerGetsOnlyTheMobStep() {
    var config = new YamlConfiguration();
    config.set("events.scale-version", 3);
    config.set("events.mob-cap", 16);
    config.set("events.meteor.raiders-min", 8);
    config.set("events.meteor.raiders-max", 15);
    ModuleConfigs.migrateCalamityScale(config);
    assertEquals(24, config.getInt("events.mob-cap"));
    assertEquals(14, config.getInt("events.meteor.raiders-min"));
    assertEquals(15, config.getInt("events.meteor.raiders-max"), "an owner's own value stays");
    assertEquals(6, config.getInt("events.scale-version"));
  }

  @Test void raidDelayDefaultBecomesAFewSecondsButOwnValueStays() {
    var old = new YamlConfiguration();
    old.set("events.scale-version", 4);
    old.set("events.meteor.raid-delay-seconds", 90);
    ModuleConfigs.migrateCalamityScale(old);
    assertEquals(5, old.getInt("events.meteor.raid-delay-seconds"));
    var own = new YamlConfiguration();
    own.set("events.scale-version", 4);
    own.set("events.meteor.raid-delay-seconds", 120);
    ModuleConfigs.migrateCalamityScale(own);
    assertEquals(120, own.getInt("events.meteor.raid-delay-seconds"), "an owner's own value stays");
    var ancient = new YamlConfiguration();
    ancient.set("events.meteor.raid-delay-seconds", 300);
    ModuleConfigs.migrateCalamityScale(ancient);
    assertEquals(5, ancient.getInt("events.meteor.raid-delay-seconds"), "an old server walks every step");
  }

  @Test void riftLengthDefaultsGrowButOwnValuesStay() {
    var old = new YamlConfiguration();
    old.set("events.scale-version", 5);
    old.set("events.rift.length-min", 18);
    old.set("events.rift.length-max", 30);
    old.set("events.mega.rift.length-min", 40);
    old.set("events.mega.rift.length-max", 56);
    ModuleConfigs.migrateCalamityScale(old);
    assertEquals(24, old.getInt("events.rift.length-min"));
    assertEquals(30, old.getInt("events.rift.length-max"), "an owner's own value stays");
    assertEquals(54, old.getInt("events.mega.rift.length-min"));
    assertEquals(72, old.getInt("events.mega.rift.length-max"));
    assertEquals(6, old.getInt("events.scale-version"));
  }
}
