package dev.lovelace.loveessential;

import dev.lovelace.loveessential.module.MechanicsService;
import dev.lovelace.loveessential.api.mechanics.PlayerMechanicsService;
import dev.lovelace.loveessential.api.*;
import dev.lovelace.loveessential.command.Commands;
import dev.lovelace.loveessential.condition.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.Gameplay;
import dev.lovelace.loveessential.npc.*;
import dev.lovelace.loveessential.storage.SqliteStore;
import dev.lovelace.loveessential.tab.*;
import dev.lovelace.loveessential.wizard.NpcWizard;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.*;
import org.bukkit.plugin.*;
import org.bukkit.plugin.java.JavaPlugin;

public class LoveEssentialPlugin extends JavaPlugin {
  public static final Set<String> MODULES =
      Set.of(
          "npc",
          "tab",
          "home",
          "spawn",
          "vanish",
          "afk",
          "skin",
          "sitride",
          "utilities",
          "nightskip",
          "portal",
          "hologram",
          "traces",
          "joinquit",
          "motd",
          "messages",
          "inventory",
          "profile",
          "nickname",
          "crafting",
          "starter",
          "worlds",
          "scenarios",
          "dialogs",
          "scoreboard",
          "revive",
          "rtp",
          "display",
          "waystones",
          "calamities",
          "secrets",
          "achievements",
          "carriage");
  private MechanicsService mechanics;

  public void mechanicsChanged(org.bukkit.entity.Player player) {
    if (mechanics != null) mechanics.refresh(player);
  }

  public void mechanicsPulse(org.bukkit.entity.Player player) {
    if (mechanics != null) mechanics.pulse(player);
  }

  /** A texture change can reset the client's list entry; restore our formatting immediately. */
  public void skinChanged(org.bukkit.entity.Player player) {
    MainThread.require();
    mechanicsPulse(player);
    if (profiles != null) profiles.skinChanged(player);
    if (tab != null) {
      tab.refreshProfile(player);
      getServer()
          .getScheduler()
          .runTask(
              this,
              () -> {
                if (player.isOnline() && tab != null) tab.refreshProfile(player);
              });
    }
  }

  private final dev.lovelace.loveessential.concurrent.VirtualIoExecutor io =
      new dev.lovelace.loveessential.concurrent.VirtualIoExecutor("love-io-", 8, 256);
  private final Object startupResources = new Object();
  private boolean stopping;
  private final Map<String, Boolean> modules = new ConcurrentHashMap<>();
  private final Map<String, Long> moduleRevisions = new HashMap<>();
  private MainThread main;
  private volatile SqliteStore store;
  private volatile Lang lang;
  private NpcService npcs;
  private NpcWizard wizard;
  private dev.lovelace.loveessential.gui.ControlMenus menus;
  private DialogService dialogs;
  private Gameplay gameplay;
  private dev.lovelace.loveessential.module.Nicknames nicknames;
  private dev.lovelace.loveessential.module.PrivateMessages messages;
  private dev.lovelace.loveessential.module.InventoryInspector inventories;
  private dev.lovelace.loveessential.module.PlayerProfiles profiles;
  private dev.lovelace.loveessential.content.ContentLibrary content;
  private dev.lovelace.loveessential.content.ContentMenus contentMenus;
  private dev.lovelace.loveessential.content.StarterItems starter;
  private dev.lovelace.loveessential.carriage.Carriage carriage;
  private dev.lovelace.loveessential.module.ModulePolicy modulePolicy;

  public boolean environmentAllows(String module, org.bukkit.entity.Player p) {
    return modulePolicy == null ? module(module) : modulePolicy.environmentAllowed(module, p);
  }

  public boolean allows(String module, org.bukkit.entity.Player p) {
    return modulePolicy == null ? module(module) : modulePolicy.allowed(module, p);
  }

  public void requireAccess(String module, org.bukkit.entity.Player p) {
    if (modulePolicy != null) modulePolicy.require(module, p);
    else if (!module(module)) throw new IllegalArgumentException("errors.module-disabled");
  }

  public void requireDestination(String module, String world) {
    if (modulePolicy != null) modulePolicy.requireDestination(module, world);
  }

  private EssentialApi essentialApi;
  private dev.lovelace.loveessential.module.Revive revive;

  /** Called by the optional DeluxeCombat addon only after an accepted native combat logout. */
  public boolean handoffDownedCombatLogout(org.bukkit.entity.Player player) {
    return revive != null && revive.handoffCombatLogout(player);
  }

  private dev.lovelace.loveessential.module.DisplayPreferences displayPrefs;
  private dev.lovelace.loveessential.module.JoinQuitStyles joinQuit;
  private dev.lovelace.loveessential.module.Secrets secrets;
  private dev.lovelace.loveessential.module.AchievementService achievements;
  private dev.lovelace.loveessential.module.AchievementFavorites favorites;
  private dev.lovelace.loveessential.npc.LoveEssentialNpcProvider npcProvider;
  private dev.lovelace.loveessential.gui.MenuNavigation navigation;
  private Extensions extensions;
  private TabModule tab;
  private LoveExpansion expansion;
  private ConditionEngine conditions;
  private dev.lovelace.loveessential.module.Visibility visibility;
  private ActionEngine actions;
  private LoveBridge love;
  private Placeholders placeholders;
  private volatile boolean ready;
  private dev.lovelace.loveessential.config.ModuleConfigs configFiles;
  private volatile org.bukkit.configuration.file.YamlConfiguration settings;
  private final java.util.concurrent.atomic.AtomicBoolean reloading =
      new java.util.concurrent.atomic.AtomicBoolean();

  @Override
  public org.bukkit.configuration.file.FileConfiguration getConfig() {
    return settings == null ? super.getConfig() : settings;
  }

  @Override
  public void saveConfig() {
    if (settings == null || configFiles == null) {
      super.saveConfig();
      return;
    }
    try {
      configFiles.save(settings);
    } catch (Exception e) {
      throw new IllegalStateException("errors.config", e);
    }
  }

  public CompletableFuture<Void> editSetting(
      String module, String path, Object expected, Object value) {
    if (module.equals("worlds") && (path.equals("entry") || path.startsWith("entry."))) {
      try {
        var candidate = new org.bukkit.configuration.file.YamlConfiguration();
        candidate.loadFromString(getConfig().saveToString());
        candidate.set("worlds." + path, value);
        candidate.loadFromString(candidate.saveToString());
        dev.lovelace.loveessential.world.WorldEntry.validateAvailable(candidate);
      } catch (Exception error) {
        return CompletableFuture.failedFuture(error);
      }
    }
    return changeSettings(() -> configFiles.update(module, path, expected, value));
  }

  public CompletableFuture<Void> editSection(
      String module, String path, Map<String, Object> value) {
    Object expected =
        dev.lovelace.loveessential.config.ModuleConfigs.snapshot(
            getConfig()
                .get(dev.lovelace.loveessential.config.ModuleConfigs.runtimePath(module, path)));
    return editSetting(module, path, expected, value);
  }

  /** Export during startup without restarting modules that are still loading. */
  public CompletableFuture<Void> exportSection(
      String module, String path, Object expected, Map<String, Object> value) {
    return async(
            () -> {
              try {
                return configFiles.update(module, path, expected, value);
              } catch (Exception error) {
                throw new CompletionException(error);
              }
            })
        .thenCompose(
            candidate ->
                main.<Void>call(
                    () -> {
                      dev.lovelace.loveessential.world.WorldEntry.validateAvailable(candidate);
                      settings = candidate;
                      if (extensions != null) extensions.worlds.entry.refreshSnapshot();
                      return null;
                    }));
  }

  private record Loaded(SqliteStore store, Lang lang) {}

  @Override
  public void onEnable() {
        // Apply the bundled style update before any module reads its documents.
        try {
            Class.forName("dev.lovelace.lovecore.gui.GuiStyles")
                    .getMethod("migrate", org.bukkit.plugin.java.JavaPlugin.class).invoke(null, this);
        } catch (java.lang.reflect.InvocationTargetException error) {
            throw new IllegalStateException("Обновление оформления остановлено; проверьте конфиги и резервные копии", error.getCause());
        } catch (ReflectiveOperationException error) {
            getLogger().warning("Оформление не обновлено: обновите LoveCore. Причина: " + error);
        }

    MainThread.require();
    main = new MainThread(this);
    configFiles = new dev.lovelace.loveessential.config.ModuleConfigs(this);
    async(
            () -> {
              try {
                saveDefaultConfig();
                settings = configFiles.load();
                var language = new Lang(this);
                var database =
                    new SqliteStore(
                        getDataFolder().toPath().resolve("loveessential.db"),
                        getConfig().getInt("storage.write-queue", 256));
                synchronized (startupResources) {
                  if (stopping) {
                    database.close();
                    throw new CancellationException("plugin-stopped-during-startup");
                  }
                  store = database;
                  lang = language;
                }
                return new Loaded(database, language);
              } catch (Exception e) {
                throw new CompletionException(e);
              }
            })
        .thenCompose(
            bundle ->
                bundle
                    .store()
                    .publications()
                    .thenCompose(
                        pending ->
                            asyncRun(
                                    () -> {
                                      try {
                                        for (var e : pending.entrySet())
                                          bundle.lang().putAll(e.getValue());
                                      } catch (Exception e) {
                                        throw new CompletionException(e);
                                      }
                                    })
                                .thenCompose(
                                    v -> {
                                      CompletableFuture<Void> chain =
                                          CompletableFuture.completedFuture(null);
                                      for (String id : pending.keySet())
                                        chain =
                                            chain.thenCompose(
                                                ignored -> bundle.store().complete(id));
                                      return chain;
                                    }))
                    .thenApply(v -> bundle))
        .whenComplete(
            (bundle, error) -> {
              if (!isEnabled()) {
                if (bundle != null) bundle.store().close();
                return;
              }
              main.execute(
                  () -> {
                    if (error != null) {
                      Throwable cause = error;
                      while (cause.getCause() != null && !(cause instanceof dev.lovelace.loveessential.config.ConfigError))
                        cause = cause.getCause();
                      if (cause instanceof dev.lovelace.loveessential.config.ConfigError config)
                        getLogger().severe("Ошибка в настройках: " + config.detail() + ". Исправьте файл или удалите этот ключ.");
                      getLogger()
                          .log(
                              java.util.logging.Level.SEVERE,
                              lang == null
                                  ? "[loveessential.startup]"
                                  : lang.text("logs.start-failed"),
                              error);
                      getServer().getPluginManager().disablePlugin(this);
                      return;
                    }
                    try {
                      setup();
                    } catch (RuntimeException e) {
                      // Without this the plugin stays enabled but half-built, answering "starting".
                      getLogger()
                          .log(java.util.logging.Level.SEVERE, "[loveessential.setup]", e);
                      getServer().getPluginManager().disablePlugin(this);
                    }
                  });
            });
  }

  private void setup() {
    MainThread.require();
    dev.lovelace.loveessential.gui.MenuStyle.configure(
        new dev.lovelace.loveessential.gui.GuiSettings(this, lang));
    var worldIds = new dev.lovelace.loveessential.world.WorldIds(getLogger());
    worldIds.learnAll();
    getServer().getPluginManager().registerEvents(worldIds, this);
    love = new LoveBridge();
    conditions = new ConditionEngine(love);
    actions = new ActionEngine(this, lang, love);
    new dev.lovelace.loveessential.integration.NeighbourMenus(this, lang, love, actions);
    npcs = new NpcService(this, main, store, lang, conditions, actions, love);
    dialogs = new DialogService(this, npcs, conditions, actions, lang, store, main, love);
    npcs.dialogs(dialogs);
    wizard = new NpcWizard(this, main, store, lang, npcs, love);
    gameplay = new Gameplay(this, main, store, lang, love, this::module, actions);
    visibility =
        new dev.lovelace.loveessential.module.Visibility(
            new dev.lovelace.loveessential.module.Visibility.Effect() {
              @Override
              public void hide(java.util.UUID viewer, java.util.UUID target) {
                var a = Bukkit.getPlayer(viewer);
                var b = Bukkit.getPlayer(target);
                if (a != null && b != null) a.hidePlayer(LoveEssentialPlugin.this, b);
              }

              @Override
              public void show(java.util.UUID viewer, java.util.UUID target) {
                var a = Bukkit.getPlayer(viewer);
                var b = Bukkit.getPlayer(target);
                if (a != null && b != null) a.showPlayer(LoveEssentialPlugin.this, b);
              }
            });
    gameplay.visibility(visibility);
    modulePolicy = new dev.lovelace.loveessential.module.ModulePolicy(this, love, gameplay, lang);
    placeholders =
        new Placeholders(
            lang,
            love,
            gameplay::afk,
            conditions,
            () -> getConfig().getConfigurationSection("tab"));
    gameplay.placeholders(placeholders);
    gameplay.holograms().setup(placeholders, actions);
    getServer()
        .getServicesManager()
        .register(HologramService.class, gameplay.holograms(), this, ServicePriority.Normal);
    nicknames = new dev.lovelace.loveessential.module.Nicknames(this, main, lang, store, love);
    placeholders.nicknames(nicknames::display, nicknames::tabNames);
    messages =
        new dev.lovelace.loveessential.module.PrivateMessages(
            this, main, lang, store, love, gameplay, nicknames);
    inventories = new dev.lovelace.loveessential.module.InventoryInspector(this, lang, love);
    revive = new dev.lovelace.loveessential.module.Revive(this, lang, love, actions, inventories);
    displayPrefs = new dev.lovelace.loveessential.module.DisplayPreferences(this, main, store);
    joinQuit = new dev.lovelace.loveessential.module.JoinQuitStyles(this, main, lang, store);
    gameplay.joinQuit(joinQuit);
    achievements = new dev.lovelace.loveessential.module.AchievementService(this, main, store, lang, love);
    favorites = new dev.lovelace.loveessential.module.AchievementFavorites(this, store, achievements);
    secrets = new dev.lovelace.loveessential.module.Secrets(this, achievements);
    revive.secrets(secrets);
    profiles =
        new dev.lovelace.loveessential.module.PlayerProfiles(
            this, lang, love, gameplay, store, placeholders, messages, inventories);
    placeholders.playerValues(
        id ->
            new dev.lovelace.loveessential.tab.PlayerValues(
                java.util.List.of(
                    source(() -> achievements.values(id), "achievements"),
                    source(() -> secrets.values(id), "secrets"),
                    source(() -> displayPrefs.values(id), "display_"),
                    source(() -> revive.values(id), "revive_"),
                    source(() -> nicknames.values(id), "nickname", "real_name"),
                    new dev.lovelace.loveessential.tab.PlayerValues.Source(
                        java.util.List.of(),
                        key -> profiles.value(id, key),
                        () -> profiles.values(id)))));
    npcs.vanish(gameplay::vanished);
    tab = new TabModule(this, lang, placeholders, visibility, main, store);
    tab.display(displayPrefs);
    navigation = new dev.lovelace.loveessential.gui.MenuNavigation(this);
    dev.lovelace.loveessential.gui.MenuStyle.navigation(navigation);
    var api =
        new EssentialApi(
            npcs,
            conditions,
            actions,
            store,
            Math.clamp(getConfig().getLong("storage.profile-cache-mib", 16), 1, 256) * 1024 * 1024);
    essentialApi = api;
    api.travelerTickets(() -> module("waystones") ? gameplay.waystones().ticket().create(1) : null);
    conditions.register(
        "flag",
        (p, a) -> {
          var result = api.profile(p.getUniqueId(), a.get("key"));
          if (!result.isDone() || result.isCompletedExceptionally())
            return LoveEssentialService.Verdict.UNAVAILABLE;
          return result
                  .getNow(Optional.empty())
                  .map(v -> v.equals(a.getOrDefault("value", "true")))
                  .orElse(false)
              ? LoveEssentialService.Verdict.ALLOW
              : LoveEssentialService.Verdict.DENY;
        });
    getServer()
        .getServicesManager()
        .register(LoveEssentialService.class, api, this, ServicePriority.Normal);
    menus =
        new dev.lovelace.loveessential.gui.ControlMenus(
            this, main, lang, love, npcs, wizard, gameplay, nicknames);
    menus.display(displayPrefs);
    menus.joinQuit(joinQuit);
    menus.achievements(achievements);
    menus.favorites(favorites);
    profiles.favorites(favorites);
    content = new dev.lovelace.loveessential.content.ContentLibrary(this, main, store, lang, love);
    starter =
        new dev.lovelace.loveessential.content.StarterItems(this, main, store, lang, love, content);
    carriage =
        new dev.lovelace.loveessential.carriage.Carriage(
            this, main, store, lang, love, npcs, gameplay.waystones().ticket());
    contentMenus =
        new dev.lovelace.loveessential.content.ContentMenus(
            this, main, lang, love, content, starter, menus, actions);
    extensions =
        new Extensions(
            this, main, store, lang, love, conditions, actions, content, tab, placeholders);
    extensions.ui.beforeShow(
        p -> {
          menus.clearInput(p);
          dev.lovelace.loveessential.gui.MenuStyle.suspend(p);
        });
    menus.nativeDialogs(extensions.ui);
    profiles.nativeDialogs(extensions.ui);
    extensions.scoreboard.moduleSettings(p -> menus.settings(p, "scoreboard", "", 0));
    menus.scoreboardEditor(extensions.scoreboard::settings);
    extensions.tabSettings.advanced = p -> menus.settings(p, "tab", "", 0);
    dialogs.nativeDialogs(extensions.ui);
    gameplay.waystones().ui(extensions.ui);
    gameplay.portals().ui(extensions.ui, content, p -> menus.modules(p));
    gameplay.motd(extensions.windows::motd);
    var commands =
        new Commands(
            this,
            main,
            lang,
            store,
            npcs,
            wizard,
            dialogs,
            gameplay,
            love,
            menus,
            messages,
            inventories,
            profiles,
            nicknames,
            contentMenus,
            extensions);
    commands.revive(revive);
    commands.display(displayPrefs);
    commands.secrets(secrets);
    commands.achievements(achievements);
    commands.tab(tab);
    commands.carriage(carriage);
    for (String name : getDescription().getCommands().keySet()) {
      var command = getCommand(name);
      if (command != null) {
        command.setExecutor(commands);
        command.setTabCompleter(commands);
      }
    }
    store
        .list("module", Boolean.class)
        .thenCompose(
            saved ->
                main.call(
                    () -> {
                      for (String name : MODULES)
                        modules.put(name, getConfig().getBoolean("modules." + name, true));
                      for (var d : saved) {
                        modules.put(d.id(), d.value());
                        moduleRevisions.put(d.id(), d.revision());
                      }
                      return null;
                    }))
        .thenCompose(
            v ->
                CompletableFuture.allOf(
                    npcs.load(),
                    gameplay.load(),
                    content.load(),
                    starter.load(),
                    carriage.load(),
                    extensions.load()))
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        getLogger()
                            .log(
                                java.util.logging.Level.SEVERE,
                                lang.text("logs.start-failed"),
                                error);
                        getServer().getPluginManager().disablePlugin(this);
                        return;
                      }
                      try {
                        startServices();
                      } catch (RuntimeException e) {
                        ready = false;
                        getLogger()
                            .log(java.util.logging.Level.SEVERE, lang.text("logs.start-failed"), e);
                        getServer().getPluginManager().disablePlugin(this);
                      }
                    }));
  }

  /** Starts every service once the stored data is loaded; any failure disables the plugin. */
  private void startServices() {
    MainThread.require();
    if (module("npc")) npcs.start();
    var bypassStore = store;
    var bypass =
        new dev.lovelace.loveessential.module.Bypass(
            id -> bypassStore.profile(id, "loveessential.bypass"),
            (id, value) -> bypassStore.profile(id, "loveessential.bypass", value));
    getServer().getPluginManager().registerEvents(bypass, this);
    getServer().getOnlinePlayers().forEach(bypass::restore);
    getServer().getPluginManager().registerEvents(new dev.lovelace.loveessential.world.PortalBlast(this, lang), this);
    // Other Love* plugins ask the core whether a player bypasses limits; the answer lives here.
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.bypass.BypassService.class,
            dev.lovelace.loveessential.module.Bypass::active,
            this,
            ServicePriority.Normal);
    gameplay.start();
    nicknames.start();
    messages.start();
    inventories.start();
    revive.start();
    profiles.start();
    if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
      expansion =
          new LoveExpansion(this, placeholders, lang, love, gameplay::afk, gameplay::vanished);
      expansion.waystoneOpened(gameplay.waystones()::openedText);
      expansion.register();
    }
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.loveessential.api.TabService.class, tab.service(), this, ServicePriority.Normal);
    if (module("tab")) tab.start();
    content.refresh();
    ready = true;
    mechanics = new MechanicsService(this, gameplay, revive);
    getServer()
        .getServicesManager()
        .register(
            PlayerMechanicsService.class,
            mechanics,
            this,
            ServicePriority.Normal);
    mechanics.start();
    starter.start();
    carriage.start();
    extensions.start();
    displayPrefs.start();
    joinQuit.start();
    achievements.start();
    favorites.start();
    // Other plugins pick these by name in their config (LoveCore.loveEssential).
    // Registered only now: a plugin that asks earlier gets "no such provider" (a warning at worst), not a
    // provider that answers "no such NPC" while the data is still loading.
    npcProvider = new dev.lovelace.loveessential.npc.LoveEssentialNpcProvider(this, main, npcs, gameplay.holograms());
    npcProvider.start();
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.npc.NpcProvider.class, npcProvider, this, ServicePriority.Normal);
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.presence.PresenceOracle.class,
            new dev.lovelace.loveessential.module.LoveEssentialPresence(gameplay, nicknames),
            this,
            ServicePriority.Normal);
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.revive.DownedOracle.class, revive, this, ServicePriority.Normal);
    // LoveBrew's revive elixir lifts the downed through this contract.
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.revive.ReviveService.class, revive, this, ServicePriority.Normal);
    // Chat (LoveChat) reads the personal tag/suffix choices through this contract.
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.display.DisplayPrefs.class,
            displayPrefs,
            this,
            ServicePriority.Normal);
    // Other plugins mark easter eggs found through this contract; they are achievements of the category «secret».
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.secrets.SecretBook.class, secrets, this, ServicePriority.Normal);
    // The shared achievements: plugins report facts here, cosmetics (join/quit styles, suffixes) ask what is unlocked.
    getServer()
        .getServicesManager()
        .register(
            dev.lovelace.lovecore.api.achievements.Achievements.class,
            achievements,
            this,
            ServicePriority.Normal);
    getLogger().info(lang.text("logs.ready"));
    Bukkit.getPluginManager().callEvent(new LoveEssentialReadyEvent(essentialApi));
  }

  public dev.lovelace.loveessential.npc.LoveEssentialNpcProvider npcProvider() {
    return npcProvider;
  }

  public boolean ready() {
    return ready;
  }

  public dev.lovelace.loveessential.module.Secrets secrets() {
    return secrets;
  }

  public dev.lovelace.loveessential.module.AchievementService achievements() {
    return achievements;
  }

  public boolean module(String name) {
    return modules.getOrDefault(name, false);
  }

  public <T> CompletableFuture<T> async(java.util.function.Supplier<T> work) {
    return io.supply(work);
  }

  public CompletableFuture<Void> asyncRun(Runnable work) {
    return io.run(work);
  }

  /** Compatibility executor; internal I/O uses async/asyncRun so stop cancels owned futures. */
  public ExecutorService io() {
    return io;
  }

  public CompletableFuture<Void> module(String name, boolean value) {
    if (!Bukkit.isPrimaryThread())
      return main.call(() -> module(name, value)).thenCompose(future -> future);
    if (!MODULES.contains(name))
      return CompletableFuture.failedFuture(new IllegalArgumentException("errors.module"));
    long revision = moduleRevisions.getOrDefault(name, 0L);
    return store
        .save("module", name, revision, value, "admin")
        .thenCompose(
            rev ->
                main.call(
                    () -> {
                      moduleRevisions.put(name, rev);
                      modules.put(name, value);
                      if (name.equals("tab")) {
                        if (value) tab.start();
                        else tab.stop();
                      }
                      if (name.equals("npc")) npcs.enabled(value);
                      gameplay.applyVanish();
                      if (name.equals("nickname")) nicknames.refresh();
                      if (name.equals("crafting")) content.refresh();
                      if (name.equals("scoreboard") || name.equals("worlds")) extensions.refresh();
                      if (name.equals("rtp") && !value) gameplay.randomTeleport().clearQueue();
                      return null;
                    }));
  }

  /** Reload definitions used by the content editor while retaining all player records. */
  public void validateContentDefinitions(String kind, java.util.Map<String,Object> definitions) {
    if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Main thread required");
    var yaml = new org.bukkit.configuration.file.YamlConfiguration();
    var root = yaml.createSection("entries", definitions);
    if (kind.equals("achievements")) {
      var errors = new java.util.ArrayList<String>();
      dev.lovelace.loveessential.module.AchievementCatalog.parse(root, errors::add);
      if (!errors.isEmpty()) throw new IllegalArgumentException(String.join("; ", errors));
    } else if (kind.equals("joinquit")) {
      for (String id : root.getKeys(false)) {
        var entry=root.getConfigurationSection(id);
        org.bukkit.Material.valueOf(entry.getString("icon", "PAPER"));
        net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(entry.getString("join", ""));
        net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(entry.getString("quit", ""));
      }
    } else throw new IllegalArgumentException("Unsupported catalogue");
  }

  public CompletableFuture<Void> reloadContentDefinitions() {
    return reloadSettings().thenCompose(v -> main.<Void>call(() -> {
      achievements.reload();
      return null;
    }));
  }

  public CompletableFuture<Void> reloadSettings() {
    return changeSettings(configFiles::load);
  }

  @FunctionalInterface
  private interface SettingsLoad {
    org.bukkit.configuration.file.YamlConfiguration load() throws Exception;
  }

  private CompletableFuture<Void> changeSettings(SettingsLoad loader) {
    if (!reloading.compareAndSet(false, true))
      return CompletableFuture.failedFuture(new IllegalArgumentException("wizard.busy"));
    return async(
            () -> {
              try {
                var candidate = loader.load();
                lang.reload();
                return candidate;
              } catch (Exception e) {
                throw new CompletionException(e);
              }
            })
        .thenCompose(
            candidate ->
                main.<Void>call(
                    () -> {
                      dev.lovelace.loveessential.world.WorldEntry.validateAvailable(candidate);
                      settings = candidate;
                      if (extensions != null) extensions.worlds.entry.refreshSnapshot();
                      return null;
                    }))
        .thenCompose(v -> store.list("module", Boolean.class))
        .thenCompose(
            saved ->
                main.<Void>call(
                    () -> {
                      boolean previousNpc = module("npc");
                      for (String name : MODULES)
                        modules.put(name, getConfig().getBoolean("modules." + name, true));
                      for (var d : saved) {
                        modules.put(d.id(), d.value());
                        moduleRevisions.put(d.id(), d.revision());
                      }
                      if (previousNpc != module("npc")) npcs.enabled(module("npc"));
                      placeholders.clear();
                      tab.stop();
                      if (module("tab")) tab.start();
                      gameplay.applyVanish();
                      gameplay.randomTeleport().clearQueue();
                      nicknames.refresh();
                      content.refresh();
                      extensions.refresh();
                      return null;
                    }))
        .whenComplete((v, error) -> reloading.set(false));
  }

  public static void validateConfig(org.bukkit.configuration.ConfigurationSection config) {
    dev.lovelace.loveessential.travel.Waystones.validate(config);
    dev.lovelace.loveessential.scoreboard.ScoreboardModule.validate(config);
    dev.lovelace.loveessential.tab.TabModule.validate(config);
    for (String module : MODULES)
      dev.lovelace.loveessential.module.ModulePolicy.validate(config, module);
    bounded(config, "storage.write-queue", 1, 65536);
    bounded(config, "storage.backup-keep", 1, 1000);
    bounded(config, "crafting.max-recipes", 1, 10000);
    bounded(config, "worlds.max-worlds", 1, 256);
    dev.lovelace.loveessential.world.WorldAccessPolicy.read(config);
    bounded(config, "scenarios.max-rules", 1, 10000);
    bounded(config, "scenarios.max-steps", 1, 128);
    bounded(config, "scenarios.max-starts-per-minute", 1, 10000);
    bounded(config, "dialogs.max-definitions", 1, 10000);
    bounded(config, "scoreboard.refresh-ticks", 2, 1200);
    bounded(config, "scoreboard.update-interval", 2, 1200);
    bounded(config, "scoreboard.delay-on-join-ms", 0, 60000);
    bounded(config, "scoreboard.show-seconds", 1, 3600);
    bounded(config, "scoreboard.overrides.max-seconds", 1, 86400);
    bounded(config, "scoreboard.overrides.per-player-limit", 1, 32);
    bounded(config, "nickname.min-length", 1, 32);
    bounded(config, "nickname.max-length", 1, 32);
    if (config.getInt("nickname.min-length", 3) > config.getInt("nickname.max-length", 24))
      throw new IllegalArgumentException("errors.config");
    String nickColor = config.getString("nickname.default-color", "");
    if (!nickColor.isBlank()) dev.lovelace.loveessential.module.Nicknames.color(nickColor);
    var gradients = config.getConfigurationSection("nickname.gradients");
    if (gradients != null)
      for (String key : gradients.getKeys(false)) {
        var colors = gradients.getStringList(key);
        if (colors.size() < 2 || colors.size() > 5)
          throw new IllegalArgumentException("errors.config");
        colors.forEach(dev.lovelace.loveessential.module.Nicknames::color);
      }
    bounded(config, "messages.max-length", 1, 4096);
    bounded(config, "messages.cooldown-ms", 0, 60000);
    bounded(config, "messages.max-ignored", 1, 10000);
    bounded(config, "inventory.refresh-ticks", 1, 200);
    for (String path :
        List.of("profile.privacy.default-visible", "profile.privacy.default-activity-visible"))
      if (config.contains(path) && !(config.get(path) instanceof Boolean))
        throw new IllegalArgumentException("errors.config");
    bounded(config, "profile.refresh-ticks", 20, 1200);
    bounded(config, "profile.persist-seconds", 60, 86400);
    bounded(config, "tab.refresh-ticks", 2, 1200);
    bounded(config, "tab.bossbar-refresh-ticks", 2, 1200);
    bounded(config, "tab.header-footer.refresh-ticks", 2, 1200);
    bounded(config, "tab.nametag.refresh-ticks", 2, 1200);
    bounded(config, "tab.per-world-playerlist.refresh-ticks", 2, 1200);
    bounded(config, "npc.max-active", 0, 10000);
    bounded(config, "npc.tracking.update-ticks", 1, 20);
    bounded(config, "npc.tracking.max-turn-degrees", 1, 180);
    bounded(config, "npc.max-definitions", 1, 100000);
    bounded(config, "npc.max-route-points", 1, 10000);
    bounded(config, "npc.pathfinding.threads", 1, 4);
    bounded(config, "npc.pathfinding.radius", 4, 24);
    bounded(config, "npc.pathfinding.max-nodes", 1, 100000);
    bounded(config, "npc.pathfinding.plans-per-tick", 1, 100);
    bounded(config, "hologram.max-holograms", 1, 4096);
    bounded(config, "hologram.max-visible-per-player", 1, 256);
    bounded(config, "hologram.max-display-entities", 33, 50000);
    bounded(config, "traces.interval-ms", 50, 5000);
    decimal(config, "hologram.creation-height", .5, 10);
    decimal(config, "traces.stride", .2, 3);
    decimal(config, "traces.view-distance", 4, 64);
    decimal(config, "sitride.ride-range", 1, 8);
    bounded(config, "sitride.ride-max-stack", 2, 8);
    if (config.contains("sitride.ride-denied-types")) {
      if (!(config.get("sitride.ride-denied-types") instanceof java.util.List<?> denied))
        throw new IllegalArgumentException("errors.config");
      for (Object type : denied)
        try {
          org.bukkit.entity.EntityType.valueOf(type.toString().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
          throw new IllegalArgumentException("errors.config", e);
        }
    }
    dev.lovelace.loveessential.module.RandomTeleport.validate(config);
    dev.lovelace.loveessential.module.Revive.validate(config);
    dev.lovelace.loveessential.carriage.Carriage.validate(config);
    dev.lovelace.loveessential.calamity.CalamityService.validate(config);
    bounded(config, "portal.max-portals", 1, 1024);
    bounded(config, "portal.max-volume", 1, 262144);
    bounded(config, "portal.default-cooldown-seconds", 0, 86400);
    bounded(config, "portal.particles.refresh-ticks", 2, 1200);
    bounded(config, "portal.particles.per-player-budget", 1, 1024);
    bounded(config, "portal.particles.per-portal-budget", 1, 256);
    bounded(config, "portal.particles.creation-ticks", 0, 1200);
    decimal(config, "portal.particles.view-distance", 4, 96);
    if (config.contains("traces.color")
        && !config.getString("traces.color", "").matches("[0-9a-fA-F]{6}"))
      throw new IllegalArgumentException("errors.config");
    bounded(config, "afk.timeout-seconds", 1, 31536000);
    bounded(config, "afk.kick-after-seconds", 0, 31536000);
    bounded(config, "night-skip.max-multiplier", 1, 1000);
    bounded(config, "actions.max-economy-amount", 1, 1000000000);
    if (config.contains("npc.allowed-types")) {
      if (!(config.get("npc.allowed-types") instanceof java.util.List<?> types) || types.isEmpty())
        throw new IllegalArgumentException("errors.config");
      for (Object value : config.getList("npc.allowed-types")) {
        try {
          var type = org.bukkit.entity.EntityType.valueOf(value.toString());
          if (!type.isAlive() || !type.isSpawnable())
            throw new IllegalArgumentException("errors.config");
        } catch (RuntimeException e) {
          throw new IllegalArgumentException("errors.config", e);
        }
      }
    }
    var bars = config.getConfigurationSection("tab.bossbars");
    if (bars != null)
      for (String id : bars.getKeys(false)) {
        try {
          net.kyori.adventure.bossbar.BossBar.Color.valueOf(
              bars.getString(id + ".color", "YELLOW"));
          net.kyori.adventure.bossbar.BossBar.Overlay.valueOf(
              bars.getString(id + ".overlay", "PROGRESS"));
          double progress = bars.getDouble(id + ".progress", 1);
          if (!Double.isFinite(progress) || progress < 0 || progress > 1)
            throw new IllegalArgumentException();
        } catch (RuntimeException e) {
          throw new IllegalArgumentException("errors.config", e);
        }
      }
  }

  private static void decimal(
      org.bukkit.configuration.ConfigurationSection config, String path, double min, double max) {
    if (!config.contains(path)) return;
    Object value = config.get(path);
    if (!(value instanceof Number n)
        || !Double.isFinite(n.doubleValue())
        || n.doubleValue() < min
        || n.doubleValue() > max) throw new IllegalArgumentException("errors.config");
  }

  private static void bounded(
      org.bukkit.configuration.ConfigurationSection config, String path, double min, double max) {
    if (!config.contains(path)) return;
    Object value = config.get(path);
    if (!(value instanceof Number n)
        || !Double.isFinite(n.doubleValue())
        || n.doubleValue() < min
        || n.doubleValue() > max
        || (!path.equals("night-skip.max-multiplier")
            && n.doubleValue() != Math.rint(n.doubleValue())))
      throw dev.lovelace.loveessential.config.ConfigError.range(path, value, min, max);
  }

  private void closeOwnedMenus() {
    MainThread.require();
    for (var player : Bukkit.getOnlinePlayers()) {
      var inventory = player.getOpenInventory().getTopInventory();
      if (inventory != null
          && inventory.getHolder() instanceof dev.lovelace.loveessential.gui.GuiLayout)
        closeSafely("menu." + player.getUniqueId(), player::closeInventory);
    }
  }

  private void closeSafely(String component, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException | LinkageError failure) {
      getLogger().log(java.util.logging.Level.SEVERE,
          "Не удалось завершить компонент LoveEssential: " + component, failure);
    }
  }

  @Override
  public void onDisable() {
    MainThread.require();
    synchronized (startupResources) { stopping = true; }
    ready = false;
    dev.lovelace.loveessential.module.Bypass.clear();
    MainThread.stop(this);
    try {
      closeSafely("open-menus", this::closeOwnedMenus);
      if (mechanics != null) closeSafely("mechanics", mechanics::close);
      closeSafely("services", () -> getServer().getServicesManager().unregisterAll(this));
      if (expansion != null) {
        closeSafely("expansion", expansion::close);
        closeSafely("expansion.unregister", () -> expansion.unregister());
      }
      if (npcProvider != null) closeSafely("npcProvider", npcProvider::close);
      if (revive != null) closeSafely("revive", revive::close);
      if (displayPrefs != null) closeSafely("displayPrefs", displayPrefs::close);
      if (joinQuit != null) closeSafely("joinQuit", joinQuit::close);
      if (favorites != null) closeSafely("favorites", favorites::close);
      if (achievements != null) closeSafely("achievements", achievements::close);
      if (extensions != null) closeSafely("extensions", extensions::close);
      if (contentMenus != null) closeSafely("contentMenus", contentMenus::close);
      if (carriage != null) closeSafely("carriage", carriage::close);
      if (starter != null) closeSafely("starter", starter::close);
      if (content != null) closeSafely("content", content::close);
      if (menus != null) closeSafely("menus", menus::close);
      if (wizard != null) closeSafely("wizard", wizard::close);
      if (dialogs != null) closeSafely("dialogs", dialogs::close);
      if (npcs != null) closeSafely("npcs", npcs::close);
      if (tab != null) closeSafely("tab", tab::close);
      if (profiles != null) closeSafely("profiles", profiles::close);
      if (inventories != null) closeSafely("inventories", inventories::close);
      if (messages != null) closeSafely("messages", messages::close);
      if (nicknames != null) closeSafely("nicknames", nicknames::close);
      if (gameplay != null) closeSafely("gameplay", gameplay::close);
      if (navigation != null) closeSafely("navigation", navigation::close);
      closeSafely("navigation.static", () -> dev.lovelace.loveessential.gui.MenuStyle.navigation(null));
      closeSafely("gui.static", () -> dev.lovelace.loveessential.gui.MenuStyle.configure(null));
      if (essentialApi != null) closeSafely("essentialApi", essentialApi::close);
    } finally {
      try {
        closeSafely("io", () -> io.stop(java.time.Duration.ofSeconds(2)));
      } finally {
        try {
          if (store != null) closeSafely("sqlite", store::close);
        } finally {
          MainThread.detach(this);
        }
      }
    }
  }

  /** Shared ignore list (chat, private messages, requests); read reflectively by LoveChat. */
  public boolean isIgnoring(java.util.UUID who, java.util.UUID target) {
    return messages != null && messages.ignores(who, target);
  }

  /** Moves one entry from another plugin's old list into the shared one; false means retry later. */
  public boolean importIgnore(org.bukkit.entity.Player who, java.util.UUID target) {
    return messages != null && messages.importIgnore(who, target);
  }

  /** Adds or removes a shared ignore entry; false means the list is not ready, retry later. */
  public boolean setIgnored(org.bukkit.entity.Player who, java.util.UUID target, boolean ignore) {
    return messages != null && messages.setIgnored(who, target, ignore);
  }

  private static dev.lovelace.loveessential.tab.PlayerValues.Source source(
      java.util.function.Supplier<java.util.Map<String, String>> map, String... prefixes) {
    return dev.lovelace.loveessential.tab.PlayerValues.Source.of(map, prefixes);
  }
}
