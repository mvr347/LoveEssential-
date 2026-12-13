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
    assertEquals(16, config.getInt("events.mob-cap"));
    config.set("events.meteor.crater-radius", 4);
    ModuleConfigs.migrateCalamityScale(config);
    assertEquals(4, config.getInt("events.meteor.crater-radius"), "runs once");
  }
}
