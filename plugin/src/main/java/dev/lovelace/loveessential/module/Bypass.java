package dev.lovelace.loveessential.module;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * {@code /lea bypass}: an administrator's switch that lifts the limits LoveEssential puts on a player (counts, cooldowns, prices,
 * warm-ups, opening of waystones, definition counts, message and report cooldowns). It is NOT a switch for safety: combat, authentication, territory and server-stability budgets
 * (display entities, pathfinding nodes) stay as they are. The switch is saved in the player's profile, so it survives a relog
 * and a restart until the player switches it off.
 */
public final class Bypass implements Listener {
  public static final String PERMISSION = "loveessential.bypass";

  static final String KEY = "loveessential.bypass";

  private static final Set<UUID> ACTIVE = ConcurrentHashMap.newKeySet();
  /** Players whose saved switch is still being read; a toggle or a quit in that window wins over the late answer. */
  private static final Set<UUID> LOADING = ConcurrentHashMap.newKeySet();

  private static volatile BiConsumer<UUID, String> saver = (id, value) -> {};

  private final Function<UUID, CompletableFuture<Optional<String>>> loader;

  /** Without storage: the switch then lasts only until the player leaves (unit tests). */
  public Bypass() {
    this.loader = id -> CompletableFuture.completedFuture(Optional.empty());
  }

  public Bypass(Function<UUID, CompletableFuture<Optional<String>>> loader, BiConsumer<UUID, String> saver) {
    this.loader = loader;
    Bypass.saver = saver;
  }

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
    UUID id = p.getUniqueId();
    LOADING.remove(id);
    boolean on = !ACTIVE.remove(id);
    if (on) ACTIVE.add(id);
    saver.accept(id, on ? "on" : "off");
    return on;
  }

  /** Drops every switch; called when the plugin shuts down so a reload never inherits one. */
  public static void clear() {
    ACTIVE.clear();
    LOADING.clear();
    saver = (id, value) -> {};
  }

  /** Reads the saved switch of a player who is (now) online. Safe to call from the server thread. */
  public void restore(Player p) {
    UUID id = p.getUniqueId();
    LOADING.add(id);
    loader
        .apply(id)
        .thenAccept(
            saved -> {
              if (LOADING.remove(id) && "on".equals(saved.orElse(null))) ACTIVE.add(id);
            });
  }

  @EventHandler
  public void join(PlayerJoinEvent e) {
    restore(e.getPlayer());
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    LOADING.remove(e.getPlayer().getUniqueId());
    ACTIVE.remove(e.getPlayer().getUniqueId());
  }
}
