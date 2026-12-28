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

  @Test
  void aPoseTheServerRejectsIsReportedNotThrown() {
    var rejecting =
        (org.bukkit.entity.LivingEntity)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {org.bukkit.entity.LivingEntity.class},
                (proxy, method, args) -> {
                  throw new IllegalStateException("Entity property 29 failed with status 5: invalid argument");
                });
    assertFalse(NpcPoses.apply(rejecting, org.bukkit.entity.Pose.USING_TONGUE, true));
  }
}
