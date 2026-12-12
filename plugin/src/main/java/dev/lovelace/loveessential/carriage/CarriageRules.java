package dev.lovelace.loveessential.carriage;

import dev.lovelace.lovecore.api.economy.Denomination;
import dev.lovelace.lovecore.api.economy.MoneyParser;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/** The carriage rules that need no server: ids, names, prices, fares and money splitting. */
public final class CarriageRules {
  public static final int MAX_NAME = 40;
  public static final int MAX_DESCRIPTION = 80;
  /** Longest travel time an owner may set: the ride is a wait, not a trip, and a long one would look like a hang. */
  public static final int MAX_SECONDS = 120;
  public static final long MAX_PRICE = 1_000_000_000L;
  private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

  private CarriageRules() {}

  public static boolean validId(String id) {
    return id != null && ID.matcher(id).matches();
  }

  /** A route name from command words: single spaces, no angle brackets (the text is shown through MiniMessage values). */
  public static String cleanName(String[] words) {
    String name = String.join(" ", words).replaceAll("\\s+", " ").trim();
    if (name.isEmpty() || name.length() > MAX_NAME || name.contains("<") || name.contains(">"))
      throw new IllegalArgumentException("carriage.bad-name");
    return name;
  }

  /**
   * A price written as in the other Love* configs ({@code 15i}, {@code 1g 50c}, {@code 250}). A number alone is copper units.
   * Anything unreadable or out of range is {@code carriage.bad-price}; a parser message must never reach a player as a key.
   */
  public static long parsePrice(String text, List<Denomination> denominations) {
    try {
      long value = MoneyParser.parse(text, denominations);
      if (value < 0 || value > MAX_PRICE) throw new IllegalArgumentException("carriage.bad-price");
      return value;
    } catch (IllegalArgumentException | ArithmeticException unreadable) {
      throw new IllegalArgumentException("carriage.bad-price");
    }
  }

  /** What a ride or a purchase costs this player: nothing under {@code /lea bypass}. */
  public static long fare(boolean bypassing, long price) {
    return bypassing ? 0 : Math.max(0, price);
  }

  /**
   * The price after the playstyle discount: {@code percents[level]} off for a player on that step of the playstyle scale
   * (0 = aggressive ... 6 = kind). A level outside the list, a negative value or a list shorter than the scale means no discount
   * for that step; the discount is capped at 90% so a typo in the config can never make a ride free.
   */
  public static long discounted(long price, int level, List<Integer> percents) {
    if (price <= 0 || percents == null || level < 0 || level >= percents.size()) return Math.max(0, price);
    int percent = Math.max(0, Math.min(90, percents.get(level) == null ? 0 : percents.get(level)));
    return price - price * percent / 100;
  }

  /** Whether the cooldown still holds; bypass lifts it. */
  public static boolean cooling(boolean bypassing, long now, long until) {
    return !bypassing && until > now;
  }

  /** One denomination in a split amount. */
  public record Part(String coin, long count) {}

  /** Splits an amount into denominations from the largest down; the coin is the short id (for example {@code iron_coin}). */
  public static List<Part> split(long amount, List<Denomination> denominations) {
    var coins = new ArrayList<>(denominations == null || denominations.isEmpty() ? MoneyParser.STANDARD : denominations);
    coins.sort((a, b) -> Long.compare(b.value(), a.value()));
    var out = new ArrayList<Part>();
    long rest = Math.max(0, amount);
    for (var coin : coins) {
      long count = rest / coin.value();
      if (count > 0) {
        String id = coin.itemId();
        out.add(new Part(id.substring(id.indexOf(':') + 1), count));
        rest -= count * coin.value();
      }
    }
    return out;
  }

  /**
   * Whether the item would fit into the storage slots of this inventory (hotbar and main grid; armor and off hand never take a
   * product). Tried on a copy, so nothing changes. The check is only a refusal before charging: change from a charge can still
   * take the free slot, which the purchase flow handles after the charge.
   */
  public static boolean fits(Inventory inventory, ItemStack item) {
    var copy = Bukkit.createInventory(null, 36);
    var storage = inventory.getStorageContents();
    for (int i = 0; i < 36 && i < storage.length; i++) copy.setItem(i, storage[i] == null ? null : storage[i].clone());
    return copy.addItem(item.clone()).isEmpty();
  }
}
