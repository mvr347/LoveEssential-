package dev.lovelace.loveessential.calamity.event;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.loveessential.calamity.event.EventLoot.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class EventLootTest {
  @Test
  void parsesEntriesAndSkipsBrokenOnesWithoutThrowing() {
    var warnings = new ArrayList<String>();
    var table =
        EventLoot.parse(
            List.of(
                Map.of("kind", "gem", "id", "domain", "chance", 0.1),
                Map.of("kind", "item", "id", "DIAMOND", "min", 2, "max", 5),
                Map.of("kind", "item", "id", "NETHERITE_SWORD", "enchants", Map.of("Sharpness", 4)),
                Map.of("kind", "nonsense", "id", "x"),
                Map.of("kind", "item"),
                Map.of("kind", "xp", "min", 30, "chance", 0.5)),
            warnings::add);
    assertEquals(4, table.size());
    assertEquals(2, warnings.size(), "a typo skips one line, not the table");
    assertEquals(Kind.GEM, table.get(0).kind());
    assertEquals(4, table.get(2).enchants().get("sharpness"), "enchant names are lower-cased for the registry");
    assertEquals(Kind.XP, table.get(3).kind());
    assertTrue(EventLoot.parse(null, warnings::add).isEmpty());
  }

  @Test
  void chanceGrowsWithParticipantsAndNeverPassesOne() {
    var table = EventLoot.parse(List.of(Map.of("kind", "item", "id", "DIAMOND", "chance", 0.1, "per-participant", 0.2)), x -> {});
    int lone = 0, crowd = 0;
    var random = new Random(11);
    for (int i = 0; i < 2000; i++) {
      lone += EventLoot.roll(table, 1, 1, random).size();
      crowd += EventLoot.roll(table, 5, 1, random).size();
    }
    assertTrue(crowd > lone * 3, "four more participants multiply the chance: " + lone + " vs " + crowd);
    assertEquals(1, EventLoot.roll(table, 99, 5, random).size(), "a chance above one still pays exactly once");
  }

  @Test
  void amountStaysInRangeAndMultiplierRaisesChance() {
    var table = EventLoot.parse(List.of(Map.of("kind", "item", "id", "DIAMOND", "min", 2, "max", 5, "chance", 0.5)), x -> {});
    var random = new Random(5);
    int normal = 0, boosted = 0;
    for (int i = 0; i < 2000; i++) {
      for (var drop : EventLoot.roll(table, 1, 1, random)) {
        assertTrue(drop.amount() >= 2 && drop.amount() <= 5);
        normal++;
      }
      boosted += EventLoot.roll(table, 1, 1.6, random).size();
    }
    assertTrue(boosted > normal, "quiet events pay more often");
  }

  @Test
  void shippedTablesParseCompletely() throws Exception {
    var y = new org.bukkit.configuration.file.YamlConfiguration();
    try (var in = getClass().getResourceAsStream("/modules/calamities/calamities.yml")) {
      y.loadFromString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }
    for (String path : List.of("events.loot.meteor-extra", "events.loot.rift-extra")) {
      var raw = y.getMapList(path);
      var warnings = new ArrayList<String>();
      var table = EventLoot.parse(raw, warnings::add);
      assertTrue(warnings.isEmpty(), path + ": " + warnings);
      assertEquals(raw.size(), table.size(), path);
      assertTrue(table.stream().anyMatch(e -> e.kind() == Kind.GEM), path + " pays gems");
    }
  }
}
