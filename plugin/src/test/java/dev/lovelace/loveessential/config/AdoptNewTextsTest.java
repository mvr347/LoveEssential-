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

  @Test
  void textNamingTheOldAliasFollowsTheRename() {
    var shipped = new org.bukkit.configuration.file.YamlConfiguration();
    shipped.set("messages.help", "/lea help");
    shipped.set("messages.list", java.util.List.of("/lea msg", "/leave stays"));
    shipped.set("messages.edited", "/lea tab");
    var installed = new org.bukkit.configuration.file.YamlConfiguration();
    installed.set("messages.help", "/le help");
    installed.set("messages.list", java.util.List.of("/le msg", "/leave stays"));
    installed.set("messages.edited", "my /le tab");

    ModuleConfigs.renameOldAlias(installed, shipped, "messages.");

    org.junit.jupiter.api.Assertions.assertEquals("/lea help", installed.getString("messages.help"));
    org.junit.jupiter.api.Assertions.assertEquals(shipped.getStringList("messages.list"), installed.getStringList("messages.list"));
    org.junit.jupiter.api.Assertions.assertEquals("my /le tab", installed.getString("messages.edited"));
  }

  @Test
  void onlyCatalogEntriesNewInThisVersionAreAdded() throws Exception {
    var previous = yaml("catalog:\n  old: {name: a}\n  deleted: {name: b}\n");
    var shipped = yaml("catalog:\n  old: {name: a}\n  deleted: {name: b}\n  fresh: {name: c, trigger: {type: counter}}\n");
    var installed = yaml("catalog:\n  old: {name: mine}\n");

    ModuleConfigs.addNewCatalogEntries(installed, previous, shipped);

    assertEquals("mine", installed.getString("catalog.old.name"));
    assertEquals("counter", installed.getString("catalog.fresh.trigger.type"));
    assertEquals(false, installed.contains("catalog.deleted"));

    ModuleConfigs.addNewCatalogEntries(installed, new YamlConfiguration(), yaml("catalog:\n  other: {name: d}\n"));
    assertEquals(false, installed.contains("catalog.other"));
  }

  @Test
  void theAchievementsThatNeverArrivedAreRestoredOnce() throws Exception {
    var shipped = yaml("catalog:\n  meteor_1: {name: m}\n  old: {name: o}\n");
    var installed = yaml("catalog:\n  mine: {name: x}\n");
    ModuleConfigs.restoreMissedAchievements(installed, shipped);
    assertEquals("m", installed.getString("catalog.meteor_1.name"));
    assertEquals(false, installed.contains("catalog.old"));

    installed.set("catalog.meteor_1", null);
    ModuleConfigs.restoreMissedAchievements(installed, shipped);
    assertEquals(false, installed.contains("catalog.meteor_1"), "a later deletion stays deleted");
  }
}
