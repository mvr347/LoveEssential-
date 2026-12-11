package dev.lovelace.loveessential.carriage;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;

/**
 * Items of LoveTweaks, obtained through reflection as {@code StarterItems#preview} does for the teleport scroll: LoveEssential has
 * no compile-time dependency on LoveTweaks, and a missing or old LoveTweaks only makes these products unavailable.
 */
public final class TweaksItems {
  public static final String TELEPORT_SCROLL = "me.lovelace.loveTweaks.items.TeleportScroll";
  public static final String COORDINATE_SCROLL = "me.lovelace.loveTweaks.items.CoordinateTeleportScroll";

  private TweaksItems() {}

  /** A new item from the public static {@code create()} of the named LoveTweaks class. Main thread. */
  public static ItemStack create(String className) {
    var tweaks = Bukkit.getPluginManager().getPlugin("LoveTweaks");
    if (tweaks == null || !tweaks.isEnabled()) throw new IllegalArgumentException("carriage.shop-unavailable");
    try {
      var factory = Class.forName(className, true, tweaks.getClass().getClassLoader()).getMethod("create");
      Object value = factory.invoke(null);
      if (!(value instanceof ItemStack item) || item.getType().isAir()) throw new IllegalStateException();
      return item.clone();
    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
      throw new IllegalArgumentException("carriage.shop-unavailable", failure);
    }
  }
}
