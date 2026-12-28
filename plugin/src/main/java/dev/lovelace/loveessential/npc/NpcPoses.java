package dev.lovelace.loveessential.npc;

import java.util.Locale;
import java.util.Set;

/** Poses a route point may hold (empty = keep the stance). */
public final class NpcPoses {
  private static final Set<String> NAMES = Set.of("STAND", "STANDING", "SIT", "SITTING", "LIE", "SLEEPING", "AUTO");

  private NpcPoses() {}

  /** What the editor offers: the poses that actually draw on an NPC, plus AUTO. */
  public static final java.util.List<String> CHOICES =
      java.util.List.of(NpcPose.AUTO, "STANDING", "SITTING", "SLEEPING", "SNEAKING", "SWIMMING", "FALL_FLYING");

  /** The short words people type (sit, lie, stand, crouch) as the pose names the game knows; other names are upper-cased. */
  public static String canonical(String name) {
    if (name == null) return "STANDING";
    String upper = name.trim().toUpperCase(Locale.ROOT);
    return switch (upper) {
      case "SIT" -> "SITTING";
      case "LIE" -> "SLEEPING";
      case "STAND", "" -> "STANDING";
      case "CROUCH", "CROUCHING" -> "SNEAKING";
      default -> upper;
    };
  }

  /**
   * Sets a pose on a live NPC and reports whether the server took it. A mannequin only draws a few poses, and Soulshale
   * throws for the rest (and for any pose on a plain mob), where Paper ignores or rejects them.
   */
  static boolean apply(org.bukkit.entity.LivingEntity entity, org.bukkit.entity.Pose pose, boolean fixed) {
    try {
      entity.setPose(pose, fixed);
      return true;
    } catch (RuntimeException rejected) {
      return false;
    }
  }

  public static boolean valid(String name) {
    return name != null && NAMES.contains(name.toUpperCase(Locale.ROOT));
  }
}
