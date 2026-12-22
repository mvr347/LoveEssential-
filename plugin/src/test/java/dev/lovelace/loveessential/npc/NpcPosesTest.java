package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class NpcPosesTest {
  @Test
  void shortWordsMeanRealPoses() {
    assertEquals("SITTING", NpcPoses.canonical("sit"));
    assertEquals("SLEEPING", NpcPoses.canonical("LIE"));
    assertEquals("STANDING", NpcPoses.canonical(null));
  }

  @Test
  void everyChoiceIsAGameOrAutoPose() {
    for (String choice : NpcPoses.CHOICES)
      if (!choice.equals(NpcPose.AUTO)) assertDoesNotThrow(() -> org.bukkit.entity.Pose.valueOf(choice));
  }
}
