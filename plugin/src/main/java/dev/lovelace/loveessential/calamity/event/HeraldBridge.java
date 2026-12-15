package dev.lovelace.loveessential.calamity.event;

import java.lang.reflect.Method;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/**
 * 2026-12-15 (owner): announcements of mega events go through the LoveTweaks herald, like those of LoveShop, instead of the
 * "Сервер »" prefix. LoveTweaks has no service, so {@code LoveTweaks#getHeraldManager()} and {@code HeraldManager#announce(Component)}
 * are called by reflection; without them (no plugin, an older build) the same prefix is put in front locally.
 *
 * <p>Main thread only: the herald broadcasts through Bukkit.
 */
final class HeraldBridge {
  /** Same look as the herald prefix of LoveTweaks ({@code herald.gui.messages.prefix}). */
  private static final Component FALLBACK_PREFIX =
      MiniMessage.miniMessage().deserialize("<dark_gray>»</dark_gray> <gold>Глашатай</gold> <dark_gray>»</dark_gray> ");

  private HeraldBridge() {}

  static void announce(Logger log, Component body) {
    if (body == null) return;
    Plugin tweaks = Bukkit.getPluginManager().getPlugin("LoveTweaks");
    if (tweaks != null && tweaks.isEnabled()) {
      try {
        Object herald = tweaks.getClass().getMethod("getHeraldManager").invoke(tweaks);
        if (herald != null) {
          Method announce = herald.getClass().getMethod("announce", Component.class);
          announce.invoke(herald, body);
          return;
        }
      } catch (NoSuchMethodException ignored) {
        // An older LoveTweaks without HeraldManager#announce: the local prefix below.
      } catch (ReflectiveOperationException | RuntimeException e) {
        log.fine("herald announce failed, using the local prefix: " + e.getMessage());
      }
    }
    Bukkit.broadcast(FALLBACK_PREFIX.append(body));
  }
}
