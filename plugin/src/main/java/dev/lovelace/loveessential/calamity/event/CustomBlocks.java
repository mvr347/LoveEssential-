package dev.lovelace.loveessential.calamity.event;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;

/**
 * Optional ItemsAdder blocks (hot core, cooled core, rift floor and seal) through reflection: the
 * plugin has no compile dependency on ItemsAdder, and an empty id or any failure means the vanilla
 * block stays. Written against the documented {@code CustomBlock#place(String, Location)} and
 * {@code CustomBlock#remove(Location)}; UNVERIFIED on a live server (see docs/METEORS_RIFTS.md).
 */
final class CustomBlocks {
  private CustomBlocks() {}

  static boolean available() {
    return Bukkit.getPluginManager().isPluginEnabled("ItemsAdder");
  }

  /** Places custom block {@code id} at {@code at}; false (nothing changed) when it cannot. */
  static boolean place(String id, Location at) {
    if (id == null || id.isBlank() || !available()) return false;
    try {
      var type = Class.forName("dev.lone.itemsadder.api.CustomBlock");
      Object placed = type.getMethod("place", String.class, Location.class).invoke(null, id, at);
      return placed != null;
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      return false;
    }
  }

  /** Removes a custom block standing at {@code at}; harmless for a vanilla block. */
  static void remove(Block at) {
    if (!available()) return;
    try {
      var type = Class.forName("dev.lone.itemsadder.api.CustomBlock");
      Object custom = type.getMethod("byAlreadyPlaced", Block.class).invoke(null, at);
      if (custom != null) type.getMethod("remove").invoke(custom);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      // Not an ItemsAdder block, or the API differs: the vanilla restore handles the block.
    }
  }
}
