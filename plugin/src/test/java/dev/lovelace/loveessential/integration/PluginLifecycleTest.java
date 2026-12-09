package dev.lovelace.loveessential.integration;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.api.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.bukkit.Bukkit;
import org.junit.jupiter.api.*;
import org.mockbukkit.mockbukkit.*;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

class PluginLifecycleTest {
  ServerMock server;
  LoveEssentialPlugin plugin;
  dev.lovelace.loveessential.dialog.NativeDialogs dialogs;
  final java.util.Map<java.util.UUID, dev.lovelace.loveessential.dialog.NativeDialogs.Form> forms =
      new java.util.HashMap<>();

  void respond(PlayerMock p, String button, java.util.Map<String, String> values) {
    assertTrue(dialogs.respond(p, forms.get(p.getUniqueId()).token(), button, values));
  }

  @BeforeEach
  void setup() throws Exception {
    server = MockBukkit.mock();
    server.addSimpleWorld("world");
    MockBukkit.createMockPlugin("LoveCore");
    plugin = MockBukkit.load(LoveEssentialPlugin.class);
    waitFor(plugin::ready);
    dialogs = internal("extensions", dev.lovelace.loveessential.Extensions.class).ui;
    dialogs.presenter((player, form) -> forms.put(player.getUniqueId(), form));
    plugin.getConfig().set("npc.max-active", 0);
    await(plugin.module("tab", false));
    await(plugin.module("scoreboard", false));
  }

  @AfterEach
  void teardown() {
    MockBukkit.unmock();
  }

  void waitFor(BooleanSupplier condition) throws Exception {
    long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < end) {
      server.getScheduler().performOneTick();
      Thread.sleep(5);
    }
    assertTrue(condition.getAsBoolean(), "async server operation did not finish");
  }

  <T> T await(CompletableFuture<T> future) throws Exception {
    waitFor(future::isDone);
    return future.get(1, TimeUnit.SECONDS);
  }

  PlayerMock admin() {
    var p = server.addPlayer("Builder");
    p.setOp(true);
    return p;
  }

  @Test
  void flatModuleMigratesWithBackupAndGuiHasCurrentEditableTemplates() throws Exception {
    var directory = plugin.getDataFolder().toPath();
    java.nio.file.Files.delete(directory.resolve("modules/afk/afk.yml"));
    java.nio.file.Files.delete(directory.resolve("modules/afk/gui.yml"));
    String legacy =
        "enabled: true\n"
            + "timeout-seconds: 19\n"
            + "gui:\n"
            + "  menus:\n"
            + "    example:\n"
            + "      title-key: common.back\n";
    java.nio.file.Files.writeString(directory.resolve("modules/afk.yml"), legacy);
    await(plugin.reloadSettings());
    assertEquals(19, plugin.getConfig().getInt("afk.timeout-seconds"));
    assertEquals(
        legacy,
        java.nio.file.Files.readString(directory.resolve("modules/afk.yml.pre-folders.bak")));
    assertFalse(java.nio.file.Files.exists(directory.resolve("modules/afk.yml")));
    assertEquals("<yellow>Назад", plugin.getConfig().getString("afk.gui.menus.example.title"));
    var gui =
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            directory.resolve("modules/profile/gui.yml").toFile());
    assertTrue(gui.contains("menus.profile-menu-title.title"));
    var p = admin();
    String previous = plugin.getConfig().getString("profile.gui.menus.profile-menu-title.title");
    await(
        plugin.editSetting(
            "profile", "gui.menus.profile-menu-title.title", previous, "<gold>Мой профиль"));
    server.dispatchCommand(p, "profile");
    assertTrue(
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(p.getOpenInventory().title())
            .contains("Мой профиль"));
    assertFalse(
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                directory.resolve("modules/profile/profile.yml").toFile())
            .contains("gui"));
  }

  @Test
  void moduleAccessStatesAreSelectedInGuiAndPersistOnlyInModuleFile() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea module home");
    click(p, itemNamed(p, "Ограничения использования"));
    click(p, itemNamed(p, "Запрещённые состояния"));
    click(p, p.getOpenInventory().getTopInventory().getSize() - 3);
    click(p, itemNamed(p, "бой"));
    waitFor(() -> plugin.getConfig().getStringList("home.access.denied-states").contains("combat"));
    var folder = plugin.getDataFolder().toPath();
    var saved =
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            folder.resolve("modules/home/home.yml").toFile());
    assertEquals(java.util.List.of("combat"), saved.getStringList("access.denied-states"));
    assertFalse(
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                folder.resolve("config.yml").toFile())
            .contains("home"));
  }

  @Test
  void registersApiAndCreatesPersistentNpcThroughWizard() throws Exception {
    PlayerMock p = admin();
    assertTrue(server.dispatchCommand(p, "npc wizard"));
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "npc set id guard");
    server.dispatchCommand(p, "npc set name Страж ворот");
    server.dispatchCommand(p, "npc set type VILLAGER");
    server.dispatchCommand(p, "npc path add");
    server.dispatchCommand(p, "npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    assertNotNull(api);
    waitFor(() -> api.npc("guard").isPresent());
    var n = api.npc("guard").orElseThrow();
    assertEquals("VILLAGER", n.entityType());
    assertEquals(1, n.route().points().size());
    assertTrue(n.revision() > 0);
    String text =
        java.nio.file.Files.readString(
            plugin.getDataFolder().toPath().resolve("modules/npc/npc.yml"));
    assertTrue(text.contains("Страж ворот"));
    assertTrue(
        java.nio.file.Files.exists(plugin.getDataFolder().toPath().resolve("loveessential.db")));
  }

  @Test
  void creatingNpcReplacesLeftoverDraftAfterConfirmation() throws Exception {
    PlayerMock p = admin();
    server.dispatchCommand(p, "npc create first");
    waitFor(() -> p.getOpenInventory().getTopInventory() != null
        && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "npc set name Первый");
    // A second create must not fail with "draft already open": it asks to replace the draft.
    server.dispatchCommand(p, "npc create second");
    server.getScheduler().performTicks(40);
    waitFor(() -> hasItemNamed(p, "Подтвердить"));
    click(p, itemNamed(p, "Подтвердить"));
    waitFor(() -> p.getOpenInventory().getTopInventory() != null
        && p.getOpenInventory().getTopInventory().getSize() >= 27
        && !hasItemNamed(p, "Заменить черновик"));
    server.dispatchCommand(p, "npc set name Второй");
    server.dispatchCommand(p, "npc set type VILLAGER");
    server.dispatchCommand(p, "npc path add");
    server.dispatchCommand(p, "npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("second").isPresent());
    assertTrue(api.npc("first").isEmpty());
  }

  @Test
  void playerWithoutEditorPermissionCannotCreateNpc() throws Exception {
    var p = server.addPlayer("Visitor");
    server.dispatchCommand(p, "npc wizard");
    server.getScheduler().performTicks(2);
    assertTrue(
        p.getOpenInventory().getTopInventory() == null
            || p.getOpenInventory().getTopInventory().getSize() != 54);
    assertTrue(Bukkit.getServicesManager().load(LoveEssentialService.class).npcs().isEmpty());
  }

  @Test
  void profileRoundTripsThroughPublicApi() throws Exception {
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    var id = java.util.UUID.randomUUID();
    await(api.profile(id, "lovequests.chapter", "3"));
    assertEquals("3", await(api.profile(id, "lovequests.chapter")).orElseThrow());
  }

  @Test
  void disabledNpcModuleRejectsCommands() throws Exception {
    PlayerMock p = admin();
    await(plugin.module("npc", false));
    server.dispatchCommand(p, "npc wizard");
    server.getScheduler().performTicks(2);
    assertTrue(
        p.getOpenInventory().getTopInventory() == null
            || p.getOpenInventory().getTopInventory().getSize() != 54);
  }

  @Test
  void reloadAppliesConfigAndPreservesSqliteModuleOverrides() throws Exception {
    plugin.getConfig().set("modules.home", false);
    plugin.saveConfig();
    await(plugin.reloadSettings());
    assertFalse(plugin.module("home"));
    await(plugin.module("home", true));
    await(plugin.reloadSettings());
    assertTrue(plugin.module("home"));
  }

  java.util.List<String> suggestions(PlayerMock p, String command, String... args) {
    return java.util.Objects.requireNonNull(plugin.getCommand(command))
        .tabComplete(p, command, args);
  }

  void click(PlayerMock p, int slot) {
    click(p, slot, org.bukkit.event.inventory.ClickType.LEFT);
  }

  void click(PlayerMock p, int slot, org.bukkit.event.inventory.ClickType type) {
    var event =
        new org.bukkit.event.inventory.InventoryClickEvent(
            p.getOpenInventory(),
            org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
            slot,
            type,
            org.bukkit.event.inventory.InventoryAction.PICKUP_ALL);
    server.getPluginManager().callEvent(event);
    server.getScheduler().performOneTick();
    assertTrue(event.isCancelled(), "menu items must never enter the player inventory");
  }

  @Test
  void allCommandsAreDiscoverableUnderLeAndHomeIsSingle() throws Exception {
    var p = admin();
    var names = suggestions(p, "loveessential", "");
    for (String name : plugin.getDescription().getCommands().keySet())
      if (!name.equals("loveessential")) assertTrue(names.contains(name), name);
    assertTrue(
        suggestions(p, "loveessential", "npc", "")
            .containsAll(java.util.List.of("create", "delete", "clone", "enable", "disable")));
    assertEquals(
        suggestions(p, "npc", "set", ""), suggestions(p, "loveessential", "npc", "set", ""));
    assertTrue(suggestions(p, "loveessential", "module", "").contains("tab"));
    assertTrue(
        suggestions(p, "loveessential", "npc", "set", "interaction-mode", "")
            .contains("RIGHT_CLICK"));
    server.dispatchCommand(p, "lea sethome");
    var store = internal("store", dev.lovelace.loveessential.storage.SqliteStore.class);
    await(store.profile(p.getUniqueId(), "test.barrier", "true"));
    assertTrue(
        await(
                store.get(
                    "place",
                    "home:" + p.getUniqueId() + ":default",
                    dev.lovelace.loveessential.module.Gameplay.Place.class))
            .isPresent());
    assertTrue(suggestions(p, "home", "").isEmpty());
    // A database barrier alone does not publish the saved home to the main-thread cache.
    var gameplay = internal("gameplay", dev.lovelace.loveessential.module.Gameplay.class);
    waitFor(() -> gameplay.names(p, "home").contains("default"));
    server.dispatchCommand(p, "lea удалитьдом");
    waitFor(() -> gameplay.names(p, "home").isEmpty());
    await(store.profile(p.getUniqueId(), "test.barrier", "true"));
    assertTrue(
        await(
                store.get(
                    "place",
                    "home:" + p.getUniqueId() + ":default",
                    dev.lovelace.loveessential.module.Gameplay.Place.class))
            .isEmpty());
  }

  @Test
  void npcCanBeCreatedAndDeletedFromRootMenus() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc");
    assertLayout(p);
    click(p, itemNamed(p, "Создать NPC"));
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && ((dev.lovelace.loveessential.gui.GuiLayout)
                        p.getOpenInventory().getTopInventory().getHolder())
                    .guiId()
                    .equals("gui.wizard-title"));
    server.dispatchCommand(p, "npc set id menu_guard");
    assertLayout(p);
    click(p, itemNamed(p, "Тип сущности"), org.bukkit.event.inventory.ClickType.SHIFT_LEFT); // full entity picker
    assertLayout(p);
    click(p, itemNamed(p, "Житель")); // VILLAGER
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("menu_guard").isPresent());
    assertEquals("VILLAGER", api.npc("menu_guard").orElseThrow().entityType());
    assertTrue(suggestions(p, "loveessential", "npc", "delete", "").contains("1"));
    server.dispatchCommand(p, "lea npc");
    // right click opens the NPC's actions; deletion is one of them and still asks for a confirmation
    click(p, itemWithLore(p, "ID: №1"), org.bukkit.event.inventory.ClickType.RIGHT);
    click(p, itemNamed(p, "Удалить NPC"));
    assertTrue(api.npc("menu_guard").isPresent(), "opening confirmation must not delete anything");
    String target =
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(
                p.getOpenInventory()
                    .getTopInventory()
                    .getItem(itemNamed(p, "№1"))
                    .getItemMeta()
                    .displayName());
    assertEquals("№1", target);
    click(p, itemNamed(p, "Подтвердить"));
    waitFor(() -> api.npc("menu_guard").isEmpty());
  }

  void assertLayout(PlayerMock p) {
    var inventory = p.getOpenInventory().getTopInventory();
    int size = inventory.getSize();
    assertTrue(java.util.Set.of(27, 36, 54).contains(size));
    int header = size >= 45 ? 18 : 9;
    for (int slot = 0; slot < header; slot++)
      assertNotNull(inventory.getItem(slot), "header " + slot);
    for (int slot = size - 9; slot < size; slot++)
      assertNotNull(inventory.getItem(slot), "footer " + slot);
    for (int row = header; row < size - 9; row += 9) {
      if (size != 54 || row != 36) {
        assertNull(inventory.getItem(row), "left wall");
        assertNull(inventory.getItem(row + 8), "right wall");
      }
      for (int slot = row + 1; slot < row + 8; slot++)
        if (inventory.getItem(slot) != null)
          assertNotEquals(
              org.bukkit.Material.GRAY_STAINED_GLASS_PANE, inventory.getItem(slot).getType());
    }
    assertTrue(
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(inventory.getItem(size - 1).getItemMeta().displayName())
            .contains("Закрыть"));
  }

  @Test
  void moduleEditorPersistsOnlyToItsOwnFileAndRejectsStaleChanges() throws Exception {
    await(plugin.editSetting("afk", "timeout-seconds", 300, 7));
    assertEquals(7, plugin.getConfig().getInt("afk.timeout-seconds"));
    var folder = plugin.getDataFolder().toPath();
    var core =
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            folder.resolve("config.yml").toFile());
    assertFalse(core.contains("afk"));
    assertFalse(core.contains("npc"));
    assertFalse(core.contains("tab"));
    assertEquals(
        7,
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                folder.resolve("modules/afk/afk.yml").toFile())
            .getInt("timeout-seconds"));
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> await(plugin.editSetting("afk", "timeout-seconds", 300, 9)));
    assertEquals(7, plugin.getConfig().getInt("afk.timeout-seconds"));
    await(plugin.reloadSettings());
    assertEquals(7, plugin.getConfig().getInt("afk.timeout-seconds"));
  }

  @Test
  void legacyConfigMigratesWithoutLosingValuesAndKeepsBackup() throws Exception {
    var folder = plugin.getDataFolder().toPath();
    try (var files = java.nio.file.Files.walk(folder.resolve("modules"))) {
      for (var path : files.sorted(java.util.Comparator.reverseOrder()).toList())
        java.nio.file.Files.delete(path);
    }
    String legacy =
        "config-version: 2\n"
            + "modules:\n"
            + "  tab: false\n"
            + "  traces: true\n"
            + "afk:\n"
            + "  timeout-seconds: 17\n"
            + "npc:\n"
            + "  max-active: 0\n"
            + "tab:\n"
            + "  refresh-ticks: 25\n"
            + "  external:\n"
            + "    config:\n"
            + "      custom-value: preserved\n"
            + "actions:\n"
            + "  max-economy-amount: 42\n";
    java.nio.file.Files.writeString(folder.resolve("config.yml"), legacy);
    await(plugin.reloadSettings());
    assertEquals(17, plugin.getConfig().getInt("afk.timeout-seconds"));
    assertEquals(25, plugin.getConfig().getInt("tab.refresh-ticks"));
    assertNull(plugin.getConfig().getString("tab.external.config.custom-value"));
    assertEquals(42, plugin.getConfig().getInt("actions.max-economy-amount"));
    assertTrue(plugin.module("traces"));
    assertEquals(
        legacy, java.nio.file.Files.readString(folder.resolve("config.yml.pre-modules.bak")));
    assertFalse(
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                folder.resolve("config.yml").toFile())
            .contains("tab"));
  }

  @Test
  void malformedModuleFileDoesNotReplaceActiveConfiguration() throws Exception {
    var previous = plugin.getConfig();
    var file = plugin.getDataFolder().toPath().resolve("modules/tab/tab.yml");
    String original = java.nio.file.Files.readString(file);
    String broken = "engine: [invalid yaml";
    java.nio.file.Files.writeString(file, broken);
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> await(plugin.reloadSettings()));
    assertSame(previous, plugin.getConfig());
    assertEquals(broken, java.nio.file.Files.readString(file));
    java.nio.file.Files.writeString(file, original);
    var npcFile = plugin.getDataFolder().toPath().resolve("modules/npc/npc.yml");
    String wrongType = "enabled: true\npathfinding: invalid-section\n";
    java.nio.file.Files.writeString(npcFile, wrongType);
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> await(plugin.reloadSettings()));
    assertSame(previous, plugin.getConfig());
    assertEquals(wrongType, java.nio.file.Files.readString(npcFile));
  }

  @Test
  void tabAndModuleSettingsOpenMenusAndPermissionIsCheckedAgainOnClick() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea tab");
    assertLayout(p);
    p.setOp(false);
    click(p, 4); // module toggle
    assertFalse(plugin.module("tab"));
    assertFalse(suggestions(p, "loveessential", "npc", "").contains("delete"));
    server.dispatchCommand(p, "lea module home");
    assertFalse(p.isOp());
  }

  @Test
  void tabBooleanCanBeEditedFromGuiAndSurvivesReload() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea module tab");
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    // The module menu pages 21 settings at a time; the next button is slot 44.
    int slot = -1;
    for (int page = 0; page < 3 && slot < 0; page++) {
      var inventory = p.getOpenInventory().getTopInventory();
      for (int i = 18; i < 45; i++) {
        var item = inventory.getItem(i);
        if (item != null
            && plain.serialize(item.getItemMeta().displayName()).equals("Сортировка включена"))
          slot = i;
      }
      if (slot < 0) click(p, 44);
    }
    assertTrue(slot >= 0, "sorting editor must be visible");
    click(p, slot);
    waitFor(() -> !plugin.getConfig().getBoolean("tab.sorting-enabled"));
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    await(plugin.reloadSettings());
    assertFalse(plugin.getConfig().getBoolean("tab.sorting-enabled"));
    var file = plugin.getDataFolder().toPath().resolve("modules/tab/tab.yml");
    assertFalse(
        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file.toFile())
            .getBoolean("sorting-enabled"));
  }

  <T> T internal(String field, Class<T> type) throws Exception {
    var f = LoveEssentialPlugin.class.getDeclaredField(field);
    f.setAccessible(true);
    return type.cast(f.get(plugin));
  }

  void messageReady(PlayerMock... players) throws Exception {
    var messages = internal("messages", dev.lovelace.loveessential.module.PrivateMessages.class);
    waitFor(
        () -> {
          try {
            for (var p : players) {
              messages.preferences(p);
              for (var other : players) if (!p.canSee(other)) return false;
            }
            return true;
          } catch (IllegalArgumentException e) {
            return false;
          }
        });
    plugin.getConfig().set("messages.cooldown-ms", 0);
    for (var p : players) drain(p);
  }

  String drain(PlayerMock player) {
    var out = new StringBuilder();
    String next;
    while ((next = player.nextMessage()) != null) out.append(next).append('\n');
    return out.toString();
  }

  public static class ModerationNeighbor extends org.bukkit.plugin.java.JavaPlugin {
    public final java.util.Set<java.util.UUID> muted=new java.util.HashSet<>();
    public ModerationNeighbor getModerationService(){return this;}
    public boolean isMuted(java.util.UUID uuid){return muted.contains(uuid);}
  }
  @Test void shadowMuteNeverReachesPrivateMessageRecipientOrReplyState()throws Exception {
    var description=new org.bukkit.plugin.PluginDescriptionFile(new java.io.StringReader("name: LoveWebAdmin\nversion: 1\nmain: "+ModerationNeighbor.class.getName()+"\n"));
    var moderation=MockBukkit.loadWith(ModerationNeighbor.class,description);
    var sender=server.addPlayer("Muted");var recipient=server.addPlayer("Receiver");
    messageReady(sender,recipient);
    moderation.muted.add(sender.getUniqueId());
    var messages=internal("messages",dev.lovelace.loveessential.module.PrivateMessages.class);
    messages.send(sender,recipient,"Скрытое сообщение");
    assertTrue(drain(sender).contains("Скрытое сообщение"));
    assertFalse(drain(recipient).contains("Скрытое сообщение"));
    moderation.muted.clear();
    messages.send(sender,recipient,"Обычное сообщение");
    assertTrue(drain(recipient).contains("Обычное сообщение"));
  }

  @Test
  void privateMessagesReplyAndEscapePlayerText() throws Exception {
    var alice = server.addPlayer("Alice");
    var bob = server.addPlayer("Bob");
    messageReady(alice, bob);
    server.dispatchCommand(alice, "lea tell Bob <red>привет</red>");
    assertTrue(
        drain(bob).contains("<red>привет</red>"),
        "message text must not become MiniMessage markup");
    server.dispatchCommand(bob, "lea r ответ");
    assertTrue(drain(alice).contains("ответ"));
    assertTrue(suggestions(alice, "loveessential", "msg", "B").contains("Bob"));
    assertFalse(suggestions(alice, "loveessential", "").contains("invsee"));
  }

  @Test
  void ignoreAndTogglePersistAndPreventDelivery() throws Exception {
    var alice = server.addPlayer("Alice");
    var bob = server.addPlayer("Bob");
    messageReady(alice, bob);
    var messages = internal("messages", dev.lovelace.loveessential.module.PrivateMessages.class);
    server.dispatchCommand(bob, "lea ignore Alice");
    waitFor(() -> messages.preferences(bob).ignored().containsKey(alice.getUniqueId().toString()));
    var store = internal("store", dev.lovelace.loveessential.storage.SqliteStore.class);
    var prefs =
        await(
                store.get(
                    "message-preferences",
                    bob.getUniqueId().toString(),
                    dev.lovelace.loveessential.module.PrivateMessages.Preferences.class))
            .orElseThrow()
            .value();
    assertEquals("Alice", prefs.ignored().get(alice.getUniqueId().toString()));
    drain(bob);
    server.dispatchCommand(alice, "lea msg Bob blocked-message");
    assertFalse(drain(bob).contains("blocked-message"));
    server.dispatchCommand(bob, "lea ignore Alice");
    waitFor(() -> messages.preferences(bob).ignored().isEmpty());
    server.dispatchCommand(bob, "lea msgtoggle");
    waitFor(() -> !messages.preferences(bob).enabled());
    drain(bob);
    server.dispatchCommand(alice, "lea msg Bob muted-message");
    assertFalse(drain(bob).contains("muted-message"));
    assertFalse(
        await(
                store.get(
                    "message-preferences",
                    bob.getUniqueId().toString(),
                    dev.lovelace.loveessential.module.PrivateMessages.Preferences.class))
            .orElseThrow()
            .value()
            .enabled());
    bob.disconnect();
    bob.reconnect();
    messageReady(bob);
    assertFalse(messages.preferences(bob).enabled());
  }

  @Test
  void moderationCancellationDoesNotCreateReplyAndHiddenPlayersStayHidden() throws Exception {
    var alice = server.addPlayer("Alice");
    var bob = server.addPlayer("Bob");
    messageReady(alice, bob);
    var listener = new org.bukkit.event.Listener() {};
    server
        .getPluginManager()
        .registerEvent(
            PrivateMessageEvent.class,
            listener,
            org.bukkit.event.EventPriority.NORMAL,
            (l, e) -> ((PrivateMessageEvent) e).setCancelled(true),
            plugin);
    server.dispatchCommand(alice, "lea msg Bob rejected");
    assertFalse(drain(bob).contains("rejected"));
    server.dispatchCommand(bob, "lea reply test");
    assertTrue(drain(bob).contains("Нет доступного собеседника"));
    org.bukkit.event.HandlerList.unregisterAll(listener);
    alice.hidePlayer(plugin, bob);
    assertFalse(suggestions(alice, "loveessential", "msg", "").contains("Bob"));
    server.dispatchCommand(alice, "lea msg Bob invisible");
    assertFalse(drain(bob).contains("invisible"));
    await(plugin.module("messages", false));
    server.dispatchCommand(alice, "lea msg Bob disabled");
    assertFalse(drain(bob).contains("disabled"));
  }

  @Test
  void messagePreferencesGuiUsesTheSamePersistentSettings() throws Exception {
    var p = server.addPlayer("Alice");
    messageReady(p);
    var messages = internal("messages", dev.lovelace.loveessential.module.PrivateMessages.class);
    server.dispatchCommand(p, "lea ignore");
    assertLayout(p);
    click(p, 4);
    waitFor(() -> !messages.preferences(p).enabled());
    assertLayout(p);
  }

  @Test
  void inventoryReadOnlyAndEditingMutateOnlyTheAuthoritativeSlot() throws Exception {
    var admin = admin();
    var target = server.addPlayer("Target");
    waitFor(() -> admin.canSee(target));
    target
        .getInventory()
        .setItem(9, new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND, 12));
    server.dispatchCommand(admin, "lea invsee Target");
    assertEquals(54, admin.getOpenInventory().getTopInventory().getSize());
    click(admin, 0);
    assertEquals(12, target.getInventory().getItem(9).getAmount());
    assertTrue(admin.getItemOnCursor().getType().isAir());
    click(admin, admin.getOpenInventory().getTopInventory().getSize() - 3);
    click(admin, 0);
    assertNull(target.getInventory().getItem(9));
    assertEquals(12, admin.getItemOnCursor().getAmount());
    click(admin, 1);
    assertEquals(12, target.getInventory().getItem(10).getAmount());
    assertTrue(admin.getItemOnCursor().getType().isAir());
    admin.closeInventory();
    assertNull(target.getInventory().getItem(9));
    assertEquals(12, target.getInventory().getItem(10).getAmount());
  }

  @Test
  void staleInventoryClickCannotOverwriteTargetAndUnsafeClicksAreCancelled() throws Exception {
    var admin = admin();
    var target = server.addPlayer("Target");
    waitFor(() -> admin.canSee(target));
    target
        .getInventory()
        .setItem(9, new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND, 12));
    server.dispatchCommand(admin, "lea invsee Target edit");
    target
        .getInventory()
        .setItem(9, new org.bukkit.inventory.ItemStack(org.bukkit.Material.GOLD_INGOT, 3));
    click(admin, 0);
    assertEquals(org.bukkit.Material.GOLD_INGOT, target.getInventory().getItem(9).getType());
    assertTrue(admin.getItemOnCursor().getType().isAir());
    for (var type :
        java.util.List.of(
            org.bukkit.event.inventory.ClickType.SHIFT_LEFT,
            org.bukkit.event.inventory.ClickType.NUMBER_KEY,
            org.bukkit.event.inventory.ClickType.DOUBLE_CLICK,
            org.bukkit.event.inventory.ClickType.DROP,
            org.bukkit.event.inventory.ClickType.MIDDLE)) {
      var event =
          new org.bukkit.event.inventory.InventoryClickEvent(
              admin.getOpenInventory(),
              org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
              0,
              type,
              org.bukkit.event.inventory.InventoryAction.MOVE_TO_OTHER_INVENTORY);
      server.getPluginManager().callEvent(event);
      assertTrue(event.isCancelled());
    }
    var drag =
        new org.bukkit.event.inventory.InventoryDragEvent(
            admin.getOpenInventory(),
            null,
            new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND),
            false,
            java.util.Map.of(0, new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND)));
    server.getPluginManager().callEvent(drag);
    assertTrue(drag.isCancelled());
    assertEquals(3, target.getInventory().getItem(9).getAmount());
    target.disconnect();
    assertTrue(
        admin.getOpenInventory().getTopInventory() == null
            || admin.getOpenInventory().getTopInventory().getSize() != 54);
  }

  @Test
  void inventoryPermissionIsRecheckedAndModuleDisableClosesView() throws Exception {
    var p = server.addPlayer("Viewer");
    var target = server.addPlayer("Target");
    waitFor(() -> p.canSee(target));
    var permissions = p.addAttachment(plugin, "loveessential.invsee", true);
    server.dispatchCommand(p, "lea invsee Target edit");
    assertTrue(
        p.getOpenInventory().getTopInventory() == null
            || p.getOpenInventory().getTopInventory().getSize() != 54);
    server.dispatchCommand(p, "lea invsee Target");
    assertEquals(54, p.getOpenInventory().getTopInventory().getSize());
    click(p, p.getOpenInventory().getTopInventory().getSize() - 3); // no edit permission
    target
        .getInventory()
        .setItem(9, new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND));
    server.getScheduler().performTicks(2);
    click(p, 0);
    assertNotNull(target.getInventory().getItem(9));
    p.removeAttachment(permissions);
    server.getScheduler().performOneTick();
    assertTrue(
        p.getOpenInventory().getTopInventory() == null
            || p.getOpenInventory().getTopInventory().getSize() != 54);
    var op = admin();
    server.dispatchCommand(op, "lea invsee Target");
    await(plugin.module("inventory", false));
    server.getScheduler().performOneTick();
    assertTrue(
        op.getOpenInventory().getTopInventory() == null
            || op.getOpenInventory().getTopInventory().getSize() != 54);
  }

  @Test
  void profileHasCurrentSkinRichPlaceholdersAndProtectedLocationCard() throws Exception {
    var viewer = server.addPlayer("Viewer");
    var target = server.addPlayer("Target");
    var profiles = internal("profiles", dev.lovelace.loveessential.module.PlayerProfiles.class);
    waitFor(
        () ->
            viewer.canSee(target)
                && profiles.privacy().loaded(target.getUniqueId())
                && profiles.privacy().loaded(viewer.getUniqueId()));
    var skin = target.getPlayerProfile();
    var textures = skin.getTextures();
    textures.setSkin(
        java.net.URI.create("https://textures.minecraft.net/texture/" + "c".repeat(64)).toURL());
    skin.setTextures(textures);
    target.setPlayerProfile(skin);
    target.setLevel(42);
    target.setStatistic(org.bukkit.Statistic.DEATHS, 7);
    server.dispatchCommand(viewer, "lea userinfo Target");
    assertEquals(27, viewer.getOpenInventory().getTopInventory().getSize());
    var skull =
        (org.bukkit.inventory.meta.SkullMeta)
            viewer.getOpenInventory().getTopInventory().getItem(0).getItemMeta();
    assertEquals(textures.getSkin(), skull.getPlayerProfile().getTextures().getSkin());
    var values = profiles.values(target.getUniqueId());
    assertEquals("42", values.get("level"));
    assertEquals("7", values.get("deaths"));
    assertEquals("Выключено", values.get("afk_state"));
    assertEquals(target.getUniqueId().toString(), values.get("uuid"));
    assertEquals(textures.getSkin().toExternalForm(), values.get("skin_url"));
    var statisticsSlot = -1;
    var contents = viewer.getOpenInventory().getTopInventory().getContents();
    for (int i = 0; i < contents.length; i++) {
      if (contents[i] != null
          && contents[i].getItemMeta() != null
          && net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(contents[i].getItemMeta().displayName()).contains("Статистика")) {
        statisticsSlot = i;
      }
    }
    assertTrue(statisticsSlot >= 0, "public profile has one Statistics button");
    var click =
        new org.bukkit.event.inventory.InventoryClickEvent(
            viewer.getOpenInventory(),
            org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
            statisticsSlot,
            org.bukkit.event.inventory.ClickType.LEFT,
            org.bukkit.event.inventory.InventoryAction.PICKUP_ALL);
    server.getPluginManager().callEvent(click);
    server.getScheduler().performOneTick();
    String lore =
        java.util.Arrays.stream(viewer.getOpenInventory().getTopInventory().getContents())
            .filter(java.util.Objects::nonNull)
            .map(item -> String.valueOf(item.getItemMeta().getLore()))
            .collect(java.util.stream.Collectors.joining())
            .replaceAll("§.", "");
    assertFalse(lore.contains("Координаты:"));
    assertTrue(lore.contains("Раздел: Мир"), lore);
    assertFalse(lore.contains("Нанесено урона"));
    server.dispatchCommand(viewer, "lea profile activity");
    assertFalse(lore.contains("<health>"));
    viewer.setOp(true);
    server.dispatchCommand(viewer, "lea profile Target");
    target.disconnect();
    var store = internal("store", dev.lovelace.loveessential.storage.SqliteStore.class);
    waitFor(
        () ->
            awaitUnchecked(store.profile(target.getUniqueId(), "loveessential.player-info"))
                .isPresent());
    assertTrue(
        await(store.profile(target.getUniqueId(), "loveessential.player-info"))
            .orElseThrow()
            .contains("c".repeat(64)));
  }

  <T> T awaitUnchecked(CompletableFuture<T> future) {
    try {
      return future.get(1, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void ownPlaceholdersRenderInCardsAndPapiNumericValuesWorkOffThread() throws Exception {
    var target = server.addPlayer("Target");
    target.setLevel(23);
    server.dispatchCommand(target, "lea profile");
    var placeholders = internal("placeholders", dev.lovelace.loveessential.tab.Placeholders.class);
    var lang = internal("lang", dev.lovelace.loveessential.lang.Lang.class);
    lang.putAll(java.util.Map.of("players.test", "<level>|<papi:loveessential_level>|<uuid>"));
    String text =
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(placeholders.render("players.test", target, target));
    assertEquals("23|23|" + target.getUniqueId(), text);
    var expansion =
        new dev.lovelace.loveessential.tab.LoveExpansion(
            placeholders,
            lang,
            internal("love", dev.lovelace.loveessential.integration.LoveBridge.class),
            p -> false,
            p -> false);
    assertEquals(
        "23",
        CompletableFuture.supplyAsync(() -> expansion.onRequest(target, "level"))
            .get(1, TimeUnit.SECONDS));
    assertEquals("survival", expansion.onRequest(target, "gamemode"));
    assertEquals("false", expansion.onRequest(target, "afk"));
  }

  @Test
  void concurrentInventoryViewersCannotTakeTheSameStackTwice() throws Exception {
    var first = admin();
    var second = server.addPlayer("OtherAdmin");
    second.setOp(true);
    var target = server.addPlayer("Target");
    waitFor(() -> first.canSee(target) && second.canSee(target));
    target
        .getInventory()
        .setItem(9, new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND, 12));
    server.dispatchCommand(first, "lea invsee Target edit");
    server.dispatchCommand(second, "lea invsee Target edit");
    // No tick between these clicks: the second GUI still contains its old copy.
    for (var p : java.util.List.of(first, second)) {
      var event =
          new org.bukkit.event.inventory.InventoryClickEvent(
              p.getOpenInventory(),
              org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
              0,
              org.bukkit.event.inventory.ClickType.LEFT,
              org.bukkit.event.inventory.InventoryAction.PICKUP_ALL);
      server.getPluginManager().callEvent(event);
      assertTrue(event.isCancelled());
    }
    assertEquals(12, first.getItemOnCursor().getAmount());
    assertTrue(second.getItemOnCursor().getType().isAir());
    assertNull(target.getInventory().getItem(9));
    first.closeInventory();
    second.closeInventory();
    assertNull(target.getInventory().getItem(9));
  }

  dev.lovelace.loveessential.module.Nicknames nickReady(PlayerMock p) throws Exception {
    var nick = internal("nicknames", dev.lovelace.loveessential.module.Nicknames.class);
    waitFor(
        () -> {
          try {
            nick.settings(p);
            return true;
          } catch (IllegalArgumentException e) {
            return false;
          }
        });
    return nick;
  }

  @Test
  void aPlayerChoosesJoinAndQuitMessagesFromTheCatalogue() throws Exception {
    var p = server.addPlayer("Alice");
    var styles = internal("joinQuit", dev.lovelace.loveessential.module.JoinQuitStyles.class);
    plugin.getConfig().set("joinquit.styles.festive.name", "Праздничное");
    plugin.getConfig().set("joinquit.styles.festive.join", "<gold>Ура, <player> пришёл!");
    plugin.getConfig().set("joinquit.styles.festive.quit", "<gold>Пока, <player>!");
    plugin.getConfig().set("joinquit.styles.festive.permission", "test.festive");
    plugin.getConfig().set("joinquit.styles.broken.join", "только вход");
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    // The built-in message comes first, the bundled styles follow, then the new one; a style with one text is skipped.
    var ids =
        styles.catalog().stream().map(dev.lovelace.loveessential.module.JoinQuitStyles.Style::id).toList();
    assertEquals("default", ids.get(0));
    assertTrue(ids.contains("king") && ids.contains("festive"), ids.toString());
    assertFalse(ids.contains("broken"), "a style with one text is skipped");
    // Without the permission the choice is refused and the default stays.
    assertThrows(Exception.class, () -> styles.choose(p, "festive").get());
    assertEquals("default", styles.chosen(p).id());
    assertThrows(Exception.class, () -> styles.choose(p, "missing").get());
    var grant = p.addAttachment(plugin, "test.festive", true);
    styles.choose(p, "festive").get();
    waitFor(() -> styles.chosen(p).id().equals("festive"));
    assertEquals("Ура, Alice пришёл!", plain.serialize(styles.join(p)));
    assertEquals("Пока, Alice!", plain.serialize(styles.quit(p)));
    // The permission is taken away: the message falls back to the default instead of breaking the join.
    p.removeAttachment(grant);
    assertEquals("default", styles.chosen(p).id());
    assertTrue(plain.serialize(styles.join(p)).contains("Alice"));
  }

  @Test
  void aStyleOfAnAchievementOpensOnlyAfterTheAchievement() throws Exception {
    var p = server.addPlayer("Alice");
    var styles = internal("joinQuit", dev.lovelace.loveessential.module.JoinQuitStyles.class);
    var achievements = plugin.achievements();
    waitFor(() -> achievements.loaded(p.getUniqueId()));
    assertThrows(Exception.class, () -> styles.choose(p, "hunter").get(), "locked until hunt_100");
    var hunter =
        styles.catalog().stream().filter(st -> st.id().equals("hunter")).findFirst().orElseThrow();
    assertFalse(styles.achievementName(hunter).isBlank(), "the menu can name the achievement");
    assertTrue(achievements.unlock(p.getUniqueId(), "hunt_100"));
    assertFalse(achievements.unlock(p.getUniqueId(), "hunt_100"), "the second unlock is not news");
    styles.choose(p, "hunter").get();
    waitFor(() -> styles.chosen(p).id().equals("hunter"));
    // Taking the achievement back closes the style again, and the message falls back to the default.
    assertTrue(achievements.revoke(p.getUniqueId(), "hunt_100"));
    assertEquals("default", styles.chosen(p).id());
  }

  @Test
  void onlyAnAdministratorCanSwitchTheJoinAndQuitMessagesOff() throws Exception {
    var p = server.addPlayer("Alice");
    var styles = internal("joinQuit", dev.lovelace.loveessential.module.JoinQuitStyles.class);
    assertThrows(Exception.class, () -> styles.setSilent(p, true).get(), "no permission, no switch");
    assertFalse(styles.silent(p));
    var grant = p.addAttachment(plugin, dev.lovelace.loveessential.module.JoinQuitStyles.SILENT_PERMISSION, true);
    styles.setSilent(p, true).get();
    waitFor(() -> styles.silent(p));
    // The switch only counts while the permission is held.
    p.removeAttachment(grant);
    assertFalse(styles.silent(p));
  }

  @Test
  void nicknameColorGradientAndBothResetsPersistWithoutChangingIdentity() throws Exception {
    var p = server.addPlayer("Alice");
    var nick = nickReady(p);
    server.dispatchCommand(p, "lea ник Аура");
    waitFor(() -> nick.settings(p).name().equals("Аура"));
    assertEquals("Alice", p.getName());
    server.dispatchCommand(p, "lea nick gradient #123456 #abcdef");
    waitFor(() -> nick.settings(p).colors().size() == 2);
    assertEquals("gradient", nick.values(p.getUniqueId()).get("nickname_style"));
    assertTrue(nick.values(p.getUniqueId()).get("nickname").contains("§x§1§2§3§4§5§6"));
    var store = internal("store", dev.lovelace.loveessential.storage.SqliteStore.class);
    assertEquals(
        "Аура",
        await(
                store.get(
                    "nickname",
                    p.getUniqueId().toString(),
                    dev.lovelace.loveessential.module.Nicknames.Settings.class))
            .orElseThrow()
            .value()
            .name());
    p.disconnect();
    p.reconnect();
    nickReady(p);
    assertEquals("Аура", nick.settings(p).name());
    assertEquals(2, nick.settings(p).colors().size());
    server.dispatchCommand(p, "lea nick gradient reset");
    waitFor(() -> nick.settings(p).colors().isEmpty());
    assertEquals("Аура", nick.settings(p).name());
    server.dispatchCommand(p, "lea nick color gold");
    waitFor(() -> nick.settings(p).colors().equals(java.util.List.of("#ffaa00")));
    server.dispatchCommand(p, "lea nick reset");
    waitFor(() -> nick.settings(p).name().isEmpty() && nick.settings(p).colors().isEmpty());
    assertEquals("Alice", nick.values(p.getUniqueId()).get("nickname_plain"));
    assertEquals(net.kyori.adventure.text.Component.text("Alice"), p.displayName());
  }

  @Test
  void nicknameRejectsTagsInvalidColorsImpersonationAndUnauthorizedChanges() throws Exception {
    var p = server.addPlayer("Alice");
    var other = server.addPlayer("Bob");
    var nick = nickReady(p);
    nickReady(other);
    waitFor(() -> p.canSee(other));
    for (String bad :
        java.util.List.of("set <red>Alice", "set Bob", "set AA", "color #123", "gradient red")) {
      server.dispatchCommand(p, "lea nick " + bad);
      assertTrue(nick.settings(p).name().isEmpty());
      assertTrue(nick.settings(p).colors().isEmpty());
    }
    server.dispatchCommand(p, "lea nick player Bob set Impostor");
    assertTrue(nick.settings(other).name().isEmpty());
    var permission = p.addAttachment(plugin, "loveessential.nick.gradient", false);
    server.dispatchCommand(p, "lea nick gradient red blue");
    waitFor(() -> nick.settings(p).colors().size() == 2);
    assertTrue(suggestions(p, "loveessential", "nick", "").contains("gradient"));
    p.removeAttachment(permission);
    var admin = admin();
    nickReady(admin);
    server.dispatchCommand(admin, "lea nick player Bob set Knight");
    waitFor(() -> nick.settings(other).name().equals("Knight"));
    assertTrue(suggestions(admin, "loveessential", "nick", "player", "").contains("Bob"));
    assertTrue(
        suggestions(p, "loveessential", "nick", "color", "")
            .containsAll(java.util.List.of("gold", "reset")));
  }

  @Test
  void nicknameGuiColorPresetAndConfirmedResetWork() throws Exception {
    var p = server.addPlayer("Alice");
    var nick = nickReady(p);
    server.dispatchCommand(p, "lea nick");
    assertLayout(p);
    // The menu is the customization design: 54 slots, sixteen colours, suffix catalogue, colour reset.
    assertEquals(54, p.getOpenInventory().getTopInventory().getSize());
    // Three header controls: colour label, the tags display menu and the suffix catalogue.
    assertTrue(itemNamed(p, "Отображение") >= 2 && itemNamed(p, "Отображение") <= 7);
    server.dispatchCommand(p, "lea nick set Princess");
    waitFor(() -> nick.settings(p).name().equals("Princess"));
    server.dispatchCommand(p, "lea nick");
    assertLayout(p);
    click(p, 19); // black, the first head of the palette
    waitFor(() -> nick.settings(p).colors().size() == 1);
    assertLayout(p);
    click(p, itemNamed(p, "Сброс цвета"));
    waitFor(() -> nick.settings(p).colors().isEmpty());
    assertEquals("Princess", nick.settings(p).name());
    // The name and the gradients stay command-only: the menu has no button for them.
    server.dispatchCommand(p, "lea nick reset");
    waitFor(() -> nick.settings(p).name().isEmpty());
  }

  @Test
  void nicknamePlaceholdersAndTabPreserveGradientAndRealName() throws Exception {
    var p = server.addPlayer("Alice");
    var nick = nickReady(p);
    await(nick.change(p, p, "set", "Aurora"));
    await(nick.change(p, p, "gradient", "#123456", "#abcdef"));
    var ph = internal("placeholders", dev.lovelace.loveessential.tab.Placeholders.class);
    var lang = internal("lang", dev.lovelace.loveessential.lang.Lang.class);
    lang.putAll(java.util.Map.of("nick.test", "<nickname>|<nickname_plain>|<real_name>"));
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    assertEquals("Aurora|Aurora|Alice", plain.serialize(ph.render("nick.test", p, p)));
    assertEquals("Aurora", plain.serialize(ph.renderName("tab.name", p, p)));
    var expansion =
        new dev.lovelace.loveessential.tab.LoveExpansion(
            ph,
            lang,
            internal("love", dev.lovelace.loveessential.integration.LoveBridge.class),
            q -> false,
            q -> false);
    String value =
        CompletableFuture.supplyAsync(() -> expansion.onRequest(p, "nickname"))
            .get(1, TimeUnit.SECONDS);
    assertTrue(value.contains("§x§1§2§3§4§5§6"));
    assertEquals("Aurora", expansion.onRequest(p, "nickname_plain"));
    assertEquals("Alice", expansion.onRequest(p, "real_name"));
    assertTrue(expansion.onRequest(p, "text_tab.name").contains("§x§1§2§3§4§5§6"));
    plugin.getConfig().set("nickname.apply-to-tab", false);
    assertEquals("Alice", plain.serialize(ph.renderName("tab.name", p, p)));
    await(plugin.module("nickname", false));
    assertEquals(net.kyori.adventure.text.Component.text("Alice"), p.displayName());
    assertEquals("Alice", expansion.onRequest(p, "nickname_plain"));
    await(plugin.module("nickname", true));
    assertEquals("Aurora", expansion.onRequest(p, "nickname_plain"));
  }

  @Test
  void messagesUseNicknameButRepliesStillTargetRealAccount() throws Exception {
    var alice = server.addPlayer("Alice");
    var bob = server.addPlayer("Bob");
    messageReady(alice, bob);
    var nick = nickReady(alice);
    nickReady(bob);
    await(nick.change(alice, alice, "set", "Aurora"));
    server.dispatchCommand(alice, "lea msg Bob hello");
    String incoming = drain(bob);
    assertTrue(incoming.contains("Aurora"));
    server.dispatchCommand(bob, "lea reply answer");
    assertTrue(drain(alice).contains("answer"));
    assertTrue(suggestions(bob, "loveessential", "msg", "").contains("Alice"));
    assertFalse(suggestions(bob, "loveessential", "msg", "").contains("Aurora"));
  }

  @Test
  void concurrentNicknameSavesCannotClaimSameNameAndResetUsesConfiguredDefault() throws Exception {
    var alice = server.addPlayer("Alice");
    var bob = server.addPlayer("Bob");
    var nick = nickReady(alice);
    nickReady(bob);
    var pending = nick.change(alice, alice, "set", "Aurora");
    assertThrows(IllegalArgumentException.class, () -> nick.change(bob, bob, "set", "aurora"));
    await(pending);
    assertTrue(nick.settings(bob).name().isEmpty());
    await(plugin.editSetting("nickname", "default-color", "", "#445566"));
    await(nick.change(alice, alice, "color", "red"));
    await(nick.change(alice, alice, "color", "reset"));
    assertEquals("Aurora", nick.values(alice.getUniqueId()).get("nickname_plain"));
    assertEquals(
        net.kyori.adventure.text.format.TextColor.color(0x445566), nick.display(alice).color());
    await(nick.change(alice, alice, "reset"));
    assertEquals(
        net.kyori.adventure.text.Component.text(
            "Alice", net.kyori.adventure.text.format.TextColor.color(0x445566)),
        nick.display(alice));
    await(plugin.reloadSettings());
    assertEquals("#445566", plugin.getConfig().getString("nickname.default-color"));
  }

  boolean hasItemNamed(PlayerMock p, String name) {
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    var inv = p.getOpenInventory().getTopInventory();
    for (int i = 0; inv != null && i < inv.getSize(); i++) {
      var item = inv.getItem(i);
      if (item != null
          && item.getItemMeta().displayName() != null
          && plain.serialize(item.getItemMeta().displayName()).contains(name)) return true;
    }
    return false;
  }

  /** The first menu item (the NPC cards carry their number in the lore, not in the name) with this text in its lore. */
  int itemWithLore(PlayerMock p, String text) {
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    var inv = p.getOpenInventory().getTopInventory();
    for (int i = 0; i < inv.getSize(); i++) {
      var item = inv.getItem(i);
      if (item != null && item.getItemMeta().lore() != null
          && item.getItemMeta().lore().stream().map(plain::serialize).anyMatch(line -> line.contains(text))) return i;
    }
    fail("Missing menu item with lore: " + text);
    return -1;
  }

  int itemNamed(PlayerMock p, String name) {
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    var inv = p.getOpenInventory().getTopInventory();
    for (int i = 0; i < inv.getSize(); i++) {
      var item = inv.getItem(i);
      if (item != null
          && item.getItemMeta().displayName() != null
          && plain.serialize(item.getItemMeta().displayName()).contains(name)) return i;
    }
    fail("Missing menu item: " + name);
    return -1;
  }

  String cancelButton(PlayerMock p) {
    net.kyori.adventure.text.Component next;
    String command = null;
    while ((next = p.nextComponentMessage()) != null) {
      if (next.clickEvent() != null
          && next.clickEvent().payload()
              instanceof net.kyori.adventure.text.event.ClickEvent.Payload.Text text
          && text.value().contains(" cancel ")) command = text.value();
    }
    assertNotNull(command, "prompt must contain a clickable cancellation button");
    return command.substring(1);
  }

  @Test
  void mainMenuContainsOnlyModuleSettingsAndToggleControls() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea");
    assertLayout(p);
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    var lang = internal("lang", dev.lovelace.loveessential.lang.Lang.class);
    var expected =
        LoveEssentialPlugin.MODULES.stream()
            .map(id -> plain.serialize(lang.render("gui.module-names." + id)))
            .collect(java.util.stream.Collectors.toSet());
    var found = new java.util.HashSet<String>();
    for (int page = 0; page < (LoveEssentialPlugin.MODULES.size() + 20) / 21; page++) {
      for (int slot : dev.lovelace.loveessential.gui.MenuStyle.CONTENT) {
        var item = p.getOpenInventory().getTopInventory().getItem(slot);
        if (item == null) continue;
        String name = plain.serialize(item.getItemMeta().displayName());
        assertTrue(expected.contains(name), name);
        found.add(name);
        assertTrue(item.getItemMeta().getLore().stream().anyMatch(line -> line.contains("ЛКМ")));
        assertTrue(item.getItemMeta().getLore().stream().anyMatch(line -> line.contains("ПКМ")));
      }
      if ((page + 1) * 21 < LoveEssentialPlugin.MODULES.size()) {
        click(p, 44);
        assertLayout(p);
      }
    }
    assertEquals(expected, found);
    assertEquals(
        org.bukkit.Material.GRAY_STAINED_GLASS_PANE,
        p.getOpenInventory().getTopInventory().getItem(51).getType());
    var regular = server.addPlayer("Visitor");
    server.dispatchCommand(regular, "lea");
    assertTrue(
        regular.getOpenInventory().getTopInventory() == null
            || regular.getOpenInventory().getTopInventory().getSize() != 54);
  }

  @Test
  void npcEditorTabsAndQuickActionsEditTheSameDraftWithoutASectionPicker() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "npc create quick_editor");
    waitFor(() -> p.getOpenInventory().getTopInventory() != null
        && p.getOpenInventory().getTopInventory().getSize() >= 27);
    // the section switch is one header button: left click goes forward (Основное -> Внешность -> Взаимодействие -> Поведение)
    click(p, 4);
    assertLayout(p);
    // all armour and hand slots live behind one button; each piece then opens its own material picker
    click(p, itemNamed(p, "Экипировка"));
    assertLayout(p);
    assertTrue(itemNamed(p, "Шлем") >= 0);
    assertTrue(itemNamed(p, "Ботинки") >= 0);
    server.dispatchCommand(p, "npc page 4"); // back to the editor, on Поведение
    assertLayout(p);
    int movement = itemNamed(p, "Движение:");
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    assertTrue(p.getOpenInventory().getTopInventory().getItem(movement).getItemMeta().lore()
        .stream().map(plain::serialize).anyMatch(line -> line.contains("Shift")));
    click(p, movement);
    click(p, itemNamed(p, "Движение:"), org.bukkit.event.inventory.ClickType.RIGHT);
    click(p, itemNamed(p, "Движение:"), org.bukkit.event.inventory.ClickType.SHIFT_LEFT);
    click(p, itemNamed(p, "Стоять на месте"));
    for (int i = 0; i < 3; i++) click(p, 4); // Маршрут, Диалоги, Расписание и физика
    assertLayout(p);
    assertTrue(itemNamed(p, "Коллизия") >= 0);
    click(p, 4, org.bukkit.event.inventory.ClickType.RIGHT); // back to Диалоги
    assertTrue(itemNamed(p, "Действия по клику") >= 0);
    p.teleport(p.getLocation().add(12, 0, 8));
    server.dispatchCommand(p, "npc page 6");
    // The last section no longer repeats "move here" and "rename": both live on the first section only.
    org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> itemNamed(p, "Переместить к себе"));
    org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> itemNamed(p, "Имя"));
    server.dispatchCommand(p, "npc page 0");
    click(p, itemNamed(p, "Появление"));
    server.dispatchCommand(p, "npc page 3");
    click(p, itemNamed(p, "Выключить NPC в черновике"));
    assertTrue(itemNamed(p, "Включить NPC в черновике") >= 0);
    click(p, itemNamed(p, "Включить NPC в черновике"));
    server.dispatchCommand(p, "npc page 0");
    click(p, itemNamed(p, "Имя"));
    ChatInput.submit(server, p, "<gold>Быстрый редактор");
    assertTrue(itemNamed(p, "Сохранить черновик") >= 0);
    server.dispatchCommand(p, "npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("quick_editor").isPresent());
    var npc = api.npc("quick_editor").orElseThrow();
    assertEquals(p.getLocation().getX(), npc.spawn().x());
    assertTrue(npc.enabled());
    assertEquals("stationary", npc.settings().get("movement"));
    assertEquals("<gold>Быстрый редактор", internal("lang", dev.lovelace.loveessential.lang.Lang.class).text(npc.nameKey()));
  }

  @Test
  void wizardIsUniversalAndPromptsExplainFieldWithClickableSafeCancellation() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc create universal");
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    assertLayout(p);
    assertFalse(suggestions(p, "loveessential", "npc", "").contains("template"));
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    for (var item : p.getOpenInventory().getTopInventory().getContents())
      if (item != null)
        assertFalse(plain.serialize(item.getItemMeta().displayName()).contains("Шаблон"));
    click(p, itemNamed(p, "Имя NPC"));
    String first = cancelButton(p);
    server.dispatchCommand(p, first);
    assertLayout(p);
    click(p, itemNamed(p, "Имя NPC"));
    String second = cancelButton(p);
    assertNotEquals(first, second);
    server.dispatchCommand(p, first); // old button must not remove the new prompt
    ChatInput.submit(server, p, "<gold>Универсальный");
    assertLayout(p);
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("universal").isPresent());
    assertEquals(
        "<gold>Универсальный",
        internal("lang", dev.lovelace.loveessential.lang.Lang.class)
            .text(api.npc("universal").orElseThrow().nameKey()));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"spawn", "/spawn"})
  void commandCanBeAddedThroughNpcActionButtons(String input) throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc create command_test");
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "lea npc page 6");
    click(p, itemNamed(p, "Действия по клику"));
    click(p, itemNamed(p, "Разрешённая команда игрока"));
    ChatInput.submit(server, p, "op {player}");
    assertTrue(drain(p).contains("Эта команда не разрешена для NPC"));
    if (input.startsWith("/")) {
      var event = new org.bukkit.event.player.PlayerCommandPreprocessEvent(p, input);
      server.getPluginManager().callEvent(event);
      assertTrue(event.isCancelled(), "the command must be recorded, not executed during editing");
    } else ChatInput.submit(server, p, input);
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("command_test").isPresent());
    assertEquals(
        java.util.List.of(new Action("command", java.util.Map.of("value", "spawn"))),
        api.npc("command_test").orElseThrow().actions());
  }

  @Test
  void commandInputKeepsTokenCheckedCancelButtonUsable() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc create cancelled_command");
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "lea npc page 6");
    click(p, itemNamed(p, "Действия по клику"));
    click(p, itemNamed(p, "Разрешённая команда игрока"));
    String cancel = cancelButton(p);
    var event = new org.bukkit.event.player.PlayerCommandPreprocessEvent(p, "/" + cancel);
    server.getPluginManager().callEvent(event);
    assertFalse(event.isCancelled());
    server.dispatchCommand(p, cancel);
    assertNotNull(p.getOpenInventory().getTopInventory(), drain(p));
    assertLayout(p);
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("cancelled_command").isPresent());
    assertEquals(java.util.List.of(), api.npc("cancelled_command").orElseThrow().actions());
  }

  @Test
  void savedSlashCommandRunsAsTheClickingPlayerWithPlayerSubstitution() throws Exception {
    var actor = server.addPlayer("Clicker");
    var count = new java.util.concurrent.atomic.AtomicInteger();
    server
        .getCommandMap()
        .register(
            "test",
            new org.bukkit.command.Command("npcprobe") {
              public boolean execute(
                  org.bukkit.command.CommandSender sender, String label, String[] args) {
                assertSame(actor, sender);
                assertFalse(actor.isOp());
                assertArrayEquals(new String[] {"Clicker"}, args);
                count.incrementAndGet();
                return true;
              }
            });
    plugin.getConfig().set("actions.allowed-player-commands", java.util.List.of("npcprobe"));
    var engine = internal("actions", dev.lovelace.loveessential.condition.ActionEngine.class);
    assertTrue(
        engine.execute(
            actor,
            java.util.List.of(
                new Action("command", java.util.Map.of("value", "/npcprobe {player}")))));
    assertEquals(1, count.get());
  }

  @Test
  void invalidWizardInputKeepsPromptAndShowsParameterDetails() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc create observer");
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "lea npc page 4");
    click(p, itemNamed(p, "Радиус взгляда"));
    String messages = drain(p);
    assertTrue(messages.contains("Радиус взгляда"));
    assertTrue(messages.contains("Пример ввода"));
    assertTrue(messages.contains("1–64"));
    ChatInput.submit(server, p, "nonsense");
    String cancel = cancelButton(p);
    server.dispatchCommand(p, cancel);
    assertLayout(p);
    click(p, itemNamed(p, "Радиус взгляда"));
    ChatInput.submit(server, p, "12");
    assertLayout(p);
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("observer").isPresent());
    assertEquals("12", api.npc("observer").orElseThrow().option("look-range", ""));
  }

  @Test
  void numericSettingsHaveButtonsAndContextualCancellableManualInput() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea module afk");
    click(p, itemNamed(p, "Время до AFK, секунды"));
    assertLayout(p);
    int before = plugin.getConfig().getInt("afk.timeout-seconds");
    click(p, itemNamed(p, "+1"));
    waitFor(() -> plugin.getConfig().getInt("afk.timeout-seconds") == before + 1);
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    click(p, p.getOpenInventory().getTopInventory().getSize() - 3);
    assertNotNull(forms.get(p.getUniqueId()));
    respond(p, "back", java.util.Map.of());
    assertLayout(p);
    click(p, p.getOpenInventory().getTopInventory().getSize() - 3);
    respond(p, "save", java.util.Map.of("value", "8"));
    waitFor(() -> plugin.getConfig().getInt("afk.timeout-seconds") == 8);
  }

  @Test
  void routeAndActionEditorsManageIndividualEntriesWithConfirmation() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea npc create route_editor");
    waitFor(
        () ->
            p.getOpenInventory().getTopInventory() != null
                && p.getOpenInventory().getTopInventory().getSize() >= 27);
    server.dispatchCommand(p, "lea npc path add");
    server.dispatchCommand(p, "lea npc path add");
    server.dispatchCommand(p, "lea npc page 5");
    click(p, itemNamed(p, "Редактировать точку"));
    assertLayout(p);
    click(p, itemNamed(p, "Точка 1"));
    assertLayout(p);
    click(p, itemNamed(p, "Ожидание в точке"));
    ChatInput.submit(server, p, "40");
    server.dispatchCommand(p, "lea npc page 5");
    click(p, itemNamed(p, "Редактировать точку"));
    click(p, itemNamed(p, "Точка 2"));
    click(p, itemNamed(p, "Удалить эту точку"));
    assertLayout(p);
    click(p, itemNamed(p, "Отмена")); // cancelling confirmation keeps the point
    click(p, itemNamed(p, "Удалить эту точку"));
    click(p, itemNamed(p, "Подтвердить"));
    server.dispatchCommand(
        p,
        "lea npc set actions"
            + " [{\"type\":\"sound\",\"args\":{\"sound\":\"ENTITY_EXPERIENCE_ORB_PICKUP\"}},{\"type\":\"message\",\"args\":{\"key\":\"common.done\"}}]");
    server.dispatchCommand(p, "lea npc page 6");
    click(p, itemNamed(p, "Действия по клику"));
    assertLayout(p);
    click(p, 4);
    assertLayout(p);
    var deleteEvent =
        new org.bukkit.event.inventory.InventoryClickEvent(
            p.getOpenInventory(),
            org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
            itemNamed(p, "Звук"),
            org.bukkit.event.inventory.ClickType.RIGHT,
            org.bukkit.event.inventory.InventoryAction.PICKUP_HALF);
    server.getPluginManager().callEvent(deleteEvent);
    server.getScheduler().performOneTick();
    click(p, itemNamed(p, "Подтвердить"));
    server.dispatchCommand(p, "lea npc publish");
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    waitFor(() -> api.npc("route_editor").isPresent());
    var npc = api.npc("route_editor").orElseThrow();
    assertEquals(1, npc.route().points().size());
    assertEquals(40, npc.route().points().getFirst().waitTicks());
    assertEquals(1, npc.actions().size());
    assertEquals("message", npc.actions().getFirst().type());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  @SuppressWarnings("unchecked")
  void pausedNpcStillTracksPlayerWhileMovementRemainsPaused(boolean preview) throws Exception {
    var player = admin();
    player.teleport(new org.bukkit.Location(player.getWorld(), 4, 64, 4));
    var npcs = internal("npcs", dev.lovelace.loveessential.npc.NpcService.class);
    var rotations = new java.util.concurrent.atomic.AtomicInteger();
    var uuid = java.util.UUID.randomUUID();
    org.bukkit.entity.LivingEntity entity =
        (org.bukkit.entity.LivingEntity)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {org.bukkit.entity.LivingEntity.class},
                (proxy, method, args) ->
                    switch (method.getName()) {
                      case "getLocation" -> new org.bukkit.Location(player.getWorld(), 0, 64, 0);
                      case "getEyeLocation" ->
                          new org.bukkit.Location(player.getWorld(), 0, 65.6, 0);
                      case "getWorld" -> player.getWorld();
                      case "getUniqueId" -> uuid;
                      case "isValid", "isVisibleByDefault" -> true;
                      case "setRotation" -> {
                        rotations.incrementAndGet();
                        yield null;
                      }
                      case "setBodyYaw", "remove" -> null;
                      default -> method.getReturnType() == boolean.class ? false : null;
                    });
    var definition =
        new NpcDefinition(
            "observer",
            1,
            player.getUniqueId(),
            "common.done",
            "MANNEQUIN",
            Position.of(new org.bukkit.Location(player.getWorld(), 0, 64, 0)),
            java.util.Map.of("look-at", "true"),
            Condition.always(),
            Condition.always(),
            Route.empty(),
            Dialog.empty(),
            java.util.List.of(),
            true);
    Class<?> liveClass = Class.forName("dev.lovelace.loveessential.npc.NpcService$Live");
    var constructor = liveClass.getDeclaredConstructors()[0];
    constructor.setAccessible(true);
    String key = preview ? "preview:" + player.getUniqueId() : definition.id();
    var live = constructor.newInstance(key, definition, player.getUniqueId(), entity, preview);
    if (!preview) {
      var definitionsField = npcs.getClass().getDeclaredField("definitions");
      definitionsField.setAccessible(true);
      ((java.util.Map<String, NpcDefinition>) definitionsField.get(npcs))
          .put(definition.id(), definition);
    }
    var pause = liveClass.getDeclaredField("pauseUntil");
    pause.setAccessible(true);
    pause.setLong(live, Long.MAX_VALUE);
    var liveField = npcs.getClass().getDeclaredField("live");
    liveField.setAccessible(true);
    ((java.util.Map<String, Object>) liveField.get(npcs)).put(key, live);
    server.getScheduler().performTicks(4);
    assertTrue(rotations.get() > 0, "paused preview must still update its gaze");
    assertEquals(Long.MAX_VALUE, pause.getLong(live));
  }

  @Test
  void moduleTogglePersistsAndTabHasOnlyNativeSettings() throws Exception {
    var p = admin();
    server.dispatchCommand(p, "lea");
    int slot = itemNamed(p, "Дома");
    var toggle =
        new org.bukkit.event.inventory.InventoryClickEvent(
            p.getOpenInventory(),
            org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
            slot,
            org.bukkit.event.inventory.ClickType.RIGHT,
            org.bukkit.event.inventory.InventoryAction.PICKUP_HALF);
    server.getPluginManager().callEvent(toggle);
    server.getScheduler().performOneTick();
    assertTrue(toggle.isCancelled());
    waitFor(() -> !plugin.module("home"));
    server.dispatchCommand(p, "lea tab");
    assertLayout(p);
    assertNull(plugin.getConfig().get("tab.engine"));
    await(plugin.reloadSettings());
    assertFalse(plugin.module("home"));
    assertNull(plugin.getConfig().get("tab.engine"));
  }
  @Test
  void rejectedReloadCompletesItsFutureAndDoesNotLeaveTheBusyFlagSet() {
    plugin.io().shutdown();
    for (int attempt = 0; attempt < 2; attempt++) {
      var rejected = assertDoesNotThrow(plugin::reloadSettings);
      assertTrue(rejected.isCompletedExceptionally());
      assertInstanceOf(RejectedExecutionException.class,
          assertThrows(ExecutionException.class, rejected::get).getCause());
    }
  }

}
