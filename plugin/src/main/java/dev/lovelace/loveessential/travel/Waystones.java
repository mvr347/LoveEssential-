package dev.lovelace.loveessential.travel;

import dev.lovelace.loveessential.gui.OwnContent;
import dev.lovelace.lovecore.api.economy.LoveEconomy;
import dev.lovelace.lovecore.api.revive.DownedOracle;
import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.Position;
import dev.lovelace.loveessential.dialog.NativeDialogs;
import dev.lovelace.loveessential.gui.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.*;
import dev.lovelace.loveessential.storage.SqliteStore;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;
import net.kyori.adventure.text.Component;
import dev.lovelace.loveessential.module.Bypass;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

/** All world/inventory access is on the server thread; SQLite owns the durable definitions. */
public final class Waystones implements Listener, AutoCloseable {
  private static final String KIND = "waystone";
  private final LoveEssentialPlugin plugin;
  private final MainThread main;
  private final SqliteStore store;
  private final Lang lang;
  private final LoveBridge love;
  private final NamespacedKey key;
  private final Map<String, SqliteStore.Document<Waystone>> nodes =
      new TreeMap<>(Comparator.comparingInt(Integer::parseInt));
  private final Map<String, List<Entity>> models = new HashMap<>();
  private final Map<String, Integer> numbers = new HashMap<>();
  private final Map<String, SqliteStore.Document<Model>> catalog = new TreeMap<>();
  private final Set<String> modelWrites = new HashSet<>();
  private final Set<String> modelNamesInFlight = new HashSet<>();

  public record Model(String name, String style, String item) {
    public Model {
      if (name == null
          || name.isBlank()
          || name.length() > 64
          || style == null
          || !Set.of("wood", "stone", "rune", "itemsadder").contains(style)
          || item == null
          || item.length() > 128
          || style.equals("itemsadder") && !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
        throw new IllegalArgumentException("waystones.invalid");
    }
  }

  private record Saved(long revision, int number) {}

  private final Map<String, SqliteStore.Document<WaystoneRender>> renderProfiles = new HashMap<>();
  private final Set<String> profileWrites = new HashSet<>();

  private final Map<String, Long> retries = new HashMap<>();
  private final Set<String> writing = new HashSet<>();
  private final Map<UUID, Object> sessions = new HashMap<>();
  private final Map<UUID, Flight> flights = new HashMap<>();
  private final Map<UUID, Long> cooldowns = new HashMap<>();
  private final Map<UUID, Object> loads = new HashMap<>();
  private final Set<UUID> loading = new HashSet<>();
  private final Map<String, SqliteStore.Document<Refund>> refunds = new HashMap<>();
  /** Stones each online player has opened (loaded with the player; absent while the load is running). */
  private final Map<UUID, Set<String>> seen = new HashMap<>();
  /** Two labels per stone: one for players who opened it and one for those who did not (hidden per player). */
  private final Map<String, Entity> openLabels = new HashMap<>();
  private final Map<String, Entity> lockedLabels = new HashMap<>();
  /** The latest opened-stones load of each player; an older callback that finds another token stops. */
  private final Map<UUID, Object> seenLoads = new HashMap<>();
  private final Set<String> refunding = new HashSet<>();
  private NativeDialogs ui;
  private BukkitTask task;
  private boolean closed;
  private long ticks;
  private TeleportPlatform platform =
      new TeleportPlatform() {
        public CompletableFuture<Chunk> loadChunk(World world, int x, int z, boolean generate) {
          return TeleportPlatform.PAPER.loadChunk(world, x, z, generate);
        }

        public boolean standable(Location at) {
          return TeleportService.standable(at);
        }

        // Chunks are already loaded. Synchronous move keeps physical payment and outcome on one
        // tick.
        public CompletableFuture<Boolean> move(Player p, Location at) {
          return CompletableFuture.completedFuture(p.teleport(at));
        }
      };

  public record Refund(UUID player, long amount) {}

  private static final class Flight {
    final Player player;
    final Waystone source, destination;
    final Waystone.Route route;
    final Location start;
    final long due;
    LoveEconomy chargedBy;
    boolean loading, moving, settled, faded;
    /** A ticket was spent for this trip (only with {@code consume-per-trip}); it is returned when the trip fails. */
    boolean ticketSpent;

    Flight(Player p, Waystone from, Waystone to, Waystone.Route route, long due) {
      player = p;
      source = from;
      destination = to;
      this.route = route;
      start = p.getLocation().clone();
      this.due = due;
    }
  }

  private static final class Menu implements GuiLayout {
    Inventory inventory;
    final String id;
    final Object route;
    Map<String, String> variables = Map.of();

    public Map<String, String> guiVariables() {
      return variables;
    }

    Predicate<Player> allowed = p -> true;
    Runnable reopen;

    public boolean guiAllowed(Player p) {
      return allowed.test(p);
    }

    public Runnable guiReopen() {
      return reopen;
    }

    final Map<Integer, Runnable> actions = new HashMap<>();

    Menu(String id, Object route) {
      this.id = id;
      this.route = route;
    }

    public String guiId() {
      return id;
    }

    public Object guiRoute() {
      return route;
    }

    public Inventory getInventory() {
      return inventory;
    }

    public void guiInventory(Inventory inv) {
      inventory = inv;
    }

    public Map<Integer, ?> guiActions() {
      return actions;
    }

    public void guiPut(int slot, Runnable action) {
      actions.put(slot, action);
    }
  }

  public Waystones(
      LoveEssentialPlugin plugin, MainThread main, SqliteStore store, Lang lang, LoveBridge love) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.love = love;
    key = new NamespacedKey(plugin, "waystone");
    ticket = new TravelerTicket(plugin, lang);
  }

  private final TravelerTicket ticket;

  /** The traveler's ticket helper (creation for the carriage shop, the admin command and the API). */
  public TravelerTicket ticket() {
    return ticket;
  }

  /** Whether this player travels without price, warm-up, cooldown or route permission: bypass or a ticket in the inventory. */
  private boolean freeTrip(Player p) {
    return TravelerTicket.freeTrip(Bypass.active(p), ticket.holds(p));
  }

  /** Destinations that are still closed to the player open for the trip when it is free (the discovery bookkeeping is not touched). */
  private boolean travelOpen(Player p, Waystone n) {
    return opened(p, n) || ticket.holds(p);
  }

  public static void validate(org.bukkit.configuration.ConfigurationSection c) {
    for (var bound :
        List.of(
            new Object[] {"max-stones", 1, 999},
            new Object[] {"max-concurrent", 1, 64},
            new Object[] {"interact-radius", 1, 16})) {
      String path = "waystones." + bound[0];
      double value = c.getDouble(path, (int) bound[1]);
      if (!Double.isFinite(value) || value < (int) bound[1] || value > (int) bound[2])
        throw new IllegalArgumentException("waystones.invalid");
    }
  }

  public void ui(NativeDialogs ui) {
    this.ui = ui;
  }

  public CompletableFuture<Void> load() {
    return store
        .list(KIND, Waystone.class)
        .thenCompose(
            saved ->
                main.call(
                    () -> {
                      nodes.clear();
                      for (var d : saved) {
                        var n = d.value();
                        // Revalidate Gson payloads (Gson does not validate non-record legacy data).
                        new Waystone(
                            n.id(),
                            n.name(),
                            n.anchor(),
                            n.arrival(),
                            n.style(),
                            n.model(),
                            n.routes(),
                            n.size(),
                            n.activation(),
                            n.activationCost(),
                            n.hidden(),
                            n.particles() == null ? "" : n.particles(),
                            n.radius());
                        nodes.put(d.id(), d);
                      }
                      return null;
                    }))
        .thenCompose(v -> store.waystoneNumbers(nodes.keySet()))
        .thenCompose(
            loaded ->
                main.call(
                    () -> {
                      numbers.clear();
                      numbers.putAll(loaded);
                      return null;
                    }))
        .thenCompose(v -> seedModels())
        .thenCompose(v -> store.list("waystone-model", Model.class))
        .thenCompose(
            loaded ->
                main.call(
                    () -> {
                      catalog.clear();
                      for (var d : loaded) {
                        var m = d.value();
                        new Model(m.name(), m.style(), m.item());
                        catalog.put(d.id(), d);
                      }
                      return null;
                    }))
        .thenCompose(v -> store.list("waystone-render", WaystoneRender.class))
        .thenCompose(
            saved ->
                main.call(
                    () -> {
                      renderProfiles.clear();
                      for (var d : saved) {
                        var r = d.value();
                        new WaystoneRender(
                            r.modelX(),
                            r.modelY(),
                            r.modelZ(),
                            r.scale(),
                            r.height(),
                            r.width(),
                            r.centerX(),
                            r.centerZ(),
                            r.gap(),
                            r.textScale(),
                            r.text(),
                            r.context());
                        renderProfiles.put(d.id(), d);
                      }
                      for (String id : List.copyOf(models.keySet())) removeModel(id);
                      return null;
                    }))
        .thenCompose(v -> store.list("waystone-refund", Refund.class))
        .thenCompose(
            saved ->
                main.call(
                    () -> {
                      refunds.clear();
                      for (var r : saved) {
                        if (r.value().player() == null
                            || r.value().amount() <= 0
                            || r.value().amount() > 1_000_000_000L)
                          throw new IllegalArgumentException("waystones.invalid");
                        refunds.put(r.id(), r);
                      }
                      return null;
                    }));
  }

  private CompletableFuture<Void> seedModels() {
    return store
        .get("waystone-catalog", "initialized", Boolean.class)
        .thenCompose(
            marker -> {
              if (marker.isPresent()) return CompletableFuture.completedFuture(null);
              var defaults = new LinkedHashMap<String, Model>();
              defaults.put("wood", new Model("Деревянный", "wood", ""));
              defaults.put("stone", new Model("Каменный", "stone", ""));
              defaults.put("rune", new Model("Рунический", "rune", ""));
              for (int i = 1; i <= 4; i++)
                defaults.put(
                    "voidcore-" + i,
                    new Model("Указатели · " + i, "itemsadder", "voidcore:waystone_" + i));
              CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
              for (var entry : defaults.entrySet())
                chain =
                    chain.thenCompose(
                        v ->
                            store
                                .get("waystone-model", entry.getKey(), Model.class)
                                .thenCompose(
                                    existing ->
                                        existing.isPresent()
                                            ? CompletableFuture.completedFuture(null)
                                            : store
                                                .save(
                                                    "waystone-model",
                                                    entry.getKey(),
                                                    0,
                                                    entry.getValue(),
                                                    "bootstrap")
                                                .thenApply(r -> null)));
              return chain.thenCompose(
                  v ->
                      store
                          .save("waystone-catalog", "initialized", 0, true, "bootstrap")
                          .thenApply(r -> null));
            });
  }

  public Collection<Model> availableModels() {
    return catalog.values().stream().map(SqliteStore.Document::value).toList();
  }

  private List<String> modelChoices() {
    var labels = new ArrayList<String>();
    for (Model m : availableModels()) if (!labels.contains(m.name())) labels.add(m.name());
    labels.add("ItemsAdder");
    return List.copyOf(labels);
  }

  private Model chosenModel(String label, String manual) {
    if (label.equals("ItemsAdder")) return new Model("ItemsAdder", "itemsadder", manual);
    return availableModels().stream()
        .filter(m -> m.name().equals(label))
        .findFirst()
        .orElseGet(
            () ->
                switch (label) {
                  case "Деревянный" -> new Model(label, "wood", "");
                  case "Каменный" -> new Model(label, "stone", "");
                  case "Рунический" -> new Model(label, "rune", "");
                  default -> throw new IllegalArgumentException("waystones.changed");
                });
  }

  private String modelLabel(Waystone n) {
    return availableModels().stream()
        .filter(m -> m.style().equals(n.style()) && m.item().equals(n.model()))
        .map(Model::name)
        .findFirst()
        .orElseGet(
            () ->
                switch (n.style()) {
                  case "wood" -> "Деревянный";
                  case "stone" -> "Каменный";
                  case "rune" -> "Рунический";
                  default -> "ItemsAdder";
                });
  }

  private void modelMenu(Player p, int requested) {
    modelMenu(p, requested, null);
  }

  private void modelMenu(Player p, int requested, Runnable parent) {
    staff(p);
    var entries = List.copyOf(catalog.values());
    int page = Math.clamp(requested, 0, Math.max(0, (entries.size() - 1) / 20));
    var m = menu(p, "models", page);
    m.allowed = who -> enabled() && admin(who);
    int count = Math.min(20, entries.size() - page * 20);
    for (int i = 0; i < count; i++) {
      var entry = entries.get(page * 20 + i);
      card(
          m,
          MenuStyle.CONTENT[i],
          setting("models", "entry-title", "<gold><name>"),
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-models.entry-lore"),
          Map.of(
              "name",
              entry.value().name(),
              "item",
              entry.value().item().isBlank() ? "Встроенная модель" : entry.value().item()),
          () -> modelForm(p, entry, page, parent));
    }
    button(
        m,
        entries.isEmpty() ? 22 : MenuStyle.CONTENT[count],
        "add-model",
        () -> modelForm(p, null, page, parent));
    if (page > 0) button(m, 36, "previous", () -> modelMenu(p, page - 1, parent));
    if ((page + 1) * 20 < entries.size())
      button(m, 44, "next", () -> modelMenu(p, page + 1, parent));
    if (parent != null) back(m, parent);
    MenuStyle.open(p, m.inventory);
  }

  private void modelForm(Player p, SqliteStore.Document<Model> doc, int page, Runnable parent) {
    staff(p);
    Model current =
        doc == null ? new Model("Новая модель", "itemsadder", "voidcore:waystone_1") : doc.value();
    String id = doc == null ? UUID.randomUUID().toString() : doc.id();
    sessions.put(p.getUniqueId(), new Object());
    var buttons = new ArrayList<NativeDialogs.Button>();
    buttons.add(
        ui.button(
            "save",
            "waystones.model-save",
            values -> {
              staff(p);
              if (doc == null && catalog.size() + modelWrites.size() >= 128
                  || doc != null && catalog.get(id) != doc)
                throw new IllegalArgumentException("waystones.changed");
              String style =
                  switch (values.get("style")) {
                    case "Деревянный" -> "wood";
                    case "Каменный" -> "stone";
                    case "Рунический" -> "rune";
                    default -> "itemsadder";
                  };
              var model =
                  new Model(
                      values.get("name"),
                      style,
                      style.equals("itemsadder") ? values.get("item") : "");
              if (catalog.values().stream()
                      .anyMatch(d -> !d.id().equals(id) && d.value().name().equals(model.name()))
                  || modelNamesInFlight.contains(model.name())
                  || model.name().equals("ItemsAdder"))
                throw new IllegalArgumentException("waystones.invalid");
              if (style.equals("itemsadder")) customItem(model.item());
              if (!modelWrites.add(id)) throw new IllegalArgumentException("waystones.busy");
              modelNamesInFlight.add(model.name());
              var pending =
                  store.save(
                      "waystone-model",
                      id,
                      doc == null ? 0 : doc.revision(),
                      model,
                      p.getUniqueId().toString());
              modelMenu(p, page, parent);
              Inventory open = p.getOpenInventory().getTopInventory();
              pending.whenComplete(
                  (revision, error) ->
                      main.execute(
                          () -> {
                            modelWrites.remove(id);
                            modelNamesInFlight.remove(model.name());
                            if (error != null) {
                              if (p.isOnline()) lang.send(p, "errors.storage");
                              return;
                            }
                            catalog.put(id, new SqliteStore.Document<>(id, revision, model));
                            if (p.isOnline()
                                && enabled()
                                && admin(p)
                                && p.getOpenInventory().getTopInventory() == open)
                              modelMenu(p, page, parent);
                          }));
            }));
    if (doc != null)
      buttons.add(
          ui.button(
              "render", "waystones.render-settings", values -> renderForm(p, doc, page, parent)));
    if (doc != null)
      buttons.add(
          ui.button(
              "delete",
              "waystones.model-delete",
              values -> {
                staff(p);
                if (catalog.get(id) != doc) throw new IllegalArgumentException("waystones.changed");
                ui.show(
                    p,
                    "waystones.model-delete",
                    "waystones.model-delete-help",
                    List.of(),
                    List.of(
                        ui.button(
                            "confirm",
                            "gui.remove",
                            ignored -> {
                              staff(p);
                              if (!modelWrites.add(id))
                                throw new IllegalArgumentException("waystones.busy");
                              var pending =
                                  store.delete(
                                      "waystone-model",
                                      id,
                                      doc.revision(),
                                      p.getUniqueId().toString());
                              modelMenu(p, page, parent);
                              Inventory open = p.getOpenInventory().getTopInventory();
                              pending.whenComplete(
                                  (v, error) ->
                                      main.execute(
                                          () -> {
                                            modelWrites.remove(id);
                                            if (error != null) {
                                              if (p.isOnline()) lang.send(p, "errors.storage");
                                              return;
                                            }
                                            catalog.remove(id);
                                            if (p.isOnline()
                                                && enabled()
                                                && admin(p)
                                                && p.getOpenInventory().getTopInventory() == open)
                                              modelMenu(p, page, parent);
                                          }));
                            }),
                        ui.button(
                            "back", "common.back", ignored -> modelForm(p, doc, page, parent))),
                    this::admin);
              }));
    buttons.add(ui.button("back", "common.back", values -> modelMenu(p, page, parent)));
    String styleLabel =
        switch (current.style()) {
          case "wood" -> "Деревянный";
          case "stone" -> "Каменный";
          case "rune" -> "Рунический";
          default -> "ItemsAdder";
        };
    ui.show(
        p,
        "waystones.models",
        "waystones.models-help",
        List.of(
            ui.text("name", "waystones.name", current.name(), 64),
            NativeDialogs.Field.select(
                "style",
                lang.render("waystones.style"),
                styleLabel,
                List.of("Деревянный", "Каменный", "Рунический", "ItemsAdder")),
            ui.text("item", "waystones.model-item", current.item(), 128)),
        buttons,
        this::admin);
  }

  private WaystoneRender renderProfile(String style, String item) {
    var saved = renderProfiles.get(WaystoneRender.key(style, item));
    return saved == null ? WaystoneRender.defaults(style, item) : saved.value();
  }

  private static double decimal(String value) {
    return Double.parseDouble(value.strip().replace(',', '.'));
  }

  private static double[] coordinates(String value, int count) {
    String[] parts = value.strip().split("\\s+");
    if (parts.length != count) throw new IllegalArgumentException("waystones.render-invalid");
    double[] result = new double[count];
    for (int i = 0; i < count; i++) result[i] = decimal(parts[i]);
    return result;
  }

  private void renderForm(Player p, SqliteStore.Document<Model> model, int page, Runnable parent) {
    staff(p);
    if (catalog.get(model.id()) != model) throw new IllegalArgumentException("waystones.changed");
    String id = WaystoneRender.key(model.value().style(), model.value().item());
    var doc = renderProfiles.get(id);
    var r = renderProfile(model.value().style(), model.value().item());
    ui.show(
        p,
        "waystones.render-settings",
        "waystones.render-help",
        List.of(
            ui.text(
                "offset",
                "waystones.render-offset",
                r.modelX() + " " + r.modelY() + " " + r.modelZ(),
                100),
            ui.text("scale", "waystones.render-scale", Double.toString(r.scale()), 24),
            ui.text("height", "waystones.render-height", Double.toString(r.height()), 24),
            ui.text("width", "waystones.render-width", Double.toString(r.width()), 24),
            ui.text("center", "waystones.render-center", r.centerX() + " " + r.centerZ(), 80),
            ui.text("gap", "waystones.render-gap", Double.toString(r.gap()), 24),
            ui.text(
                "text_scale", "waystones.render-text-scale", Double.toString(r.textScale()), 24),
            NativeDialogs.Field.select(
                "text",
                lang.render("waystones.render-text"),
                r.text() ? "Показывать" : "Скрыть",
                List.of("Показывать", "Скрыть")),
            NativeDialogs.Field.select(
                "context",
                lang.render("waystones.render-context"),
                r.context().equals("FIXED") ? "Фиксированный" : "Без преобразований",
                List.of("Фиксированный", "Без преобразований"))),
        List.of(
            ui.button(
                "save",
                "waystones.render-save",
                values -> {
                  staff(p);
                  if (catalog.get(model.id()) != model || renderProfiles.get(id) != doc)
                    throw new IllegalArgumentException("waystones.changed");
                  WaystoneRender next;
                  try {
                    double[] offset = coordinates(values.get("offset"), 3),
                        center = coordinates(values.get("center"), 2);
                    next =
                        new WaystoneRender(
                            offset[0],
                            offset[1],
                            offset[2],
                            decimal(values.get("scale")),
                            decimal(values.get("height")),
                            decimal(values.get("width")),
                            center[0],
                            center[1],
                            decimal(values.get("gap")),
                            decimal(values.get("text_scale")),
                            values.get("text").equals("Показывать"),
                            values.get("context").equals("Фиксированный") ? "FIXED" : "NONE");
                  } catch (RuntimeException invalid) {
                    throw new IllegalArgumentException("waystones.render-invalid", invalid);
                  }
                  if (!profileWrites.add(id)) throw new IllegalArgumentException("waystones.busy");
                  var pending =
                      store.save(
                          "waystone-render",
                          id,
                          doc == null ? 0 : doc.revision(),
                          next,
                          p.getUniqueId().toString());
                  modelMenu(p, page, parent);
                  Inventory open = p.getOpenInventory().getTopInventory();
                  pending.whenComplete(
                      (revision, error) ->
                          main.execute(
                              () -> {
                                profileWrites.remove(id);
                                if (error != null) {
                                  if (p.isOnline()) lang.send(p, "errors.storage");
                                  return;
                                }
                                renderProfiles.put(
                                    id, new SqliteStore.Document<>(id, revision, next));
                                for (Waystone n : all())
                                  if (WaystoneRender.key(n.style(), n.model()).equals(id)) {
                                    removeModel(n.id());
                                    retries.remove(n.id());
                                  }
                                if (p.isOnline()
                                    && enabled()
                                    && admin(p)
                                    && p.getOpenInventory().getTopInventory() == open)
                                  modelMenu(p, page, parent);
                              }));
                }),
            ui.button("back", "common.back", values -> modelForm(p, model, page, parent))),
        this::admin);
  }

  public void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    for (var w : Bukkit.getWorlds()) {
      for (var c : w.getLoadedChunks()) sweepOrphanModels(c);
    }
    for (var p : Bukkit.getOnlinePlayers()) loadPlayer(p);
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
  }

  private boolean enabled() {
    return !closed && plugin.module("waystones");
  }

  private boolean admin(Player p) {
    return p.isOp() || p.hasPermission("loveessential.waystones.admin");
  }

  private void staff(Player p) {
    if (!enabled() || !admin(p)) throw new IllegalArgumentException("errors.permission");
  }

  private void require(Player p) {
    if (!enabled() || !plugin.ready()) throw new IllegalArgumentException("errors.module-disabled");
    plugin.requireAccess("waystones", p);
    if (!love.authenticated(p)
        || love.combat(p)
        || p.isInsideVehicle()
        || !p.getPassengers().isEmpty()
        || Bukkit.getServicesManager().getRegistrations(DownedOracle.class).stream()
            .anyMatch(r -> r.getProvider().downed(p.getUniqueId())))
      throw new IllegalArgumentException("waystones.blocked");
  }

  private boolean near(Player p, Waystone source) {
    return p.getWorld().getUID().equals(source.anchor().world())
        && p.getLocation().distanceSquared(source.anchor().location())
            <= Math.pow(plugin.getConfig().getDouble("waystones.interact-radius", 5), 2);
  }

  private Waystone node(String id) {
    if (id == null || !id.matches("[1-9][0-9]{0,9}"))
      throw new IllegalArgumentException("waystones.not-found");
    var d = nodes.get(id);
    if (d == null) throw new IllegalArgumentException("waystones.not-found");
    return d.value();
  }

  public Collection<Waystone> all() {
    return nodes.values().stream()
        .map(SqliteStore.Document::value)
        .sorted(Comparator.comparingInt(n -> number(n.id())))
        .toList();
  }

  public int number(String id) {
    return numbers.getOrDefault(id, 0);
  }

  /**
   * Placeholder value for {@code %loveessential_waystone_opened_<number>%}: "true" when the player may use the stone (opened it,
   * or it is always open or discovery is off), "false" when it is still closed, empty when the number is unknown or the player's
   * opened set is not loaded yet (an empty value is "unknown", not "closed": a visibility rule must not hide on it). Main thread.
   */
  public String openedText(Player p, String number) {
    MainThread.require();
    if (number == null || !number.matches("[1-9][0-9]{0,9}")) return "";
    String id = numbers.entrySet().stream()
        .filter(e -> e.getValue().toString().equals(number))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
    var n = id == null ? null : nodes.get(id);
    if (n == null) return "";
    if (discovery() && !modeOf(n.value()).equals("open") && seen.get(p.getUniqueId()) == null) return "";
    return Boolean.toString(opened(p, n.value()));
  }

  private String byNumber(String value) {
    return numbers.entrySet().stream()
        .filter(e -> e.getValue().toString().equals(value))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("waystones.not-found"));
  }

  public void command(Player p, String[] args) {
    if (args.length > 0) {
      if (args[0].equals("pay") && args.length > 1) {
        pay(p, args[1]);
        return;
      }
      if (Set.of("cancel", "отмена").contains(args[0])) {
        var f = flights.get(p.getUniqueId());
        if (f != null && !f.moving) finish(f, false);
        return;
      }
      staff(p);
      if (Set.of("models", "модели").contains(args[0])) modelMenu(p, 0);
      else if (Set.of("create", "создать").contains(args[0])) create(p);
      else if (Set.of("open", "открыть", "close", "закрыть").contains(args[0].toLowerCase(java.util.Locale.ROOT)))
        changeOpened(p, args, Set.of("open", "открыть").contains(args[0].toLowerCase(java.util.Locale.ROOT)));
      else if (Set.of("edit", "изменить", "меню").contains(args[0])) {
        if (args.length == 1) list(p, 0);
        else editor(p, byNumber(args[1]));
      } else throw new IllegalArgumentException("waystones.usage");
      return;
    }
    require(p);
    var closest =
        all().stream()
            .filter(n -> near(p, n))
            .min(
                Comparator.comparingDouble(
                    n -> p.getLocation().distanceSquared(n.anchor().location())))
            .orElseThrow(() -> new IllegalArgumentException("waystones.nearby"));
    use(p, closest.id());
  }

  /**
   * {@code /waystone open|close <player> <number|all>} (2026-12-12): opens a stone for a player or takes the opening back, as if they
   * had never found it. Works for an online player (the loaded set is changed and the labels refresh) and for an offline one (the saved
   * set is read, changed and written back). Administrators only; "always open" stones stay open whatever the set says.
   */
  private void changeOpened(Player admin, String[] args, boolean open) {
    if (args.length < 3) throw new IllegalArgumentException("waystones.open-usage");
    boolean everything = Set.of("all", "все").contains(args[2].toLowerCase(java.util.Locale.ROOT));
    Set<String> ids =
        everything ? all().stream().map(Waystone::id).collect(java.util.stream.Collectors.toSet()) : Set.of(byNumber(args[2]));
    var online = Bukkit.getPlayerExact(args[1]);
    OfflinePlayer target = online != null ? online : Bukkit.getOfflinePlayerIfCached(args[1]);
    if (target == null || online == null && !target.hasPlayedBefore())
      throw new IllegalArgumentException("waystones.player-missing");
    var name = target.getName() == null ? args[1] : target.getName();
    var values = Map.of("player", name, "count", Integer.toString(ids.size()), "what", everything ? "все" : args[2]);
    if (online != null) {
      var set = seen.get(online.getUniqueId());
      if (set == null) throw new IllegalArgumentException("waystones.seen-not-loaded");
      if (open) set.addAll(ids);
      else set.removeAll(ids);
      persistSeen(online.getUniqueId(), set);
      refreshLabels(online);
      lang.send(admin, open ? "waystones.opened-for" : "waystones.closed-for", values);
      return;
    }
    UUID id = target.getUniqueId();
    store
        .profile(id, "waystones-seen")
        .whenComplete(
            (value, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.send(admin, "errors.storage");
                        return;
                      }
                      var set = new HashSet<String>();
                      value.ifPresent(csv -> { for (String part : csv.split(",")) if (!part.isBlank()) set.add(part.trim()); });
                      if (open) set.addAll(ids);
                      else set.removeAll(ids);
                      persistSeen(id, set);
                      lang.send(admin, open ? "waystones.opened-for" : "waystones.closed-for", values);
                    }));
  }

  public List<String> suggestions(Player p, String[] args) {
    if (!admin(p)) return args.length <= 1 ? List.of("cancel", "отмена") : List.of();
    if (args.length <= 1)
      return List.of(
          "create", "создать", "edit", "изменить", "models", "модели", "open", "close", "cancel", "отмена");
    if (args.length == 2 && Set.of("open", "close", "открыть", "закрыть").contains(args[0].toLowerCase(java.util.Locale.ROOT)))
      return Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
    if (args.length == 3 && Set.of("open", "close", "открыть", "закрыть").contains(args[0].toLowerCase(java.util.Locale.ROOT))) {
      var out = new ArrayList<String>(numbers.values().stream().sorted().map(String::valueOf).toList());
      out.add("all");
      return out;
    }
    if (args.length == 2 && Set.of("edit", "изменить").contains(args[0]))
      return numbers.values().stream().sorted().map(String::valueOf).toList();
    return List.of();
  }

  /**
   * A price as a MiniMessage fragment: one glyph and count per coin denomination (white before each glyph, gui_gen RULE 10),
   * or a short name when ItemsAdder has no image for the coin. Zero is "free".
   */
  private String coins(long amount) {
    if (amount <= 0) return "Бесплатно";
    java.util.List<dev.lovelace.lovecore.api.economy.Denomination> denominations = null;
    try {
      denominations = love.economy().map(LoveEconomy::allDenominations).orElse(null);
    } catch (RuntimeException unavailable) {
      // A price in a menu must never break the menu: the standard denominations are used instead.
    }
    var out = new StringBuilder();
    for (var part : dev.lovelace.loveessential.carriage.CarriageRules.split(amount, denominations)) {
      if (out.length() > 0) out.append(' ');
      String token = "%img_" + part.coin() + "%";
      String glyph = ItemsAdderFonts.resolve(token);
      if (glyph.equals(token)) out.append("<white>").append(part.count()).append(' ').append(part.coin().replace("_coin", "")).append("</white>");
      else out.append(glyph).append(" <white>").append(part.count()).append("</white>");
    }
    return out.toString();
  }

  private Component text(String value, Map<String, String> vars) {
    return lang.renderText(value, vars);
  }

  private Menu menu(Player p, String screen, Object context) {
    sessions.put(p.getUniqueId(), new Object());
    var m = new Menu("waystones." + screen, List.of(screen, context));
    String nodeId =
        context instanceof String id
            ? id
            : context instanceof List<?> parts && !parts.isEmpty()
                ? String.valueOf(parts.getFirst())
                : "";
    if (nodeId.matches("[1-9][0-9]{0,9}") && nodes.containsKey(nodeId))
      m.variables = Map.of("name", node(nodeId).name());
    int size =
        screen.equals("list")
                || screen.equals("models")
                || screen.equals("routes")
                || screen.equals("travel")
            ? 54
            : 27;
    m.inventory =
        Bukkit.createInventory(
            m, size, text(setting(screen, "title", "<gold>Путевые столбы"), m.variables));
    m.allowed = who -> enabled() && love.authenticated(who);
    MenuStyle.frame(m.inventory);
    m.inventory.setItem(
        size - 1,
        MenuStyle.head(head(), lang.render("gui.close"), List.of(lang.render("gui.click.close"))));
    m.actions.put(size - 1, p::closeInventory);
    return m;
  }

  private String setting(String screen, String field, String fallback) {
    return plugin
        .getConfig()
        .getString("waystones.gui.menus.waystones-" + screen + "." + field, fallback);
  }

  private String head() {
    return plugin
        .getConfig()
        .getString(
            "waystones.gui.texture",
            "bd69e06e5dadfd84e5f3d1c21063f2553b2fa945ee1d4d7152fdc5425bc12a9");
  }

  private void card(
      Menu m,
      int slot,
      String title,
      List<String> lore,
      Map<String, String> vars,
      Runnable action) {
    m.inventory.setItem(
        slot,
        MenuStyle.head(head(), text(title, vars), lore.stream().map(s -> text(s, vars)).toList()));
    if (action != null) m.actions.put(slot, action);
  }

  private void button(Menu m, int slot, String id, Runnable action) {
    String path = "waystones.gui.buttons." + id;
    card(
        m,
        slot,
        plugin.getConfig().getString(path + ".title", id),
        plugin.getConfig().getStringList(path + ".lore"),
        Map.of(),
        action);
  }

  private void back(Menu m, Runnable action) {
    button(m, m.inventory.getSize() - 2, "back", action);
  }

  private void pages(Menu m, int page, int count, IntConsumer open) {
    // Pagination is a header control (gui_gen): the side columns stay empty.
    if (page > 0) button(m, 1, "previous", () -> open.accept(page - 1));
    if ((page + 1) * 21 < count) button(m, 5, "next", () -> open.accept(page + 1));
  }

  private int page(int page, int count) {
    return Math.clamp(page, 0, Math.max(0, (count - 1) / 21));
  }

  // ---- size ----------------------------------------------------------------------------

  private List<Double> sizePresets() {
    var out = new ArrayList<Double>();
    for (Object v : plugin.getConfig().getList("waystones.render.size-presets", List.of()))
      try {
        double d = Double.parseDouble(v.toString());
        if (d >= Waystone.MIN_SIZE && d <= Waystone.MAX_SIZE) out.add(d);
      } catch (NumberFormatException skip) {
        // A bad preset is ignored; the defaults below keep the dialog usable.
      }
    return out.isEmpty() ? List.of(.5, 1.0, 1.5, 2.0, 2.5, 3.0) : out;
  }

  private static String sizeLabel(double size) {
    return "×" + (size == Math.rint(size) ? Long.toString((long) size) : Double.toString(size));
  }

  private List<NativeDialogs.Field> sizeFields(double current) {
    var labels = new ArrayList<String>();
    for (double d : sizePresets()) labels.add(sizeLabel(d));
    String custom = lang.text("waystones.size-custom-option");
    labels.add(custom);
    String selected = labels.contains(sizeLabel(current)) ? sizeLabel(current) : custom;
    return List.of(
        NativeDialogs.Field.select("size", lang.render("waystones.size"), selected, labels),
        ui.text("size_custom", "waystones.size-custom", Double.toString(current), 8));
  }

  /** Labels of the discovery modes in the editor: the module default first, then open / near / click / paid. */
  private List<String> discoveryLabels() {
    return List.of(
        lang.text("waystones.act-default"),
        lang.text("waystones.act-open"),
        lang.text("waystones.act-near"),
        lang.text("waystones.act-click"),
        lang.text("waystones.act-paid"),
        lang.text("waystones.act-near-click"));
  }

  private static String trimNumber(double value) {
    return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
  }

  /** The stone's own walk-up radius from the editor: 0 (module default) up to {@link Waystone#MAX_RADIUS}. */
  private static double chosenRadius(Map<String, String> values) {
    try {
      double v = Double.parseDouble(values.get("radius").strip().replace(',', '.'));
      if (v >= 0 && v <= Waystone.MAX_RADIUS) return v;
    } catch (NumberFormatException invalid) {
      // reported below with the field name
    }
    throw new IllegalArgumentException("waystones.route-invalid-radius");
  }

  private double chosenSize(Map<String, String> values) {
    String picked = values.get("size");
    if (!picked.equals(lang.text("waystones.size-custom-option")))
      return Double.parseDouble(picked.substring(1));
    try {
      double d = decimal(values.get("size_custom"));
      if (d >= Waystone.MIN_SIZE && d <= Waystone.MAX_SIZE) return d;
    } catch (NumberFormatException invalid) {
      // fall through to the shared message
    }
    throw new IllegalArgumentException("waystones.size-invalid");
  }

  /** Render profile with this stone's own multiplier applied, capped so a stone stays loadable. */
  private WaystoneRender profileFor(Waystone n) {
    var base = renderProfile(n.style(), n.model());
    double factor = Math.min(n.factor(), Math.max(.05, 8 / base.scale()));
    return base.scaled(factor);
  }

  /** Keeps the arrival point out of the (possibly enlarged) interaction box. */
  private Position clearOfModel(Waystone n, Position arrival) {
    var profile = profileFor(n);
    double radius = profile.width() * profile.effective() / 2 + 1;
    var anchor = n.anchor().location();
    var at = arrival.location();
    if (!at.getWorld().equals(anchor.getWorld())) return arrival;
    double dx = at.getX() - anchor.getX(), dz = at.getZ() - anchor.getZ();
    if (Math.sqrt(dx * dx + dz * dz) >= radius) return arrival;
    var moved = anchor.clone().add(anchor.getDirection().setY(0).normalize().multiply(radius));
    moved.setYaw(at.getYaw());
    moved.setPitch(at.getPitch());
    return Position.of(moved);
  }

  // ---- routes --------------------------------------------------------------------------

  private double distance(Waystone a, Waystone b) {
    var x = a.anchor().location();
    var y = b.anchor().location();
    return x.getWorld().equals(y.getWorld()) ? x.distance(y) : Double.MAX_VALUE;
  }

  private String distanceText(Waystone a, Waystone b) {
    double d = distance(a, b);
    return d == Double.MAX_VALUE ? lang.text("waystones.other-world") : Math.round(d) + "";
  }

  private long suggestedCost(Waystone a, Waystone b) {
    var cfg = plugin.getConfig();
    double d = distance(a, b);
    if (d == Double.MAX_VALUE) return Math.max(0, cfg.getLong("waystones.route-defaults.cross-world-cost", 0));
    return Math.max(
        0, Math.round(d / 100 * cfg.getDouble("waystones.route-defaults.cost-per-100-blocks", 0)));
  }

  private static boolean hasRoute(Waystone from, Waystone to) {
    return from.routes().stream().anyMatch(r -> r.target().equals(to.id()));
  }

  private String linkStatus(Waystone from, Waystone to) {
    boolean out = hasRoute(from, to), back = hasRoute(to, from);
    return lang.text(
        out && back
            ? "waystones.dir-both"
            : out ? "waystones.dir-out" : back ? "waystones.dir-back" : "waystones.dir-none");
  }

  private static long number(Map<String, String> values, String field, long min, long max) {
    try {
      long v = Long.parseLong(values.get(field).strip());
      if (v >= min && v <= max) return v;
    } catch (NumberFormatException invalid) {
      // reported below with the field name
    }
    throw new IllegalArgumentException("waystones.route-invalid-" + field);
  }

  private static Waystone withRoute(Waystone n, Waystone.Route route) {
    var list = new ArrayList<>(n.routes());
    list.removeIf(a -> a.target().equals(route.target()));
    list.add(route);
    return n.withRoutes(list);
  }

  private static Waystone withoutRoute(Waystone n, String target) {
    return n.withRoutes(n.routes().stream().filter(a -> !a.target().equals(target)).toList());
  }

  /**
   * Saves {@code first}, then {@code second}; if the second write fails the first is restored, so
   * a two-way link is never left half made.
   */
  private void saveBoth(
      Player p, Waystone first, Waystone second, Runnable after) {
    var before = node(first.id());
    long firstRevision = nodes.get(first.id()).revision();
    var secondDoc = nodes.get(second.id());
    save(
        p,
        first,
        firstRevision,
        () -> {
          if (nodes.get(second.id()) != secondDoc) {
            restore(p, before);
            return;
          }
          save(p, second, secondDoc.revision(), after, () -> restore(p, before));
        },
        null);
  }

  private void restore(Player p, Waystone before) {
    var doc = nodes.get(before.id());
    if (doc == null) return;
    lang.send(p, "waystones.route-rollback");
    save(p, before, doc.revision(), () -> {}, null);
  }

  private void list(Player p, int requested) {
    staff(p);
    var list = List.copyOf(all());
    int page = page(requested, list.size());
    var m = menu(p, "list", page);
    for (int i = page * 21; i < Math.min(list.size(), (page + 1) * 21); i++) {
      var n = list.get(i);
      var world = Bukkit.getWorld(n.anchor().world());
      var at = n.anchor().location();
      card(
          m,
          MenuStyle.CONTENT[i % 21],
          setting("list", "entry-title", "<gold><name> · №<id>"),
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-list.entry-lore"),
          Map.of(
              "name", n.name(),
              "id", Integer.toString(number(n.id())),
              "world", world == null ? "?" : world.getName(),
              "pos", Math.round(at.getX()) + " " + Math.round(at.getY()) + " " + Math.round(at.getZ()),
              "routes", Integer.toString(n.routes().size()),
              "model", modelLabel(n),
              "size", sizeLabel(n.factor())),
          () -> editor(p, n.id()));
    }
    if (list.isEmpty())
      card(
          m,
          22,
          setting("list", "empty-title", "<gray>Столбов пока нет"),
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-list.empty-lore"),
          Map.of(),
          null);
    button(m, 2, "create", () -> create(p));
    button(m, 3, "models", () -> modelMenu(p, 0, () -> list(p, page)));
    pages(m, page, list.size(), a -> list(p, a));
    MenuStyle.open(p, m.inventory);
  }

  private void create(Player p) {
    staff(p);
    sessions.put(p.getUniqueId(), new Object());
    var fields = new ArrayList<NativeDialogs.Field>();
    fields.add(NativeDialogs.Field.text("name", lang.render("waystones.name"), "Путевой столб", 64));
    fields.add(
        NativeDialogs.Field.select(
            "style",
            lang.render("waystones.style"),
            modelChoices().contains("Каменный") ? "Каменный" : modelChoices().getFirst(),
            modelChoices()));
    fields.add(
        NativeDialogs.Field.select(
            "direction",
            lang.render("waystones.direction"),
            "Север",
            List.of("Север", "Восток", "Юг", "Запад")));
    fields.addAll(sizeFields(1));
    fields.add(NativeDialogs.Field.text("model", lang.render("waystones.model"), "", 128));
    ui.show(
        p,
        "waystones.create",
        "waystones.create-help",
        fields,
        List.of(
            ui.button(
                "create",
                "waystones.place",
                v -> {
                  staff(p);
                  if (!Bypass.active(p)
                      && nodes.size() + writing.size()
                          >= plugin.getConfig().getInt("waystones.max-stones", 100))
                    throw new IllegalArgumentException("waystones.limit");
                  Model chosen = chosenModel(v.get("style"), v.get("model"));
                  String style = chosen.style();
                  double size = chosenSize(v);
                  float yaw =
                      switch (v.get("direction")) {
                        case "Восток" -> 270;
                        case "Юг" -> 0;
                        case "Запад" -> 90;
                        default -> 180;
                      };
                  var at = p.getLocation().getBlock().getLocation().add(.5, 0, .5);
                  at.setYaw(yaw);
                  if (all().stream()
                      .anyMatch(
                          n ->
                              n.anchor().world().equals(at.getWorld().getUID())
                                  && n.anchor().location().distanceSquared(at) < 4))
                    throw new IllegalArgumentException("waystones.overlap");
                  if (style.equals("itemsadder")) customItem(chosen.item());
                  var arrival = at.clone().add(at.getDirection().multiply(2));
                  if (v.get("name").isBlank())
                    throw new IllegalArgumentException("waystones.invalid");
                  Object session = sessions.get(p.getUniqueId());
                  store
                      .nextSequence("waystone", Integer.MAX_VALUE)
                      .whenComplete(
                          (number, error) ->
                              main.execute(
                                  () -> {
                                    if (!p.isOnline()
                                        || !enabled()
                                        || session != sessions.get(p.getUniqueId())) return;
                                    if (error != null) {
                                      lang.send(p, "errors.storage");
                                      return;
                                    }
                                    String id = number.toString();
                                    if (!Bypass.active(p)
                                        && nodes.size() + writing.size()
                                            >= plugin.getConfig().getInt("waystones.max-stones", 100)) {
                                      lang.send(p, "waystones.limit");
                                      return;
                                    }
                                    var draft =
                                        new Waystone(
                                            id,
                                            v.get("name"),
                                            Position.of(at),
                                            Position.of(arrival),
                                            style,
                                            chosen.item(),
                                            List.of(),
                                            size);
                                    var n = draft.withArrival(clearOfModel(draft, draft.arrival()));
                                    save(
                                        p,
                                        n,
                                        0,
                                        () -> {
                                          lang.send(p, "waystones.next-step");
                                          editor(p, id);
                                        });
                                  }));
                }),
            ui.button("back", "common.back", v -> list(p, 0))),
        this::admin);
  }

  /**
   * Moves the stone to the administrator's block (2026-12-08). Number, routes, model and settings stay; the arrival point keeps
   * its offset from the stone. The same two-block rule as for a new stone applies, and the stone itself is not a neighbour.
   */
  private void relocate(Player p, String id) {
    staff(p);
    var n = node(id);
    var at = p.getLocation().getBlock().getLocation().add(.5, 0, .5);
    at.setYaw(n.anchor().yaw());
    if (all().stream()
        .anyMatch(
            other ->
                !other.id().equals(id)
                    && other.anchor().world().equals(at.getWorld().getUID())
                    && other.anchor().location().distanceSquared(at) < 4))
      throw new IllegalArgumentException("waystones.overlap");
    var from = n.anchor();
    var moved = n.withAnchor(Position.of(at));
    var arrival = n.arrival();
    // Keep the arrival's offset when both points are in one world, otherwise stand it two blocks in front of the new place.
    Position next =
        from.world().equals(arrival.world()) && from.world().equals(at.getWorld().getUID())
            ? new Position(
                arrival.world(),
                at.getX() + (arrival.x() - from.x()),
                at.getY() + (arrival.y() - from.y()),
                at.getZ() + (arrival.z() - from.z()),
                arrival.yaw(),
                arrival.pitch())
            : Position.of(at.clone().add(at.getDirection().setY(0).normalize().multiply(2)));
    save(p, moved.withArrival(clearOfModel(moved, next)), nodes.get(id).revision(), () -> editor(p, id));
  }

  private void editor(Player p, String id) {
    staff(p);
    var n = node(id);
    var m = menu(p, "editor", id);
    m.allowed = who -> enabled() && admin(who) && nodes.containsKey(id) && node(id) == n;
    m.reopen = () -> editor(p, id);
    // Five actions in the middle of the work row (slots 9-17 of a 27-slot menu), in the order an
    // administrator normally goes: look, directions, arrival, turn, visit.
    // Six buttons now; the side walls stay empty and the gap sits in the middle.
    int[] columns = {1, 2, 3, 5, 6, 7};
    button(m, 9 + columns[0], "appearance", () -> appearance(p, n));
    button(m, 9 + columns[1], "directions", () -> routes(p, id, 0));
    button(
        m,
        9 + columns[2],
        "arrival",
        () ->
            save(
                p,
                n.withArrival(Position.of(p.getLocation())),
                nodes.get(id).revision(),
                () -> editor(p, id)));
    button(
        m,
        9 + columns[3],
        "move",
        () -> relocate(p, id));
    button(
        m,
        9 + columns[4],
        "rotate",
        () -> {
          var a = n.anchor();
          save(
              p,
              n.withAnchor(
                  new Position(a.world(), a.x(), a.y(), a.z(), (a.yaw() + 90) % 360, 0)),
              nodes.get(id).revision(),
              () -> editor(p, id));
        });
    button(m, 9 + columns[5], "visit", () -> p.teleport(n.arrival().location()));
    // Deleting is a header control, away from the everyday buttons.
    button(
        m,
        4,
        "delete",
        () ->
            ui.show(
                p,
                "waystones.delete",
                "waystones.delete-help",
                List.of(),
                List.of(
                    ui.button("delete", "gui.remove", v -> remove(p, n)),
                    ui.button("back", "common.back", v -> editor(p, id))),
                this::admin));
    MenuStyle.open(p, m.inventory);
  }

  private void appearance(Player p, Waystone n) {
    staff(p);
    var doc = nodes.get(n.id());
    List<String> styles = new ArrayList<>(modelChoices());
    String selected = modelLabel(n);
    // Preserve a manually selected legacy model if its catalog entry was removed.
    if (!styles.contains(selected)) styles.add(selected);
    var fields = new ArrayList<NativeDialogs.Field>();
    fields.add(ui.text("name", "waystones.name", n.name(), 64));
    fields.add(NativeDialogs.Field.select("style", lang.render("waystones.style"), selected, styles));
    fields.addAll(sizeFields(n.factor()));
    fields.add(ui.text("model", "waystones.model", n.model(), 128));
    var modes = discoveryLabels();
    String currentMode =
        n.activation() == null || n.activation().isBlank()
            ? modes.get(0)
            : modes.get(1 + Waystone.EDITOR_MODES.indexOf(n.activation()));
    fields.add(
        NativeDialogs.Field.select(
            "activation", lang.render("waystones.activation"), currentMode, modes));
    fields.add(ui.text("act_cost", "waystones.activation-cost", "" + n.activationCost(), 10));
    String shown = lang.text("waystones.hidden-shown");
    String hiddenLabel = lang.text("waystones.hidden-hidden");
    fields.add(
        NativeDialogs.Field.select(
            "hidden",
            lang.render("waystones.hidden"),
            n.hidden() ? hiddenLabel : shown,
            List.of(shown, hiddenLabel)));
    var particleLabels =
        List.of(
            lang.text("waystones.particles-default"),
            lang.text("waystones.particles-on"),
            lang.text("waystones.particles-off"));
    String particleNow =
        particleLabels.get(
            n.particles() == null || n.particles().isEmpty() ? 0 : n.particles().equals("on") ? 1 : 2);
    fields.add(
        NativeDialogs.Field.select(
            "particles", lang.render("waystones.particles"), particleNow, particleLabels));
    fields.add(ui.text("radius", "waystones.radius", trimNumber(n.radius()), 6));
    ui.show(
        p,
        "waystones.appearance",
        "waystones.appearance-help",
        fields,
        List.of(
            ui.button(
                "save",
                "content.save",
                v -> {
                  staff(p);
                  if (nodes.get(n.id()) != doc)
                    throw new IllegalArgumentException("waystones.changed");
                  Model chosen = chosenModel(v.get("style"), v.get("model"));
                  String style = chosen.style();
                  if (style.equals("itemsadder")) customItem(chosen.item());
                  int modeIndex = Math.max(0, modes.indexOf(v.get("activation")));
                  String mode = modeIndex == 0 ? "" : Waystone.EDITOR_MODES.get(modeIndex - 1);
                  long cost = number(v, "act_cost", 0, 1_000_000_000L);
                  var next =
                      n.withAppearance(
                              v.get("name"), style, chosen.item(), chosenSize(v), n.arrival())
                          .withDiscovery(mode, cost, hiddenLabel.equals(v.get("hidden")))
                          .withExtras(
                              List.of("", "on", "off").get(Math.max(0, particleLabels.indexOf(v.get("particles")))),
                              chosenRadius(v));
                  save(
                      p,
                      next.withArrival(clearOfModel(next, n.arrival())),
                      doc.revision(),
                      () -> editor(p, n.id()));
                }),
            ui.button("back", "common.back", v -> editor(p, n.id()))),
        this::admin);
  }

  private void routes(Player p, String source, int requested) {
    staff(p);
    var n = node(source);
    var targets =
        all().stream()
            .filter(t -> !t.id().equals(source))
            .sorted(
                Comparator.<Waystone>comparingDouble(t -> distance(n, t))
                    .thenComparing(t -> t.anchor().world().toString())
                    .thenComparing(Waystone::name))
            .toList();
    int page = page(requested, targets.size());
    var m = menu(p, "routes", List.of(source, page));
    m.allowed = who -> enabled() && admin(who) && nodes.containsKey(source) && node(source) == n;
    m.reopen = () -> routes(p, source, page);
    for (int i = page * 21; i < Math.min(targets.size(), (page + 1) * 21); i++) {
      var target = targets.get(i);
      var route =
          n.routes().stream().filter(r -> r.target().equals(target.id())).findFirst().orElse(null);
      var world = Bukkit.getWorld(target.anchor().world());
      card(
          m,
          MenuStyle.CONTENT[i % 21],
          setting("routes", "entry-title", "<gold><name>"),
          plugin
              .getConfig()
              .getStringList(
                  "waystones.gui.menus.waystones-routes."
                      + (route != null ? "linked-lore" : "unlinked-lore")),
          Map.of(
              "name", target.name(),
              "world", world == null ? "?" : world.getName(),
              "distance", distanceText(n, target),
              "status", linkStatus(n, target),
              "cost", route == null ? "—" : Long.toString(route.cost()),
              "warmup", route == null ? "—" : Integer.toString(route.warmup()),
              "cooldown", route == null ? "—" : Integer.toString(route.cooldown())),
          () -> routeForm(p, n, target, page));
    }
    if (targets.isEmpty())
      card(
          m,
          22,
          setting("routes", "empty-title", "<gray>Других столбов нет"),
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-routes.empty-lore"),
          Map.of(),
          null);
    long missing =
        targets.stream()
            .filter(t -> distance(n, t) != Double.MAX_VALUE && (!hasRoute(n, t) || !hasRoute(t, n)))
            .count();
    if (missing > 0)
      button(m, 4, "link-all", () -> linkAll(p, source, page));
    pages(m, page, targets.size(), a -> routes(p, source, a));
    MenuStyle.open(p, m.inventory);
  }

  /** Links this stone with every other stone in its world, both ways, with default settings. */
  private void linkAll(Player p, String source, int page) {
    staff(p);
    var n = node(source);
    var targets =
        all().stream()
            .filter(t -> !t.id().equals(source) && distance(n, t) != Double.MAX_VALUE)
            .filter(t -> !hasRoute(n, t) || !hasRoute(t, n))
            .toList();
    ui.show(
        p,
        lang.render("waystones.link-all"),
        lang.render(
            "waystones.link-all-help", Map.of("count", Integer.toString(targets.size()))),
        List.of(),
        List.of(
            ui.button(
                "link",
                "waystones.link-all-confirm",
                v -> linkNext(p, source, new ArrayDeque<>(targets.stream().map(Waystone::id).toList()), page)),
            ui.button("back", "common.back", v -> routes(p, source, page))),
        this::admin);
  }

  private void linkNext(Player p, String source, Deque<String> queue, int page) {
    staff(p);
    if (queue.isEmpty()) {
      routes(p, source, page);
      return;
    }
    var a = node(source);
    var b = nodes.get(queue.peek()) == null ? null : node(queue.peek());
    queue.poll();
    if (b == null) {
      linkNext(p, source, queue, page);
      return;
    }
    var cfg = plugin.getConfig();
    int warmup = cfg.getInt("waystones.route-defaults.warmup", 3);
    int cooldown = cfg.getInt("waystones.route-defaults.cooldown", 30);
    Waystone nextA = hasRoute(a, b) ? a : withRoute(a, new Waystone.Route(b.id(), suggestedCost(a, b), warmup, cooldown, ""));
    Waystone nextB = hasRoute(b, a) ? b : withRoute(b, new Waystone.Route(a.id(), suggestedCost(b, a), warmup, cooldown, ""));
    saveBoth(p, nextA, nextB, () -> linkNext(p, source, queue, page));
  }

  private void routeForm(Player p, Waystone n, Waystone target, int page) {
    staff(p);
    var doc = nodes.get(n.id());
    var targetDoc = nodes.get(target.id());
    var cfg = plugin.getConfig();
    var existing = n.routes().stream().filter(v -> v.target().equals(target.id())).findFirst();
    var r =
        existing.orElse(
            new Waystone.Route(
                target.id(),
                suggestedCost(n, target),
                cfg.getInt("waystones.route-defaults.warmup", 3),
                cfg.getInt("waystones.route-defaults.cooldown", 30),
                ""));
    String both = lang.text("waystones.route-both"), one = lang.text("waystones.route-one");
    // Making a link two-way is the usual wish, so a new link offers it first.
    String mode = existing.isPresent() && !hasRoute(target, n) ? one : both;
    var buttons = new ArrayList<NativeDialogs.Button>();
    buttons.add(
        ui.button(
            "save",
            "content.save",
            v -> {
              staff(p);
              if (nodes.get(n.id()) != doc
                  || nodes.get(target.id()) != targetDoc
                  || !nodes.containsKey(target.id()))
                throw new IllegalArgumentException("waystones.changed");
              String permission = v.get("permission").strip();
              if (permission.length() > 128)
                throw new IllegalArgumentException("waystones.route-invalid-permission");
              long cost = number(v, "cost", 0, 1_000_000_000L);
              int warmup = (int) number(v, "warmup", 0, 300);
              int cooldown = (int) number(v, "cooldown", 0, 86400);
              var forward = withRoute(n, new Waystone.Route(target.id(), cost, warmup, cooldown, permission));
              if (v.get("mode").equals(both))
                saveBoth(
                    p,
                    forward,
                    withRoute(target, new Waystone.Route(n.id(), cost, warmup, cooldown, permission)),
                    () -> routes(p, n.id(), page));
              else save(p, forward, doc.revision(), () -> routes(p, n.id(), page));
            }));
    if (existing.isPresent())
      buttons.add(
          ui.button(
              "delete",
              "waystones.unlink",
              v -> {
                staff(p);
                if (nodes.get(n.id()) != doc || nodes.get(target.id()) != targetDoc)
                  throw new IllegalArgumentException("waystones.changed");
                var forward = withoutRoute(n, target.id());
                if (v.get("mode").equals(both) && hasRoute(target, n))
                  saveBoth(p, forward, withoutRoute(target, n.id()), () -> routes(p, n.id(), page));
                else save(p, forward, doc.revision(), () -> routes(p, n.id(), page));
              }));
    buttons.add(ui.button("back", "common.back", v -> routes(p, n.id(), page)));
    ui.show(
        p,
        lang.render("waystones.route-title", Map.of("from", n.name(), "to", target.name())),
        lang.render("waystones.route-help"),
        List.of(
            NativeDialogs.Field.select(
                "mode", lang.render("waystones.route-mode"), mode, List.of(both, one)),
            ui.text("cost", "waystones.cost", "" + r.cost(), 10),
            ui.text("warmup", "waystones.warmup", "" + r.warmup(), 3),
            ui.text("cooldown", "waystones.cooldown", "" + r.cooldown(), 5),
            ui.text("permission", "waystones.permission", r.permission(), 128)),
        buttons,
        this::admin);
  }

  private void save(Player p, Waystone n, long expected, Runnable after) {
    save(p, n, expected, after, null);
  }

  /** {@code failed} runs when the write did not happen (storage error or a busy stone). */
  private void save(Player p, Waystone n, long expected, Runnable after, Runnable failed) {
    staff(p);
    if (!writing.add(n.id())) {
      if (failed != null) failed.run();
      return;
    }
    Object session = sessions.get(p.getUniqueId());
    store
        .save(KIND, n.id(), expected, n, p.getUniqueId().toString())
        .thenCompose(
            revision ->
                store
                    .waystoneNumbers(List.of(n.id()))
                    .thenApply(assigned -> new Saved(revision, assigned.get(n.id()))))
        .whenComplete(
            (revision, error) ->
                main.execute(
                    () -> {
                      writing.remove(n.id());
                      if (error != null) {
                        if (p.isOnline()) lang.send(p, "errors.storage");
                        if (failed != null) failed.run();
                        return;
                      }
                      numbers.put(n.id(), revision.number());
                      nodes.put(n.id(), new SqliteStore.Document<>(n.id(), revision.revision(), n));
                      retries.remove(n.id());
                      removeModel(n.id());
                      if (p.isOnline() && session == sessions.get(p.getUniqueId()) && enabled())
                        after.run();
                    }));
  }

  private void remove(Player p, Waystone n) {
    staff(p);
    var doc = nodes.get(n.id());
    if (doc == null || doc.value() != n || !writing.add(n.id()))
      throw new IllegalArgumentException("waystones.changed");
    store
        .delete(KIND, n.id(), doc.revision(), p.getUniqueId().toString())
        .whenComplete(
            (v, e) ->
                main.execute(
                    () -> {
                      writing.remove(n.id());
                      if (e != null) {
                        if (p.isOnline()) lang.send(p, "errors.storage");
                        return;
                      }
                      nodes.remove(n.id());
                      numbers.remove(n.id());
                      retries.remove(n.id());
                      removeModel(n.id());
                      if (p.isOnline() && enabled()) list(p, 0);
                    }));
  }

  // ---------------------------------------------------------------- discovery (2026-11-30)

  private boolean discovery() {
    return plugin.getConfig().getBoolean("waystones.discovery.enabled", true);
  }

  /** The stone's own mode, or the module default when the stone has none; unknown values fall back to a click. */
  private String modeOf(Waystone n) {
    String mode = n.activation();
    if (mode == null || mode.isBlank())
      mode = plugin.getConfig().getString("waystones.discovery.default-mode", "click");
    return Waystone.ACTIVATIONS.contains(mode) ? mode : "click";
  }

  private long openCost(Waystone n) {
    return n.activationCost() > 0
        ? n.activationCost()
        : Math.max(0, plugin.getConfig().getLong("waystones.discovery.default-cost", 100));
  }

  /** Whether the player may use the stone: discovery is off, the stone is always open, or the player opened it. */
  private boolean opened(Player p, Waystone n) {
    if (!discovery() || modeOf(n).equals("open") || Bypass.active(p)) return true;
    var set = seen.get(p.getUniqueId());
    return set != null && set.contains(n.id());
  }

  private void persistSeen(UUID player, Set<String> set) {
    store
        .profile(player, "waystones-seen", String.join(",", new TreeSet<>(set)))
        .whenComplete(
            (v, e) -> {
              if (e != null)
                plugin
                    .getLogger()
                    .warning("Не удалось сохранить открытые путевые столбы игрока " + player + ": " + e);
            });
  }

  private void loadSeen(Player p) {
    loadSeen(p, 0);
  }

  /**
   * Reads the player's opened stones. A newer load of the same player (quit and rejoin) wins over an older callback,
   * and one failed read is retried after five seconds; without the set the player could not use any closed stone.
   */
  private void loadSeen(Player p, int attempt) {
    Object token = new Object();
    seenLoads.put(p.getUniqueId(), token);
    store
        .profile(p.getUniqueId(), "waystones-seen")
        .whenComplete(
            (value, e) ->
                main.execute(
                    () -> {
                      if (closed || !p.isOnline() || seenLoads.get(p.getUniqueId()) != token) return;
                      if (e != null) {
                        if (attempt < 2) {
                          Bukkit.getScheduler().runTaskLater(plugin, () -> loadSeen(p, attempt + 1), 100L);
                        } else {
                          lang.send(p, "errors.storage");
                        }
                        return;
                      }
                      var set = new HashSet<String>();
                      value.ifPresent(
                          csv -> {
                            for (String id : csv.split(",")) if (!id.isBlank()) set.add(id.trim());
                          });
                      seen.put(p.getUniqueId(), set);
                      plugin
                          .getLogger()
                          .fine(
                              "[Waystones] loadSeen "
                                  + p.getName()
                                  + " ("
                                  + p.getUniqueId()
                                  + "): "
                                  + set);
                      refreshLabels(p);
                    }));
  }

  /** Opens the stone for the player and tells them; does nothing when it is already open or the data is not loaded. */
  private boolean discover(Player p, Waystone n) {
    var set = seen.get(p.getUniqueId());
    if (set == null || !set.add(n.id())) return false;
    plugin
        .getLogger()
        .fine(
            "[Waystones] discover "
                + p.getName()
                + " -> #"
                + n.id()
                + " ("
                + n.name()
                + ", mode="
                + modeOf(n)
                + ")");
    persistSeen(p.getUniqueId(), set);
    lang.send(p, "waystones.discovered", Map.of("name", n.name()));
    p.playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, .6f, 1.5f);
    p.spawnParticle(
        Particle.END_ROD, n.anchor().location().add(0, 1.2, 0), 24, .3, .6, .3, .02);
    animateOpening(p, n);
    updateLabels(p, n.id());
    return true;
  }

  /**
   * The opening show (2026-12-08): a rising particle spiral around the stone with a bell and a chime on top of the beacon
   * sound. Only the player who opened it sees it. The task stops when the player leaves, the module closes or the
   * stone is gone, so it never outlives its audience.
   */
  private void animateOpening(Player p, Waystone n) {
    var cfg = plugin.getConfig();
    if (!cfg.getBoolean("waystones.discovery.animation.enabled", true)) return;
    int ticks = Math.clamp(cfg.getInt("waystones.discovery.animation.ticks", 30), 5, 100);
    Particle type;
    try {
      type = Particle.valueOf(cfg.getString("waystones.discovery.animation.particle", "END_ROD").toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException e) {
      type = Particle.END_ROD;
    }
    final Particle shown = type;
    var base = n.anchor().location();
    double height = Math.max(1, n.factor() * 2);
    p.playSound(base, Sound.BLOCK_BELL_USE, .7f, 1.2f);
    var task = new org.bukkit.scheduler.BukkitRunnable() {
      int tick;

      @Override
      public void run() {
        if (closed || !p.isOnline() || !nodes.containsKey(n.id()) || tick >= ticks) {
          cancel();
          return;
        }
        double progress = tick / (double) ticks, angle = tick * .55;
        for (int arm = 0; arm < 2; arm++) {
          double a = angle + arm * Math.PI;
          p.spawnParticle(shown, base.getX() + Math.cos(a) * .9, base.getY() + progress * height, base.getZ() + Math.sin(a) * .9, 1, 0, 0, 0, 0);
        }
        if (tick == ticks / 2) p.playSound(base, Sound.BLOCK_AMETHYST_BLOCK_CHIME, .8f, 1.4f);
        tick++;
      }
    };
    task.runTaskTimer(plugin, 1L, 1L);
  }

  /** Shows the label that matches the player's state and hides the other one, for one stone. */
  private void updateLabels(Player p, String id) {
    var n = nodes.get(id);
    var open = openLabels.get(id);
    var locked = lockedLabels.get(id);
    if (n == null || open == null || locked == null) return;
    boolean isOpen = opened(p, n.value());
    setVisible(p, open, isOpen);
    // A stone marked "hidden" shows nothing to a player who has not opened it, not even its name.
    setVisible(p, locked, !isOpen && !n.value().hidden());
  }

  private void refreshLabels(Player p) {
    for (String id : List.copyOf(openLabels.keySet())) updateLabels(p, id);
  }

  private void setVisible(Player p, Entity e, boolean visible) {
    if (e == null || !e.isValid()) return;
    if (visible) p.showEntity(plugin, e);
    else p.hideEntity(plugin, e);
  }

  /** "near-click" opens by either: walking up (scan) or a click, so it joins the "near" scan (owner, 2026-12-09). */
  private static boolean isNearMode(String mode) {
    return mode.equals("near") || mode.equals("near-click");
  }

  /** Opens by walking up: checked once a second for every online player who has not opened a "near" stone yet. */
  private void scanNear() {
    if (!discovery() || !enabled()) return;
    double radius = plugin.getConfig().getDouble("waystones.discovery.radius", 4);
    double limit = radius * radius;
    // The stones that open by walking up, found once per scan instead of once per player and stone.
    var nearStones = new ArrayList<Waystone>();
    for (var d : nodes.values()) if (isNearMode(modeOf(d.value()))) nearStones.add(d.value());
    if (nearStones.isEmpty()) return;
    for (var p : Bukkit.getOnlinePlayers()) {
      var set = seen.get(p.getUniqueId());
      if (set == null || !love.authenticated(p)) continue;
      var at = p.getLocation();
      for (var n : nearStones) {
        if (set.contains(n.id()) || !p.getWorld().getUID().equals(n.anchor().world())) continue;
        double own = n.radius() > 0 ? n.radius() * n.radius() : limit;
        if (at.distanceSquared(n.anchor().location()) <= own) discover(p, n);
      }
    }
  }

  /**
   * Once a second: a closed stone sparkles for the players who have not opened it and are close enough to see it, so
   * it can be found from afar (2026-12-03). Per stone: "on"/"off" overrides the module default; hidden stones stay quiet.
   */
  private void pulseLocked() {
    var cfg = plugin.getConfig();
    if (!discovery() || !cfg.getBoolean("waystones.discovery.particles.enabled", true)) return;
    Particle type;
    try {
      type = Particle.valueOf(cfg.getString("waystones.discovery.particles.type", "END_ROD").toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException invalid) {
      type = Particle.END_ROD;
    }
    int count = Math.max(1, Math.min(40, cfg.getInt("waystones.discovery.particles.count", 8)));
    double range = Math.max(4, Math.min(64, cfg.getDouble("waystones.discovery.particles.range", 32)));
    double limit = range * range;
    boolean byDefault = true;
    for (var p : Bukkit.getOnlinePlayers()) {
      var set = seen.get(p.getUniqueId());
      if (set == null || !love.authenticated(p)) continue;
      var at = p.getLocation();
      for (var d : nodes.values()) {
        var n = d.value();
        if (set.contains(n.id()) || n.hidden() || modeOf(n).equals("open")) continue;
        boolean on = n.particles() == null || n.particles().isEmpty() ? byDefault : n.particles().equals("on");
        if (!on || !p.getWorld().getUID().equals(n.anchor().world())) continue;
        var spot = n.anchor().location();
        if (at.distanceSquared(spot) > limit) continue;
        p.spawnParticle(type, spot.add(0, 1.2 * n.factor(), 0), count, .35, .7 * n.factor(), .35, .01);
      }
    }
  }

  /** The player used the stone: open it first when it is closed (click, or a payment prompt), then show the travel menu. */
  public void use(Player p, String id) {
    var n = node(id);
    if (!opened(p, n)) {
      require(p);
      if (!near(p, n)) throw new IllegalArgumentException("waystones.nearby");
      if (seen.get(p.getUniqueId()) == null) throw new IllegalArgumentException("waystones.busy");
      String mode = modeOf(n);
      if (mode.equals("paid") && ticket.holds(p)) {
        // A ticket holder is not asked to pay for the stone; it is not marked opened, so losing the ticket costs nothing extra.
        travelMenu(p, id, 0);
        return;
      }
      if (mode.equals("paid")) {
        long cost = openCost(n);
        p.sendMessage(
            lang.renderText(lang.text("waystones.pay-prompt").replace("<cost>", coins(cost)), Map.of("name", n.name()))
                .append(Component.space())
                .append(
                    lang.render("waystones.pay-button")
                        .clickEvent(
                            net.kyori.adventure.text.event.ClickEvent.runCommand(
                                "/waystone pay " + number(n.id())))));
        return;
      }
      // "near" and "near-click" stones also open on a click, so a player who stands at one is never told to wait for the scan.
      discover(p, n);
    }
    travelMenu(p, id, 0);
  }

  /** {@code /waystone pay <number>}: pays the opening price of a closed "paid" stone. */
  private void pay(Player p, String number) {
    require(p);
    var n = node(byNumber(number));
    if (!near(p, n)) throw new IllegalArgumentException("waystones.nearby");
    if (opened(p, n) || !modeOf(n).equals("paid")) return;
    if (seen.get(p.getUniqueId()) == null) throw new IllegalArgumentException("waystones.busy");
    long cost = openCost(n);
    var economy = love.economy().orElse(null);
    if (cost > 0 && (economy == null || !economy.has(p, cost)))
      throw new IllegalArgumentException("waystones.no-funds");
    if (cost > 0 && !economy.charge(p, cost)) throw new IllegalArgumentException("waystones.no-funds");
    if (!discover(p, n) && cost > 0) economy.give(p, cost);
  }

  public void travelMenu(Player p, String source, int requested) {
    require(p);
    var n = node(source);
    if (!near(p, n)) throw new IllegalArgumentException("waystones.nearby");
    // A closed destination is shown grey ("not opened"), unless the stone is marked hidden: then it is not listed at all.
    var routes =
        n.routes().stream()
            .filter(r -> nodes.containsKey(r.target()))
            .filter(r -> travelOpen(p, node(r.target())) || !node(r.target()).hidden())
            .toList();
    int page = page(requested, routes.size());
    var m = menu(p, "travel", List.of(source, page));
    m.allowed = who -> enabled() && nodes.containsKey(source) && node(source) == n && near(who, n);
    m.reopen = () -> travelMenu(p, source, page);
    for (int i = page * 21; i < Math.min(routes.size(), (page + 1) * 21); i++) {
      var r = routes.get(i);
      var target = node(r.target());
      Map<String, String> vars =
          Map.of(
              "name",
              target.name(),
              "cost",
              r.cost() == 0
                  ? "Бесплатно"
                  : r.cost() + " " + love.economy().map(LoveEconomy::currencyName).orElse("монет"),
              "warmup",
              "" + r.warmup(),
              "cooldown",
              "" + r.cooldown(),
              "status",
              status(p, r, target));
      // The price is spliced into the template as coin glyphs (a value passed through the variables is plain text).
      var lore =
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-travel.route-lore").stream()
              .map(line -> line.replace("<cost>", coins(r.cost())))
              .toList();
      if (!travelOpen(p, target)) {
        card(
            m,
            MenuStyle.CONTENT[i % 21],
            plugin
                .getConfig()
                .getString("waystones.discovery.locked-title", "<gray><name> <dark_gray>· <red>не открыт"),
            plugin.getConfig().getStringList("waystones.discovery.locked-lore"),
            vars,
            null);
        continue;
      }
      card(
          m,
          MenuStyle.CONTENT[i % 21],
          setting("travel", "route-title", "<gold><name>"),
          lore,
          vars,
          () -> begin(p, source, r.target()));
    }
    if (routes.isEmpty())
      card(
          m,
          22,
          setting("travel", "empty-title", "<gray>Направлений пока нет"),
          plugin.getConfig().getStringList("waystones.gui.menus.waystones-travel.empty-lore"),
          Map.of(),
          null);
    pages(m, page, routes.size(), a -> travelMenu(p, source, a));
    MenuStyle.open(p, m.inventory);
  }

  /** The route as this player pays and waits for it: free, instant and without a permission under {@code /lea bypass}. */
  private Waystone.Route effective(Player p, Waystone.Route r) {
    return freeTrip(p) ? new Waystone.Route(r.target(), 0, 0, 0, "") : r;
  }

  private boolean cooling(Player p) {
    return !freeTrip(p) && cooldowns.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis();
  }

  private String status(Player p, Waystone.Route original, Waystone destination) {
    var route = effective(p, original);
    String state = "available";
    try {
      if (!route.permission().isBlank() && !p.hasPermission(route.permission()))
        state = "permission";
      else if (cooling(p))
        state = "cooldown";
      else if (route.cost() > 0 && love.economy().filter(e -> e.has(p, route.cost())).isEmpty())
        state = "funds";
      else check(p, route, destination);
    } catch (RuntimeException unavailable) {
      state = "unavailable";
    }
    return plugin.getConfig().getString("waystones.gui.status." + state, "Недоступно");
  }

  public void begin(Player p, String source, String target) {
    require(p);
    var n = node(source);
    var to = node(target);
    if (!near(p, n) || flights.containsKey(p.getUniqueId()) || loading.contains(p.getUniqueId()))
      throw new IllegalArgumentException("waystones.busy");
    var r =
        effective(
            p,
            n.routes().stream()
                .filter(a -> a.target().equals(target))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("waystones.not-found")));
    if (!travelOpen(p, to)) throw new IllegalArgumentException("waystones.locked");
    check(p, r, to);
    if (cooling(p)) throw new IllegalArgumentException("waystones.cooling");
    if (r.cost() > 0 && love.economy().filter(e -> e.has(p, r.cost())).isEmpty())
      throw new IllegalArgumentException("waystones.no-funds");
    flights.put(p.getUniqueId(), new Flight(p, n, to, r, ticks + r.warmup() * 20L));
    p.closeInventory();
    // No warm-up means the move starts on the next tick: "preparing, click to cancel" would only flash by.
    if (r.warmup() > 0)
      love.notify(
          p,
          lang.render("waystones.preparing")
              .append(Component.space())
              .append(
                  lang.render("waystones.cancel-button")
                      .clickEvent(
                          net.kyori.adventure.text.event.ClickEvent.runCommand("/waystone cancel"))));
  }

  private void check(Player p, Waystone.Route r, Waystone to) {
    require(p);
    if (!r.permission().isBlank() && !p.hasPermission(r.permission()))
      throw new IllegalArgumentException("errors.permission");
    World destinationWorld = Bukkit.getWorld(to.arrival().world());
    if (destinationWorld == null)
      throw new IllegalArgumentException("waystones.destination-unavailable");
    plugin.requireDestination("waystones", destinationWorld.getName());
    if (!love.territorialAccess(p, to.arrival().location()))
      throw new IllegalArgumentException("errors.territory");
  }

  private boolean valid(Flight f) {
    Player p = f.player;
    try {
      check(p, f.route, f.destination);
      return p.isOnline()
          && enabled()
          && nodes.get(f.source.id()) != null
          && node(f.source.id()) == f.source
          && nodes.get(f.destination.id()) != null
          && node(f.destination.id()) == f.destination
          && p.getWorld().equals(f.start.getWorld())
          && (f.moving || p.getLocation().distanceSquared(f.start) <= .25);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private void tick() {
    ticks++;
    for (var f : List.copyOf(flights.values())) {
      if (f.moving) continue;
      if (ticks % 20 == 0 && f.due > ticks && f.player.isOnline())
        f.player.sendActionBar(
            lang.render(
                "waystones.countdown", Map.of("seconds", "" + ((f.due - ticks + 19) / 20))));
      if (!valid(f)) {
        finish(f, false);
        continue;
      }
      if (f.loading && ticks - f.due > 400) {
        finish(f, false);
        continue;
      }
      if (!f.loading
          && f.due <= ticks
          && flights.values().stream().filter(a -> a.loading).count()
              < plugin.getConfig().getInt("waystones.max-concurrent", 8)) {
        f.loading = true;
        move(f);
      }
    }
    if (ticks % 20 == 0) {
      reconcile();
      scanNear();
      pulseLocked();
      for (var p : Bukkit.getOnlinePlayers()) deliver(p);
    }
  }

  private void move(Flight f) {
    var at = f.destination.arrival().location();
    try {
      platform
          // With generation: the server core can answer a load without it with no chunk for a saved one.
          .loadChunk(at.getWorld(), at.getBlockX() >> 4, at.getBlockZ() >> 4, true)
          .whenComplete(
              (chunk, error) ->
                  main.execute(
                      () -> {
                        if (f.settled) return;
                        try {
                          if (error != null || chunk == null) {
                            plugin
                                .getLogger()
                                .log(
                                    java.util.logging.Level.WARNING,
                                    "Путевой столб " + f.destination.id() + ": чанк прибытия не загрузился",
                                    error);
                          }
                          if (error != null
                              || chunk == null
                              || !valid(f)
                              || !at.getWorld()
                                  .isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)
                              || !at.getWorld().getWorldBorder().isInside(at)
                              || !platform.standable(at)) {
                            finish(f, false);
                            return;
                          }
                          // The ticket is checked again here: it may have been dropped during the chunk load.
                          if (TravelerTicket.spendsTicket(
                              Bypass.active(f.player), ticket.holds(f.player), ticket.consumePerTrip())) {
                            if (!ticket.consumeOne(f.player)) {
                              finish(f, false);
                              return;
                            }
                            f.ticketSpent = true;
                          }
                          if (f.route.cost() > 0) {
                            var economy = love.economy().orElse(null);
                            if (economy == null || !economy.charge(f.player, f.route.cost())) {
                              finish(f, false);
                              return;
                            }
                            f.chargedBy = economy;
                          }
                          f.moving = true;
                          fade(f);
                          try {
                            platform
                                .move(f.player, at)
                                .whenComplete(
                                    (ok, e) ->
                                        main.execute(
                                            () -> finish(f, e == null && Boolean.TRUE.equals(ok))));
                          } catch (RuntimeException e) {
                            finish(f, false);
                          }
                        } catch (RuntimeException e) {
                          finish(f, false);
                        }
                      }));
    } catch (RuntimeException e) {
      finish(f, false);
    }
  }

  /**
   * Darkens the screen around the jump (2026-12-08): a vanilla blindness effect needs no resource pack. It starts at the
   * departure and runs on after the arrival, so the world pops in behind the dark; a failed jump takes it off again.
   */
  private void fade(Flight f) {
    var cfg = plugin.getConfig();
    if (!cfg.getBoolean("waystones.teleport-fade.enabled", true)) return;
    int ticks = Math.clamp(cfg.getInt("waystones.teleport-fade.ticks", 30), 5, 200);
    f.faded =
        f.player.addPotionEffect(
            new org.bukkit.potion.PotionEffect(
                org.bukkit.potion.PotionEffectType.BLINDNESS, ticks, 0, false, false, false));
  }

  private void finish(Flight f, boolean arrived) {
    if (f.settled) return;
    f.settled = true;
    flights.remove(f.player.getUniqueId(), f);
    if (!arrived && f.faded) f.player.removePotionEffect(org.bukkit.potion.PotionEffectType.BLINDNESS);
    if (!arrived && f.ticketSpent && f.player.isOnline()) ticket.giveBack(f.player);
    if (!arrived && f.chargedBy != null) {
      if (f.player.isOnline()) {
        try {
          f.chargedBy.give(f.player, f.route.cost());
        } catch (RuntimeException failure) {
          plugin
              .getLogger()
              .log(
                  java.util.logging.Level.SEVERE,
                  "Возврат путевого столба не подтверждён: "
                      + f.player.getUniqueId()
                      + ", сумма "
                      + f.route.cost(),
                  failure);
        }
      } else refund(f.player.getUniqueId(), f.route.cost());
    }
    if (arrived) {
      // The route of a bypassing player already has no cooldown (see effective), so nothing is stored for them.
      long until = System.currentTimeMillis() + f.route.cooldown() * 1000L;
      cooldowns.put(f.player.getUniqueId(), until);
      store
          .profile(f.player.getUniqueId(), "waystones-cooldown", "" + until)
          .whenComplete(
              (v, error) -> {
                if (error != null)
                  plugin
                      .getLogger()
                      .warning(
                          "Не удалось сохранить задержку путевого столба: "
                              + f.player.getUniqueId());
              });
      if (f.player.isOnline()) {
        lang.send(f.player, "waystones.arrived");
        f.player.playSound(f.player.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, .6f, 1);
      }
    } else if (f.player.isOnline()) lang.send(f.player, "waystones.cancelled");
  }

  private void refund(UUID player, long amount) {
    String id = UUID.randomUUID().toString();
    var value = new Refund(player, amount);
    store
        .save("waystone-refund", id, 0, value, "system")
        .whenComplete(
            (rev, error) ->
                main.execute(
                    () -> {
                      if (error == null)
                        refunds.put(id, new SqliteStore.Document<>(id, rev, value));
                      else
                        plugin
                            .getLogger()
                            .severe(
                                "Не удалось сохранить возврат путевого столба: "
                                    + player
                                    + ", сумма "
                                    + amount);
                    }));
  }

  private void deliver(Player p) {
    if (!love.authenticated(p)) return;
    var economy = love.economy();
    if (economy.isEmpty()) return;
    for (var doc : List.copyOf(refunds.values()))
      if (doc.value().player().equals(p.getUniqueId()) && refunding.add(doc.id())) {
        economy.get().give(p, doc.value().amount());
        store
            .delete("waystone-refund", doc.id(), doc.revision(), p.getUniqueId().toString())
            .whenComplete(
                (v, error) ->
                    main.execute(
                        () -> {
                          // Never retry a physical payout in the current process after a delete
                          // failure.
                          if (error == null) {
                            refunds.remove(doc.id());
                            refunding.remove(doc.id());
                          } else
                            plugin
                                .getLogger()
                                .severe(
                                    "Не удалось подтвердить возврат путевого столба: " + doc.id());
                        }));
      }
  }

  private void loadPlayer(Player p) {
    loading.add(p.getUniqueId());
    Object session = new Object();
    loads.put(p.getUniqueId(), session);
    store
        .profile(p.getUniqueId(), "waystones-cooldown")
        .whenComplete(
            (value, e) ->
                main.execute(
                    () -> {
                      if (closed || !p.isOnline() || loads.get(p.getUniqueId()) != session) return;
                      if (e == null) {
                        try {
                          cooldowns.put(p.getUniqueId(), value.map(Long::parseLong).orElse(0L));
                          loading.remove(p.getUniqueId());
                          loadSeen(p);
                          deliver(p);
                        } catch (NumberFormatException invalid) {
                          lang.send(p, "errors.storage");
                        }
                      } else lang.send(p, "errors.storage");
                    }));
  }

  private ItemStack customItem(String id) {
    if (OwnContent.active()) {
      ItemStack own = OwnContent.item(id);
      if (own == null) throw new IllegalArgumentException("waystones.model-unavailable");
      return own;
    }
    try {
      var items = Bukkit.getPluginManager().getPlugin("ItemsAdder");
      if (items == null || !items.isEnabled())
        throw new IllegalArgumentException("waystones.model-unavailable");
      var type =
          Class.forName(
              "dev.lone.itemsadder.api.CustomStack", true, items.getClass().getClassLoader());
      var stack = type.getMethod("getInstance", String.class).invoke(null, id);
      if (stack == null) throw new IllegalArgumentException("waystones.model-unavailable");
      return ((ItemStack) type.getMethod("getItemStack").invoke(stack)).clone();
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException("waystones.model-unavailable", e);
    }
  }

  private void reconcile() {
    for (String id : List.copyOf(models.keySet())) {
      var d = nodes.get(id);
      if (!enabled()
          || !plugin.getConfig().getBoolean("waystones.render.enabled", true)
          || d == null
          || !loaded(d.value())
          || models.get(id).stream().anyMatch(e -> !e.isValid())) removeModel(id);
    }
    if (enabled() && plugin.getConfig().getBoolean("waystones.render.enabled", true))
      for (var d : nodes.values())
        if (loaded(d.value())
            && !models.containsKey(d.id())
            && retries.getOrDefault(d.id(), 0L) <= ticks) {
          try {
            spawn(d.value());
          } catch (RuntimeException e) {
            retries.put(d.id(), ticks + 1200);
            plugin
                .getLogger()
                .warning("Не удалось показать путевой столб №" + d.id() + ": " + e.getMessage());
          }
        }
  }

  private boolean loaded(Waystone n) {
    World w = Bukkit.getWorld(n.anchor().world());
    return w != null
        && w.isChunkLoaded(
            (int) Math.floor(n.anchor().x()) >> 4, (int) Math.floor(n.anchor().z()) >> 4);
  }

  private <T extends Entity> T entity(
      Location at, Class<T> type, List<Entity> entities, Consumer<T> setup, String id) {
    var e =
        at.getWorld()
            .spawn(
                at,
                type,
                value -> {
                  entities.add(value);
                  value.setPersistent(false);
                  value.getPersistentDataContainer().set(key, PersistentDataType.STRING, id);
                  setup.accept(value);
                });
    return e;
  }

  private void spawn(Waystone n) {
    var entities = new ArrayList<Entity>();
    var at = n.anchor().location();
    sweepOrphanModels(at.getChunk());
    var profile = profileFor(n);
    var origin = profile.model(at);
    float scale = (float) profile.effective();
    try {
      if (n.style().equals("itemsadder"))
        entity(
            origin,
            ItemDisplay.class,
            entities,
            e -> {
              e.setItemStack(customItem(n.model()));
              e.setItemDisplayTransform(
                  ItemDisplay.ItemDisplayTransform.valueOf(profile.context()));
              var tr = e.getTransformation();
              tr.getScale().set(scale);
              e.setTransformation(tr);
            },
            n.id());
      else {
        Material pole =
            n.style().equals("wood")
                ? Material.STRIPPED_SPRUCE_LOG
                : n.style().equals("rune") ? Material.POLISHED_DEEPSLATE : Material.STONE_BRICKS;
        for (int i = 0; i < 3; i++) {
          int level = i;
          entity(
              origin.clone().add(0, i * .7 * scale, 0),
              BlockDisplay.class,
              entities,
              e -> {
                e.setBlock(
                    (level == 2 && n.style().equals("rune") ? Material.SEA_LANTERN : pole)
                        .createBlockData());
                var tr = e.getTransformation();
                float width = level == 0 ? .8f : .35f;
                tr.getScale().set(width * scale, .7f * scale, .35f * scale);
                tr.getTranslation().set(-width * scale / 2, 0, -.175f * scale);
                e.setTransformation(tr);
              },
              n.id());
        }
        if (n.style().equals("wood"))
          entity(
              origin.clone().add(0, 1.5 * scale, 0),
              BlockDisplay.class,
              entities,
              e -> {
                e.setBlock(Material.SPRUCE_PLANKS.createBlockData());
                var t = e.getTransformation();
                t.getScale().set(1.2f * scale, .3f * scale, .15f * scale);
                t.getTranslation().set(-.6f * scale, 0, -.075f * scale);
                e.setTransformation(t);
              },
              n.id());
      }
      if (profile.text()) {
        // Two labels on the same spot; each player sees the one that matches their state (see updateLabels).
        String hint =
            plugin
                .getConfig()
                .getString("waystones.discovery.hints." + modeOf(n), "")
                .replace("<cost>", "" + openCost(n)); // plain text: the hint travels as an unparsed variable, a glyph template would show its tags
        for (boolean locked : new boolean[] {false, true}) {
          var label =
              entity(
                  profile.label(at, n.style()),
                  TextDisplay.class,
                  entities,
                  e -> {
                    e.text(
                        text(
                            locked
                                ? plugin
                                    .getConfig()
                                    .getString(
                                        "waystones.discovery.label-locked",
                                        "<gray><name> <dark_gray>· <red>не открыт <gray><hint>")
                                : plugin
                                    .getConfig()
                                    .getString(
                                        "waystones.render.label-text", "<gold><name> <gray>· ПКМ"),
                            Map.of("name", n.name(), "hint", hint)));
                    e.setBillboard(Display.Billboard.CENTER);
                    e.setAlignment(TextDisplay.TextAlignment.CENTER);
                    e.setShadowed(true);
                    // The "not opened" caption is made to be seen from afar: dark plate, bigger text, readable
                    // through blocks (settings under waystones.discovery.label-*).
                    boolean bright = locked && plugin.getConfig().getBoolean("waystones.discovery.label-bright", true);
                    e.setDefaultBackground(false);
                    e.setBackgroundColor(
                        bright
                            ? Color.fromARGB(
                                (int)
                                    Math.max(
                                        0,
                                        Math.min(
                                            255,
                                            plugin.getConfig().getInt("waystones.discovery.label-background", 170))),
                                0,
                                0,
                                0)
                            : Color.fromARGB(0));
                    e.setSeeThrough(bright && plugin.getConfig().getBoolean("waystones.discovery.label-see-through", true));
                    e.setLineWidth(240);
                    var tr = e.getTransformation();
                    float boost =
                        bright ? (float) plugin.getConfig().getDouble("waystones.discovery.label-scale", 1.3) : 1f;
                    tr.getScale().set((float) profile.textScale() * boost);
                    e.setTransformation(tr);
                  },
                  n.id());
          (locked ? lockedLabels : openLabels).put(n.id(), label);
        }
      }
      entity(
          profile.center(at, n.style()),
          Interaction.class,
          entities,
          e -> {
            e.setInteractionWidth((float) (profile.width() * profile.effective()));
            e.setInteractionHeight((float) (profile.height() * profile.effective()));
            e.setResponsive(true);
          },
          n.id());
      models.put(n.id(), entities);
      plugin
          .getLogger()
          .fine(
              "[Waystones] spawn #"
                  + n.id()
                  + " ("
                  + n.name()
                  + ", mode="
                  + modeOf(n)
                  + ") entities="
                  + entities.size());
      for (var player : Bukkit.getOnlinePlayers()) updateLabels(player, n.id());
    } catch (RuntimeException e) {
      entities.forEach(Entity::remove);
      openLabels.remove(n.id());
      lockedLabels.remove(n.id());
      throw e;
    }
  }

  private void removeModel(String id) {
    openLabels.remove(id);
    lockedLabels.remove(id);
    var list = models.remove(id);
    if (list != null) list.forEach(Entity::remove);
  }

  private boolean isTrackedModelEntity(UUID uid) {
    for (var list : models.values()) {
      for (var e : list) {
        if (e.getUniqueId().equals(uid)) return true;
      }
    }
    return false;
  }

  private void sweepOrphanModels(Chunk chunk) {
    for (Entity e : chunk.getEntities()) {
      if (e.getPersistentDataContainer().has(key, PersistentDataType.STRING)
          && !isTrackedModelEntity(e.getUniqueId())) {
        e.remove();
      }
    }
  }

  @EventHandler
  public void onChunkLoad(ChunkLoadEvent e) {
    sweepOrphanModels(e.getChunk());
  }

  @EventHandler
  public void interact(PlayerInteractEntityEvent e) {
    String id =
        e.getRightClicked().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    if (id == null) {
      if (e.getRightClicked() instanceof Interaction && e.getHand() == EquipmentSlot.HAND)
        plugin
            .getLogger()
            .fine(
                "[Waystones] Interaction click without PDC key! player="
                    + e.getPlayer().getName()
                    + " entity="
                    + e.getRightClicked().getUniqueId()
                    + " at="
                    + e.getRightClicked().getLocation());
      return;
    }
    e.setCancelled(true);
    if (e.getHand() != EquipmentSlot.HAND) return;
    var doc = nodes.get(id);
    String openedStr = doc == null ? "missing" : Boolean.toString(opened(e.getPlayer(), doc.value()));
    plugin
        .getLogger()
        .fine(
            "[Waystones] interact player="
                + e.getPlayer().getName()
                + " stone=#"
                + id
                + " opened="
                + openedStr);
    try {
      use(e.getPlayer(), id);
    } catch (IllegalArgumentException failure) {
      plugin
          .getLogger()
          .fine(
              "[Waystones] use failed for "
                  + e.getPlayer().getName()
                  + " stone=#"
                  + id
                  + ": "
                  + failure.getMessage());
      lang.send(e.getPlayer(), failure.getMessage());
    }
  }

  @EventHandler(priority = EventPriority.HIGHEST)
  public void protectModel(EntityDamageEvent e) {
    if (e.getEntity().getPersistentDataContainer().has(key)) e.setCancelled(true);
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void damage(EntityDamageEvent e) {
    if (e.getEntity() instanceof Player p) {
      var f = flights.get(p.getUniqueId());
      if (f != null && !f.moving) finish(f, false);
    }
  }

  @EventHandler
  public void click(InventoryClickEvent e) {
    if (!(e.getInventory().getHolder() instanceof Menu m)) return;
    e.setCancelled(true);
    if (e.getWhoClicked() instanceof Player p
        && e.getRawSlot() >= 0
        && e.getRawSlot() < m.inventory.getSize()) {
      if (!m.guiAllowed(p)) {
        p.closeInventory();
        lang.send(p, "waystones.changed");
        return;
      }
      var action = m.actions.get(e.getRawSlot());
      if (action != null)
        try {
          MenuStyle.action(p, action);
        } catch (IllegalArgumentException failure) {
          lang.send(p, failure.getMessage());
        }
    }
  }

  @EventHandler
  public void drag(InventoryDragEvent e) {
    if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
  }

  @EventHandler
  public void join(PlayerJoinEvent e) {
    loadPlayer(e.getPlayer());
    // Until the opened stones are loaded every stone counts as closed for this player, so only the locked labels show
    // (a new player otherwise sees the open and the locked label on top of each other).
    refreshLabels(e.getPlayer());
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    Player p = e.getPlayer();
    var f = flights.get(p.getUniqueId());
    if (f != null && !f.moving) finish(f, false);
    loads.remove(p.getUniqueId());
    sessions.remove(p.getUniqueId());
    cooldowns.remove(p.getUniqueId());
    loading.remove(p.getUniqueId());
    seen.remove(p.getUniqueId());
    seenLoads.remove(p.getUniqueId());
  }

  @Override
  public void close() {
    closed = true;
    if (task != null) task.cancel();
    HandlerList.unregisterAll(this);
    for (var f : List.copyOf(flights.values())) finish(f, false);
    for (String id : List.copyOf(models.keySet())) removeModel(id);
    retries.clear();
    sessions.clear();
    loads.clear();
    cooldowns.clear();
    loading.clear();
    seen.clear();
    seenLoads.clear();
  }
}
