package dev.lovelace.loveessential.npc;

/**
 * Decides what an NPC set to {@code pose: AUTO} does with the block it stands on. Pure (names only), so it needs no live server.
 * STRAW_BED and the sixteen *_CUSHION blocks are vanilla materials of 26.3.
 */
public final class NpcPose {
  public enum Kind {
    STAND,
    LIE,
    SIT
  }

  public static final String AUTO = "AUTO";

  private NpcPose() {}

  /**
   * True when the NPC's own pose leaves room to adapt to the block it stops on (the default standing pose and AUTO). An explicit
   * pose the admin chose (sitting, sleeping, sneaking...) is kept as it is.
   */
  static boolean adapts(String ownPose) {
    String pose = NpcPoses.canonical(ownPose);
    return pose.equals("STANDING") || pose.equals(AUTO);
  }

  /** The behaviour for the block the NPC is placed in or on; {@code null} or an unknown name means standing. */
  public static Kind forBlock(String materialName) {
    if (materialName == null) return Kind.STAND;
    if (materialName.equals("STRAW_BED")) return Kind.LIE;
    if (materialName.endsWith("_CUSHION")) return Kind.SIT;
    return Kind.STAND;
  }
}
