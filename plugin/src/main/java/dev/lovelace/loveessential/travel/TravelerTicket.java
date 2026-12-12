package dev.lovelace.loveessential.travel;

import dev.lovelace.loveessential.gui.ItemsAdderItems;
import dev.lovelace.loveessential.lang.Lang;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The traveler's ticket: an item in the inventory that works as {@code /lea bypass} for waystone routes only (no price, no
 * warm-up, no cooldown, no route permission, closed destinations open). Recognition is by the persistent-data key alone: the
 * ticket may be made of an ItemsAdder item or plain paper, so the look never decides what the item is, and the check costs a
 * scan of one inventory with no reflection. Everything that touches the world stays on the main thread.
 */
public final class TravelerTicket {
  public static final String KEY = "traveler_ticket";

  private final JavaPlugin plugin;
  private final Lang lang;
  private final NamespacedKey key;

  public TravelerTicket(JavaPlugin plugin, Lang lang) {
    this.plugin = plugin;
    this.lang = lang;
    this.key = new NamespacedKey(plugin, KEY);
  }

  /** Whether a route is free for this player: a bypassing player or a ticket holder. Pure so the rule can be tested alone. */
  public static boolean freeTrip(boolean bypassing, boolean holdsTicket) {
    return bypassing || holdsTicket;
  }

  /**
   * Whether this trip spends a ticket. Bypass wins (an administrator never burns a ticket), and a ticket is only spent when the
   * server asked for it ({@code consume-per-trip}).
   */
  public static boolean spendsTicket(boolean bypassing, boolean holdsTicket, boolean consumePerTrip) {
    return !bypassing && holdsTicket && consumePerTrip;
  }

  public boolean consumePerTrip() {
    return plugin.getConfig().getBoolean("waystones.traveler-ticket.consume-per-trip", false);
  }

  public boolean isTicket(ItemStack item) {
    return item != null
        && !item.getType().isAir()
        && item.hasItemMeta()
        && item.getItemMeta().getPersistentDataContainer().has(key, PersistentDataType.BYTE);
  }

  /** Whether any inventory slot (storage, armor or off hand) holds a ticket. */
  public boolean holds(Player p) {
    return slot(p) >= 0;
  }

  private static final int NONE = -1;

  private int slot(Player p) {
    var contents = p.getInventory().getContents();
    for (int i = 0; i < contents.length; i++) if (isTicket(contents[i])) return i;
    return NONE;
  }

  /** Takes one ticket out of the inventory; false when there is none (it was dropped or traded away meanwhile). */
  public boolean consumeOne(Player p) {
    int slot = slot(p);
    if (slot == NONE) return false;
    var stack = p.getInventory().getItem(slot);
    if (stack.getAmount() <= 1) p.getInventory().setItem(slot, null);
    else stack.setAmount(stack.getAmount() - 1);
    return true;
  }

  /** Returns one ticket after a failed trip; what does not fit lies at the player's feet. */
  public void giveBack(Player p) {
    var leftover = p.getInventory().addItem(create(1));
    leftover.values().forEach(item -> p.getWorld().dropItemNaturally(p.getLocation(), item));
  }

  /** A new ticket. Main thread: the ItemsAdder lookup reads the live registry. Empty id in the config means plain paper. */
  public ItemStack create(int amount) {
    // A blank value kept from an older config.yml must not hide the default texture (Bukkit defaults fill only absent keys).
    String id = plugin.getConfig().getString("waystones.traveler-ticket.itemsadder-id", "");
    if (id == null || id.isBlank()) id = "voidcore:stranger_ticket";
    var item = ItemsAdderItems.find(id).orElseGet(() -> new ItemStack(Material.PAPER));
    item.setAmount(Math.max(1, Math.min(amount, item.getMaxStackSize())));
    var meta = item.getItemMeta();
    meta.displayName(lang.render("waystones.ticket-name").decoration(TextDecoration.ITALIC, false));
    List<Component> lore =
        lang.lines("waystones.ticket-lore").stream()
            .map(line -> lang.renderText(line, Map.of()).decoration(TextDecoration.ITALIC, false))
            .toList();
    meta.lore(lore);
    meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
    item.setItemMeta(meta);
    return item;
  }
}
