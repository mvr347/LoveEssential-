package dev.lovelace.loveessential.command;

import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.module.Gameplay;
import dev.lovelace.loveessential.npc.*;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public final class CommandSuggestions {
  private final LoveEssentialPlugin plugin;
  private final NpcService npcs;
  private final Gameplay gameplay;
  private final dev.lovelace.loveessential.module.PlayerProfiles profiles;
  private final LoveBridge love;
  private final dev.lovelace.loveessential.module.PrivateMessages messages;
  private static final Map<String, String> NPC_PERMISSIONS =
      Map.ofEntries(
          Map.entry("menu", "view"),
          Map.entry("help", "view"),
          Map.entry("wizard", "edit"),
          Map.entry("create", "create"),
          Map.entry("edit", "edit"),
          Map.entry("set", "edit"),
          Map.entry("here", "edit"),
          Map.entry("page", "edit"),
          Map.entry("save", "edit"),
          Map.entry("discard", "edit"),
          Map.entry("publish", "publish"),
          Map.entry("preview", "edit"),
          Map.entry("path", "path"),
          // 2026-12-14: route, hours, windows and traj were missing here, so their tab completion needed the admin permission.
          Map.entry("route", "path"),
          Map.entry("traj", "path"),
          Map.entry("hours", "publish"),
          Map.entry("windows", "publish"),
          Map.entry("dialog", "dialog"),
          Map.entry("clone", "create"),
          Map.entry("export", "export"),
          Map.entry("import", "import"),
          Map.entry("schedule", "edit"),
          Map.entry("skin", "edit"),
          Map.entry("list", "view"),
          Map.entry("near", "view"),
          Map.entry("new", "create"),
          Map.entry("tp", "teleport"),
          Map.entry("move", "edit"),
          Map.entry("place", "edit"),
          Map.entry("debug", "debug"),
          Map.entry("select", "view"),
          Map.entry("sel", "view"),
          Map.entry("info", "view"),
          Map.entry("deselect", "view"),
          Map.entry("unselect", "view"),
          Map.entry("rename", "edit"),
          Map.entry("delete", "delete"),
          Map.entry("enable", "publish"),
          Map.entry("disable", "publish"));
  private static final Map<String, String> ALIASES =
      Map.ofEntries(
          Map.entry("создать", "create"),
          Map.entry("выбрать", "select"),
          Map.entry("инфо", "info"),
          Map.entry("снять", "deselect"),
          Map.entry("сбросить", "deselect"),
          Map.entry("меню", "menu"),
          Map.entry("помощь", "help"),
          Map.entry("мастер", "wizard"),
          Map.entry("список", "list"),
          Map.entry("отладка", "debug"),
          Map.entry("удалить", "delete"),
          Map.entry("изменить", "edit"),
          Map.entry("настроить", "set"),
          Map.entry("путь", "path"),
          Map.entry("маршрут", "path"),
          Map.entry("траектория", "path"),
          Map.entry("часы", "publish"),
          Map.entry("окна", "publish"),
          Map.entry("диалог", "dialog"),
          Map.entry("расписание", "schedule"),
          Map.entry("скин", "skin"),
          Map.entry("копия", "clone"),
          Map.entry("экспорт", "export"),
          Map.entry("импорт", "import"),
          Map.entry("переименовать", "rename"),
          Map.entry("рядом", "near"),
          Map.entry("новый", "new"),
          Map.entry("тп", "tp"),
          Map.entry("переместить", "move"),
          Map.entry("места", "place"),
          Map.entry("точка", "place"),
          Map.entry("включить", "enable"),
          Map.entry("выключить", "disable"));

  public CommandSuggestions(
      LoveEssentialPlugin plugin,
      NpcService npcs,
      Gameplay gameplay,
      LoveBridge love,
      dev.lovelace.loveessential.module.PrivateMessages messages,
      dev.lovelace.loveessential.module.PlayerProfiles profiles) {
    this.plugin = plugin;
    this.npcs = npcs;
    this.gameplay = gameplay;
    this.love = love;
    this.messages = messages;
    this.profiles = profiles;
  }

  private dev.lovelace.loveessential.carriage.Carriage carriage;

  public CommandSuggestions carriage(dev.lovelace.loveessential.carriage.Carriage value) {
    this.carriage = value;
    return this;
  }

  private dev.lovelace.loveessential.module.Revive revive;

  public CommandSuggestions revive(dev.lovelace.loveessential.module.Revive revive) {
    this.revive = revive;
    return this;
  }

  public List<String> complete(CommandSender sender, String command, String[] args) {
    if (!plugin.ready()) return List.of();
    if (sender instanceof Player p && !love.authenticated(p)) return List.of();
    if (command.equals("loveessential")) {
      if (args.length <= 1) {
        var out = new ArrayList<>(List.of("help", "помощь"));
        if (NPC_PERMISSIONS.values().stream()
            .anyMatch(v -> sender.hasPermission("loveessential.npc." + v))) out.add("npc");
        if (sender.hasPermission("loveessential.admin"))
          out.addAll(
              List.of("menu", "меню", "module", "reload", "integrations", "backup", "tab", "таб"));
        if (sender.hasPermission(dev.lovelace.loveessential.module.Bypass.PERMISSION)) out.add("bypass");
        if (sender.hasPermission("loveessential.admin")) out.add("ticket");
        if (sender.hasPermission("loveessential.admin")) out.add("carriage");
        for (String name : plugin.getDescription().getCommands().keySet())
          if (!name.equals("loveessential")
              && !name.equals("npc")
              && (sender.hasPermission("loveessential.admin")
                  || Set.of(
                          "waystone",
                          "home",
                          "sethome",
                          "delhome",
                          "spawn",
                          "afk",
                          "skin",
                          "sit",
                          "lay",
                          "eject",
                          "ride",
                          "hat",
                          "traces",
                          "profile",
                          "nick",
                          "msg",
                          "reply",
                          "ignore",
                          "msgtoggle",
                          "scoreboard",
                          "calamity",
                          "report")
                      .contains(name)
                  || name.equals("invsee") && sender.hasPermission("loveessential.invsee")))
            out.add(name);
        return out;
      }
      String op = args[0].toLowerCase(Locale.ROOT);
      String routed = resolve(plugin, op);
      if (routed != null && !routed.equals("loveessential"))
        return complete(sender, routed, Arrays.copyOfRange(args, 1, args.length));
      if (!sender.hasPermission("loveessential.admin")) return List.of();
      if ((op.equals("carriage") || op.equals("возничий")) && carriage != null)
        return carriage.suggestions(sender, Arrays.copyOfRange(args, 1, args.length));
      if (op.equals("ticket") || op.equals("билет")) {
        if (args.length == 2) return List.of("give");
        if (args.length == 3) return players(sender);
        return List.of();
      }
      if (op.equals("module") || op.equals("модуль")) {
        if (args.length == 2) return List.copyOf(LoveEssentialPlugin.MODULES);
        if (args.length == 3 && LoveEssentialPlugin.MODULES.contains(args[1]))
          return List.of("enable", "disable", "info", "settings", "reload");
      }
      return List.of();
    }
    if (command.equals("nick")) {
      if (!plugin.module("nickname")) return List.of();
      int offset = 0;
      if (args.length > 0 && args[0].equalsIgnoreCase("player")) {
        if (!sender.hasPermission("loveessential.nick.others")) return List.of();
        if (args.length == 2) return players(sender);
        if (args.length > 2) offset = 2;
      }
      if (args.length <= offset + 1) {
        var out = new ArrayList<>(List.of("set", "reset"));
        out.add("color");
        out.add("gradient");
        if (offset == 0 && plugin.module("joinquit")) out.add("joinquit");
        if (offset == 0 && sender.hasPermission("loveessential.nick.others")) out.add("player");
        return out;
      }
      String op = args[offset].toLowerCase(Locale.ROOT);
      if (Set.of("color", "gradient").contains(op)) {
        var out = new ArrayList<String>();
        if (args.length == offset + 2) out.add("reset");
        if (op.equals("color") ? args.length == offset + 2 : args.length <= offset + 6) {
          out.addAll(net.kyori.adventure.text.format.NamedTextColor.NAMES.keys());
          out.addAll(List.of("#ff6699", "#ffcc66", "#55ffff"));
        }
        return out;
      }
      return List.of();
    }
    if (command.equals("npc")) {
      if (!plugin.module("npc")) return List.of();
      if (args.length <= 1) {
        var result = new TreeSet<String>();
        NPC_PERMISSIONS.entrySet().stream()
            .filter(e -> sender.hasPermission("loveessential.npc." + e.getValue()))
            .map(Map.Entry::getKey)
            .forEach(result::add);
        ALIASES.forEach((alias, canonical) -> {
          if (result.contains(canonical)) result.add(alias);
        });
        return List.copyOf(result);
      }
      String op = args[0].toLowerCase(Locale.ROOT);
      op = ALIASES.getOrDefault(op, op);
      if (!sender.hasPermission("loveessential.npc." + NPC_PERMISSIONS.getOrDefault(op, "admin")))
        return List.of();
      if (args.length == 2
          && Set.of(
                  "edit",
                  "info",
                  "sel",
                  "select",
                  "debug",
                  "delete",
                  "enable",
                  "disable",
                  "clone",
                  "export",
                  "schedule",
                  "skin",
                  "tp",
                  "move")
              .contains(op)) {
        var result = new ArrayList<>(ids());
        if (op.equals("delete")) result.addAll(List.of("confirm", "cancel"));
        return result;
      }
      if (op.equals("set")) {
        if (args.length == 2) return NpcOptions.fields();
        if (args.length == 3) {
          if (args[1].equals("follow-player") || args[1].equals("skin")) return players(sender);
          return NpcOptions.choices(args[1], plugin.getConfig());
        }
      }
      if (op.equals("delete") && args.length == 3 && npcs.get(npcs.resolve(args[1])).isPresent())
        return List.of("confirm");
      if (op.equals("page") && args.length == 2) return List.of("1", "2", "3", "4", "5", "6", "7");
      if (op.equals("list") && args.length == 2) return List.of("all", "on", "off", "near", "world");
      if (op.equals("list") && args.length == 3 && args[1].equalsIgnoreCase("near")) return List.of("16", "32", "64", "128");
      if (op.equals("list") && args.length == 3 && args[1].equalsIgnoreCase("world"))
        return Bukkit.getWorlds().stream().map(org.bukkit.World::getName).toList();
      if (op.equals("new")) {
        String previous = args.length >= 2 ? args[args.length - 2].toLowerCase(Locale.ROOT) : "";
        if (previous.equals("--type") || previous.equals("--тип"))
          return plugin.getConfig().getStringList("npc.allowed-types");
        if (previous.equals("--skin") || previous.equals("--скин")) return players(sender);
        return List.of("--skin", "--type");
      }
      if (op.equals("near") && args.length == 2) return List.of("16", "32", "64", "128");
      if (op.equals("rename") && args.length == 2) return ids();
      if (op.equals("import") && args.length == 2) {
        var result = new ArrayList<String>(List.of("citizens"));
        var exports = plugin.getDataFolder().toPath().resolve("exports");
        try (var files = java.nio.file.Files.list(exports)) {
          files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".json"))
              .map(n -> n.substring(0, n.length() - 5)).sorted().forEach(result::add);
        } catch (java.io.IOException | RuntimeException noExports) {
          // no exports yet: only the citizens importer is offered
        }
        return result;
      }
      if (op.equals("hours") || op.equals("часы")) {
        if (args.length == 2) return List.of("off", "6", "12", "18", "0");
        if (args.length == 3) return List.of("6", "12", "18", "24");
      }
      if (op.equals("windows") || op.equals("окна")) {
        if (args.length == 2) return List.of("off", "6-12", "6-12,18-22", "18-6");
      }
      if (op.equals("traj") || op.equals("траектория")) {
        if (args.length == 2) return List.of("list", "create", "delete", "pick", "main");
        if (args.length == 3 && args[1].equals("pick")) return List.of("sequential", "random");
        if (args.length == 3 && !List.of("list", "create", "delete").contains(args[1]))
          return List.of("add", "list", "remove", "clear", "undo", "mode", "pose", "wait");
        if (args.length >= 4 && args[2].equals("mode")) return List.of("ONCE", "LOOP", "PING_PONG", "RANDOM", "HOP");
        if (args.length >= 4 && args[2].equals("add")) return List.of("SIT", "LIE", "AUTO", "STAND", "20", "100");
        if (args.length == 5 && args[2].equals("pose")) return List.of("SIT", "LIE", "AUTO", "STAND", "none");
      }
      if (op.equals("route") || op.equals("маршрут")) {
        if (args.length == 2) return List.of("add", "list", "remove", "keep", "undo", "clear", "mode", "test");
        if (args.length == 3 && args[1].equals("mode")) return List.of("ONCE", "LOOP", "PING_PONG", "RANDOM", "HOP");
        if (args.length == 3 && args[1].equals("remove")) return List.of("all", "1", "1-5", "5-");
      }
      if (op.equals("path")) {
        if (args.length == 2)
          return List.of(
              "wizard", "add", "list", "point", "mode", "remove", "clear", "keep", "move", "undo", "redo", "record", "tool",
              "show", "test", "pause", "resume", "step");
        if (args.length == 3 && args[1].equals("remove")) return List.of("all", "1", "1-5", "5-");
        if (args.length == 3 && args[1].equals("wizard")) return ids();
        if (args.length == 3 && args[1].equals("mode"))
          return List.of("ONCE", "LOOP", "PING_PONG", "RANDOM", "HOP");
        if (args.length == 4 && args[1].equals("point"))
          return List.of("wait", "speed", "radius", "position", "condition", "actions");
      }
      if (op.equals("dialog")) {
        if (args.length == 2)
          return List.of(
              "wizard", "node", "answer", "start", "remove", "answer-condition", "answer-actions");
        if (args.length == 3 && args[1].equals("wizard")) return ids();
      }
      return List.of();
    }
    if (dev.lovelace.loveessential.module.Comfort.TARGETED.contains(command)
        && sender.hasPermission("loveessential." + command)) {
      boolean others = sender.hasPermission("loveessential." + command + ".others");
      switch (command) {
        case "gamemode" -> {
          if (args.length == 1) return List.of("survival", "creative", "adventure", "spectator");
          return args.length == 2 && others ? players(sender) : List.of();
        }
        case "speed" -> {
          if (args.length == 1) return List.of("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
          return args.length == 2 && others ? players(sender) : List.of();
        }
        case "god" -> {
          if (args.length == 1) {
            var out = new ArrayList<>(List.of("on", "off"));
            if (others) out.addAll(players(sender));
            return out;
          }
          return args.length == 2 && others ? players(sender) : List.of();
        }
        default -> {
          return args.length == 1 && others ? players(sender) : List.of();
        }
      }
    }
    if (!(sender instanceof Player p)) return List.of();
    if (command.equals("profile")) {
      if (!plugin.module("profile")) return List.of();
      var names =
          Bukkit.getOnlinePlayers().stream()
              .filter(target -> profiles.canView(p, target))
              .map(Player::getName)
              .toList();
      if (args.length == 1) {
        var out = new ArrayList<>(names);
        out.addAll(
            List.of(
                "view",
                "list",
                "settings",
                "stats",
                "statistics",
                "activity",
                "privacy",
                "hide",
                "show",
                "toggle"));
        return out;
      }
      if (args.length == 2)
        return switch (args[0].toLowerCase(Locale.ROOT)) {
          case "view" -> names;
          case "activity" -> List.of("show", "hide", "toggle");
          case "privacy" -> List.of("public", "private");
          default -> List.of();
        };
      return List.of();
    }
    if (Set.of("msg", "ignore", "invsee").contains(command)) {
      String module = command.equals("invsee") ? "inventory" : "messages";
      String permission = command.equals("invsee") ? "invsee" : module;
      if (!plugin.allows(module, p)
          || command.equals("invsee") && !p.hasPermission("loveessential." + permission))
        return List.of();
      if (command.equals("invsee") && args.length == 2)
        return p.hasPermission("loveessential.invsee.edit")
            ? List.of("view", "edit")
            : List.of("view");
      if (args.length == 1) {
        var out = new ArrayList<>(players(sender));
        if (command.equals("ignore")) out.addAll(messages.ignoredNames(p));
        return out;
      }
    }
    if (command.equals("ride") && args.length == 1 && plugin.module("sitride")) {
      var options = new ArrayList<>(players(sender));
      options.addAll(List.of("eject", "сбросить"));
      return options;
    }
    if (command.equals("revive") && plugin.module("revive")) {
      if (args.length == 1)
        return List.of("suicide", "revive", "down", "kill").stream()
            .filter(sub -> sub.equals("suicide") || sender.hasPermission("loveessential.revive.command." + sub))
            .toList();
      if (args.length == 2 && Set.of("revive", "kill").contains(args[0].toLowerCase(Locale.ROOT)))
        return revive == null ? List.of() : revive.downedNames();
      if (args.length == 2 && args[0].equalsIgnoreCase("down")) return players(sender);
      return List.of();
    }
    if (command.equals("traces") && args.length == 1 && plugin.module("traces"))
      return List.of("on", "off");
    if (command.equals("skin") && args.length == 1 && plugin.module("skin")) {
      var skins = new ArrayList<>(players(sender));
      skins.add("reset");
      return skins;
    }
    if (Set.of("spawn", "setspawn").contains(command) && args.length == 1 && plugin.module("spawn"))
      return gameplay.names(p, "spawn");
    if (command.equals("waystone")) return gameplay.waystones().suggestions(p, args);
    if (command.equals("portal")) return gameplay.portals().suggestions(p, args);
    if (Set.of("hologram", "portal").contains(command)
        && sender.hasPermission("loveessential.admin")
        && plugin.module(command)) {
      if (args.length == 1)
        return command.equals("hologram")
            ? List.of("create", "edit", "info", "addline", "move", "delete")
            : List.of("pos1", "create", "destination", "delete");
      if (args.length == 2 && !Set.of("create", "pos1").contains(args[0]))
        return gameplay.names(p, command);
    }
    return List.of();
  }

  public static String resolve(LoveEssentialPlugin plugin, String input) {
    for (var e : plugin.getDescription().getCommands().entrySet()) {
      if (e.getKey().equalsIgnoreCase(input)) return e.getKey();
      Object aliases = e.getValue().get("aliases");
      if (aliases instanceof List<?> list
          && list.stream().anyMatch(a -> a.toString().equalsIgnoreCase(input))) return e.getKey();
      if (aliases instanceof String s && s.equalsIgnoreCase(input)) return e.getKey();
    }
    return null;
  }

  private List<String> ids() {
    return npcs.all().stream().mapToInt(n -> npcs.number(n.id())).filter(id -> id > 0)
        .sorted().mapToObj(Integer::toString).toList();
  }

  private List<String> players(CommandSender sender) {
    return Bukkit.getOnlinePlayers().stream()
        .filter(p -> !(sender instanceof Player viewer) || viewer.canSee(p))
        .filter(love::authenticated)
        .map(Player::getName)
        .toList();
  }
}
