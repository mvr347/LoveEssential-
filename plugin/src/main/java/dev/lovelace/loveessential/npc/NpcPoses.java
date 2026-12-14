package dev.lovelace.loveessential.npc;

import java.util.Locale;
import java.util.Set;

/** Poses a route point may hold (empty = keep the stance). */
public final class NpcPoses {
  private static final Set<String> NAMES = Set.of("STAND", "STANDING", "SIT", "SITTING", "LIE", "SLEEPING", "AUTO");

  private NpcPoses() {}

  public static boolean valid(String name) {
    return name != null && NAMES.contains(name.toUpperCase(Locale.ROOT));
  }
}
