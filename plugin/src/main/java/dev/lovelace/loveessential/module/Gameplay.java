package dev.lovelace.loveessential.module;

import dev.lovelace.loveessential.api.mechanics.PlayerMechanics;
import com.destroystokyo.paper.profile.ProfileProperty;
import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.storage.SqliteStore;
import dev.lovelace.loveessential.tab.Placeholders;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.event.server.ServerListPingEvent;
import org.bukkit.inventory.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** Supporting modules share storage and services, and can each be disabled. */
public final class Gameplay implements Listener, AutoCloseable {
  public record Place(Position position, Map<String, String> options, List<String> textKeys) {
    public Place {
      options = Map.copyOf(options);
      textKeys = List.copyOf(textKeys);
    }
  }

  private final JavaPlugin plugin;
  private final MainThread main;
  private final SqliteStore store;
  private final Lang lang;
  private final LoveBridge love;
  private final Predicate<String> enabled;
  private final TeleportService teleport;

  /** The shared teleport gate (combat, authentication, delay), for commands that move a player to a place. */
  public TeleportService teleportService() {
    return teleport;
  }
  private final Map<String, SqliteStore.Document<Place>> places = new HashMap<>();
  // PlaceholderAPI expansions can be queried from async chat threads, so these are concurrent.
  private final Set<UUID> vanished = ConcurrentHashMap.newKeySet(),
      loading = ConcurrentHashMap.newKeySet(),
      manualAfk = ConcurrentHashMap.newKeySet();
  private final Map<UUID, Long> active = new ConcurrentHashMap<>();
  private final Map<UUID, net.kyori.adventure.text.Component> vanillaJoin =
      new ConcurrentHashMap<>();
  private final Comfort comfort;
  private final Vanish vanishFx;
  private final Holograms hologramService;
  private final dev.lovelace.loveessential.portal.Portals portals;
  private final RandomTeleport randomTeleport;
  private final dev.lovelace.loveessential.travel.Waystones waystones;

  private BukkitTask task;
  private BukkitTask nightTask;
  private Placeholders placeholders;
  private long ticks;

  public Gameplay(
      JavaPlugin plugin,
      MainThread main,
      SqliteStore store,
      Lang lang,
      LoveBridge love,
      Predicate<String> enabled,
      dev.lovelace.loveessential.condition.ActionEngine actions) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.love = love;
    this.enabled = enabled;
    teleport = new TeleportService(plugin, main, store, lang, love);
    portals =
        new dev.lovelace.loveessential.portal.Portals(
            (LoveEssentialPlugin) plugin, main, store, lang, love, teleport, actions);
    waystones = new dev.lovelace.loveessential.travel.Waystones((LoveEssentialPlugin) plugin, main, store, lang, love);
    comfort = new Comfort((LoveEssentialPlugin) plugin, main, store, lang, love, this);
    vanishFx = new Vanish((LoveEssentialPlugin) plugin, this, lang);
    hologramService = new Holograms((LoveEssentialPlugin) plugin, main, store, lang, love);
    randomTeleport =
        new RandomTeleport((LoveEssentialPlugin) plugin, main, store, lang, love, teleport);
  }

  public dev.lovelace.loveessential.travel.Waystones waystones() { return waystones; }

  public RandomTeleport randomTeleport() {
    return randomTeleport;
  }

  public dev.lovelace.loveessential.portal.Portals portals() {
    return portals;
  }

  public java.util.Set<PlayerMechanics.State> mechanics(
      UUID id) {
    return comfort.mechanics(id);
  }

  public Vanish vanishEffects() {
    return vanishFx;
  }

  public Holograms holograms() {
    return hologramService;
  }

  public void placeholders(Placeholders p) {
    placeholders = p;
  }

  public java.util.concurrent.CompletableFuture<Void> load() {
    return store
        .list("place", Place.class)
        .thenCompose(
            list ->
                main.call(
                    () -> {
                      places.clear();
                      list.forEach(d -> places.put(d.id(), d));
                      return null;
                    }))
        .thenCompose(v -> hologramService.load())
        .thenCompose(v -> portals.load())
        .thenCompose(v -> waystones.load());
  }

  /** Whether the player is lying down through {@code /lay}. */
  public boolean lying(java.util.UUID id) {
    return comfort.lying(id);
  }

  public void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    for (var p : Bukkit.getOnlinePlayers()) loadPlayer(p, false);
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20, 20);
    nightTask = Bukkit.getScheduler().runTaskTimer(plugin, this::nightSkip, 1, 1);
    comfort.start();
    vanishFx.start();
    portals.start();
    waystones.start();
    hologramService.start();
    randomTeleport.start();
  }

  public boolean afk(Player p) {
    return enabled.test("afk")
        && (manualAfk.contains(p.getUniqueId())
            || System.currentTimeMillis()
                    - active.getOrDefault(p.getUniqueId(), System.currentTimeMillis())
                > plugin.getConfig().getLong("afk.timeout-seconds", 300) * 1000);
  }

  public boolean vanished(Player p) {
    return vanished.contains(p.getUniqueId());
  }

  /** Millisecond timestamp of the player's last movement or click; empty for offline players. */
  public OptionalLong lastActivity(UUID id) {
    Long at = active.get(id);
    return at == null ? OptionalLong.empty() : OptionalLong.of(at);
  }

  private final Set<UUID> afkReported = ConcurrentHashMap.newKeySet();

  /** Fires {@link AfkChangeEvent} on each transition; AFK itself is derived from the clock. */
  private void reportAfk() {
    for (var p : Bukkit.getOnlinePlayers()) {
      boolean now = afk(p);
      if (now ? afkReported.add(p.getUniqueId()) : afkReported.remove(p.getUniqueId()))
        Bukkit.getPluginManager().callEvent(new AfkChangeEvent(p, now));
    }
  }

  private void loadPlayer(Player p, boolean announce) {
    active.put(p.getUniqueId(), System.currentTimeMillis());
    loading.add(p.getUniqueId());
    applyVanish();
    // Each login owns its own chain of reads, so a quick relog cannot announce twice.
    var session = new Object();
    loadSessions.put(p.getUniqueId(), session);
    readVanish(p, announce, session, 0);
    applySavedSkin(p);
  }

  private static final int LOAD_RETRIES = 3;
  private final Map<UUID, Object> loadSessions = new ConcurrentHashMap<>();

  private void readVanish(Player p, boolean announce, Object session, int attempt) {
    store
        .profile(p.getUniqueId(), "loveessential.vanish")
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      var id = p.getUniqueId();
                      if (!p.isOnline() || loadSessions.get(id) != session) return;
                      if (error != null) {
                        // A failed read (for example storage-busy during a join wave) must never
                        // leave an ordinary player hidden from everyone until the next relog. Staff
                        // who may be vanished stay hidden and keep retrying instead: showing them
                        // by mistake would reveal exactly what vanish is meant to hide.
                        boolean staff = p.hasPermission("loveessential.vanish");
                        if (attempt + 1 < LOAD_RETRIES || staff) {
                          if (attempt + 1 == LOAD_RETRIES) lang.send(p, "errors.storage");
                          Bukkit.getScheduler()
                              .runTaskLater(
                                  plugin,
                                  () -> readVanish(p, announce, session, attempt + 1),
                                  attempt + 1 < LOAD_RETRIES ? 40L : 200L);
                          return;
                        }
                        lang.send(p, "errors.storage");
                      }
                      loadSessions.remove(id);
                      loading.remove(id);
                      if (error == null && Boolean.parseBoolean(v.orElse("false"))) {
                        vanished.add(id);
                        vanishFx.apply(p, true);
                        Bukkit.getPluginManager().callEvent(new VanishChangeEvent(p, true));
                      }
                      applyVanish();
                      var vanilla = vanillaJoin.remove(id);
                      if (!announce || vanished(p)) return;
                      Runnable announceJoin =
                          () -> {
                            // An administrator who switched the messages off enters without one.
                            if (joinQuit != null && joinQuit.silent(p)) return;
                            var message =
                                ((LoveEssentialPlugin) plugin).allows("joinquit", p)
                                    ? (joinQuit == null
                                        ? lang.render("joinquit.join", Map.of("player", p.getName()))
                                        : joinQuit.join(p))
                                    : vanilla;
                            if (message != null)
                              for (var viewer : Bukkit.getOnlinePlayers())
                                if (viewer.canSee(p) && !vanished(p)) viewer.sendMessage(message);
                          };
                      // The player's chosen style is read from the store first; the default is used if that fails.
                      if (joinQuit != null && ((LoveEssentialPlugin) plugin).allows("joinquit", p))
                        joinQuit.afterLoaded(p, announceJoin);
                      else announceJoin.run();
                    }));
  }

  /** Changes and saves the vanish state; the side effects follow once the write succeeded. */
  public CompletableFuture<Void> setVanish(Player p, boolean value) {
    check("vanish");
    ((LoveEssentialPlugin) plugin).requireAccess("vanish", p);
    if (!p.hasPermission("loveessential.vanish"))
      throw new IllegalArgumentException("errors.permission");
    var result = new CompletableFuture<Void>();
    store
        .profile(p.getUniqueId(), "loveessential.vanish", Boolean.toString(value))
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.send(p, "errors.storage");
                        result.completeExceptionally(error);
                        return;
                      }
                      if (!p.isOnline()) {
                        result.complete(null);
                        return;
                      }
                      boolean was = vanished.contains(p.getUniqueId());
                      if (value) vanished.add(p.getUniqueId());
                      else vanished.remove(p.getUniqueId());
                      applyVanish();
                      vanishFx.apply(p, value);
                      if (was != value) {
                        Bukkit.getPluginManager().callEvent(new VanishChangeEvent(p, value));
                        vanishFx.announce(p, value);
                      }
                      lang.send(p, value ? "vanish.enabled" : "vanish.disabled");
                      result.complete(null);
                    }));
    return result;
  }

  /** Vanish and the loading guard only state their own reasons; {@link Visibility} does the rest. */
  public void applyVanish() {
    for (var viewer : Bukkit.getOnlinePlayers())
      for (var target : Bukkit.getOnlinePlayers()) {
        if (viewer.equals(target)) continue;
        visibility.set(
            "loading", viewer.getUniqueId(), target.getUniqueId(), loading.contains(target.getUniqueId()));
        boolean hidden =
            enabled.test("vanish")
                && vanished(target)
                && !viewer.hasPermission("loveessential.vanish.see");
        visibility.set("vanish", viewer.getUniqueId(), target.getUniqueId(), hidden);
      }
  }

  /** The catalogue of join and quit messages players choose from; set once by the plugin at startup. */
  private JoinQuitStyles joinQuit;

  public void joinQuit(JoinQuitStyles value) {
    joinQuit = value;
  }

  /** Shared arbiter for every hidePlayer/showPlayer decision; set once by the plugin at startup. */
  private Visibility visibility;

  public void visibility(Visibility value) {
    visibility = value;
  }

  public List<String> names(Player p, String kind) {
    if (kind.equals("portal"))
      return portals.all().stream().map(SqliteStore.Document::id).sorted().toList();
    if (kind.equals("hologram"))
      return hologramService.all().stream().map(d -> d.value().id()).sorted().toList();
    String prefix = kind.equals("home") ? "home:" + p.getUniqueId() + ":" : kind + ":";
    return places.keySet().stream()
        .filter(k -> k.startsWith(prefix))
        .map(k -> k.substring(prefix.length()))
        .sorted()
        .toList();
  }

  /** The commands of {@link Comfort#TARGETED}, also from the console. */
  public void targeted(org.bukkit.command.CommandSender sender, String cmd, String[] args) {
    comfort.targeted(sender, cmd, args);
  }

  public void command(Player p, String cmd, String[] args) {
    if (Comfort.COMMANDS.contains(cmd)) {
      comfort.command(p, cmd, args);
      return;
    }
    String name = args.length > 0 ? args[0] : "default";
    switch (cmd) {
      case "sethome" -> {
        if (love.service(dev.lovelace.lovecore.api.revive.DownedOracle.class)
            .map(o -> o.downed(p.getUniqueId())).orElse(false))
          throw new IllegalArgumentException("revive.refused");
        check("home");
        ((LoveEssentialPlugin) plugin).requireAccess("home", p);
        if (args.length != 0) throw new IllegalArgumentException("home.simple-usage");
        save(p, home(p, "default"), new Place(Position.of(p.getLocation()), Map.of(), List.of()));
      }
      case "home" -> {
        check("home");
        ((LoveEssentialPlugin) plugin).requireAccess("home", p);
        if (args.length != 0) throw new IllegalArgumentException("home.simple-usage");
        var place = places.get(home(p, "default"));
        if (place == null) {
          lang.send(p, "home.none");
          return;
        }
        travel(p, "home", place.value().position());
      }
      case "delhome" -> {
        check("home");
        ((LoveEssentialPlugin) plugin).requireAccess("home", p);
        if (args.length != 0) throw new IllegalArgumentException("home.simple-usage");
        remove(p, home(p, "default"));
      }
      case "setspawn" -> {
        check("spawn");
        admin(p);
        save(p, "spawn:" + name, new Place(Position.of(p.getLocation()), Map.of(), List.of()));
      }
      case "spawn" -> {
        check("spawn");
        ((LoveEssentialPlugin) plugin).requireAccess("spawn", p);
        go(p, "spawn:" + name);
      }
      case "vanish" -> {
        boolean value =
            switch (args.length == 0 ? "toggle" : args[0].toLowerCase(Locale.ROOT)) {
              case "on", "вкл" -> true;
              case "off", "выкл" -> false;
              case "toggle", "переключить" -> !vanished(p);
              default -> throw new IllegalArgumentException("vanish.usage");
            };
        setVanish(p, value);
      }
      case "afk" -> {
        check("afk");
        ((LoveEssentialPlugin) plugin).requireAccess("afk", p);
        if (!manualAfk.add(p.getUniqueId())) manualAfk.remove(p.getUniqueId());
        lang.send(p, "afk.changed");
      }
      case "skin" -> {
        check("skin");
        ((LoveEssentialPlugin) plugin).requireAccess("skin", p);
        boolean reset = name.equals("default") || name.equalsIgnoreCase(p.getName());
        String skin = reset ? p.getName() : name;
        if (!skin.matches("[a-zA-Z0-9_]{1,16}")) throw new IllegalArgumentException("errors.input");
        long now = System.currentTimeMillis();
        var last = lastSkin.get(p.getUniqueId());
        if (last != null && now - last < SKIN_COOLDOWN_MS) {
          lang.send(
              p, "skin.cooldown", Map.of("seconds", Long.toString(SKIN_COOLDOWN_MS / 1000)));
          return;
        }
        lastSkin.put(p.getUniqueId(), now);
        Object request = skinRequests.begin(p.getUniqueId());
        var profile = Bukkit.createProfile(skin);
        ((LoveEssentialPlugin) plugin).async(
                () -> lookupSkin(profile, skin, reset))
            .whenComplete(
                (lookup, failure) ->
                    main.execute(() -> applyLookup(p, skin, reset, lookup, failure, request)));
      }
      case "profile" ->
          lang.send(
              p,
              "profile.info",
              Map.of(
                  "player",
                  p.getName(),
                  "clan",
                  love.clan(p).orElse(""),
                  "reputation",
                  love.reputation(p).isPresent()
                      ? Integer.toString(love.reputation(p).getAsInt())
                      : "",
                  "authenticated",
                  Boolean.toString(love.authenticated(p))));
      default -> throw new IllegalArgumentException("errors.input");
    }
  }

  public void portal(Player p, String op, String id) {
    portals.command(p, id.isBlank() ? new String[] {op} : new String[] {op, id});
  }

  /** The night begins at this time of day; 24000 is the next morning. */
  static final long NIGHT_START = 12542, DAY_LENGTH = 24000;

  /** 101 percent can never be reached, so the vanilla night skip never starts while our own skip runs. */
  static final int VANILLA_SKIP_OFF = 101;
  static final int VANILLA_SLEEP_PERCENT = 100;
  /** World game-rule values to bring back; kept in memory only (see {@link #backupValue}). */
  private final Map<UUID, Integer> sleepRuleBackup = new HashMap<>();

  /**
   * The value to restore for a world whose rule currently reads {@code current}. A world that already reads 101 was left
   * there by a crash (the rule is saved in level.dat), so it goes back to the vanilla default instead of staying off.
   */
  static int backupValue(int current) {
    return current == VANILLA_SKIP_OFF ? VANILLA_SLEEP_PERCENT : current;
  }

  private void holdSleepRule(World w) {
    Integer current = w.getGameRuleValue(GameRule.PLAYERS_SLEEPING_PERCENTAGE);
    if (current == null) return;
    sleepRuleBackup.putIfAbsent(w.getUID(), backupValue(current));
    if (current != VANILLA_SKIP_OFF) w.setGameRule(GameRule.PLAYERS_SLEEPING_PERCENTAGE, VANILLA_SKIP_OFF);
  }

  private void releaseSleepRule(World w) {
    Integer saved = sleepRuleBackup.remove(w.getUID());
    if (saved != null) w.setGameRule(GameRule.PLAYERS_SLEEPING_PERCENTAGE, saved);
  }

  private void releaseSleepRules() {
    for (UUID id : new ArrayList<>(sleepRuleBackup.keySet())) {
      World w = Bukkit.getWorld(id);
      if (w != null) releaseSleepRule(w);
      else sleepRuleBackup.remove(id);
    }
  }

  private final Set<UUID> skipping = ConcurrentHashMap.newKeySet();

  /**
   * Ticks to add to the clock right now. Nothing until {@code requiredPercent} of the players who count
   * are asleep; once the skip has started it goes on while anybody still sleeps, so a player turning
   * over in bed does not stop it half way. Each tick adds {@code speed - 1} (the clock already moves
   * by one) and the last step ends exactly at the morning, which wakes the sleepers the vanilla way.
   */
  static long nightStep(
      long sleeping,
      long eligible,
      double requiredPercent,
      double speed,
      boolean started,
      long timeOfDay) {
    if (timeOfDay < NIGHT_START || sleeping <= 0) return 0;
    if (!started && sleeping * 100.0 < requiredPercent * eligible) return 0;
    long step = Math.max(0, Math.round(speed - 1));
    return Math.min(step, DAY_LENGTH - timeOfDay);
  }

  /**
   * Runs every tick, so the sky moves in small steps (a step every few ticks makes it jump). A sleeping
   * player never counts as away: lying in bed is exactly what makes the idle timer run out.
   */
  @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
  public void vanillaNightSkip(org.bukkit.event.world.TimeSkipEvent event) {
    if (event.getSkipReason() == org.bukkit.event.world.TimeSkipEvent.SkipReason.NIGHT_SKIP
        && event.getWorld().getTime() >= NIGHT_START
        && enabled.test("nightskip")
        && event.getWorld().getPlayers().stream()
            .anyMatch(p -> ((LoveEssentialPlugin) plugin).allows("nightskip", p))) {
      event.setCancelled(true);
    }
  }

  private void nightSkip() {
    if (!enabled.test("nightskip")) {
      skipping.clear();
      releaseSleepRules();
      return;
    }
    double required = plugin.getConfig().getDouble("night-skip.required-percent", 50);
    double speed = plugin.getConfig().getDouble("night-skip.max-multiplier", 38);
    for (World w : Bukkit.getWorlds()) {
      // Vanilla would skip the night by its own percentage rule (and a core that never delivers TimeSkipEvent cannot be
      // stopped by cancelling it), so the rule itself is held off while someone here is covered by our night skip.
      if (w.getPlayers().stream().anyMatch(p -> ((LoveEssentialPlugin) plugin).allows("nightskip", p))) holdSleepRule(w);
      else releaseSleepRule(w);
      long timeOfDay = w.getTime();
      if (timeOfDay < NIGHT_START) {
        skipping.remove(w.getUID());
        continue;
      }
      long eligible = 0, sleeping = 0;
      for (var p : w.getPlayers()) {
        if (!((LoveEssentialPlugin) plugin).allows("nightskip", p) || vanished(p)) continue;
        if (p.isSleeping()) {
          sleeping++;
          eligible++;
        } else if (!afk(p)) eligible++;
      }
      long step = nightStep(sleeping, eligible, required, speed, skipping.contains(w.getUID()), timeOfDay);
      if (step <= 0) {
        skipping.remove(w.getUID());
        continue;
      }
      skipping.add(w.getUID());
      w.setFullTime(w.getFullTime() + step);
      if (w.getTime() < NIGHT_START) {
        skipping.remove(w.getUID());
        for (var sleeper : w.getPlayers()) if (sleeper.isSleeping()) sleeper.wakeup(false);
      }
    }
  }

  private void tick() {
    ticks += 20;
    reportAfk();
    if (enabled.test("afk")) {
      long kick = plugin.getConfig().getLong("afk.kick-after-seconds", 0);
      if (kick > 0)
        for (var p : Bukkit.getOnlinePlayers())
          if (((LoveEssentialPlugin) plugin).allows("afk", p)
              && !p.hasPermission("loveessential.afk.bypass")
              && System.currentTimeMillis()
                      - active.getOrDefault(p.getUniqueId(), System.currentTimeMillis())
                  > kick * 1000) p.kick(lang.render("afk.kick"));
    }
  }

  private void save(Player p, String id, Place value) {
    if (!love.territorialAccess(p, value.position().location()))
      throw new IllegalArgumentException("errors.territory");
    long revision =
        Optional.ofNullable(places.get(id)).map(SqliteStore.Document::revision).orElse(0L);
    store
        .save("place", id, revision, value, p.getUniqueId().toString())
        .whenComplete(
            (rev, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.send(p, "errors.storage");
                        return;
                      }
                      places.put(id, new SqliteStore.Document<>(id, rev, value));
                      if (id.startsWith("home:")) lang.send(p, "home.point-set");
                      else lang.send(p, "chat.saved");
                    }));
  }

  private void remove(Player p, String id) {
    var old = places.get(id);
    if (old == null) throw new IllegalArgumentException("errors.not-found");
    store
        .delete("place", id, old.revision(), p.getUniqueId().toString())
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        lang.send(p, "errors.storage");
                        return;
                      }
                      places.remove(id);
                      lang.send(p, "common.done");
                    }));
  }

  private void go(Player p, String id) {
    var place = places.get(id);
    if (place == null) throw new IllegalArgumentException("errors.not-found");
    travel(p, id.startsWith("home:") ? "home" : "spawn", place.value().position());
  }

  /** Home and spawn share one gate: the module's world rules also apply to where you land. */
  private void travel(Player p, String module, Position destination) {
    var world = Bukkit.getWorld(destination.world());
    if (world == null) throw new IllegalArgumentException("worlds.not-loaded");
    ((LoveEssentialPlugin) plugin).requireDestination(module, world.getName());
    teleport.teleport(p, destination);
  }

  private String home(Player p, String name) {
    if (!name.matches("[a-zA-Z0-9_-]{1,32}")) throw new IllegalArgumentException("validation.id");
    return "home:" + p.getUniqueId() + ":" + name.toLowerCase(Locale.ROOT);
  }

  private static final long SKIN_COOLDOWN_MS = 10_000;
  private final Map<UUID, Long> lastSkin = new ConcurrentHashMap<>();
  private final SkinRequests skinRequests = new SkinRequests();

  private record SkinLookup(com.destroystokyo.paper.profile.PlayerProfile profile, boolean ok) {}

  private final java.net.http.HttpClient mojang = java.net.http.HttpClient.newHttpClient();

  /** Resolve the real account by name, never a cached offline UUID or another player's chosen skin. */
  private SkinLookup lookupSkin(com.destroystokyo.paper.profile.PlayerProfile profile, String name, boolean reset) {
    try {
      var textures = MojangSkins.fetch(mojang, name);
      if (textures.isPresent()) {
        profile.setProperty(new ProfileProperty("textures", textures.get().value(), textures.get().signature()));
        return new SkinLookup(profile, true);
      }
      return new SkinLookup(profile, reset);
    } catch (java.io.IOException e) {
      return new SkinLookup(profile, false);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new SkinLookup(profile, false);
    }
  }

  private void applyLookup(
      Player p, String skin, boolean reset, SkinLookup lookup, Throwable failure, Object request) {
    if (!p.isOnline() || !skinRequests.current(p.getUniqueId(), request)) return;
    // A failed or rate-limited lookup says nothing about the skin; leave everything as it is.
    // The cooldown stays: a failed lookup is still a request to Mojang.
    if (failure != null || lookup == null || !lookup.ok()) {
      lang.send(p, "skin.lookup-failed");
      return;
    }
    // Only the textures move to the player; the fetched profile also carries another account's
    // name and UUID, which must never replace our own.
    var textures =
        lookup.profile().getProperties().stream()
            .filter(property -> property.getName().equals("textures"))
            .findFirst();
    if (textures.isEmpty() && !reset) {
      lang.send(p, "errors.not-found");
      return;
    }
    String value = textures.map(ProfileProperty::getValue).orElse("");
    String signature = textures.map(ProfileProperty::getSignature).orElse("");
    if (signature == null) signature = "";
    String finalSignature = signature;
    // Reset applies the account's own textures but forgets the saved choice.
    String saved = reset ? "" : String.join("\n", skin, value, signature);
    store
        .profile(p.getUniqueId(), SKIN_KEY, saved)
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (!p.isOnline() || !skinRequests.current(p.getUniqueId(), request)) return;
                      if (error != null) {
                        lang.send(p, "errors.storage");
                        return;
                      }
                      if (!p.isOnline()) return;
                      applyTextures(p, value, finalSignature);
                      lang.send(p, "common.done");
                    }));
  }

  /** The saved choice is one record, "name\ntextures\nsignature", so it can never be half-written. */
  private static final String SKIN_KEY = "loveessential.skin";

  /** Swaps only the textures property; the account name and UUID of the profile stay untouched. */
  private void applyTextures(Player p, String value, String signature) {
    var current = p.getPlayerProfile();
    current.removeProperty("textures");
    if (value != null && !value.isBlank())
      current.setProperty(
          new ProfileProperty(
              "textures", value, signature == null || signature.isBlank() ? null : signature));
    p.setPlayerProfile(current);
    if (plugin instanceof LoveEssentialPlugin essential) essential.skinChanged(p);
    refreshForViewers(p);
  }

  private static final String SKIN_REFRESH_REASON = "skin-refresh";

  /**
   * The profile change reaches the player list and chat at once, but other clients keep the old model until the
   * player entity is sent again: hide the player and show them on the next tick. Only viewers who can see them
   * now are touched, and a vanished player is left alone, so this can never reveal anybody.
   */
  private void refreshForViewers(Player p) {
    if (vanished(p) || visibility == null) return;
    java.util.List<Player> viewers = new java.util.ArrayList<>();
    for (Player viewer : Bukkit.getOnlinePlayers()) {
      // Pairs already hidden by another reason (vanish, world lists) are skipped: the arbiter keeps those hidden.
      if (!viewer.equals(p) && viewer.canSee(p)) {
        visibility.set(SKIN_REFRESH_REASON, viewer.getUniqueId(), p.getUniqueId(), true);
        viewers.add(viewer);
      }
    }
    if (viewers.isEmpty()) return;
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              // Releasing only our own reason: the player is shown again unless another source still hides them.
              for (Player viewer : viewers)
                visibility.set(SKIN_REFRESH_REASON, viewer.getUniqueId(), p.getUniqueId(), false);
            });
  }

  /** A chosen skin is persisted as signed textures, so it survives a relog without a Mojang call. */
  private void applySavedSkin(Player p) {
    if (!enabled.test("skin")) return;
    Object request = skinRequests.begin(p.getUniqueId());
    store
        .profile(p.getUniqueId(), SKIN_KEY)
        .thenAccept(
            saved ->
                main.execute(
                    () -> {
                      if (!p.isOnline() || !skinRequests.current(p.getUniqueId(), request)) return;
                      // Older installs stored just the name here; that carries no textures.
                      var parts = saved.orElse("").split("\n", -1);
                      if (parts.length == 3 && !parts[1].isBlank())
                        applyTextures(p, parts[1], parts[2]);
                    }));
  }

  private void check(String module) {
    if (!enabled.test(module)) throw new IllegalArgumentException("errors.module-disabled");
  }

  private void admin(Player p) {
    if (!p.hasPermission("loveessential.admin"))
      throw new IllegalArgumentException("errors.permission");
  }

  @EventHandler
  public void join(PlayerJoinEvent e) {
    // The vanish state is read asynchronously, so the vanilla message is held back and re-sent
    // by loadPlayer only to viewers who can see the player.
    if (!enabled.test("joinquit") && enabled.test("vanish") && e.joinMessage() != null)
      vanillaJoin.put(e.getPlayer().getUniqueId(), e.joinMessage());
    if (enabled.test("joinquit") || enabled.test("vanish")) e.joinMessage(null);
    loadPlayer(e.getPlayer(), true);
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    var p = e.getPlayer();
    if (enabled.test("joinquit"))
      e.quitMessage(
          vanished(p)
                  || (joinQuit != null && joinQuit.silent(p))
                  || !((LoveEssentialPlugin) plugin).allows("joinquit", p)
              ? null
              : joinQuit == null
                  ? lang.render("joinquit.quit", Map.of("player", p.getName()))
                  : joinQuit.quit(p));
    else if (vanished(p)) e.quitMessage(null);
    vanillaJoin.remove(p.getUniqueId());
    loadSessions.remove(p.getUniqueId());
    vanished.remove(p.getUniqueId());
    loading.remove(p.getUniqueId());
    active.remove(p.getUniqueId());
    afkReported.remove(p.getUniqueId());
    manualAfk.remove(p.getUniqueId());
    lastSkin.remove(p.getUniqueId());
    skinRequests.forget(p.getUniqueId());
    teleport.forget(p);
  }

  @EventHandler
  public void move(PlayerMoveEvent e) {
    if (e.getTo() == null
        || e.getFrom().getWorld().equals(e.getTo().getWorld())
            && e.getFrom().distanceSquared(e.getTo()) < .001) return;
    var p = e.getPlayer();
    active.put(p.getUniqueId(), System.currentTimeMillis());
    manualAfk.remove(p.getUniqueId());
  }

  @EventHandler
  public void interact(PlayerInteractEvent e) {
    active.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
  }

  private java.util.function.Supplier<net.kyori.adventure.text.Component> motd;

  public void motd(java.util.function.Supplier<net.kyori.adventure.text.Component> provider) {
    motd = provider;
  }

  @EventHandler
  public void ping(ServerListPingEvent e) {
    if (enabled.test("motd")) e.motd(motd == null ? lang.render("motd.text") : motd.get());
  }

  public void close() {
    skinRequests.clear();
    if (task != null) task.cancel();
    if (nightTask != null) nightTask.cancel();
    releaseSleepRules();
    HandlerList.unregisterAll(this);
    comfort.close();
    vanishFx.close();
    hologramService.close();
    portals.close();
    waystones.close();
    randomTeleport.close();
    if (visibility != null) {
      visibility.release("vanish");
      visibility.release("loading");
    }
  }
}
