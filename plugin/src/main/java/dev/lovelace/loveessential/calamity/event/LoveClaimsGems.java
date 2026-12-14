package dev.lovelace.loveessential.calamity.event;

import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * Basic gems of LoveClaims through reflection: LoveEssential has no dependency on it, so every failure answers {@code null}
 * (no plugin, unknown gem id, not a basic gem) and the reward line is simply skipped.
 */
final class LoveClaimsGems {
  private LoveClaimsGems() {}

  private static boolean warned;

  static ItemStack basicGem(String gemId, int amount) {
    try {
      Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveClaims");
      if (plugin == null || !plugin.isEnabled()) return null;
      Class<?> api = Class.forName("me.lovelace.loveclaims.api.LoveClaimsAPI", true, plugin.getClass().getClassLoader());
      Object target = api.getMethod("getInstance").invoke(null);
      Object result = api.getMethod("createBasicGem", String.class, int.class).invoke(target, gemId, amount);
      return result instanceof ItemStack stack ? stack : null;
    } catch (ReflectiveOperationException | LinkageError e) {
      if (!warned) {
        warned = true;
        Bukkit.getLogger().log(Level.WARNING, "[LoveEssential] LoveClaims gem reward unavailable: " + e);
      }
      return null;
    }
  }
}
