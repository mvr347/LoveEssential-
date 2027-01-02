package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NpcPoseTest {
  @Test
  void strawBedLies() {
    assertEquals(NpcPose.Kind.LIE, NpcPose.forBlock("STRAW_BED"));
  }

  @Test
  void everyCushionColourSits() {
    for (String colour : new String[] {"RED", "LIGHT_BLUE", "LIGHT_GRAY", "BLACK"})
      assertEquals(NpcPose.Kind.SIT, NpcPose.forBlock(colour + "_CUSHION"));
  }

  @Test
  void onlyStandingAndAutoAdaptToTheBlock() {
    for (String pose : new String[] {null, "", "STANDING", "stand", "AUTO"}) org.junit.jupiter.api.Assertions.assertTrue(NpcPose.adapts(pose));
    for (String pose : new String[] {"SITTING", "sit", "SLEEPING", "SNEAKING"}) org.junit.jupiter.api.Assertions.assertFalse(NpcPose.adapts(pose));
  }

  @Test
  void otherBlocksStand() {
    assertEquals(NpcPose.Kind.STAND, NpcPose.forBlock("RED_BED"));
    assertEquals(NpcPose.Kind.STAND, NpcPose.forBlock("HAY_BLOCK"));
    assertEquals(NpcPose.Kind.STAND, NpcPose.forBlock("AIR"));
    assertEquals(NpcPose.Kind.STAND, NpcPose.forBlock(null));
  }
}
