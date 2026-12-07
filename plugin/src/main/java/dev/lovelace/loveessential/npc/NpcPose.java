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

  /** The behaviour for the block the NPC is placed in or on; {@code null} or an unknown name means standing. */
  public static Kind forBlock(String materialName) {
    if (materialName == null) return Kind.STAND;
    if (materialName.equals("STRAW_BED")) return Kind.LIE;
    if (materialName.endsWith("_CUSHION")) return Kind.SIT;
    return Kind.STAND;
  }
}
