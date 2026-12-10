package dev.lovelace.loveessential.module;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * {@code /lea bypass}: an administrator's switch that lifts the limits LoveEssential puts on a player (counts, cooldowns, prices,
 * warm-ups, opening of waystones, definition counts, message and report cooldowns). It is NOT a switch for safety: combat, authentication, territory and server-stability budgets
 * (display entities, pathfinding nodes) stay as they are. The state lives in memory only and ends with the session.
 */
public final class Bypass implements Listener {
  public static final String PERMISSION = "loveessential.bypass";

  private static final Set<UUID> ACTIVE = ConcurrentHashMap.newKeySet();

  /** Whether the player has switched the bypass on and may still use it (the permission is re-checked on every question). */
  public static boolean active(Player p) {
    return p != null && ACTIVE.contains(p.getUniqueId()) && p.hasPermission(PERMISSION);
  }

  /**
   * The same question for a saved record's actor (the player's UUID as text, or a non-player label such as "provider"). Resolves the
   * player through the online list, so an actor that is offline or not a player never bypasses anything.
   */
  public static boolean activeActor(String actor) {
    if (actor == null) return false;
    try {
      return active(org.bukkit.Bukkit.getPlayer(UUID.fromString(actor)));
    } catch (IllegalArgumentException notAPlayer) {
      return false;
    }
  }

  /** Flips the switch; returns the new state. Needs the permission. */
  public static boolean toggle(Player p) {
    if (!p.hasPermission(PERMISSION)) throw new IllegalArgumentException("errors.permission");
    if (ACTIVE.remove(p.getUniqueId())) return false;
    ACTIVE.add(p.getUniqueId());
    return true;
  }

  /** Drops every switch; called when the plugin shuts down so a reload never inherits one. */
  public static void clear() {
    ACTIVE.clear();
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    ACTIVE.remove(e.getPlayer().getUniqueId());
  }
}
