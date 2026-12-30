package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class NpcSkinsTest {
  private final Map<String, Object> pins =
      Map.of("Феодал", "Acesahn", "tag:loveshops_type=banker", "Barrelrider_97", "Охотник", "");

  @Test
  void matchesByNameIgnoringCase() {
    assertEquals(Optional.of("Acesahn"), NpcSkins.pinned(pins, " феодал ", Map.of()));
  }

  @Test
  void markWinsOverName() {
    assertEquals(
        Optional.of("Barrelrider_97"),
        NpcSkins.pinned(pins, "Феодал", Map.of("tag.loveshops_type", "banker")));
  }

  @Test
  void otherMarksAndNamesAreLeftAlone() {
    assertEquals(
        Optional.empty(),
        NpcSkins.pinned(pins, "Прохожий", Map.of("tag.loveshops_type", "caravaner")));
  }

  @Test
  void emptyValueSwitchesThePinOff() {
    assertEquals(Optional.empty(), NpcSkins.pinned(pins, "Охотник", Map.of()));
  }
}
