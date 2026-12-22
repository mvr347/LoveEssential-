package dev.lovelace.loveessential.world;

import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.Bypass;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.EndPortalFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.inventory.EquipmentSlot;

/**
 * Owner, 2026-12-22: nether and end portals must blow up instead of forming. The blast hurts but breaks no terrain; only
 * the portal's own frame burns out. An administrator with the bypass on may still build portals.
 */
public final class PortalBlast implements Listener {
  private final LoveEssentialPlugin plugin;
  private final Lang lang;

  public PortalBlast(LoveEssentialPlugin plugin, Lang lang) {
    this.plugin = plugin;
    this.lang = lang;
  }

  private boolean active() {
    return plugin.module("worlds") && plugin.getConfig().getBoolean("worlds.portal-explosion.enabled", true);
  }

  private float power() {
    return (float) Math.clamp(plugin.getConfig().getDouble("worlds.portal-explosion.power", 4), 0, 8);
  }

  @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
  public void nether(PortalCreateEvent e) {
    // FIRE is a player (or flint, lava, a fire charge) lighting a frame; portals the server pairs on the other side stay.
    if (!active() || e.getReason() != PortalCreateEvent.CreateReason.FIRE || e.getBlocks().isEmpty()) return;
    Player player = e.getEntity() instanceof Player p ? p : null;
    if (Bypass.active(player)) return;
    e.setCancelled(true);
    double x = 0, y = 0, z = 0;
    for (var state : e.getBlocks()) {
      x += state.getX() + 0.5;
      y += state.getY() + 0.5;
      z += state.getZ() + 0.5;
    }
    int n = e.getBlocks().size();
    var at = new Location(e.getWorld(), x / n, y / n, z / n);
    var frame = e.getBlocks().stream().map(state -> state.getBlock()).filter(b -> b.getType() == Material.OBSIDIAN).toList();
    // Next tick: changing blocks and exploding from inside the portal event would re-enter the block update that raised it.
    plugin.getServer().getScheduler().runTask(plugin, () -> {
      frame.forEach(b -> b.setType(Material.AIR));
      blast(at, player);
    });
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void end(PlayerInteractEvent e) {
    if (!active() || e.getHand() == null || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
    var block = e.getClickedBlock();
    var item = e.getItem();
    if (block == null || item == null || item.getType() != Material.ENDER_EYE) return;
    if (e.useItemInHand() == org.bukkit.event.Event.Result.DENY || !isEmptyFrame(block)) return;
    List<Block> ring = completedRing(block);
    var player = e.getPlayer();
    if (ring.isEmpty() || Bypass.active(player)) return;
    e.setCancelled(true);
    if (player.getGameMode() != org.bukkit.GameMode.CREATIVE) {
      var hand = e.getHand() == EquipmentSlot.OFF_HAND ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND;
      var stack = player.getInventory().getItem(hand);
      stack.setAmount(stack.getAmount() - 1);
      player.getInventory().setItem(hand, stack);
    }
    var at = block.getLocation().add(0.5, 1, 0.5);
    plugin.getServer().getScheduler().runTask(plugin, () -> {
      ring.forEach(b -> {
        if (b.getType() == Material.END_PORTAL_FRAME) b.setType(Material.AIR);
      });
      blast(at, player);
    });
  }

  private void blast(Location at, Player player) {
    at.getWorld().createExplosion(at, power(), false, false);
    if (player != null && player.isOnline()) lang.send(player, "worlds.portal-blast");
  }

  private static boolean isEmptyFrame(Block block) {
    return block.getBlockData() instanceof EndPortalFrame frame && !frame.hasEye();
  }

  /** One frame of a ring: its place relative to the ring centre and the side it has to face. */
  record Slot(int dx, int dz, BlockFace facing) {}

  static List<Slot> ring() {
    var out = new ArrayList<Slot>(12);
    for (int i = -1; i <= 1; i++) {
      out.add(new Slot(i, -2, BlockFace.SOUTH));
      out.add(new Slot(i, 2, BlockFace.NORTH));
      out.add(new Slot(-2, i, BlockFace.EAST));
      out.add(new Slot(2, i, BlockFace.WEST));
    }
    return out;
  }

  /** The twelve frames of the ring this eye would complete, or nothing when some other frame is missing or empty. */
  private static List<Block> completedRing(Block clicked) {
    var facing = ((EndPortalFrame) clicked.getBlockData()).getFacing();
    for (Slot own : ring()) {
      if (own.facing() != facing) continue;
      Block centre = clicked.getRelative(-own.dx(), 0, -own.dz());
      var blocks = new ArrayList<Block>(12);
      for (Slot slot : ring()) {
        Block b = centre.getRelative(slot.dx(), 0, slot.dz());
        if (b.getType() != Material.END_PORTAL_FRAME
            || !(b.getBlockData() instanceof EndPortalFrame frame)
            || frame.getFacing() != slot.facing()
            || !frame.hasEye() && !b.equals(clicked)) break;
        blocks.add(b);
      }
      if (blocks.size() == 12) return blocks;
    }
    return List.of();
  }
}
