package dev.lovelace.loveessential.npc;

import java.util.ArrayList;
import java.util.List;

/**
 * Several daily windows in which an NPC shows up (2026-12-14: "stands always, or only at some times"). Written in game-clock hours as
 * {@code 6-12,18-22} (6 is sunrise, 0-24, a window may wrap midnight); the existing single-window {@code enabled-hours} stays as it is.
 * An empty value means "no windows": the NPC is not limited.
 */
public final class NpcWindows {
  public static final int MAX = 6;

  private NpcWindows() {}

  /** One window in world ticks: {@code from} to {@code to} inclusive, and it wraps midnight when {@code from > to}. */
  public record Window(int from, int to) {
    boolean contains(long time) {
      return from <= to ? time >= from && time <= to : time >= from || time <= to;
    }
  }

  static int toTick(int hour) {
    return Math.floorMod(hour - 6, 24) * 1000;
  }

  /** Reads {@code text}; any unreadable, equal-ended or too many windows reject the whole value (never "some of it"). */
  public static List<Window> parse(String text) {
    var out = new ArrayList<Window>();
    if (text == null || text.isBlank()) return out;
    for (String part : text.split(",")) {
      var ends = part.trim().split("-");
      if (ends.length != 2) throw new IllegalArgumentException("bad window: " + part);
      int from, to;
      try {
        from = Integer.parseInt(ends[0].trim());
        to = Integer.parseInt(ends[1].trim());
      } catch (NumberFormatException bad) {
        throw new IllegalArgumentException("bad window: " + part);
      }
      if (from < 0 || from > 24 || to < 0 || to > 24 || from == to) throw new IllegalArgumentException("bad window: " + part);
      int end = toTick(to) - 1;
      out.add(new Window(toTick(from), end < 0 ? 23_999 : end));
    }
    if (out.size() > MAX) throw new IllegalArgumentException("too many windows");
    return out;
  }

  public static boolean valid(String text) {
    try {
      parse(text);
      return true;
    } catch (IllegalArgumentException bad) {
      return false;
    }
  }

  /** True when there are no windows, or the world time falls into one of them. */
  public static boolean active(List<Window> windows, long worldTime) {
    if (windows.isEmpty()) return true;
    long time = Math.floorMod(worldTime, 24_000L);
    for (var w : windows) if (w.contains(time)) return true;
    return false;
  }
}
