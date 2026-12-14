package dev.lovelace.loveessential.calamity.event;

import static org.junit.jupiter.api.Assertions.*;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class EventSettingsTest {
  private static YamlConfiguration with(String path, Object value) {
    var y = new YamlConfiguration();
    y.set("events." + path, value);
    return y;
  }

  @Test
  void bundledDefaultsAreValid() throws Exception {
    var y = new YamlConfiguration();
    try (var in = getClass().getResourceAsStream("/modules/calamities/calamities.yml")) {
      y.loadFromString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }
    assertDoesNotThrow(() -> EventSettings.validate(y));
  }

  @Test
  void ownerLimitsAreEnforced() {
    for (var bad :
        java.util.Map.<String, Object>ofEntries(
            java.util.Map.entry("check-interval-ticks", 5),
            java.util.Map.entry("effect-radius", 100),
            java.util.Map.entry("meteor.max-active", 3),
            java.util.Map.entry("meteor.crater-radius", 11),
            java.util.Map.entry("rift.scorch-radius", 30),
            java.util.Map.entry("rift.core-hits", 40),
            java.util.Map.entry("rift.guards", 9),
            java.util.Map.entry("meteor.cool-wet-fraction", 0.9),
            java.util.Map.entry("rift.wave-size-max", 30),
            java.util.Map.entry("meteor.raiders-max", 40),
            java.util.Map.entry("mob-cap", 40),
            java.util.Map.entry("meteor.cool-seconds", 90),
            java.util.Map.entry("quiet-announce-max-seconds", 600))
            .entrySet())
      assertThrows(IllegalArgumentException.class, () -> EventSettings.validate(with(bad.getKey(), bad.getValue())), bad.getKey());
  }

  @Test
  void settingsClampEvenIfValidationWereSkipped() {
    var y = new YamlConfiguration();
    y.set("check-interval-ticks", 1);
    y.set("meteor.max-active", 9);
    var s = new EventSettings(y);
    assertEquals(20, s.checkTicks);
    assertEquals(2, s.maxMeteors);
  }
}
