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

  @Test
  void oldAstrologerBlockOfALiveFileStillCountsAndTheNewBlockWins() {
    var old = new YamlConfiguration();
    old.set("astrologer.valid-hours", 3);
    old.set("astrologer.zone-grid", 90);
    // Bundled defaults supply the new block, but must not hide what the owner wrote under the old name.
    var bundled = new YamlConfiguration();
    bundled.set("meteorologist.valid-hours", 6);
    bundled.set("meteorologist.games-hours", 24);
    old.setDefaults(bundled);
    var s = new EventSettings(old);
    assertEquals(3.0, s.dm("valid-hours", 6), "the owner's old value is read");
    assertEquals(90, s.im("zone-grid", 150));
    assertEquals(1.0, s.dm("games-hours", 1), "a key absent from the file falls back to the code value (the same as the shipped one)");
    assertEquals(7.0, s.dm("never-written", 7));

    var fresh = new YamlConfiguration();
    fresh.set("meteorologist.valid-hours", 8);
    fresh.set("astrologer.valid-hours", 3);
    assertEquals(8.0, new EventSettings(fresh).dm("valid-hours", 6), "when both are written the new block wins");
  }

  @Test
  void meteorologistGameSettingsAreRangeChecked() {
    for (var bad : java.util.Map.of(
            "meteorologist.games-hours", 0,
            "meteorologist.telescope.friction", 0.99,
            "meteorologist.stars.count", 20,
            "meteorologist.points.limit-ticks", 5)
        .entrySet())
      assertThrows(IllegalArgumentException.class, () -> EventSettings.validate(with(bad.getKey(), bad.getValue())), bad.getKey());
  }
}
