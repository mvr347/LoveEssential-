package dev.lovelace.loveessential.npc;

import java.util.ArrayList;
import java.util.List;

/** Pure helpers for deleting route points in bulk (1-based numbers, like everything the player sees). */
public final class RouteEdit {
  private RouteEdit() {}

  /**
   * Removes the points named by {@code spec}: {@code 5} (one), {@code 5-20} (a range), {@code 5-} (from 5 to the end),
   * {@code -3} (the first three) or {@code all}. Throws {@link IllegalArgumentException} for text that is not one of those or a
   * number outside the list, so a typo never deletes the wrong points silently.
   */
  public static <T> List<T> remove(List<T> points, String spec) {
    String s = spec == null ? "" : spec.trim().toLowerCase(java.util.Locale.ROOT);
    if (s.equals("all") || s.equals("все")) return new ArrayList<>();
    int from;
    int to;
    try {
      if (s.startsWith("-")) {
        from = 1;
        to = Integer.parseInt(s.substring(1));
      } else if (s.endsWith("-")) {
        from = Integer.parseInt(s.substring(0, s.length() - 1));
        to = points.size();
      } else if (s.contains("-")) {
        String[] parts = s.split("-", 2);
        from = Integer.parseInt(parts[0]);
        to = Integer.parseInt(parts[1]);
      } else {
        from = Integer.parseInt(s);
        to = from;
      }
    } catch (NumberFormatException bad) {
      throw new IllegalArgumentException("validation.points");
    }
    if (from < 1 || to < from || to > points.size()) throw new IllegalArgumentException("validation.points");
    var result = new ArrayList<T>(points.size() - (to - from + 1));
    for (int i = 0; i < points.size(); i++) if (i + 1 < from || i + 1 > to) result.add(points.get(i));
    return result;
  }

  /** Keeps only the first {@code keep} points (the rest were added by mistake). */
  public static <T> List<T> keep(List<T> points, int keep) {
    if (keep < 0 || keep > points.size()) throw new IllegalArgumentException("validation.points");
    return new ArrayList<>(points.subList(0, keep));
  }
}
