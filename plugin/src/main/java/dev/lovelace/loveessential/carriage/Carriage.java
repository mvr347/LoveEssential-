package dev.lovelace.loveessential.carriage;

import dev.lovelace.lovecore.api.economy.LoveEconomy;
import dev.lovelace.lovecore.api.economy.MoneyConfig;
import dev.lovelace.lovecore.api.revive.DownedOracle;
import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.MainThread;
import dev.lovelace.loveessential.api.LoveEssentialService;
import dev.lovelace.loveessential.api.NpcDefinition;
import dev.lovelace.loveessential.api.Position;
import dev.lovelace.loveessential.gui.ItemsAdderFonts;
import dev.lovelace.loveessential.gui.ItemsAdderItems;
import dev.lovelace.loveessential.gui.ListMenu;
import dev.lovelace.loveessential.gui.MenuStyle;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.Bypass;
import dev.lovelace.loveessential.module.TeleportPlatform;
import dev.lovelace.loveessential.npc.NpcService;
import dev.lovelace.loveessential.storage.SqliteStore;
import dev.lovelace.loveessential.travel.TravelerTicket;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;

/**
 * The carriage driver: an NPC that opens a menu with two tabs. "Маршруты" lists the routes the owner created by hand (a name, a
 * price and the owner's own position as the destination); "Лавка" sells the traveler's ticket and the two teleport scrolls of
 * LoveTweaks. A ride reuses the pieces of the waystone trip: a warm-up in which the player stands still, the module and world
 * access, the territory check, the charge right before the move, a refund when the move fails (kept in the database when the
 * player is gone) and a cooldown. Under {@code /lea bypass} a ride and a purchase are free and instant, because that switch lifts
 * prices and waits; the safety checks stay.
 */
public final class Carriage implements Listener, AutoCloseable {
  /** Same info-head texture as the commissioner and the other trade NPC menus (checked: 200 on textures.minecraft.net). */
  private static final String NPC_HEADER_TEXTURE = "badc048a7ce78f7dad72a07da27d85c0916881e5522eeed1e3daf217a38c1a";

  static final String ROUTE = "carriage-route", NPC = "carriage-npc", REFUND = "carriage-refund";
  private static final MiniMessage MINI = MiniMessage.miniMessage();

  /** A bound NPC (the document id is the NPC id). */
  public record Binding(String npc) {}

  /** Money owed to a player who was offline when a ride failed after the charge. */
  public record Refund(UUID player, long amount) {}

  /** The goods of the shop tab. */
  enum Product {
    TICKET("ticket", Material.PAPER),
    TELEPORT_SCROLL("teleport-scroll", Material.BOOK),
    COORDINATE_SCROLL("coordinate-scroll", Material.COMPASS);

    final String key;
    final Material icon;

    Product(String key, Material icon) {
      this.key = key;
      this.icon = icon;
    }
  }

  private enum Tab {
    ROUTES,
    SHOP
  }

  private static final class Ride {
    final Player player;
    final CarriageRoute route;
    final Location start;
    final long due;
    final long fare;
    LoveEconomy chargedBy;
    boolean loading, moving, settled;
    long loadingSince;

    Ride(Player p, CarriageRoute route, long fare, long due) {
      this.player = p;
      this.route = route;
      this.fare = fare;
      this.start = p.getLocation().clone();
      this.due = due;
    }
  }

  private final LoveEssentialPlugin plugin;
  private final MainThread main;
  private final SqliteStore store;
  private final Lang lang;
  private final LoveBridge love;
  private final NpcService npcs;
  private final TravelerTicket tickets;

  private final Map<String, SqliteStore.Document<CarriageRoute>> routes = new TreeMap<>();
  private final Map<String, SqliteStore.Document<Binding>> bound = new HashMap<>();
  private final Map<String, SqliteStore.Document<Refund>> refunds = new HashMap<>();
  private final Set<String> refunding = new HashSet<>();
  private final Map<UUID, Ride> rides = new HashMap<>();
  /** Cooldown ends and the last menu click per player; both are dropped when the player leaves. */
  private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();

  private final Map<UUID, Long> lastClick = new ConcurrentHashMap<>();
  private final Set<UUID> saving = new HashSet<>();
  /** Rides abandoned during the warm-up in a row, per player (main thread only); an arrival or leaving the server resets it. */
  private final Map<UUID, Integer> abandoned = new HashMap<>();
  private TeleportPlatform platform = TeleportPlatform.PAPER;
  private LoveEssentialService.Registration hook;
  private BukkitTask task;
  private long ticks;

  public Carriage(
      LoveEssentialPlugin plugin,
      MainThread main,
      SqliteStore store,
      Lang lang,
      LoveBridge love,
      NpcService npcs,
      TravelerTicket tickets) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.love = love;
    this.npcs = npcs;
    this.tickets = tickets;
  }

  // ---------------------------------------------------------------------------------------------------------------- setup

  public static void validate(org.bukkit.configuration.ConfigurationSection c) {
    bounded(c, "carriage.rides.warmup-seconds", 0, 60);
    bounded(c, "carriage.rides.cooldown-seconds", 0, 3600);
    bounded(c, "carriage.max-routes", 1, 500);
    bounded(c, "carriage.click-delay-ms", 0, 5000);
    var shop = c.getConfigurationSection("carriage.shop");
    if (shop != null)
      for (String key : shop.getKeys(false)) {
        try {
          CarriageRules.parsePrice(String.valueOf(shop.get(key)), dev.lovelace.lovecore.api.economy.MoneyParser.STANDARD);
        } catch (IllegalArgumentException bad) {
          throw new IllegalArgumentException("errors.config");
        }
      }
  }

  private static void bounded(org.bukkit.configuration.ConfigurationSection c, String path, int min, int max) {
    double value = c.getDouble(path, min);
    if (!Double.isFinite(value) || value < min || value > max) throw new IllegalArgumentException("errors.config");
  }

  /** Loads routes, bound NPCs and unpaid refunds; completes on the main thread. */
  public java.util.concurrent.CompletableFuture<Void> load() {
    return store
        .list(ROUTE, CarriageRoute.class)
        .thenCompose(
            saved ->
                store
                    .list(NPC, Binding.class)
                    .thenCompose(
                        bindings ->
                            store
                                .list(REFUND, Refund.class)
                                .thenCompose(
                                    owed ->
                                        main.call(
                                            () -> {
                                              routes.clear();
                                              bound.clear();
                                              refunds.clear();
                                              for (var d : saved) routes.put(d.id(), d);
                                              for (var d : bindings) bound.put(d.id(), d);
                                              for (var d : owed) refunds.put(d.id(), d);
                                              return null;
                                            }))));
  }

  public void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    hook = npcs.interaction("loveessential:carriage", 100, (p, n) -> interact(p, n));
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 5, 5);
    // NPCs bound before the role tag existed get it once the NPC service has loaded its definitions.
    Bukkit.getScheduler().runTaskLater(plugin, () -> {
      for (String id : List.copyOf(bound.keySet())) retag(id, true, "carriage");
    }, 100L);
  }

  @Override
  public void close() {
    if (hook != null) hook.close();
    if (task != null) task.cancel();
    org.bukkit.event.HandlerList.unregisterAll(this);
    for (var ride : List.copyOf(rides.values())) finish(ride, false);
    rides.clear();
  }

  /** Test and command helpers: whether a route exists and what it costs. */
  boolean hasRoute(String id) {
    return routes.containsKey(id);
  }

  long routePrice(String id) {
    var doc = routes.get(id);
    return doc == null ? -1 : doc.value().price();
  }

  boolean holdsTicket(Player p) {
    return tickets.holds(p);
  }

  boolean enabled() {
    return plugin.module("carriage");
  }

  /** Tests replace the platform: the mock server answers neither the async chunk load nor the async move. */
  void platform(TeleportPlatform value) {
    this.platform = value;
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    UUID id = e.getPlayer().getUniqueId();
    cooldowns.remove(id);
    lastClick.remove(id);
    saving.remove(id);
    var ride = rides.get(id);
    if (ride != null) finish(ride, false);
    // After finish(): leaving mid-warm-up is not a change of mind and must not feed the secret below.
    abandoned.remove(id);
  }

  // ------------------------------------------------------------------------------------------------------------------ npc

  private boolean interact(Player p, NpcDefinition n) {
    if (!bound.containsKey(n.id())) return false;
    safely(p, () -> open(p));
    return true;
  }

  /** Runs a player action; a refusal (an {@code IllegalArgumentException} with a language key) is shown to the player, not thrown into the click handler. */
  private void safely(Player p, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException failure) {
      lang.error(p, failure);
    }
  }

  /** Opens the menu on the routes tab. Anything that makes the module unusable for this player is an error, not a silent no-op. */
  public void open(Player p) {
    MainThread.require();
    ready(p);
    menu(p, Tab.ROUTES, 0);
  }

  // ------------------------------------------------------------------------------------------------------------------ menu

  private void menu(Player p, Tab tab, int page) {
    var controls =
        List.of(
            tabButton(p, Tab.ROUTES, tab, Material.COMPASS, "carriage.tab-routes", "carriage.tab-routes-lore"),
            tabButton(p, Tab.SHOP, tab, Material.EMERALD, "carriage.tab-shop", "carriage.tab-shop-lore"));
    var header =
        MenuStyle.head(
            NPC_HEADER_TEXTURE,
            lang.render("carriage.info-title"),
            lang.lines("carriage.info-lore").stream().map(l -> lang.renderText(l, Map.of())).toList());
    ListMenu.open(lang, p, "carriage.menu", controls, tab == Tab.ROUTES ? routeItems(p) : shopItems(p), page, null, header);
  }

  private ListMenu.Item tabButton(Player p, Tab self, Tab current, Material icon, String title, String lore) {
    boolean here = self == current;
    var item =
        MenuStyle.button(lang, icon, title, here ? "carriage.tab-here-lore" : lore);
    return new ListMenu.Item(item, here ? () -> {} : () -> menu(p, self, 0));
  }

  private List<ListMenu.Item> routeItems(Player p) {
    var out = new ArrayList<ListMenu.Item>();
    boolean free = Bypass.active(p);
    for (var doc : routes.values()) {
      var route = doc.value();
      String world = Optional.ofNullable(Bukkit.getWorld(route.to().world())).map(w -> w.getName()).orElse("—");
      String distance = distance(p, route);
      var lore = new ArrayList<Component>();
      // The owner's own description comes first, dark gray like the other subtitles (gui_gen RULE 10).
      if (!route.description().isBlank()) {
        lore.add(lang.renderText(lang.text("carriage.route-description"), Map.of("description", route.description())));
        lore.add(Component.empty());
      }
      lore.addAll(render(
              "carriage.route-lore",
              Map.of("world", world, "distance", distance,
                  "time", lang.text(route.seconds() <= 0 || free ? "carriage.time-instant" : "carriage.time-seconds").replace("<seconds>", "" + route.seconds())),
              Map.of("price", price(CarriageRules.fare(free, quoted(p, route.price()))))));
      out.add(
          new ListMenu.Item(
              MenuStyle.item(Material.COMPASS, lang.renderText(lang.text("carriage.route-title"), Map.of("name", route.name())), lore),
              () -> {
                if (!clickAllowed(p)) return;
                safely(p, () -> {
                  if (plugin.getConfig().getBoolean("carriage.confirm.enabled", true)) confirmRide(p, route.id());
                  else ride(p, route.id());
                });
              }));
    }
    if (out.isEmpty())
      out.add(
          new ListMenu.Item(
              MenuStyle.item(Material.PAPER, lang.render("carriage.routes-empty"), lang.lines("carriage.routes-empty-lore").stream().map(l -> lang.renderText(l, Map.of())).toList()),
              () -> {}));
    return out;
  }

  // ------------------------------------------------------------------------------------------- ride confirmation window

  private static final String YES_TEXTURE =
      "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYmFkYzA0OGE3Y2U3OGY3ZGFkNzJhMDdkYTI3ZDg1YzA5MTY4ODFlNTUyMmVlZWQxZTNkYWYyMTdhMzhjMWEifX19";
  private static final String NO_TEXTURE =
      "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYzYxODczMWUwNjMzNzlhZWJmODJmMWQ2NGM0MTljOTBkN2YwYzE2NDhjNTQ4ZTliNjE1MWIxYmFiYTY2ZDcyMyJ9fX0=";

  /** 27 slots: yes at 11, the route at 13, no at 15; back and close in the footer. */
  private static final class Confirm implements org.bukkit.inventory.InventoryHolder {
    private final String route;
    private org.bukkit.inventory.Inventory inventory;

    private Confirm(String route) {
      this.route = route;
    }

    @Override
    public org.bukkit.inventory.Inventory getInventory() {
      return inventory;
    }
  }

  private void confirmRide(Player p, String id) {
    var doc = routes.get(id);
    if (doc == null) throw new IllegalArgumentException("carriage.route-missing");
    var route = doc.value();
    var holder = new Confirm(id);
    holder.inventory = Bukkit.createInventory(holder, 27, MenuStyle.title(lang, "carriage.confirm-title", Map.of()));
    MenuStyle.frame(holder.inventory);
    var price = price(CarriageRules.fare(Bypass.active(p), quoted(p, route.price())));
    holder.inventory.setItem(11, confirmButton("yes", YES_TEXTURE, "carriage.confirm-yes",
        lang.lines("carriage.confirm-yes-lore").stream()
            .map(l -> lang.renderText(l, Map.of("name", route.name()), Map.of("price", price)))
            .toList()));
    holder.inventory.setItem(13, MenuStyle.item(Material.COMPASS,
        lang.renderText(lang.text("carriage.route-title"), Map.of("name", route.name())),
        route.description().isBlank()
            ? List.of()
            : List.of(lang.renderText(lang.text("carriage.route-description"), Map.of("description", route.description())))));
    holder.inventory.setItem(15, confirmButton("no", NO_TEXTURE, "carriage.confirm-no",
        lang.lines("carriage.confirm-no-lore").stream().map(l -> lang.renderText(l, Map.of())).toList()));
    holder.inventory.setItem(25, MenuStyle.button(lang, Material.ARROW, "common.back", "gui.click.open"));
    holder.inventory.setItem(26, MenuStyle.button(lang, Material.BARRIER, "gui.close", "gui.click.close"));
    p.openInventory(holder.inventory);
  }

  /** An ItemsAdder item when the server names one, otherwise the standard yes/no head. */
  private org.bukkit.inventory.ItemStack confirmButton(String kind, String texture, String titleKey, List<Component> lore) {
    var title = lang.render(titleKey).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false);
    var custom = ItemsAdderItems.find(plugin.getConfig().getString("carriage.confirm." + kind + "-itemsadder-id", ""));
    if (custom.isEmpty()) return MenuStyle.head(texture, title, lore);
    var item = custom.get();
    var meta = item.getItemMeta();
    meta.displayName(title);
    meta.lore(lore.stream().map(c -> c.decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false)).toList());
    item.setItemMeta(meta);
    return item;
  }

  @EventHandler
  public void confirmClick(org.bukkit.event.inventory.InventoryClickEvent e) {
    if (!(e.getView().getTopInventory().getHolder() instanceof Confirm confirm)) return;
    e.setCancelled(true);
    if (!(e.getWhoClicked() instanceof Player p) || e.getClick() != org.bukkit.event.inventory.ClickType.LEFT) return;
    int slot = e.getRawSlot();
    if (slot == 26) p.closeInventory();
    else if (slot == 11 && clickAllowed(p)) safely(p, () -> ride(p, confirm.route));
    else if (slot == 15 || slot == 25) safely(p, () -> menu(p, Tab.ROUTES, 0));
  }

  @EventHandler
  public void confirmDrag(org.bukkit.event.inventory.InventoryDragEvent e) {
    if (e.getView().getTopInventory().getHolder() instanceof Confirm) e.setCancelled(true);
  }

  private List<ListMenu.Item> shopItems(Player p) {
    var out = new ArrayList<ListMenu.Item>();
    boolean free = Bypass.active(p);
    for (var product : Product.values()) {
      var lore =
          render(
              "carriage.shop-" + product.key + "-lore",
              Map.of(),
              Map.of("price", price(CarriageRules.fare(free, quoted(p, productPrice(product))))));
      out.add(
          new ListMenu.Item(
              MenuStyle.item(product.icon, lang.render("carriage.shop-" + product.key + "-title"), lore),
              () -> {
                if (!clickAllowed(p)) return;
                safely(p, () -> buy(p, product));
              }));
    }
    return out;
  }

  private List<Component> render(String key, Map<String, String> values, Map<String, Component> components) {
    return lang.lines(key).stream().map(line -> lang.renderText(line, values, components)).toList();
  }

  private String distance(Player p, CarriageRoute route) {
    try {
      var at = route.to().location();
      return at.getWorld().equals(p.getWorld()) ? "" + Math.round(at.distance(p.getLocation())) : "—";
    } catch (IllegalStateException unloaded) {
      return "—";
    }
  }

  /** A short delay between two clicks of one player: a double click must not start two rides or buy twice. */
  private boolean clickAllowed(Player p) {
    long now = System.currentTimeMillis();
    long delay = plugin.getConfig().getLong("carriage.click-delay-ms", 600);
    Long last = lastClick.put(p.getUniqueId(), now);
    return last == null || now - last >= delay;
  }

  // ----------------------------------------------------------------------------------------------------------------- money

  private List<dev.lovelace.lovecore.api.economy.Denomination> denominations() {
    return love.economy().map(LoveEconomy::allDenominations).orElse(null);
  }

  /** The price as a component: a glyph or a short name per coin, white before the coin, or "free" for zero. */
  Component price(long amount) {
    if (amount <= 0) return lang.render("carriage.free");
    var out = Component.text();
    boolean first = true;
    for (var part : CarriageRules.split(amount, denominations())) {
      if (!first) out.append(Component.text(" "));
      first = false;
      out.append(coin(part.coin()));
      out.append(Component.text(" " + part.count(), net.kyori.adventure.text.format.NamedTextColor.GRAY));
    }
    return out.build();
  }

  private Component coin(String id) {
    String token = "%img_" + id + "%";
    String resolved = ItemsAdderFonts.resolve(token);
    if (!resolved.equals(token)) return MINI.deserialize(resolved);
    String key = "carriage.coin-" + id.replace("_coin", "");
    return lang.contains(key) ? lang.render(key) : Component.text(id, net.kyori.adventure.text.format.NamedTextColor.WHITE);
  }

  /**
   * The listed price with the playstyle discount of this player (2026-12-12, owner: a more aggressive style rides cheaper).
   * Without LoveBehavior the step is unknown and nobody gets a discount. Read on the main thread, and the same call prices the menu
   * and the charge, so a button never promises a different fare than the one taken.
   */
  long quoted(Player p, long price) {
    var levels = love.service(dev.lovelace.lovecore.api.social.BehaviorLevels.class);
    if (levels.isEmpty()) return price;
    return CarriageRules.discounted(price, levels.get().playstyleLevel(p.getUniqueId()),
        plugin.getConfig().getIntegerList("carriage.playstyle-discount-percent"));
  }

  long productPrice(Product product) {
    var shop = plugin.getConfig().getConfigurationSection("carriage.shop");
    long fallback =
        switch (product) {
          case TICKET -> 20_000;
          case TELEPORT_SCROLL -> 6_000;
          case COORDINATE_SCROLL -> 12_000;
        };
    return MoneyConfig.getScaled(shop, product.key + "-price", fallback);
  }

  // ------------------------------------------------------------------------------------------------------------------ shop

  private ItemStack make(Product product) {
    return switch (product) {
      case TICKET -> tickets.create(1);
      case TELEPORT_SCROLL -> TweaksItems.create(TweaksItems.TELEPORT_SCROLL);
      case COORDINATE_SCROLL -> TweaksItems.create(TweaksItems.COORDINATE_SCROLL);
    };
  }

  /**
   * Buys one product. Order: build the item (a missing LoveTweaks refuses here, before any charge), check that it fits, check the
   * funds, charge, give. The change of a charge can take the slot that was free a moment ago, so the item is added after the
   * charge and, if it does not fit any more, the coins go back. Everything runs on the main thread, so no other click can slip
   * between the steps.
   */
  void buy(Player p, Product product) {
    MainThread.require();
    ready(p);
    if (!saving.add(p.getUniqueId())) return;
    try {
      ItemStack item = make(product);
      long fare = CarriageRules.fare(Bypass.active(p), quoted(p, productPrice(product)));
      if (!CarriageRules.fits(p.getInventory(), item)) throw new IllegalArgumentException("carriage.no-room");
      LoveEconomy economy = null;
      if (fare > 0) {
        economy = love.economy().orElseThrow(() -> new IllegalArgumentException("carriage.no-economy"));
        if (!economy.has(p, fare) || !economy.charge(p, fare)) throw new IllegalArgumentException("carriage.no-funds");
      }
      var leftover = p.getInventory().addItem(item);
      if (!leftover.isEmpty()) {
        if (economy != null) economy.give(p, fare);
        throw new IllegalArgumentException("carriage.no-room");
      }
      lang.send(p, "carriage.bought", Map.of("item", lang.text("carriage.shop-" + product.key + "-name")));
      p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, .7f, 1.2f);
    } finally {
      saving.remove(p.getUniqueId());
    }
  }

  // ------------------------------------------------------------------------------------------------------------------ ride

  /** What every action of the module needs: the module on, access for this player, an authenticated player. */
  private void ready(Player p) {
    if (!enabled() || !plugin.ready()) throw new IllegalArgumentException("errors.module-disabled");
    plugin.requireAccess("carriage", p);
    if (!love.authenticated(p)) throw new IllegalArgumentException("carriage.blocked");
  }

  private void requireFit(Player p) {
    ready(p);
    if (love.combat(p)
        || p.isInsideVehicle()
        || !p.getPassengers().isEmpty()
        || Bukkit.getServicesManager().getRegistrations(DownedOracle.class).stream()
            .anyMatch(r -> r.getProvider().downed(p.getUniqueId()))) throw new IllegalArgumentException("carriage.blocked");
  }

  /** Starts a ride along a route: the player stands still for the warm-up, then is set down at the destination. */
  public void ride(Player p, String id) {
    MainThread.require();
    requireFit(p);
    var doc = routes.get(id);
    if (doc == null) throw new IllegalArgumentException("carriage.route-missing");
    var route = doc.value();
    boolean free = Bypass.active(p);
    if (rides.containsKey(p.getUniqueId())) throw new IllegalArgumentException("carriage.busy");
    if (CarriageRules.cooling(free, System.currentTimeMillis(), cooldowns.getOrDefault(p.getUniqueId(), 0L)))
      throw new IllegalArgumentException("carriage.cooling");
    check(p, route);
    long fare = CarriageRules.fare(free, quoted(p, route.price()));
    if (fare > 0 && love.economy().filter(e -> e.has(p, fare)).isEmpty()) throw new IllegalArgumentException("carriage.no-funds");
    int warmup = free ? 0 : plugin.getConfig().getInt("carriage.rides.warmup-seconds", 3) + route.seconds();
    rides.put(p.getUniqueId(), new Ride(p, route, fare, ticks + warmup * 20L));
    p.closeInventory();
    if (warmup > 0) lang.send(p, "carriage.started", Map.of("name", route.name(), "seconds", "" + warmup));
  }

  private void check(Player p, CarriageRoute route) {
    World destination = world(route);
    plugin.requireDestination("carriage", destination.getName());
    if (!love.territorialAccess(p, route.to().location())) throw new IllegalArgumentException("errors.territory");
  }

  private World world(CarriageRoute route) {
    var world = Bukkit.getWorld(route.to().world());
    if (world == null) throw new IllegalArgumentException("carriage.unavailable");
    return world;
  }

  private boolean valid(Ride r) {
    try {
      requireFit(r.player);
      check(r.player, r.route);
      return r.player.isOnline()
          && rides.get(r.player.getUniqueId()) == r
          && routes.containsKey(r.route.id())
          && r.player.getWorld().equals(r.start.getWorld())
          && (r.moving || r.player.getLocation().distanceSquared(r.start) <= .25);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private void tick() {
    ticks += 5;
    for (var r : List.copyOf(rides.values())) {
      if (r.moving) continue;
      if (ticks % 20 == 0 && r.due > ticks && r.player.isOnline())
        r.player.sendActionBar(lang.render("carriage.countdown", Map.of("seconds", "" + ((r.due - ticks + 19) / 20))));
      if (!valid(r)) {
        finish(r, false);
        continue;
      }
      if (r.loading && ticks - r.loadingSince > 400) {
        finish(r, false);
        continue;
      }
      if (!r.loading && r.due <= ticks) {
        r.loading = true;
        r.loadingSince = ticks;
        move(r);
      }
    }
    if (ticks % 20 == 0) deliver();
  }

  private void move(Ride r) {
    try {
      var at = r.route.to().location();
      platform
          // With generation: the server core can answer a load without it with no chunk for a saved one.
          .loadChunk(at.getWorld(), at.getBlockX() >> 4, at.getBlockZ() >> 4, true)
          .whenComplete(
              (chunk, error) ->
                  main.execute(
                      () -> {
                        if (r.settled) return;
                        try {
                          if (error != null || chunk == null) {
                            plugin.getLogger().log(java.util.logging.Level.WARNING,
                                "Возничий, маршрут " + r.route.id() + ": чанк прибытия не загрузился", error);
                          }
                          if (error != null
                              || chunk == null
                              || !valid(r)
                              || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)
                              || !at.getWorld().getWorldBorder().isInside(at)
                              || !platform.standable(at)) {
                            finish(r, false);
                            return;
                          }
                          if (r.fare > 0) {
                            var economy = love.economy().orElse(null);
                            if (economy == null || !economy.charge(r.player, r.fare)) {
                              finish(r, false);
                              return;
                            }
                            r.chargedBy = economy;
                          }
                          r.moving = true;
                          platform
                              .move(r.player, at)
                              .whenComplete((ok, e) -> main.execute(() -> finish(r, e == null && Boolean.TRUE.equals(ok))));
                        } catch (RuntimeException e) {
                          finish(r, false);
                        }
                      }));
    } catch (RuntimeException e) {
      finish(r, false);
    }
  }

  private void finish(Ride r, boolean arrived) {
    if (r.settled) return;
    r.settled = true;
    rides.remove(r.player.getUniqueId(), r);
    if (!arrived && r.chargedBy != null) {
      if (r.player.isOnline()) {
        try {
          r.chargedBy.give(r.player, r.fare);
        } catch (RuntimeException failure) {
          plugin.getLogger().log(java.util.logging.Level.SEVERE, "Возврат возничему не подтверждён: " + r.player.getUniqueId() + ", сумма " + r.fare, failure);
        }
      } else owe(r.player.getUniqueId(), r.fare);
    }
    if (arrived) {
      // A bypassing player's fare and warm-up were already zero; the cooldown is skipped for them as well.
      int seconds = plugin.getConfig().getInt("carriage.rides.cooldown-seconds", 10);
      if (seconds > 0 && !Bypass.active(r.player)) cooldowns.put(r.player.getUniqueId(), System.currentTimeMillis() + seconds * 1000L);
      if (r.player.isOnline()) {
        lang.send(r.player, "carriage.arrived", Map.of("name", r.route.name()));
        love.stat(r.player, "carriage.rides", 1);
        abandoned.remove(r.player.getUniqueId());
        visited(r);
        r.player.playSound(r.player.getLocation(), Sound.ENTITY_HORSE_GALLOP, .6f, 1f);
      }
    } else if (r.player.isOnline()) {
      lang.send(r.player, "carriage.cancelled");
      // Only a ride dropped while the countdown was still running counts as a change of mind (not a failed move).
      if (!r.loading && !r.moving && r.due > ticks) changedMind(r.player);
    }
  }

  /** Secrets: three rides abandoned in the countdown in a row. */
  private void changedMind(Player p) {
    int streak = abandoned.merge(p.getUniqueId(), 1, Integer::sum);
    var secrets = plugin.secrets();
    if (streak >= 3 && secrets != null) secrets.discover(p.getUniqueId(), "carriage_dither");
  }

  /** Remembers the route in the player's set and opens the secret once every route has been ridden (at least three exist). */
  private void visited(Ride r) {
    var achievements = plugin.achievements();
    var secrets = plugin.secrets();
    if (achievements == null || secrets == null) return;
    var id = r.player.getUniqueId();
    achievements.collect(id, "carriage.routes", r.route.id());
    // The set lives in the player's progress, so the routes added later still count and nothing is kept here.
    if (routes.size() >= 3 && achievements.collected(id, "carriage.routes").containsAll(routes.keySet()))
      secrets.discover(id, "carriage_all_routes");
  }

  private void owe(UUID player, long amount) {
    String id = UUID.randomUUID().toString();
    var value = new Refund(player, amount);
    store
        .save(REFUND, id, 0, value, "system")
        .whenComplete(
            (rev, error) ->
                main.execute(
                    () -> {
                      if (error == null) refunds.put(id, new SqliteStore.Document<>(id, rev, value));
                      else plugin.getLogger().severe("Не удалось сохранить возврат возничего: " + player + ", сумма " + amount);
                    }));
  }

  /** Pays the stored refunds of players who are online again. */
  private void deliver() {
    if (refunds.isEmpty()) return;
    var economy = love.economy();
    if (economy.isEmpty()) return;
    for (var doc : List.copyOf(refunds.values())) {
      var p = Bukkit.getPlayer(doc.value().player());
      if (p == null || !love.authenticated(p) || !refunding.add(doc.id())) continue;
      // The record goes first: a failure between the steps loses a refund, the other order would pay twice.
      store
          .delete(REFUND, doc.id(), doc.revision(), p.getUniqueId().toString())
          .whenComplete(
              (v, error) ->
                  main.execute(
                      () -> {
                        refunding.remove(doc.id());
                        if (error != null) {
                          plugin.getLogger().severe("Не удалось снять запись возврата возничего: " + doc.id());
                          return;
                        }
                        refunds.remove(doc.id());
                        if (p.isOnline()) economy.get().give(p, doc.value().amount());
                        else owe(doc.value().player(), doc.value().amount());
                      }));
    }
  }

  // ---------------------------------------------------------------------------------------------------------------- admin

  private static void admin(CommandSender s) {
    if (!s.hasPermission("loveessential.admin")) throw new IllegalArgumentException("errors.permission");
  }

  private static Player player(CommandSender s) {
    if (s instanceof Player p) return p;
    throw new IllegalArgumentException("errors.player-only");
  }

  public List<String> suggestions(CommandSender sender, String[] args) {
    if (!sender.hasPermission("loveessential.admin")) return List.of();
    if (args.length <= 1) return List.of("route", "npc");
    String first = args[0].toLowerCase(Locale.ROOT);
    if (first.equals("npc")) return args.length == 2 ? List.of("create", "bind", "unbind", "list") : List.of();
    if (first.equals("route")) {
      if (args.length == 2) return List.of("add", "remove", "list", "price", "rename", "desc", "time");
      if (args.length == 3 && !args[1].equalsIgnoreCase("add") && !args[1].equalsIgnoreCase("list"))
        return List.copyOf(routes.keySet());
    }
    return List.of();
  }

  /** {@code /lea carriage route|npc ...}. Administrators only. */
  public void command(CommandSender sender, String[] args) {
    MainThread.require();
    admin(sender);
    if (args.length == 0) {
      lang.send(sender, "carriage.usage");
      return;
    }
    switch (args[0].toLowerCase(Locale.ROOT)) {
      case "route", "маршрут" -> route(sender, Arrays.copyOfRange(args, 1, args.length));
      case "npc" -> npc(sender, Arrays.copyOfRange(args, 1, args.length));
      default -> lang.send(sender, "carriage.usage");
    }
  }

  private void route(CommandSender sender, String[] args) {
    String op = args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
    switch (op) {
      case "list", "список" -> {
        if (routes.isEmpty()) lang.send(sender, "carriage.list-empty");
        for (var doc : routes.values()) {
          var r = doc.value();
          lang.send(sender, "carriage.list-line", Map.of("id", r.id(), "name", r.name(), "price", plain(r.price())));
        }
      }
      case "add", "добавить" -> {
        var p = player(sender);
        if (args.length < 3) throw new IllegalArgumentException("carriage.usage-add");
        String id = args[1].toLowerCase(Locale.ROOT);
        if (!CarriageRules.validId(id)) throw new IllegalArgumentException("carriage.bad-id");
        if (routes.containsKey(id)) throw new IllegalArgumentException("carriage.route-exists");
        if (routes.size() >= plugin.getConfig().getInt("carriage.max-routes", 100) && !Bypass.active(p))
          throw new IllegalArgumentException("carriage.route-limit");
        long price = CarriageRules.parsePrice(args[2], denominations());
        String name = args.length > 3 ? CarriageRules.cleanName(Arrays.copyOfRange(args, 3, args.length)) : id;
        var route = new CarriageRoute(id, name, price, Position.of(p.getLocation()));
        save(sender, route, 0, "carriage.route-added");
      }
      case "remove", "удалить" -> {
        var doc = existing(args);
        store
            .delete(ROUTE, doc.id(), doc.revision(), actor(sender))
            .whenComplete(
                (v, error) ->
                    main.execute(
                        () -> {
                          if (error != null) lang.error(sender, error);
                          else {
                            routes.remove(doc.id());
                            lang.send(sender, "carriage.route-removed", Map.of("id", doc.id()));
                          }
                        }));
      }
      case "price", "цена" -> {
        var doc = existing(args);
        if (args.length < 3) throw new IllegalArgumentException("carriage.usage-price");
        save(sender, doc.value().withPrice(CarriageRules.parsePrice(args[2], denominations())), doc.revision(), "carriage.route-priced");
      }
      case "desc", "описание" -> {
        var doc = existing(args);
        // No text clears the description.
        String text = args.length < 3 ? "" : String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim();
        save(sender, doc.value().withDescription(text), doc.revision(), "carriage.route-described");
      }
      case "time", "время" -> {
        var doc = existing(args);
        if (args.length < 3) throw new IllegalArgumentException("carriage.usage-time");
        int seconds;
        try {
          seconds = Integer.parseInt(args[2]);
        } catch (NumberFormatException bad) {
          throw new IllegalArgumentException("carriage.usage-time");
        }
        save(sender, doc.value().withSeconds(seconds), doc.revision(), "carriage.route-timed");
      }
      case "rename", "переименовать" -> {
        var doc = existing(args);
        if (args.length < 3) throw new IllegalArgumentException("carriage.usage-rename");
        save(sender, doc.value().withName(CarriageRules.cleanName(Arrays.copyOfRange(args, 2, args.length))), doc.revision(), "carriage.route-renamed");
      }
      default -> lang.send(sender, "carriage.usage");
    }
  }

  private SqliteStore.Document<CarriageRoute> existing(String[] args) {
    if (args.length < 2) throw new IllegalArgumentException("carriage.usage");
    var doc = routes.get(args[1].toLowerCase(Locale.ROOT));
    if (doc == null) throw new IllegalArgumentException("carriage.route-missing");
    return doc;
  }

  private static String actor(CommandSender sender) {
    return sender instanceof Player p ? p.getUniqueId().toString() : "console";
  }

  private String plain(long amount) {
    return amount <= 0
        ? lang.text("carriage.free")
        : net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(price(amount));
  }

  private void save(CommandSender sender, CarriageRoute route, long revision, String done) {
    store
        .save(ROUTE, route.id(), revision, route, actor(sender))
        .whenComplete(
            (rev, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.error(sender, error);
                        return;
                      }
                      routes.put(route.id(), new SqliteStore.Document<>(route.id(), rev, route));
                      lang.send(sender, done, Map.of("id", route.id(), "name", route.name(), "price", plain(route.price())));
                    }));
  }

  private void npc(CommandSender sender, String[] args) {
    var p = player(sender);
    String op = args.length == 0 ? "create" : args[0].toLowerCase(Locale.ROOT);
    switch (op) {
      case "create", "создать" -> {
        String id = "carriage-" + UUID.randomUUID().toString().substring(0, 8);
        var definition =
            NpcDefinition.create(id, p.getUniqueId(), "@inline:" + lang.text("carriage.npc-name"), EntityType.MANNEQUIN.name(), Position.of(p.getLocation()));
        npcs.save(definition, 0, p.getUniqueId().toString())
            .whenComplete(
                (saved, error) ->
                    main.execute(
                        () -> {
                          if (error != null) {
                            lang.error(sender, error);
                            return;
                          }
                          bind(sender, id);
                        }));
      }
      case "bind", "привязать" -> {
        String id =
            npcs.lookedAt(p, 10).orElseThrow(() -> new IllegalArgumentException("carriage.npc-none"));
        bind(sender, id);
      }
      case "unbind", "отвязать" -> {
        String id = args.length > 1 ? args[1] : npcs.lookedAt(p, 10).orElseThrow(() -> new IllegalArgumentException("carriage.npc-none"));
        var doc = bound.get(id);
        if (doc == null) throw new IllegalArgumentException("carriage.npc-none");
        store
            .delete(NPC, id, doc.revision(), actor(sender))
            .whenComplete(
                (v, error) ->
                    main.execute(
                        () -> {
                          if (error != null) lang.error(sender, error);
                          else {
                            bound.remove(id);
                            retag(id, false, actor(sender));
                            lang.send(sender, "carriage.npc-unbound", Map.of("id", id));
                          }
                        }));
      }
      case "list", "список" -> {
        if (bound.isEmpty()) lang.send(sender, "carriage.npc-empty");
        for (String id : new TreeSet<>(bound.keySet())) lang.send(sender, "carriage.npc-line", Map.of("id", id));
      }
      default -> lang.send(sender, "carriage.usage");
    }
  }

  /** Owner tag that lets the dialog window of LoveContracts recognise a carriage NPC (@tag:carriage-role=carriage). */
  private static final String ROLE_TAG = "tag.carriage-role";

  /** Sets or clears the role tag of an NPC; does nothing when it is already right. Main thread. */
  private void retag(String npcId, boolean on, String actor) {
    npcs.get(npcId)
        .ifPresent(
            definition -> {
              if (on == "carriage".equals(definition.option(ROLE_TAG, ""))) return;
              npcs.save(definition.withSetting(ROLE_TAG, on ? "carriage" : null), definition.revision(), actor)
                  .exceptionally(
                      error -> {
                        plugin.getLogger().warning("carriage: role tag of " + npcId + " not saved: " + error);
                        return null;
                      });
            });
  }

  private void bind(CommandSender sender, String npcId) {
    if (npcs.get(npcId).isEmpty()) throw new IllegalArgumentException("carriage.npc-none");
    var existing = bound.get(npcId);
    store
        .save(NPC, npcId, existing == null ? 0 : existing.revision(), new Binding(npcId), actor(sender))
        .whenComplete(
            (rev, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.error(sender, error);
                        return;
                      }
                      bound.put(npcId, new SqliteStore.Document<>(npcId, rev, new Binding(npcId)));
                      retag(npcId, true, actor(sender));
                      lang.send(sender, "carriage.npc-bound", Map.of("id", npcId));
                    }));
  }
}
