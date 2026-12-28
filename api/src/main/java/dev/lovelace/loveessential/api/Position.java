package dev.lovelace.loveessential.api;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;

/** Immutable world reference; resolve only on the server thread. */
public record Position(UUID world, double x, double y, double z, float yaw, float pitch) {
  /** Stored world ids that the server now knows under another one. */
  private static final Map<UUID, UUID> MOVED = new ConcurrentHashMap<>();

  /** From now on every position saved with {@code stored} points to {@code current}. */
  public static void moved(UUID stored, UUID current) {
    if (!stored.equals(current)) MOVED.put(stored, current);
  }

  public Position {
    if (world == null
        || !Double.isFinite(x)
        || !Double.isFinite(y)
        || !Double.isFinite(z)
        || !Float.isFinite(yaw)
        || !Float.isFinite(pitch)
        || Math.abs(x) > 30_000_000
        || Math.abs(z) > 30_000_000) throw new IllegalArgumentException("invalid-position");
    world = MOVED.getOrDefault(world, world);
  }

  public static Position of(Location l) {
    return new Position(
        l.getWorld().getUID(), l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch());
  }

  public Location location() {
    var w = Bukkit.getWorld(world);
    if (w == null) throw new IllegalStateException("world-unavailable");
    return new Location(w, x, y, z, yaw, pitch);
  }
}
