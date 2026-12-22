package dev.lovelace.loveessential.command;

import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.Bypass;
import dev.lovelace.loveessential.module.Gameplay;
import dev.lovelace.loveessential.npc.*;
import dev.lovelace.loveessential.storage.SqliteStore;
import dev.lovelace.loveessential.wizard.NpcWizard;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

public final class Commands implements CommandExecutor, TabCompleter {
  private final LoveEssentialPlugin plugin;
  private final Extensions extensions;
  private final MainThread main;
  private final Lang lang;
  private final RamInfo ramInfo;
  private final SqliteStore store;
  private final NpcService npcs;
  private final NpcWizard wizard;
  private final DialogService dialogs;
  private final Gameplay gameplay;
  private final dev.lovelace.loveessential.module.Nicknames nicknames;
  private final dev.lovelace.loveessential.module.PrivateMessages messages;
  private final dev.lovelace.loveessential.module.InventoryInspector inventories;
  private final dev.lovelace.loveessential.module.PlayerProfiles profiles;
  private final LoveBridge love;
  private final dev.lovelace.loveessential.gui.ControlMenus menus;
  private final NpcCommandSelection npcSelection;

  private final dev.lovelace.loveessential.content.ContentMenus contentMenus;

  public Commands(
      LoveEssentialPlugin plugin,
      MainThread main,
      Lang lang,
      SqliteStore store,
      NpcService npcs,
      NpcWizard wizard,
      DialogService dialogs,
      Gameplay gameplay,
      LoveBridge love,
      dev.lovelace.loveessential.gui.ControlMenus menus,
      dev.lovelace.loveessential.module.PrivateMessages messages,
      dev.lovelace.loveessential.module.InventoryInspector inventories,
      dev.lovelace.loveessential.module.PlayerProfiles profiles,
      dev.lovelace.loveessential.module.Nicknames nicknames,
      dev.lovelace.loveessential.content.ContentMenus contentMenus,
      Extensions extensions) {
    this.plugin = plugin;
    this.main = main;
    this.lang = lang;
    this.ramInfo = new RamInfo(plugin, lang, main);
    this.store = store;
    this.npcs = npcs;
    this.npcSelection = new NpcCommandSelection(plugin, npcs);
    this.wizard = wizard;
    wizard.selection(npcSelection);
    this.dialogs = dialogs;
    this.gameplay = gameplay;
    this.love = love;
    this.menus = menus;
    this.messages = messages;
    this.inventories = inventories;
    this.profiles = profiles;
    this.nicknames = nicknames;
    this.contentMenus = contentMenus;
    this.extensions = extensions;
  }

  private dev.lovelace.loveessential.module.DisplayPreferences displayPrefs;

  private dev.lovelace.loveessential.module.Secrets secrets;

  public void secrets(dev.lovelace.loveessential.module.Secrets secrets) {
    this.secrets = secrets;
  }

  private dev.lovelace.loveessential.module.AchievementService achievements;

  public void achievements(dev.lovelace.loveessential.module.AchievementService achievements) {
    this.achievements = achievements;
  }

  public void display(dev.lovelace.loveessential.module.DisplayPreferences displayPrefs) {
    this.displayPrefs = displayPrefs;
  }

  private dev.lovelace.loveessential.module.Revive revive;

  public void revive(dev.lovelace.loveessential.module.Revive revive) {
    this.revive = revive;
  }

  private dev.lovelace.loveessential.tab.TabCommands tabCommands;

  private dev.lovelace.loveessential.carriage.Carriage carriage;

  public void carriage(dev.lovelace.loveessential.carriage.Carriage value) {
    this.carriage = value;
  }

  public void tab(dev.lovelace.loveessential.tab.TabModule tab) {
    this.tabCommands =
        new dev.lovelace.loveessential.tab.TabCommands(
            plugin, lang, love, tab, extensions.tabSettings);
  }

  @Override
  public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
    try {
      if (!plugin.ready()) {
        lang.send(sender, "errors.starting");
        return true;
      }
      String cmd = command.getName();
      boolean inputCommand =
          cmd.equals("loveessential")
              && args.length > 0
              && Set.of("cancel").contains(args[0].toLowerCase(Locale.ROOT));
      if (!inputCommand && sender instanceof Player p) {
        profiles.cancelPending(p);
        extensions.ui.cancel(p);
        menus.cancelInput(p);
        wizard.cancelInput(p);
      }
      if (sender instanceof Player actor) {
        String screen =
            args.length == 0 && cmd.equals("profile")
                ? "profile-menu.title"
                : args.length == 0 && cmd.equals("nick")
                    ? "nick.title"
                    : cmd.equals("loveessential")
                            && args.length == 1
                            && args[0].equalsIgnoreCase("profile")
                        ? "profile-menu.title"
                        : cmd.equals("loveessential")
                                && args.length == 1
                                && args[0].equalsIgnoreCase("nick")
                            ? "nick.title"
                            : "";
        if (dev.lovelace.loveessential.gui.MenuStyle.resumeExternal(actor, screen)) return true;
        dev.lovelace.loveessential.gui.MenuStyle.command(actor);
      }
      if (cmd.equals("revive")) {
        revive.command(sender, args);
        return true;
      }
      if (cmd.equals("loveessential")) {
        if (args.length == 0) {
          if (sender instanceof Player p && p.hasPermission("loveessential.admin"))
            menus.direct(p, () -> menus.home(p));
          else if (sender instanceof Player p) lang.send(p, "help.player");
          else lang.send(sender, "help.overview");
          return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
          case "menu", "меню" -> {
            var p = player(sender);
            menus.direct(p, () -> menus.home(p));
          }
          case "help", "помощь" -> {
            lang.send(
                sender, sender.hasPermission("loveessential.admin") ? "help.admin" : "help.player");
          }
          case "answer" -> {
            var p = player(sender);
            if (args.length != 4) throw new IllegalArgumentException("errors.input");
            dialogs.answer(p, args[1], args[2], args[3]);
          }
          case "npc" -> npc(player(sender), slice(args, 1));
          case "cancel" -> {
            var p = player(sender);
            if (args.length != 2
                || !menus.cancelPrompt(p, args[1]) && !wizard.cancelPrompt(p, args[1]))
              lang.send(p, "input.stale-cancel");
          }
          case "reload", "перезагрузить" -> {
            admin(sender);
            reload(sender);
          }
          case "bypass", "обход" -> {
            if (!(sender instanceof Player p)) throw new IllegalArgumentException("errors.player-only");
            lang.send(p, Bypass.toggle(p) ? "bypass.on" : "bypass.off");
          }
          case "diag", "диаг" -> {
            admin(sender);
            var target = args.length < 2 ? null : org.bukkit.Bukkit.getPlayerExact(args[1]);
            if (target == null) throw new IllegalArgumentException("diag.usage");
            if (args.length > 2 && args[2].equalsIgnoreCase("reset")) {
              lang.send(sender, "diag.reset",
                  Map.of("player", target.getName(), "value", dev.lovelace.loveessential.module.Diag.reset(target)));
              return true;
            }
            lang.send(sender, "diag.header", Map.of("player", target.getName()));
            dev.lovelace.loveessential.module.Diag.report(
                    target,
                    revive != null && revive.downed(target.getUniqueId()),
                    gameplay.lying(target.getUniqueId()))
                .forEach((name, value) -> sender.sendMessage(
                    lang.render("diag.line", Map.of("name", name, "value", value))));
          }
          case "ticket", "билет" -> ticket(sender, slice(args, 1));
          case "carriage", "возничий" -> {
            if (carriage == null || !plugin.module("carriage")) throw new IllegalArgumentException("errors.module-disabled");
            carriage.command(sender, slice(args, 1));
          }
          case "module", "модуль" -> {
            admin(sender);
            if (args.length < 2) {
              if (sender instanceof Player p) {
                menus.direct(p, () -> menus.modules(p));
                break;
              }
              lang.send(
                  sender,
                  "modules.list",
                  Map.of(
                      "modules",
                      String.join(", ", LoveEssentialPlugin.MODULES.stream().sorted().toList())));
              break;
            }
            String name = args[1];
            if (!LoveEssentialPlugin.MODULES.contains(name))
              throw new IllegalArgumentException("errors.module");
            if (sender instanceof Player p && (args.length < 3 || args[2].equals("settings"))) {
              menus.direct(p, () -> menus.settings(p, name, "", 0));
              break;
            }
            if (args.length < 3 || args[2].equals("info")) {
              lang.send(
                  sender,
                  "modules.state",
                  Map.of("module", name, "state", Boolean.toString(plugin.module(name))));
              break;
            }
            switch (args[2]) {
              case "enable" -> complete(sender, plugin.module(name, true), "common.done");
              case "disable" -> complete(sender, plugin.module(name, false), "common.done");
              case "reload" -> reload(sender);
              default -> throw new IllegalArgumentException("errors.input");
            }
          }
          case "integrations", "интеграции" -> {
            admin(sender);
            love.status()
                .forEach(
                    (name, state) ->
                        lang.send(
                            sender, "integrations.entry", Map.of("name", name, "state", state)));
          }
          case "backup" -> {
            admin(sender);
            var folder = plugin.getDataFolder().toPath().resolve("backups");
            complete(
                sender,
                store
                    .backup(folder.resolve("backup-" + System.currentTimeMillis() + ".db"))
                    .thenApply(
                        saved -> {
                          try {
                            SqliteStore.pruneBackups(
                                folder, plugin.getConfig().getInt("storage.backup-keep", 10));
                          } catch (java.io.IOException | RuntimeException e) {
                            plugin.getLogger().warning("Backup rotation failed: " + e);
                          }
                          return saved;
                        }),
                "chat.saved");
          }
          case "tab", "таб" -> {
            if (tabCommands == null) throw new IllegalArgumentException("errors.starting");
            tabCommands.run(sender, slice(args, 1));
          }
          default -> {
            String target = CommandSuggestions.resolve(plugin, args[0]);
            if (target != null && !target.equals("loveessential"))
              return onCommand(
                  sender,
                  Objects.requireNonNull(plugin.getCommand(target)),
                  target,
                  slice(args, 1));
            lang.send(sender, "help.overview");
          }
        }
        return true;
      }
      if (cmd.equals("raminfo")) {
        ramInfo.command(sender, args);
        return true;
      }
      if (cmd.equals("worlds") && !(sender instanceof Player)) {
        extensions.worlds.console(sender, args);
        return true;
      }
      if (cmd.equals("calamity") && !(sender instanceof Player)) {
        extensions.calamities.command(sender, args);
        return true;
      }
      if (dev.lovelace.loveessential.module.Comfort.TARGETED.contains(cmd) && !(sender instanceof Player)) {
        gameplay.targeted(sender, cmd, args);
        return true;
      }
      Player p = player(sender);
      if (!love.authenticated(p)) throw new IllegalArgumentException("errors.access");
      if (Extensions.COMMANDS.contains(cmd)) {
        extensions.command(p, cmd, args);
        return true;
      }
      if (Set.of("recipes", "starter", "craftguide").contains(cmd)) {
        contentMenus.command(p, cmd, args);
        return true;
      }
      if (Set.of("msg", "reply", "ignore", "msgtoggle").contains(cmd)) {
        if (cmd.equals("msg") && args.length == 0) profiles.players(p, "msg", 0);
        else if (cmd.equals("ignore") && args.length == 0) profiles.preferences(p, 0);
        else messages.command(p, cmd, args);
        return true;
      }
      if (cmd.equals("nick")) {
        plugin.requireAccess("nickname", p);
        if (args.length == 0) menus.direct(p, () -> menus.nickname(p));
        else if (args[0].equalsIgnoreCase("joinquit")) {
          // "/lea nick joinquit [return <command>]": the join/quit menu, optionally opened by another plugin
          // (LoveSubnames' marks menu); Back then runs <command> (checked to exist).
          plugin.requireAccess("joinquit", p);
          String back =
              args.length >= 3 && args[1].equalsIgnoreCase("return")
                  ? String.join(" ", slice(args, 2)).strip()
                  : "";
          boolean usable =
              !back.isBlank() && Bukkit.getCommandMap().getCommand(back.split(" ", 2)[0]) != null;
          menus.direct(p, () -> menus.joinQuitMenu(p, usable ? back : ""));
        } else if (args.length >= 2 && args[0].equalsIgnoreCase("return")) {
          // "/lea nick return <command>": opened by another plugin; Back runs <command> (checked to exist).
          String back = String.join(" ", slice(args, 1)).strip();
          boolean usable = Bukkit.getCommandMap().getCommand(back.split(" ", 2)[0]) != null;
          menus.direct(p, () -> menus.nickname(p, usable ? back : ""));
        } else {
          Player target = p;
          String[] options = args;
          if (args[0].equalsIgnoreCase("player")) {
            if (!p.hasPermission("loveessential.nick.others"))
              throw new IllegalArgumentException("errors.permission");
            if (args.length < 3) throw new IllegalArgumentException("nick.usage");
            target = messages.target(p, args[1]);
            options = slice(args, 2);
          }
          complete(p, nicknames.change(p, target, options), "nick.saved");
        }
        return true;
      }
      if (cmd.equals("report")) {
        if (args.length != 1) throw new IllegalArgumentException("profile-reports.usage");
        profiles.reportCommand(p, args[0]);
        return true;
      }
      if (cmd.equals("reports")) {
        profiles.reportsCommand(p, args);
        return true;
      }
      if (cmd.equals("profile")) {
        profiles.command(p, args);
        return true;
      }
      if (cmd.equals("invsee")) {
        if (args.length == 0) profiles.players(p, "invsee", 0);
        else {
          if (args.length > 2
              || args.length == 2
                  && !Set.of("edit", "view").contains(args[1].toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("inventory.usage");
          inventories.open(
              p, messages.target(p, args[0]), args.length == 2 && args[1].equalsIgnoreCase("edit"));
        }
        return true;
      }
      if (cmd.equals("npc")) {
        npc(p, args);
        return true;
      }
      if (cmd.equals("skin") && args.length == 1 && args[0].equalsIgnoreCase("reset")) {
        gameplay.command(p, "skin", new String[] {p.getName()});
        return true;
      }
      if (cmd.equals("hologram") && args.length == 0) {
        menus.direct(p, () -> menus.places(p, cmd, 0));
        return true;
      }
      if (cmd.equals("hologram")) {
        menus.hologramCommand(p, args);
        return true;
      }
      if (cmd.equals("waystone")) { gameplay.waystones().command(p, args); return true; }
      if (cmd.equals("portal")) {
        gameplay.portals().command(p, args);
        return true;
      }
      if (cmd.equals("rtp")) {
        gameplay.randomTeleport().command(p, args);
        return true;
      }
      if (cmd.equals("display")) {
        display(player(sender), args);
        return true;
      }
      if (cmd.equals("secrets")) {
        // The book of secrets is the category «secret» of the achievements now.
        plugin.requireAccess("secrets", p);
        if (!secrets.loaded(p.getUniqueId())) throw new IllegalArgumentException("errors.starting");
        menus.direct(p, () -> menus.achievementsMenu(p, "secret", 0));
        return true;
      }
      if (cmd.equals("achievements")) {
        achievements(p, args);
        return true;
      }
      if (cmd.equals("vanish")
          && args.length == 0
          && plugin.module("vanish")
          && p.hasPermission("loveessential.vanish.gui")) {
        menus.direct(p, () -> menus.vanishMenu(p, 0));
        return true;
      }
      gameplay.command(p, cmd, args);
    } catch (dev.lovelace.loveessential.module.ModulePolicy.Denied e) {
      lang.send(sender, e.getMessage(), e.variables());
    } catch (RuntimeException e) {
      String key = e.getMessage();
      lang.send(sender, key != null && lang.contains(key) ? key : "errors.input");
    }
    return true;
  }

  private void npc(Player p, String[] args) {
    if (!plugin.module("npc")) throw new IllegalArgumentException("errors.module-disabled");
    if (!love.authenticated(p)) throw new IllegalArgumentException("errors.access");
    if (args.length == 0) {
      // With an NPC already picked, /npc goes straight to its editor (owner, 2026-12-22).
      var picked = npcSelection.current(p);
      if (picked.isPresent() && p.hasPermission("loveessential.npc.edit")) wizard.edit(p, picked.get());
      else menus.direct(p, () -> menus.npcList(p, 0));
      return;
    }
    String op = args[0].toLowerCase(Locale.ROOT);
    switch (op) {
      case "menu", "меню" -> menus.direct(p, () -> menus.npcList(p, 0));
      case "help", "помощь" -> lang.send(p, "help.npc-commands");
      case "wizard", "мастер" -> wizard.open(p);
      case "create", "создать" -> {
        if (args.length > 1) wizard.create(p, args[1]);
        else wizard.createNew(p, null);
      }
      case "edit", "изменить" -> wizard.edit(p, npcSelection.target(p, args.length > 1 ? args[1] : null).id());
      case "set", "настроить" -> {
        if (args.length < 3) {
          usage(p, "/npc set <параметр> <значение>");
          return;
        }
        wizard.set(p, args[1], String.join(" ", slice(args, 2)));
        // A draft of an existing NPC is published at once; only a brand-new NPC waits for /npc publish.
        wizard.autoPublish(p);
      }
      case "here", "сюда" -> {
        permission(p, "edit");
        // /npc here [NPC]: brings the selected (or looked-at) NPC to the player; only the NPC whose draft is open is moved in
        // the draft instead, so it never answers "open /npc wizard" to someone who just wants an NPC next to them
        String active = wizard.editingId(p);
        NpcDefinition target = null;
        try {
          target = npcSelection.target(p, args.length > 1 ? args[1] : null);
        } catch (IllegalArgumentException noTarget) {
          if (active == null) throw noTarget;
        }
        if (target == null || target.id().equals(active)) {
          wizard.spawnHere(p);
          if (!wizard.autoPublish(p)) lang.send(p, "wizard.spawn-draft", Map.of());
        } else {
          npcMoveHere(p, target);
        }
      }
      case "page", "шаг" -> {
        if (args.length < 2 || !args[1].matches("[0-9]{1,2}")) {
          usage(p, "/npc page <номер шага>");
          return;
        }
        wizard.page(p, Integer.parseInt(args[1]) - 1);
      }
      case "save", "сохранить" -> wizard.save(p);
      case "discard", "отмена" -> wizard.discard(p);
      case "publish", "опубликовать" -> wizard.publish(p);
      case "preview", "просмотр" -> wizard.preview(p);
      case "path", "путь" -> {
        if (args.length == 1 || args[1].equals("wizard") || args[1].equals("мастер")) {
          if (args.length > 2) wizard.edit(p, npcSelection.target(p, args[2]).id(), 4);
          else if (wizard.editing(p)) wizard.page(p, 4);
          else wizard.edit(p, npcSelection.target(p, null).id(), 4);
        } else npcPath(p, args);
      }
      case "dialog", "диалог" -> {
        if (args.length == 1 || args[1].equals("wizard") || args[1].equals("мастер")) {
          if (args.length > 2) wizard.edit(p, npcSelection.target(p, args[2]).id(), 5);
          else if (wizard.editing(p)) wizard.page(p, 5);
          else wizard.edit(p, npcSelection.target(p, null).id(), 5);
        } else {
          wizard.dialog(
              p,
              args[1],
              joinTail(
                  args, 2, args[1].equals("answer") ? 3 : args[1].startsWith("answer-") ? 2 : 1));
          wizard.autoPublish(p);
        }
      }
      case "clone", "копия", "копировать" -> {
        permission(p, "create");
        if (args.length > 3) throw new IllegalArgumentException("errors.input");
        var original = npcSelection.target(p, args.length > 1 ? args[1] : null);
        String newId = args.length > 2 ? args[2]
            : dev.lovelace.loveessential.wizard.NpcDraft.create(p.getUniqueId(), Position.of(p.getLocation())).npc().id();
        if (npcs.get(newId).isPresent()) throw new IllegalArgumentException("errors.conflict");
        wizard.imported(p, NpcBundle.export(original, lang).draft(newId, p.getUniqueId()));
      }
      case "export", "экспорт" -> {
        permission(p, "export");
        var n = npcSelection.target(p, args.length > 1 ? args[1] : null);
        String json =
            new com.google.gson.GsonBuilder()
                .setPrettyPrinting()
                .create()
                .toJson(NpcBundle.export(n, lang));
        var path = plugin.getDataFolder().toPath().resolve("exports").resolve(n.id() + ".json");
        complete(
            p,
            plugin.asyncRun(
                () -> {
                  try {
                    java.nio.file.Files.createDirectories(path.getParent());
                    java.nio.file.Files.writeString(path, json);
                  } catch (Exception e) {
                    throw new CompletionException(e);
                  }
                }),
            "chat.saved");
      }
      case "import", "импорт" -> {
        permission(p, "import");
        if (args.length > 1 && args[1].equalsIgnoreCase("citizens")) {
          importCitizens(p, args);
          return;
        }
        if (args.length < 3) {
          usage(p, "/npc import <имя файла из exports> <новый id>  или  /npc import citizens [номер|all]");
          return;
        }
        String source = args[1], newId = args[2];
        if (!source.matches("[a-z0-9_-]{1,48}"))
          throw new IllegalArgumentException("validation.id");
        var path = plugin.getDataFolder().toPath().resolve("exports").resolve(source + ".json");
        plugin.async(
                () -> {
                  try {
                    if (java.nio.file.Files.size(path) > 2_000_000)
                      throw new IllegalArgumentException("errors.input");
                    return new com.google.gson.Gson()
                        .fromJson(java.nio.file.Files.readString(path), NpcBundle.class);
                  } catch (Exception e) {
                    throw new CompletionException(e);
                  }
                })
            .whenComplete(
                (bundle, error) ->
                    main.execute(
                        () -> {
                          try {
                            if (error != null) {
                              lang.send(p, "errors.input");
                              return;
                            }
                            wizard.imported(p, bundle.draft(newId, p.getUniqueId()));
                          } catch (RuntimeException e) {
                            lang.send(p, "errors.input");
                          }
                        }));
      }
      case "schedule", "расписание" -> wizard.edit(p, npcSelection.target(p, args.length > 1 ? args[1] : null).id(), 6);
      case "skin", "скин" -> wizard.edit(p, npcSelection.target(p, args.length > 1 ? args[1] : null).id(), 1);
      case "list", "список" -> {
        permission(p, "view");
        // bare /npc list opens the menu; with a filter or a page it prints a list in the chat
        if (args.length == 1) menus.direct(p, () -> menus.npcList(p, 0));
        else npcChatList(p, NpcCommandLogic.parseList(slice(args, 1)));
      }
      case "new", "новый" -> npcQuickCreate(p, NpcCommandLogic.parseNew(slice(args, 1)));
      case "near", "рядом" -> {
        permission(p, "view");
        String[] words = new String[args.length];
        words[0] = "near";
        System.arraycopy(args, 1, words, 1, args.length - 1);
        npcChatList(p, NpcCommandLogic.parseList(words));
      }
      case "tp", "тп" -> {
        permission(p, "teleport");
        npcTeleport(p, npcSelection.target(p, args.length > 1 ? args[1] : null));
      }
      case "move", "переместить" -> {
        permission(p, "edit");
        npcMoveHere(p, npcSelection.target(p, args.length > 1 ? args[1] : null));
      }
      case "place", "места", "точка" -> {
        permission(p, "edit");
        npcPlace(p, slice(args, 1));
      }
      case "debug", "отладка" -> {
        permission(p, "debug");
        lang.send(p, "npc.debug", Map.of("state", npcs.debug(npcSelection.target(p, args.length > 1 ? args[1] : null).id())));
      }
      case "sel", "select", "выбрать" -> {
        permission(p, "view");
        String id = null;
        if (args.length > 1) id = args[1];
        else {
          id = npcs.lookedAt(p, 8).orElse(null);
        }
        if (id == null) throw new IllegalArgumentException("npc.none-targeted");
        final String reference = id;
        var npc = args.length > 1 ? npcSelection.target(p, reference)
            : npcs.get(reference).filter(n -> n.id().equals(reference))
                .orElseThrow(() -> new IllegalArgumentException("npc.none-targeted"));
        npcSelection.select(p, npc);
        npcSummary(p, npc, "npc.selected");
      }
      case "info", "инфо" -> {
        permission(p, "view");
        npcSummary(p, npcSelection.target(p, args.length > 1 ? args[1] : null), "npc.info");
      }
      case "deselect", "unselect", "снять", "сбросить" -> {
        permission(p, "view");
        npcSelection.clear(p);
        lang.send(p, "npc.deselected");
      }
      case "rename", "переименовать" -> {
        permission(p, "edit");
        // /npc rename [number] <name>: a leading NPC number or id addresses that NPC, otherwise the selection (or the NPC looked at)
        var parsed = NpcCommandLogic.parseRename(slice(args, 1), ref -> npcs.get(npcs.resolve(ref)).isPresent());
        var n = npcSelection.target(p, parsed.ref());
        String text = parsed.name();
        if (text.isEmpty() || text.length() > 256) throw new IllegalArgumentException("npc.rename-usage");
        // "&eБанкир" is read like "<yellow>Банкир"; the name is kept inline, so it shows at once.
        String named = dev.lovelace.loveessential.tab.TabSyntax.legacy(text);
        npcUpdated(p, npcs.save(n.withNameKey("@inline:" + named), n.revision(), p.getUniqueId().toString()));
      }
      case "delete", "удалить" -> {
        permission(p, "delete");
        if (args.length > 3) throw new IllegalArgumentException("errors.input");
        if (args.length > 1 && Set.of("cancel", "отмена").contains(args[1].toLowerCase(Locale.ROOT))) {
          npcSelection.cancel(p, args.length > 2 ? args[2] : null);
          lang.send(p, "npc.delete-cancelled");
        } else if (args.length > 1 && Set.of("confirm", "подтвердить").contains(args[1].toLowerCase(Locale.ROOT))) {
          var confirmation = npcSelection.confirm(p, args.length > 2 ? args[2] : null);
          complete(p, npcs.delete(confirmation.id(), confirmation.revision(), p.getUniqueId().toString()), "npc.deleted");
        } else {
          var n = npcSelection.target(p, args.length > 1 ? args[1] : null);
          if (args.length > 2 && Set.of("confirm", "подтвердить").contains(args[2].toLowerCase(Locale.ROOT))) {
            complete(p, npcs.delete(n.id(), n.revision(), p.getUniqueId().toString()), "npc.deleted");
          } else {
            var confirmation = npcSelection.request(p, n);
            npcDeletePrompt(p, n, confirmation.token());
          }
        }
      }
      case "enable", "disable", "включить", "выключить" -> {
        permission(p, "publish");
        var n = npcSelection.target(p, args.length > 1 ? args[1] : null);
        boolean value = Set.of("enable", "включить").contains(op);
        npcUpdated(p, npcs.save(n.withEnabled(value), n.revision(), p.getUniqueId().toString()));
      }
      case "route", "маршрут" -> npcRoute(p, args);
      case "hours", "часы" -> npcHours(p, args);
      case "windows", "окна" -> npcWindows(p, args);
      case "traj", "траектория" -> npcTraj(p, args);
      default -> lang.send(p, "help.npc-commands");
    }
  }

  /** Route operations that change the points: after them a draft of a published NPC is published at once. */
  private static final Set<String> PATH_CHANGES = Set.of("add", "mode", "remove", "clear", "keep", "move", "point", "undo", "redo");
  /** Operations {@code /npc path} can do straight on a published NPC without opening a draft ({@link #npcRoute}). */
  private static final Set<String> PATH_DIRECT = Set.of("add", "mode", "remove", "clear", "keep", "undo", "list", "test");

  /**
   * {@code /npc path <операция> ...}: with an open draft of this NPC it edits the draft (and publishes it at once when the NPC
   * already exists); without one it edits the selected NPC directly, like {@code /npc route}, so "/npc sel" then "/npc path clear"
   * just works. Operations that need the editor session (record, tool, point, move, redo...) open a draft of the selected NPC and ask to repeat the command.
   */
  private void npcPath(Player p, String[] args) {
    String sub = args[1].toLowerCase(Locale.ROOT);
    String active = wizard.editingId(p);
    boolean draftOpen = active != null;
    if (draftOpen) {
      // The draft belongs to another NPC than the selected one: do not edit it by accident, work on the selected NPC.
      try {
        var target = npcSelection.target(p, null);
        if (!target.id().equals(active) && PATH_DIRECT.contains(sub)) draftOpen = false;
      } catch (IllegalArgumentException noSelection) {
        // nothing selected: the open draft is the only NPC this can mean
      }
    }
    if (!draftOpen && PATH_DIRECT.contains(sub) && !sub.equals("list")) {
      String[] routeArgs = new String[args.length];
      routeArgs[0] = "route";
      System.arraycopy(args, 1, routeArgs, 1, args.length - 1);
      npcRoute(p, routeArgs);
      return;
    }
    if (!draftOpen && sub.equals("list")) {
      npcRoute(p, new String[] {"route", "list"});
      return;
    }
    if (!draftOpen) {
      // Needs the editor session: open it for the selected (or looked-at) NPC and keep going.
      // The draft loads asynchronously, so the command cannot run in the same tick: the player repeats it.
      permission(p, "path");
      wizard.edit(p, npcSelection.target(p, null).id());
      lang.send(p, "npc.path-draft-opened", Map.of("op", sub));
      return;
    }
    wizard.path(p, args[1], slice(args, 2));
    if (PATH_CHANGES.contains(sub)) wizard.autoPublish(p);
  }

  /**
   * {@code /npc route <add [x y z]|list|remove <номер|от-до|all>|keep <N>|undo|clear|mode <режим>|test> [NPC]}: route editing without opening the editor. It saves the
   * published NPC (revision-checked like every save), so a route can be built from the console-free chat alone.
   */
  private void npcRoute(Player p, String[] args) {
    permission(p, "path");
    if (args.length < 2) {
      usage(p, "/npc route <add [x y z]|list|remove <номер|от-до|all>|keep <N>|undo|clear|mode <ONCE|LOOP|RANDOM|PING_PONG>|test> [NPC]");
      return;
    }
    String sub = args[1].toLowerCase(Locale.ROOT);
    boolean coords = sub.equals("add") && args.length >= 5;
    int npcArg = coords ? 5 : sub.equals("mode") || sub.equals("remove") || sub.equals("keep") ? 3 : 2;
    var n = npcSelection.target(p, args.length > npcArg ? args[npcArg] : null);
    var route = n.route();
    var points = new ArrayList<>(route.points());
    switch (sub) {
      case "test" -> {
        npcs.preview(p, n);
        lang.send(p, "npc.route-test", Map.of("count", Integer.toString(points.size())));
        return;
      }
      case "list" -> {
        lang.send(p, "npc.route-list", Map.of("count", Integer.toString(points.size()), "mode", route.mode().name()));
        for (int i = 0; i < points.size(); i++) {
          var loc = points.get(i).position();
          lang.send(p, "npc.route-point", Map.of("index", Integer.toString(i + 1),
              "x", String.format(Locale.ROOT, "%.1f", loc.x()), "y", String.format(Locale.ROOT, "%.1f", loc.y()),
              "z", String.format(Locale.ROOT, "%.1f", loc.z())));
        }
        return;
      }
      case "clear" -> points.clear();
      case "undo" -> {
        if (points.isEmpty()) throw new IllegalArgumentException("validation.points");
        points.removeLast();
      }
      case "remove" -> {
        if (args.length < 3) {
          usage(p, "/npc route remove <номер | от-до | от- | -до | all> [NPC]");
          return;
        }
        points = new ArrayList<>(dev.lovelace.loveessential.npc.RouteEdit.remove(points, args[2]));
      }
      case "keep" -> {
        int keep;
        try {
          keep = Integer.parseInt(args.length > 2 ? args[2] : "");
        } catch (NumberFormatException bad) {
          usage(p, "/npc route keep <сколько первых точек оставить> [NPC]");
          return;
        }
        points = new ArrayList<>(dev.lovelace.loveessential.npc.RouteEdit.keep(points, keep));
      }
      case "mode" -> {
        if (args.length < 3) {
          usage(p, "/npc route mode <ONCE|LOOP|RANDOM|PING_PONG> [NPC]");
          return;
        }
        try {
          route = route.withMain(Route.Mode.valueOf(args[2].toUpperCase(Locale.ROOT)), points);
        } catch (IllegalArgumentException bad) {
          usage(p, "/npc route mode <ONCE|LOOP|RANDOM|PING_PONG> [NPC]");
          return;
        }
      }
      case "add" -> {
        Location at = p.getLocation();
        if (coords) {
          try {
            at = new Location(p.getWorld(), Double.parseDouble(args[2]), Double.parseDouble(args[3]), Double.parseDouble(args[4]));
          } catch (NumberFormatException bad) {
            usage(p, "/npc route add <x> <y> <z> [NPC]");
            return;
          }
        }
        if (!love.territorialAccess(p, at)) throw new IllegalArgumentException("errors.territory");
        if (points.size() >= plugin.getConfig().getInt("npc.max-route-points", 128)) throw new IllegalArgumentException("validation.points");
        // A route point lives in the NPC's own world (the validator refuses transitions), so a point elsewhere is refused up front.
        if (!p.getWorld().getUID().equals(n.spawn().world())) throw new IllegalArgumentException("validation.world-transition");
        points.add(new Route.Point(Position.of(at), 20, 1, .5, Condition.always(), List.of()));
      }
      default -> {
        usage(p, "/npc route <add [x y z]|list|remove <номер|от-до|all>|keep <N>|undo|clear|mode <режим>|test> [NPC]");
        return;
      }
    }
    var saved = n.withRoute(sub.equals("mode") ? route : route.withMain(route.mode(), points));
    complete(p, npcs.save(saved, n.revision(), p.getUniqueId().toString()), "npc.route-saved");
  }

  /**
   * {@code /npc hours <с> <до>|off [NPC]}: the NPC works only between two game-clock hours (0-24, 6 is sunrise). Outside the window it
   * does not answer (the same "enabled-hours" setting the editor has, but in hours instead of raw ticks).
   */
  private void npcHours(Player p, String[] args) {
    permission(p, "publish");
    if (args.length < 2) {
      usage(p, "/npc hours <с> <до> [NPC] | /npc hours off [NPC]");
      return;
    }
    boolean off = args[1].equalsIgnoreCase("off") || args[1].equalsIgnoreCase("выкл");
    if (off) {
      var n = npcSelection.target(p, args.length > 2 ? args[2] : null);
      complete(p, npcs.save(n.withSetting("enabled-hours", "false"), n.revision(), p.getUniqueId().toString()), "npc.hours-off");
      return;
    }
    if (args.length < 3) {
      usage(p, "/npc hours <с> <до> [NPC]");
      return;
    }
    int from, to;
    try {
      from = Integer.parseInt(args[1]);
      to = Integer.parseInt(args[2]);
    } catch (NumberFormatException bad) {
      usage(p, "/npc hours <с> <до> [NPC]");
      return;
    }
    if (from < 0 || from > 24 || to < 0 || to > 24 || from == to) {
      usage(p, "/npc hours <с> <до> (0-24, разные)");
      return;
    }
    var n = npcSelection.target(p, args.length > 3 ? args[3] : null);
    var saved = n.withSetting("enabled-hours", "true")
        .withSetting("hour-from", Integer.toString(NpcHours.toTick(from)))
        .withSetting("hour-to", Integer.toString(NpcHours.toTick(to) - 1 < 0 ? 23999 : NpcHours.toTick(to) - 1));
    complete(p, npcs.save(saved, n.revision(), p.getUniqueId().toString()), "npc.hours-set");
  }


  /**
   * {@code /npc windows <с-до>[,<с-до>...]|off [NPC]}: the NPC shows up only in these game-clock windows (several per day, 6 = sunrise),
   * e.g. {@code 6-12,18-22}. {@link NpcWindows} reads the text; an unreadable value is refused whole.
   */
  private void npcWindows(Player p, String[] args) {
    permission(p, "publish");
    if (args.length < 2) {
      usage(p, "/npc windows <с-до>[,<с-до>] [NPC] | /npc windows off [NPC]");
      return;
    }
    boolean off = args[1].equalsIgnoreCase("off") || args[1].equalsIgnoreCase("выкл");
    if (!off && !NpcWindows.valid(args[1])) {
      usage(p, "/npc windows 6-12,18-22 (часы 0-24, разные концы, до " + NpcWindows.MAX + " окон)");
      return;
    }
    var n = npcSelection.target(p, args.length > 2 ? args[2] : null);
    var saved = n.withSetting("windows", off ? null : args[1]);
    complete(p, npcs.save(saved, n.revision(), p.getUniqueId().toString()), off ? "npc.windows-off" : "npc.windows-set",
        Map.of("windows", off ? "" : args[1]));
  }

  private static boolean isNumber(String text) {
    try {
      Integer.parseInt(text);
      return true;
    } catch (NumberFormatException bad) {
      return false;
    }
  }

  /**
   * {@code /npc traj ...}: any number of named trajectories on an NPC. {@code main} is the ordinary route ({@code /npc route} edits the
   * same one). The name is in every command, so there is no hidden "currently edited" state to forget or to clean up on quit.
   */
  private void npcTraj(Player p, String[] args) {
    permission(p, "path");
    if (args.length < 2) {
      lang.send(p, "npc.traj-usage");
      return;
    }
    String first = args[1].toLowerCase(Locale.ROOT);
    switch (first) {
      case "list" -> {
        var n = npcSelection.target(p, args.length > 2 ? args[2] : null);
        var route = n.route();
        lang.send(p, "npc.traj-list", Map.of("pick", route.pick()));
        for (int i = 0; i < route.trajectories(); i++)
          lang.send(p, "npc.traj-line", Map.of("name", i == 0 ? "main" : route.more().get(i - 1).name(),
              "count", Integer.toString(route.pointsOf(i).size()), "mode", route.modeOf(i).name()));
        return;
      }
      case "create" -> {
        if (args.length < 3) {
          lang.send(p, "npc.traj-usage");
          return;
        }
        String name = args[2].toLowerCase(Locale.ROOT);
        var n = npcSelection.target(p, args.length > 3 ? args[3] : null);
        if (!name.matches("[a-z0-9_-]{1,24}") || n.route().indexOf(name) >= 0) throw new IllegalArgumentException("npc.traj-exists");
        var more = new ArrayList<>(n.route().more());
        more.add(new Route.Trajectory(name, Route.Mode.LOOP, List.of()));
        complete(p, npcs.save(n.withRoute(n.route().withMore(more)), n.revision(), p.getUniqueId().toString()), "npc.traj-created",
            Map.of("name", name));
        return;
      }
      case "delete" -> {
        if (args.length < 3) {
          lang.send(p, "npc.traj-usage");
          return;
        }
        var n = npcSelection.target(p, args.length > 3 ? args[3] : null);
        int index = n.route().indexOf(args[2]);
        if (index <= 0) throw new IllegalArgumentException("npc.traj-none");
        var more = new ArrayList<>(n.route().more());
        more.remove(index - 1);
        complete(p, npcs.save(n.withRoute(n.route().withMore(more)), n.revision(), p.getUniqueId().toString()), "npc.traj-deleted",
            Map.of("name", args[2].toLowerCase(Locale.ROOT)));
        return;
      }
      case "pick" -> {
        String rule = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "";
        if (!rule.equals("sequential") && !rule.equals("random")) {
          lang.send(p, "npc.traj-usage");
          return;
        }
        var n = npcSelection.target(p, args.length > 3 ? args[3] : null);
        complete(p, npcs.save(n.withRoute(n.route().withPick(rule)), n.revision(), p.getUniqueId().toString()), "npc.traj-pick",
            Map.of("pick", rule));
        return;
      }
      default -> {}
    }
    // /npc traj <name|main> <op> ...
    String op = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "list";
    int npcArg;
    switch (op) {
      case "remove", "mode" -> npcArg = 4;
      case "pose", "wait" -> npcArg = 5;
      case "add" -> {
        npcArg = 3;
        while (npcArg < args.length && (isNumber(args[npcArg]) || NpcPoses.valid(args[npcArg]))) npcArg++;
      }
      default -> npcArg = 3;
    }
    var n = npcSelection.target(p, args.length > npcArg ? args[npcArg] : null);
    var route = n.route();
    int index = route.indexOf(args[1]);
    if (index < 0) throw new IllegalArgumentException("npc.traj-none");
    var mode = route.modeOf(index);
    var points = new ArrayList<>(route.pointsOf(index));
    switch (op) {
      case "list" -> {
        for (int i = 0; i < points.size(); i++) {
          var pt = points.get(i);
          lang.send(p, "npc.route-point", Map.of("index", Integer.toString(i + 1),
              "x", String.format(Locale.ROOT, "%.1f", pt.position().x()), "y", String.format(Locale.ROOT, "%.1f", pt.position().y()),
              "z", String.format(Locale.ROOT, "%.1f", pt.position().z())));
        }
        return;
      }
      case "clear" -> points.clear();
      case "undo" -> {
        if (points.isEmpty()) throw new IllegalArgumentException("validation.points");
        points.removeLast();
      }
      case "remove" -> {
        if (args.length < 4) {
          lang.send(p, "npc.traj-usage");
          return;
        }
        points = new ArrayList<>(dev.lovelace.loveessential.npc.RouteEdit.remove(points, args[3]));
      }
      case "mode" -> {
        try {
          mode = Route.Mode.valueOf((args.length > 3 ? args[3] : "").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException bad) {
          lang.send(p, "npc.traj-usage");
          return;
        }
      }
      case "pose", "wait" -> {
        try {
          int at = Integer.parseInt(args[3]) - 1;
          var old = points.get(at);
          String value = args[4];
          boolean pose = op.equals("pose");
          if (pose && !value.equalsIgnoreCase("none") && !NpcPoses.valid(value)) throw new IllegalArgumentException("validation.pose");
          points.set(at, new Route.Point(old.position(), pose ? old.waitTicks() : Integer.parseInt(value), old.speed(), old.radius(),
              old.condition(), old.actions(), pose ? (value.equalsIgnoreCase("none") ? "" : value.toUpperCase(Locale.ROOT)) : old.pose()));
        } catch (NumberFormatException | IndexOutOfBoundsException bad) {
          lang.send(p, "npc.traj-usage");
          return;
        }
      }
      case "add" -> {
        int wait = 20;
        String pose = "";
        for (int i = 3; i < npcArg; i++) {
          if (isNumber(args[i])) wait = Math.clamp(Integer.parseInt(args[i]), 0, 72000);
          else pose = args[i].toUpperCase(Locale.ROOT);
        }
        var at = p.getLocation();
        if (!love.territorialAccess(p, at)) throw new IllegalArgumentException("errors.territory");
        if (points.size() >= plugin.getConfig().getInt("npc.max-route-points", 128)) throw new IllegalArgumentException("validation.points");
        if (!p.getWorld().getUID().equals(n.spawn().world())) throw new IllegalArgumentException("validation.world-transition");
        points.add(new Route.Point(Position.of(at), wait, 1, .5, Condition.always(), List.of(), pose));
      }
      default -> {
        lang.send(p, "npc.traj-usage");
        return;
      }
    }
    complete(p, npcs.save(n.withRoute(route.replace(index, mode, points)), n.revision(), p.getUniqueId().toString()), "npc.traj-saved");
  }

  private void npcMoveHere(Player p, NpcDefinition n) {
    if (!love.territorialAccess(p, p.getLocation())) throw new IllegalArgumentException("errors.territory");
    var moved = n.withSpawn(Position.of(p.getLocation()));
    complete(p, npcs.save(moved, n.revision(), p.getUniqueId().toString()), "npc.moved");
  }

  /**
   * {@code /npc new}: a published NPC where the player stands, in one command. The id is generated, the name may carry colour
   * codes, the skin and type are optional; dialogue and click actions are added afterwards in the editor.
   */
  private void npcQuickCreate(Player p, NpcCommandLogic.NewNpc spec) {
    permission(p, "create");
    permission(p, "publish");
    if (!love.territorialAccess(p, p.getLocation())) throw new IllegalArgumentException("errors.territory");
    String type = spec.type() == null ? "MANNEQUIN" : spec.type().toUpperCase(Locale.ROOT);
    if (!plugin.getConfig().getStringList("npc.allowed-types").contains(type))
      throw new IllegalArgumentException("validation.entity");
    var base = dev.lovelace.loveessential.wizard.NpcDraft.create(p.getUniqueId(), Position.of(p.getLocation())).npc();
    var settings = new HashMap<>(base.settings());
    if (spec.skin() != null) settings.put("skin", spec.skin());
    String named = dev.lovelace.loveessential.tab.TabSyntax.legacy(spec.name());
    var created = new NpcDefinition(base.id(), 0, base.owner(), "@inline:" + named, type, base.spawn(), settings,
        base.visibility(), base.access(), base.route(), base.dialog(), base.actions(), true);
    var errors = npcs.validator(lang::contains).validate(created, plugin.getConfig().getInt("npc.max-route-points", 128));
    if (!errors.isEmpty()) {
      errors.forEach(key -> lang.send(p, key));
      return;
    }
    npcs.save(created, 0, p.getUniqueId().toString()).whenComplete((saved, error) -> main.execute(() -> {
      if (!p.isOnline()) return;
      if (error != null) {
        lang.error(p, error);
        return;
      }
      npcSelection.select(p, saved);
      npcSummary(p, saved, "npc.created");
    }));
  }

  /**
   * {@code /npc place add <с часа> <до часа> [NPC]} adds the admin's current spot as a place of the NPC for those game
   * hours (6 = sunrise, 12 = noon, 18 = sunset, 0 = midnight); {@code list}, {@code remove <n>} and {@code clear} manage
   * them. Several places make the NPC stand "here by day, there by evening".
   */
  private void npcPlace(Player p, String[] a) {
    String sub = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
    switch (sub) {
      case "add", "добавить" -> {
        if (a.length < 3) {
          usage(p, "/npc place add <с часа 0-24> <до часа 0-24> [номер NPC]");
          return;
        }
        int from;
        int to;
        try {
          from = Integer.parseInt(a[1]);
          to = Integer.parseInt(a[2]);
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("npc.place-hours");
        }
        var n = npcSelection.target(p, a.length > 3 ? a[3] : null);
        if (!love.territorialAccess(p, p.getLocation())) throw new IllegalArgumentException("errors.territory");
        var slots = new ArrayList<>(NpcPlaces.parse(n.option(NpcPlaces.KEY, "")));
        if (slots.size() >= NpcPlaces.MAX) throw new IllegalArgumentException("npc.place-limit");
        slots.add(new NpcPlaces.Slot(from, to, Position.of(p.getLocation())));
        savePlaces(p, n, slots, "npc.place-added");
      }
      case "remove", "удалить" -> {
        if (a.length < 2) {
          usage(p, "/npc place remove <номер места> [номер NPC]");
          return;
        }
        var n = npcSelection.target(p, a.length > 2 ? a[2] : null);
        var slots = new ArrayList<>(NpcPlaces.parse(n.option(NpcPlaces.KEY, "")));
        int index;
        try {
          index = Integer.parseInt(a[1]) - 1;
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("errors.input");
        }
        if (index < 0 || index >= slots.size()) throw new IllegalArgumentException("npc.place-none");
        slots.remove(index);
        savePlaces(p, n, slots, "npc.place-removed");
      }
      case "clear", "очистить" -> {
        var n = npcSelection.target(p, a.length > 1 ? a[1] : null);
        savePlaces(p, n, List.of(), "npc.place-cleared");
      }
      default -> {
        var n = npcSelection.target(p, a.length > 1 && sub.equals("list") ? a[1] : null);
        var slots = NpcPlaces.parse(n.option(NpcPlaces.KEY, ""));
        if (slots.isEmpty()) {
          lang.send(p, "npc.place-empty");
          return;
        }
        for (int i = 0; i < slots.size(); i++) {
          var s = slots.get(i);
          var world = Bukkit.getWorld(s.at().world());
          lang.send(p, "npc.place-line", Map.of(
              "index", "" + (i + 1), "from", "" + s.from(), "to", "" + s.to(),
              "where", (world == null ? "?" : world.getName()) + " " + Math.round(s.at().x()) + " "
                  + Math.round(s.at().y()) + " " + Math.round(s.at().z())));
        }
      }
    }
  }

  private void savePlaces(Player p, NpcDefinition n, List<NpcPlaces.Slot> slots, String success) {
    var settings = new HashMap<>(n.settings());
    if (slots.isEmpty()) settings.remove(NpcPlaces.KEY);
    else settings.put(NpcPlaces.KEY, NpcPlaces.format(slots));
    complete(p, npcs.save(n.withSettings(settings), n.revision(), p.getUniqueId().toString()), success);
  }

  private void usage(Player p, String usage) {
    lang.send(p, "npc.usage", Map.of("usage", usage));
  }

  /** The chat form of {@code /npc list}: the NPCs a filter selects, eight to a page, each with its own buttons. */
  private void npcChatList(Player p, NpcCommandLogic.Query query) {
    var rows = new ArrayList<NpcCommandLogic.Row>();
    var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
    for (var n : npcs.all()) {
      int number = npcs.number(n.id());
      if (number <= 0) continue;
      // where it is now (it may walk a route or follow a player), not where it was placed
      var s = npcs.livePosition(n, p);
      rows.add(new NpcCommandLogic.Row(n.id(), number, plain.serialize(lang.render(n.nameKey())), n.enabled(), s.world(), s.x(), s.y(), s.z()));
    }
    var here = p.getLocation();
    UUID worldId = null;
    if (query.kind() == NpcCommandLogic.Kind.WORLD) {
      var world = Bukkit.getWorld(query.worldName());
      if (world == null) throw new IllegalArgumentException("errors.not-found");
      worldId = world.getUID();
    }
    var selected = NpcCommandLogic.select(rows, query, worldId, here.getWorld().getUID(), here.getX(), here.getY(), here.getZ());
    int pages = NpcCommandLogic.pages(selected.size());
    int page = Math.min(query.page(), pages);
    String filter = lang.text("npc.filter." + query.kind().name().toLowerCase(Locale.ROOT));
    p.sendMessage(lang.renderText(lang.text("npc.list-header"),
        Map.of("filter", filter + (query.kind() == NpcCommandLogic.Kind.NEAR ? " " + (int) query.radius() + " м" : "")
                + (query.kind() == NpcCommandLogic.Kind.WORLD ? " " + query.worldName() : ""),
            "count", Integer.toString(selected.size()), "page", Integer.toString(page), "pages", Integer.toString(pages)),
        Map.of()));
    if (selected.isEmpty()) {
      lang.send(p, "npc.list-empty");
      return;
    }
    for (var row : NpcCommandLogic.page(selected, page)) {
      var npc = npcs.get(row.id()).orElse(null);
      if (npc == null) continue;
      var world = Bukkit.getWorld(row.world());
      double away = NpcCommandLogic.distance(row, here.getWorld().getUID(), here.getX(), here.getY(), here.getZ());
      var variables = new HashMap<String, String>();
      variables.put("id", Integer.toString(row.number()));
      variables.put("world", world == null ? "?" : world.getName());
      variables.put("x", Integer.toString((int) Math.floor(row.x())));
      variables.put("y", Integer.toString((int) Math.floor(row.y())));
      variables.put("z", Integer.toString((int) Math.floor(row.z())));
      variables.put("state", lang.text(row.enabled() ? "npc.state-enabled" : "npc.state-disabled"));
      variables.put("distance", away < 0 ? "—" : (int) Math.round(away) + " м");
      var line = lang.renderText(lang.text("npc.list-line"), variables, Map.of("name", lang.render(npc.nameKey())));
      line = line.append(npcButton("npc.buttons.info", "/npc info " + row.number(), false));
      if (p.hasPermission("loveessential.npc.teleport")) line = line.append(npcButton("npc.buttons.tp", "/npc tp " + row.number(), false));
      if (p.hasPermission("loveessential.npc.edit")) line = line.append(npcButton("npc.buttons.edit", "/npc edit " + row.number(), false));
      p.sendMessage(line);
    }
    if (pages > 1) {
      var nav = net.kyori.adventure.text.Component.empty();
      if (page > 1) nav = nav.append(npcButton("npc.buttons.page-prev", listCommand(query, page - 1), false));
      if (page < pages) nav = nav.append(npcButton("npc.buttons.page-next", listCommand(query, page + 1), false));
      p.sendMessage(nav);
    }
  }

  /** The command that shows {@code page} of the same list, for the page buttons. */
  private static String listCommand(NpcCommandLogic.Query query, int page) {
    return "/npc list "
        + switch (query.kind()) {
          case ALL -> "all";
          case ENABLED -> "on";
          case DISABLED -> "off";
          case NEAR -> "near " + (int) query.radius();
          case WORLD -> "world " + query.worldName();
        }
        + " " + page;
  }

  /** Brings the player next to the NPC, facing it. */
  private void npcTeleport(Player p, NpcDefinition npc) {
    gameplay.teleportService().teleport(p, npcs.approach(p, npc), arrived -> {
      if (arrived) lang.send(p, "npc.teleported", npcVariables(npc));
    });
  }

  private Map<String, String> npcVariables(NpcDefinition npc) {
    return Map.of(
        "id", Integer.toString(npcs.number(npc.id())),
        "state", lang.text(npc.enabled() ? "npc.state-enabled" : "npc.state-disabled"));
  }

  private void npcUpdated(Player player, CompletableFuture<NpcDefinition> change) {
    change.whenComplete((saved, error) -> main.execute(() -> {
      if (!player.isOnline()) return;
      if (error != null) lang.error(player, error);
      else npcSummary(player, saved, "npc.info");
    }));
  }

  private void npcSummary(Player player, NpcDefinition npc, String title) {
    var variables = npcVariables(npc);
    player.sendMessage(lang.renderText(lang.text(title), variables, Map.of("name", lang.render(npc.nameKey()))));
    // where it stands and how much is set up: enough to tell NPCs apart without opening the editor
    var spawn = npc.spawn();
    var world = Bukkit.getWorld(spawn.world());
    var details = new HashMap<String, String>();
    details.put("type", npc.entityType());
    details.put("world", world == null ? "?" : world.getName());
    details.put("x", Integer.toString((int) Math.floor(spawn.x())));
    details.put("y", Integer.toString((int) Math.floor(spawn.y())));
    details.put("z", Integer.toString((int) Math.floor(spawn.z())));
    details.put("points", Integer.toString(npc.route() == null ? 0 : npc.route().points().size()));
    details.put("nodes", Integer.toString(npc.dialog() == null ? 0 : npc.dialog().nodes().size()));
    details.put("revision", Long.toString(npc.revision()));
    player.sendMessage(lang.renderText(lang.text("npc.info-details"), details, Map.of()));
    var buttons = net.kyori.adventure.text.Component.empty();
    String number = variables.get("id");
    if (player.hasPermission("loveessential.npc.edit")) {
      buttons = buttons.append(npcButton("npc.buttons.edit", "/npc edit " + number, false));
      buttons = buttons.append(npcButton("npc.buttons.rename", "/npc rename " + number + " ", true));
      buttons = buttons.append(npcButton("npc.buttons.skin", "/npc skin " + number, false));
    }
    if (player.hasPermission("loveessential.npc.path") && player.hasPermission("loveessential.npc.edit"))
      buttons = buttons.append(npcButton("npc.buttons.path", "/npc path wizard " + number, false));
    if (player.hasPermission("loveessential.npc.publish"))
      buttons = buttons.append(npcButton(npc.enabled() ? "npc.buttons.disable" : "npc.buttons.enable",
          "/npc " + (npc.enabled() ? "disable " : "enable ") + number, false));
    if (player.hasPermission("loveessential.npc.delete"))
      buttons = buttons.append(npcButton("npc.buttons.delete", "/npc delete " + number, false));
    // Rename works on the selection, so the summary offers selection when queried by explicit ID.
    buttons = buttons.append(npcButton(npcSelection.selected(player, npc.id()) ? "npc.buttons.deselect" : "npc.buttons.select",
        npcSelection.selected(player, npc.id()) ? "/npc deselect" : "/npc sel " + number, false));
    player.sendMessage(buttons);
  }

  private net.kyori.adventure.text.Component npcButton(String key, String command, boolean suggest) {
    return lang.render(key)
        .clickEvent(suggest
            ? net.kyori.adventure.text.event.ClickEvent.suggestCommand(command)
            : net.kyori.adventure.text.event.ClickEvent.runCommand(command))
        .hoverEvent(lang.render(key + "-hover"));
  }

  private void npcDeletePrompt(Player player, NpcDefinition npc, String token) {
    player.sendMessage(lang.renderText(lang.text("npc.confirm-delete-selected"), npcVariables(npc),
        Map.of("name", lang.render(npc.nameKey()))));
    player.sendMessage(npcButton("npc.buttons.confirm-delete", "/npc delete confirm " + token, false)
        .append(npcButton("npc.buttons.cancel-delete", "/npc delete cancel " + token, false)));
  }


  /**
   * {@code /npc import citizens [number|all]}: copies the NPCs of {@code plugins/Citizens/saves.yml}
   * into LoveEssential and points the config bindings of the other Love plugins at the new NPCs.
   */
  private void importCitizens(Player p, String[] args) {
    var provider = plugin.npcProvider();
    if (provider == null || !provider.bound()) throw new IllegalArgumentException("errors.access");
    var file = plugin.getDataFolder().toPath().toAbsolutePath().getParent().resolve("Citizens").resolve("saves.yml");
    String only = args.length > 2 && !args[2].equalsIgnoreCase("all") ? args[2] : null;
    plugin.async(
            () -> {
              if (!java.nio.file.Files.isRegularFile(file)) throw new IllegalArgumentException("npc.import-nofile");
              return dev.lovelace.loveessential.npc.CitizensImport.parse(
                  org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file.toFile()));
            })
        .whenComplete(
            (result, error) ->
                main.execute(
                    () -> {
                      if (error != null) {
                        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                        lang.send(p, cause instanceof IllegalArgumentException ? cause.getMessage() : "errors.input");
                        return;
                      }
                      try {
                        runCitizensImport(p, provider, result, only);
                      } catch (RuntimeException e) {
                        plugin.getLogger().log(java.util.logging.Level.WARNING, "Citizens import failed", e);
                        lang.send(p, "errors.input");
                      }
                    }));
  }

  private void runCitizensImport(
      Player p,
      dev.lovelace.loveessential.npc.LoveEssentialNpcProvider provider,
      dev.lovelace.loveessential.npc.CitizensImport.Result result,
      String only) {
    var known = new HashMap<Integer, String>();
    for (var handle : provider.all())
      handle.tag("citizens-id").ifPresent(id -> {
        try {
          known.put(Integer.parseInt(id), handle.key());
        } catch (NumberFormatException ignored) {
          // Not one of ours.
        }
      });
    var mapping = new LinkedHashMap<Integer, String>();
    int created = 0, existing = 0;
    var problems = new ArrayList<String>(result.skipped());
    var mini = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage();
    for (var e : result.entries()) {
      if (only != null && !only.equals(Integer.toString(e.id()))) continue;
      if (known.containsKey(e.id())) {
        mapping.put(e.id(), known.get(e.id()));
        existing++;
        continue;
      }
      var world = Bukkit.getWorld(e.world());
      if (world == null) {
        problems.add(e.id() + ": world " + e.world() + " is not loaded");
        continue;
      }
      org.bukkit.entity.EntityType type;
      try {
        type = org.bukkit.entity.EntityType.valueOf(e.type());
      } catch (IllegalArgumentException unknown) {
        problems.add(e.id() + ": unknown type " + e.type());
        continue;
      }
      var spec =
          dev.lovelace.lovecore.api.npc.NpcSpec.at(
                  mini.deserialize(dev.lovelace.loveessential.tab.TabSyntax.legacy(e.name())),
                  new org.bukkit.Location(world, e.x(), e.y(), e.z(), e.yaw(), e.pitch()))
              .withType(type)
              .withLookClose(e.lookClose())
              .withHologram(
                  e.hologram().stream()
                      .map(line -> mini.deserialize(dev.lovelace.loveessential.tab.TabSyntax.legacy(line)))
                      .toList())
              .withTags(Map.of("citizens-id", Integer.toString(e.id())));
      if (!e.skinValue().isBlank())
        spec = spec.withSkin(new dev.lovelace.lovecore.api.presence.SkinTexture(e.skinValue(), e.skinSignature()));
      else if (!e.skinName().isBlank()) spec = spec.withSkinName(e.skinName());
      mapping.put(e.id(), provider.create(spec).key());
      created++;
    }
    lang.send(
        p,
        "npc.import-done",
        Map.of(
            "created", Integer.toString(created),
            "existing", Integer.toString(existing),
            "skipped", Integer.toString(problems.size())));
    mapping.forEach(
        (old, key) -> lang.send(p, "npc.import-line", Map.of("old", Integer.toString(old), "new", key)));
    problems.forEach(problem -> lang.send(p, "npc.import-problem", Map.of("problem", problem)));
    if (mapping.isEmpty()) return;
    var table = new org.bukkit.configuration.file.YamlConfiguration();
    var tableFile = plugin.getDataFolder().toPath().resolve("citizens-import.yml").toFile();
    if (tableFile.isFile()) {
      try {
        table.load(tableFile);
      } catch (Exception unreadable) {
        // Start a fresh table; the old file is overwritten below.
      }
    }
    mapping.forEach((old, key) -> table.set(Integer.toString(old), key));
    try {
      table.save(tableFile);
    } catch (java.io.IOException failed) {
      plugin.getLogger().warning("Cannot write citizens-import.yml: " + failed.getMessage());
    }
    var changed = new TreeSet<String>();
    for (var target : dev.lovelace.loveessential.npc.CitizensRebind.TARGETS) {
      var other = Bukkit.getPluginManager().getPlugin(target.plugin());
      if (other == null || !other.isEnabled()) continue;
      Object current = other.getConfig().get(target.path());
      var replacement = dev.lovelace.loveessential.npc.CitizensRebind.replacement(current, mapping);
      if (replacement.isEmpty()) continue;
      other.getConfig().set(target.path(), replacement.get());
      other.saveConfig();
      changed.add(target.plugin());
      lang.send(
          p,
          "npc.import-rebound",
          Map.of("plugin", target.plugin(), "path", target.path(), "old", String.valueOf(current), "new", replacement.get()));
    }
    lang.send(p, "npc.import-manual", Map.of("reload", changed.isEmpty() ? "-" : String.join(", ", changed)));
  }

  /** {@code /lea reload}: failures are logged in full and named in the chat instead of "could not save". */
  private void reload(CommandSender sender) {
    plugin
        .reloadSettings()
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (error == null) {
                        lang.send(sender, "common.reloaded");
                        return;
                      }
                      plugin.getLogger().log(java.util.logging.Level.WARNING, "Reload failed; the previous settings stay active", error);
                      lang.error(sender, error);
                    }));
  }

  private void complete(CommandSender sender, CompletableFuture<?> future, String success, Map<String, String> vars) {
    future.whenComplete(
        (v, error) ->
            main.execute(
                () ->
                    lang.send(
                        sender,
                        error == null
                            ? success
                            : root(error) instanceof SqliteStore.Conflict
                                ? "errors.conflict"
                                : "errors.storage",
                        error == null ? vars : Map.of())));
  }

  private void complete(CommandSender sender, CompletableFuture<?> future, String success) {
    future.whenComplete(
        (v, error) ->
            main.execute(
                () ->
                    lang.send(
                        sender,
                        error == null
                            ? success
                            : root(error) instanceof SqliteStore.Conflict
                                ? "errors.conflict"
                                : "errors.storage")));
  }

  private static Throwable root(Throwable e) {
    while (e.getCause() != null) e = e.getCause();
    return e;
  }

  /**
   * {@code /display}: the menu, or {@code [own] <clan|suffix> <chat|tab|nametag> [on|off]}.
   * Changes the player's own signature for every viewer, including themselves.
   */
  /** {@code /achievements}: the menu for everybody; give, take, reset, reload and list for administrators. */
  private void achievements(Player p, String[] args) {
    plugin.requireAccess("achievements", p);
    boolean admin = p.hasPermission("loveessential.achievements.admin");
    String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
    if (!admin || sub.isEmpty() || !Set.of("give", "take", "reset", "reload", "list").contains(sub)) {
      if (!achievements.loaded(p.getUniqueId())) throw new IllegalArgumentException("errors.starting");
      menus.direct(p, () -> menus.achievementsMenu(p, args.length == 0 ? "all" : args[0], 0));
      return;
    }
    switch (sub) {
      case "reload" -> {
        achievements.reload();
        lang.send(p, "achievements.admin-reloaded", Map.of("count", "" + achievements.catalog().all().size()));
      }
      case "list" ->
          lang.send(p, "achievements.admin-list", Map.of("ids", String.join(", ", achievements.catalogIds().stream().sorted().toList())));
      default -> {
        if (args.length < 2) throw new IllegalArgumentException("achievements.admin-usage");
        var target = Bukkit.getPlayerExact(args[1]);
        if (target == null) throw new IllegalArgumentException("errors.not-found");
        var id = target.getUniqueId();
        if (!achievements.loaded(id)) throw new IllegalArgumentException("errors.starting");
        switch (sub) {
          case "reset" -> {
            achievements.reset(id);
            lang.send(p, "achievements.admin-reset", Map.of("player", target.getName()));
          }
          case "give", "take" -> {
            if (args.length < 3 || !achievements.catalog().contains(args[2]))
              throw new IllegalArgumentException("achievements.admin-unknown");
            boolean changed = sub.equals("give") ? achievements.unlock(id, args[2]) : achievements.revoke(id, args[2]);
            lang.send(
                p,
                changed ? "achievements.admin-done" : "achievements.admin-nothing",
                Map.of("player", target.getName(), "id", args[2]));
          }
          default -> {}
        }
      }
    }
  }

  private void display(Player p, String[] args) {
    if (!plugin.module("display") || !love.authenticated(p))
      throw new IllegalArgumentException("errors.permission");
    if (!displayPrefs.loaded(p.getUniqueId())) throw new IllegalArgumentException("errors.starting");
    if (args.length == 0) {
      menus.direct(p, () -> menus.displayMenu(p));
      return;
    }
    var choice = dev.lovelace.loveessential.module.DisplayPreferences.parse(args);
    boolean value =
        choice.value() != null
            ? choice.value()
            : !displayPrefs.shown(p.getUniqueId(), choice.surface(), choice.element(), choice.scope());
    displayPrefs.set(p.getUniqueId(), choice.surface(), choice.element(), choice.scope(), value);
    lang.send(p, value ? "display.changed-on" : "display.changed-off", displayVariables(choice));
  }

  private Map<String, String> displayVariables(dev.lovelace.loveessential.module.DisplayPreferences.Choice choice) {
    return Map.of(
        "scope", lang.text("display.scope-" + choice.scope().name().toLowerCase(Locale.ROOT)),
        "element", lang.text("display.element-" + choice.element().name().toLowerCase(Locale.ROOT)),
        "surface", lang.text("display.surface-" + choice.surface().name().toLowerCase(Locale.ROOT)));
  }

  private static Player player(CommandSender s) {
    if (!(s instanceof Player p)) throw new IllegalArgumentException("errors.player-only");
    return p;
  }

  /** {@code /lea ticket give [player] [amount]}: hands out traveler's tickets (administrators only). */
  private void ticket(CommandSender sender, String[] args) {
    admin(sender);
    if (args.length < 1 || !args[0].equalsIgnoreCase("give")) {
      lang.send(sender, "waystones.ticket-usage");
      return;
    }
    // Online players only: an offline lookup by name may block the main thread on a Mojang request.
    Player target =
        args.length > 1 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player self ? self : null;
    if (target == null) throw new IllegalArgumentException("errors.not-found");
    int amount = 1;
    if (args.length > 2) {
      try {
        amount = Integer.parseInt(args[2]);
      } catch (NumberFormatException bad) {
        throw new IllegalArgumentException("errors.input");
      }
      if (amount < 1 || amount > 64) throw new IllegalArgumentException("errors.input");
    }
    var tickets = gameplay.waystones().ticket();
    var item = tickets.create(amount);
    var leftover = target.getInventory().addItem(item);
    leftover.values().forEach(rest -> target.getWorld().dropItemNaturally(target.getLocation(), rest));
    lang.send(sender, "waystones.ticket-given", Map.of("player", target.getName(), "amount", "" + amount));
    if (sender != target) lang.send(target, "waystones.ticket-received");
  }

  private static void admin(CommandSender s) {
    if (!s.hasPermission("loveessential.admin"))
      throw new IllegalArgumentException("errors.permission");
  }

  private static void permission(Player p, String action) {
    if (!p.hasPermission("loveessential.npc." + action))
      throw new IllegalArgumentException("errors.permission");
  }

  private static String[] slice(String[] a, int from) {
    return Arrays.copyOfRange(a, Math.min(from, a.length), a.length);
  }

  private static String[] joinTail(String[] a, int from, int fixed) {
    var tail = slice(a, from);
    if (tail.length <= fixed) return tail;
    var out = Arrays.copyOf(tail, fixed + 1);
    out[fixed] = String.join(" ", Arrays.copyOfRange(tail, fixed, tail.length));
    return out;
  }

  @Override
  public List<String> onTabComplete(
      CommandSender sender, Command cmd, String alias, String[] args) {
    if (!plugin.ready()) return List.of();
    if (cmd.getName().equals("raminfo")) return sender.hasPermission("loveessential.raminfo") ? ramInfo.suggestions(args) : List.of();
    var candidates =
        cmd.getName().equals("worlds") && !(sender instanceof Player)
            ? args.length <= 1 ? List.of("enable", "disable", "portals", "status")
                : extensions.worlds.entry.suggestions(sender, args, extensions.worlds.names())
            : cmd.getName().equals("loveessential") && args.length > 1 && args[0].equalsIgnoreCase("worlds") && !(sender instanceof Player)
                ? args.length == 2 ? List.of("enable", "disable", "portals", "status")
                    : extensions.worlds.entry.suggestions(sender, slice(args, 1), extensions.worlds.names())
                : sender instanceof Player p && Extensions.COMMANDS.contains(cmd.getName())
            ? extensions.suggestions(p, cmd.getName(), args)
            : cmd.getName().equals("loveessential")
                    && args.length > 1
                    && sender instanceof Player p
                    && Extensions.COMMANDS.contains(
                        java.util.Objects.toString(CommandSuggestions.resolve(plugin, args[0]), ""))
                ? extensions.suggestions(
                    p, CommandSuggestions.resolve(plugin, args[0]), slice(args, 1))
                : sender instanceof Player p && Set.of("recipes", "starter").contains(cmd.getName())
                    ? contentMenus.suggestions(p, cmd.getName(), args)
                    : cmd.getName().equals("loveessential")
                            && args.length > 1
                            && sender instanceof Player p
                            && Set.of("recipes", "starter")
                                .contains(
                                    java.util.Objects.toString(
                                        CommandSuggestions.resolve(plugin, args[0]), ""))
                        ? contentMenus.suggestions(
                            p, CommandSuggestions.resolve(plugin, args[0]), slice(args, 1))
                        : new CommandSuggestions(plugin, npcs, gameplay, love, messages, profiles)
                            .revive(revive)
                            .carriage(carriage)
                            .complete(sender, cmd.getName(), args);
    String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
    return candidates.stream()
        .filter(v -> v.toLowerCase(Locale.ROOT).startsWith(prefix))
        .distinct()
        .sorted(String.CASE_INSENSITIVE_ORDER)
        .toList();
  }
}
