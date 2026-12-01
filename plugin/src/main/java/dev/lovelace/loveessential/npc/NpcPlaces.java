package dev.lovelace.loveessential.npc;

import dev.lovelace.loveessential.api.Position;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Several places for one NPC with a time of day for each (2026-11-30): "from 6 to 12 at the market, from 12 to 20 in
 * the tavern". Hours are the in-game clock (6 = sunrise = world tick 0, 12 = noon, 18 = sunset, 0 = midnight). Kept
 * in the NPC settings under {@link #KEY} as {@code from-to@world,x,y,z,yaw,pitch;...}, so it needs no schema change.
 */
public final class NpcPlaces {
  public static final String KEY = "places";
  public static final int MAX = 8;

  /** One place: active from {@code from} up to (not including) {@code to}, both in game hours 0..24. */
  public record Slot(int from, int to, Position at) {
    public Slot {
      if (from < 0 || from > 24 || to < 0 || to > 24) throw new IllegalArgumentException("npc.place-hours");
    }
  }

  private NpcPlaces() {}

  /** World tick (0..23999) at which a game hour starts: 6:00 is tick 0. */
  static int tick(int hour) {
    return Math.floorMod(hour - 6, 24) * 1000;
  }

  public static List<Slot> parse(String raw) {
    var out = new ArrayList<Slot>();
    if (raw == null || raw.isBlank()) return out;
    for (String part : raw.split(";")) {
      if (part.isBlank()) continue;
      String[] sides = part.split("@", 2);
      String[] hours = sides[0].split("-", 2);
      String[] pos = sides.length == 2 ? sides[1].split(",") : new String[0];
      if (hours.length != 2 || pos.length != 6) throw new IllegalArgumentException("npc.place-invalid");
      try {
        out.add(
            new Slot(
                Integer.parseInt(hours[0].strip()),
                Integer.parseInt(hours[1].strip()),
                new Position(
                    UUID.fromString(pos[0].strip()),
                    Double.parseDouble(pos[1]),
                    Double.parseDouble(pos[2]),
                    Double.parseDouble(pos[3]),
                    Float.parseFloat(pos[4]),
                    Float.parseFloat(pos[5]))));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("npc.place-invalid");
      }
    }
    if (out.size() > MAX) throw new IllegalArgumentException("npc.place-limit");
    return out;
  }

  public static String format(List<Slot> slots) {
    var sb = new StringBuilder();
    for (var s : slots) {
      if (sb.length() > 0) sb.append(';');
      sb.append(
          String.format(
              Locale.ROOT,
              "%d-%d@%s,%.2f,%.2f,%.2f,%.1f,%.1f",
              s.from(),
              s.to(),
              s.at().world(),
              s.at().x(),
              s.at().y(),
              s.at().z(),
              s.at().yaw(),
              s.at().pitch()));
    }
    return sb.toString();
  }

  public static boolean valid(String raw) {
    try {
      parse(raw);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** The slot that holds the world time, the first one wins when slots overlap; empty when none does. */
  public static Optional<Integer> active(List<Slot> slots, long worldTime) {
    int t = (int) Math.floorMod(worldTime, 24000L);
    for (int i = 0; i < slots.size(); i++) {
      int from = tick(slots.get(i).from());
      int to = tick(slots.get(i).to());
      // 0-24 (or 6-6 after the wrap) covers the whole day.
      boolean in = from == to || (from < to ? t >= from && t < to : t >= from || t < to);
      if (in) return Optional.of(i);
    }
    return Optional.empty();
  }
}
