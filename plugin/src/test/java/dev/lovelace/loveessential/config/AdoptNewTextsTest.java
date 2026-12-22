package dev.lovelace.loveessential.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class AdoptNewTextsTest {

  private static YamlConfiguration yaml(String text) throws Exception {
    var y = new YamlConfiguration();
    y.loadFromString(text);
    return y;
  }

  @Test
  void onlyUntouchedTextsFollowThePlugin() throws Exception {
    var previous = yaml("messages:\n  a: old\n  b: old\n  n: 1\nother: old\n");
    var shipped = yaml("messages:\n  a: new\n  b: new\n  n: 2\nother: new\n");
    var installed = yaml("messages:\n  a: old\n  b: mine\n  n: 1\nother: old\n");

    ModuleConfigs.adoptNewTexts(installed, previous, shipped, "messages.");

    assertEquals("new", installed.getString("messages.a"));
    assertEquals("mine", installed.getString("messages.b"));
    assertEquals(1, installed.getInt("messages.n"));
    assertEquals("old", installed.getString("other"));
  }

  @Test
  void theFirstStartChangesNothing() throws Exception {
    var installed = yaml("messages:\n  a: old\n");
    ModuleConfigs.adoptNewTexts(installed, new YamlConfiguration(), yaml("messages:\n  a: new\n"), "");
    assertEquals("old", installed.getString("messages.a"));
  }
}
