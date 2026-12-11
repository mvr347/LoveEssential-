package dev.lovelace.loveessential.calamity.event;

import dev.lovelace.loveessential.calamity.event.EventState.Snap;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;

/**
 * Every block an event changes, with its original. The original is taken once ({@code putIfAbsent}),
 * so grass that became dirt and then stone still goes back to grass. Nothing here loads a chunk: a
 * block in an unloaded chunk stays pending and is restored when the chunk comes back.
 *
 * <p>Main thread only.
 */
public final class BlockLedger {
  private record Planned(Snap snap, BlockData data) {}

  private final Map<String, Snap> snaps = new LinkedHashMap<>();
  private final List<Planned> planned = new ArrayList<>();

  public Collection<Snap> snaps() {
    return snaps.values();
  }

  public boolean has(Block b) {
    return snaps.containsKey(key(b));
  }

  public boolean has(String world, int x, int y, int z) {
    return snaps.containsKey(world + ":" + x + ":" + y + ":" + z);
  }

  public int size() {
    return snaps.size();
  }

  private static String key(Block b) {
    return b.getWorld().getName() + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ();
  }

  /** Remembers the original and what will be placed, without touching the world yet. */
  public void plan(Block b, BlockData placed) {
    var snap =
        snaps.computeIfAbsent(
            key(b),
            k -> {
              var s = new Snap();
              s.world = b.getWorld().getName();
              s.x = b.getX();
              s.y = b.getY();
              s.z = b.getZ();
              s.original = b.getBlockData().getAsString();
              return s;
            });
    String text = placed.getAsString();
    if (!snap.owned.contains(text)) snap.owned.add(text);
    planned.add(new Planned(snap, placed));
  }

  /** Puts every planned block into the world; call only after the plan has been saved. */
  public void applyPlanned() {
    for (Planned p : planned) {
      var world = Bukkit.getWorld(p.snap.world);
      if (world == null || !world.isChunkLoaded(p.snap.x >> 4, p.snap.z >> 4)) continue;
      Block b = world.getBlockAt(p.snap.x, p.snap.y, p.snap.z);
      // A block changed by somebody since the plan was made (a player built there) is left alone.
      String now = b.getBlockData().getAsString();
      if (now.equals(p.snap.original) || p.snap.owned.contains(now)) b.setBlockData(p.data, false);
    }
    planned.clear();
  }

  /** Marks a block as holding an ItemsAdder block placed by the event. */
  public void markCustom(Block b) {
    var snap = snaps.get(key(b));
    if (snap != null) snap.custom = true;
  }

  /** Planned blocks are dropped (the event was aborted before they were placed). */
  public void discardPlanned() {
    planned.clear();
  }

  public List<Snap> restoreAll() {
    var all = new ArrayList<>(snaps.values());
    snaps.clear();
    planned.clear();
    return restore(all);
  }

  /**
   * Gives each block its original back unless a player has put something of their own there: it is
   * ours when it is still a state we placed, or air, liquid or fire (holes and what flowed into them).
   * Returns the snaps that could not be restored because their chunk is not loaded.
   */
  public static List<Snap> restore(Collection<Snap> all) {
    var pending = new ArrayList<Snap>();
    var list = new ArrayList<>(all);
    Collections.reverse(list);
    for (Snap s : list) {
      var world = Bukkit.getWorld(s.world);
      if (world == null) continue;
      if (!world.isChunkLoaded(s.x >> 4, s.z >> 4)) {
        pending.add(s);
        continue;
      }
      Block b = world.getBlockAt(s.x, s.y, s.z);
      if (!ours(b, s)) continue;
      if (s.custom) CustomBlocks.remove(b);
      try {
        b.setBlockData(Bukkit.createBlockData(s.original), false);
      } catch (IllegalArgumentException broken) {
        // An unreadable original cannot be restored; the block stays as it is.
      }
    }
    return pending;
  }

  static boolean ours(Block b, Snap s) {
    Material m = b.getType();
    return m.isAir()
        || m == Material.WATER
        || m == Material.LAVA
        || m == Material.FIRE
        || m == Material.SOUL_FIRE
        || s.custom
        || s.owned.contains(b.getBlockData().getAsString());
  }
}
