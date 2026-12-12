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
        java.util.Map.<String, Object>of(
            "check-interval-ticks", 5,
            "effect-radius", 100,
            "meteor.max-active", 3,
            "meteor.crater-radius", 11,
            "rift.degrade-radius", 7,
            "rift.wave-size-max", 30,
            "meteor.raiders-max", 40,
            "mob-cap", 40,
            "rift.seal-seconds", 60,
            "quiet-announce-max-seconds", 600)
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
