package dev.lovelace.loveessential.gui;

import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.NpcDefinition;
import dev.lovelace.loveessential.api.Position;
import dev.lovelace.loveessential.config.ModuleConfigs;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.module.Gameplay;
import dev.lovelace.loveessential.npc.NpcService;
import dev.lovelace.loveessential.wizard.NpcWizard;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import dev.lovelace.loveessential.module.PersonalizationSections;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;

/** Native inventory controls; all mutations still pass through permission and service checks. */
public final class ControlMenus implements Listener, AutoCloseable {
  private dev.lovelace.loveessential.dialog.NativeDialogs nativeUi;

  public void nativeDialogs(dev.lovelace.loveessential.dialog.NativeDialogs ui) {
    nativeUi = ui;
  }

  private final LoveEssentialPlugin plugin;
  private final MainThread main;
  private final Lang lang;
  private final LoveBridge love;
  private final NpcService npcs;
  private final NpcWizard wizard;
  private final Gameplay gameplay;
  private final dev.lovelace.loveessential.module.Nicknames nicknames;
  private final Map<UUID, Prompt> prompts = new ConcurrentHashMap<>();
  private final Map<UUID, String> roots = new HashMap<>();
  private final Set<UUID> direct = new HashSet<>(), dispatching = new HashSet<>();

  public void cancelInput(Player p) {
    var cancelled = prompts.remove(p.getUniqueId());
    if (cancelled != null) ChatPrompt.release(p.getUniqueId(), cancelled.token);
  }

  public void direct(Player p, Runnable open) {
    if (!dispatching.contains(p.getUniqueId())) direct.add(p.getUniqueId());
    try {
      open.run();
    } finally {
      direct.remove(p.getUniqueId());
    }
  }

  private record Prompt(
      long expires,
      Predicate<Player> allowed,
      Consumer<String> input,
      Runnable back,
      String token,
      Component context,
      String instructionKey,
      String example,
      String current) {}

  private static final class Menu implements dev.lovelace.loveessential.gui.GuiLayout {
    Inventory inventory;
    String menuId = "gui.menu";

    public String guiId() {
      return menuId;
    }

    public Map<Integer, ?> guiActions() {
      return actions;
    }

    public void guiPut(int slot, Runnable action) {
      actions.put(slot, click -> action.run());
    }

    final Map<Integer, Consumer<ClickType>> actions = new HashMap<>();
    final Predicate<Player> allowed;
    boolean root;
    /** Back for a menu with no parent (see {@link GuiLayout#guiBack()}). */
    Runnable back;

    public Runnable guiBack() {
      return back;
    }

    Map<String, String> variables = Map.of();
    Runnable reopen;
    Object route;

    public Object guiRoute() {
      return route == null ? dev.lovelace.loveessential.gui.GuiLayout.super.guiRoute() : route;
    }

    public Map<String, String> guiVariables() {
      return variables;
    }

    public Runnable guiReopen() {
      return reopen;
    }

    public boolean guiAllowed(Player player) {
      return allowed.test(player);
    }

    Menu(Predicate<Player> allowed) {
      this.allowed = allowed;
    }

    public Inventory getInventory() {
      return inventory;
    }

    public void guiInventory(Inventory value) {
      inventory = value;
    }
  }

  public ControlMenus(
      LoveEssentialPlugin plugin,
      MainThread main,
      Lang lang,
      LoveBridge love,
      NpcService npcs,
      NpcWizard wizard,
      Gameplay gameplay,
      dev.lovelace.loveessential.module.Nicknames nicknames) {
    this.plugin = plugin;
    this.main = main;
    this.lang = lang;
    this.love = love;
    this.npcs = npcs;
    this.wizard = wizard;
    this.gameplay = gameplay;
    this.nicknames = nicknames;
    Bukkit.getPluginManager().registerEvents(this, plugin);
  }

  private boolean admin(Player p) {
    return p.hasPermission("loveessential.admin");
  }

  private boolean npcView(Player p) {
    return plugin.module("npc")
        && (p.hasPermission("loveessential.npc.view")
            || p.hasPermission("loveessential.npc.create"));
  }

  private Menu menu(Player p, String title, Map<String, String> vars, Predicate<Player> allowed) {
    if (!plugin.ready() || !love.authenticated(p) || !allowed.test(p))
      throw new IllegalArgumentException("errors.permission");
    var cancelled = prompts.remove(p.getUniqueId());
    if (cancelled != null) ChatPrompt.release(p.getUniqueId(), cancelled.token);
    wizard.cancelInput(p);
    var m = new Menu(allowed);
    String route = title + new TreeMap<>(vars);
    if (direct.remove(p.getUniqueId())) roots.put(p.getUniqueId(), route);
    m.root = route.equals(roots.get(p.getUniqueId()));
    m.menuId = title;
    m.variables = vars;
    m.inventory = Bukkit.createInventory(m, 54, MenuStyle.title(lang, title, vars));
    MenuStyle.frame(m.inventory);
    m.inventory.setItem(
        0,
        MenuStyle.head(
            "d0d5a4eba140cbb34d45e40d62dd3f7e6584b2ab0b4155a0bcc603d5d750f793",
            lang.render(title, vars),
            List.of()));
    return m;
  }

  private void put(
      Menu m, int slot, Material icon, String title, String action, Consumer<ClickType> click) {
    m.inventory.setItem(slot, MenuStyle.button(lang, icon, title, "gui.separator", action));
    m.actions.put(slot, click);
  }

  private void entry(
      Menu m,
      int slot,
      Material icon,
      Component title,
      List<Component> lore,
      Consumer<ClickType> click) {
    m.inventory.setItem(slot, MenuStyle.item(icon, title, lore));
    m.actions.put(slot, click);
  }

  /** Tile whose lore comes from a language list: subtitle, sections, separator and click line. */
  private void tile(
      Menu m,
      int slot,
      Material icon,
      String nameKey,
      String loreKey,
      Map<String, String> vars,
      Consumer<ClickType> click) {
    tile(m, slot, icon, nameKey, loreKey, vars, Map.of(), click);
  }

  private void tile(
      Menu m,
      int slot,
      Material icon,
      String nameKey,
      String loreKey,
      Map<String, String> vars,
      Map<String, Component> parts,
      Consumer<ClickType> click) {
    entry(
        m,
        slot,
        icon,
        lang.renderText(lang.text(nameKey), vars, parts),
        lang.lines(loreKey).stream().map(text -> lang.renderText(text, vars, parts)).toList(),
        click);
  }

  // Textures chosen by the owner (2026-11-08) for the /display menu: "show all" and tile toggles.
  private static final String DISPLAY_ALL_OFF =
      "6e946ac468fa3eb801f5ded64e3cf6a92e32553f4ff70f984c2c7f0145649c15";
  private static final String DISPLAY_ALL_ON =
      "e861292e00a36de13f42cd99ede68b19ff584ea862b0c433c8043005940ab78f";
  private static final String DISPLAY_TOGGLE_OFF =
      "cef119f08851a72a5f10fbc3247d95e1c006360d2b4f412b23ce054092756b0c";
  private static final String DISPLAY_TOGGLE_ON =
      "9b5871c72987266e15f1be49b1ec334ef6b618e9653fb78e918abd39563dbb93";

  // Owner textures (2026-11-12): a join/quit message that is not available to the player.
  private static final String JOINQUIT_UNAVAILABLE =
      "93a5c336794f33e551bb9677c1120a51d3c0131f005890ceb0208d0a699a993d";
  // Owner textures (2026-11-12) for the join/quit message tiles and for the section button.
  private static final String JOINQUIT_SELECTED =
      "80c916180e312bf793e60f1818e1e1d436a2d59d3ad7fc3e7a5d44b42b897864";
  private static final String JOINQUIT_AVAILABLE =
      "3c80b82c0a806ff894d82f286f3a9ccc4386956af5c321eea57799a5f536b8f";
  private static final String JOINQUIT_BUTTON =
      "e47ae209e8a52591cc20ac0c9ec6a5cb3dc04f238ac2d743b1d54f11e9c5c85";
  // Heads shared by the nickname menu and the header of the join/quit menu.
  private static final String NICK_LABEL_TEXTURE =
      "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNTA3Y2FhMWM5ZjNiNzEzZTc0ZjFhYmQ5YjkxMDc5MTBkYWFiYThiNTNkOWQxMDM3NmIyZDgyN2Y1NDNiZWUzOSJ9fX0=";
  private static final String NICK_SUFFIXES_TEXTURE =
      "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvOWFlODVmNzRmOGUyYzA1NGI3ODFhMjlmYTliMjU5MzRiYTYzYmI3OWYxZGU4YTk1YjQzNmQ5YmZkY2FmNGNkIn19fQ==";

  /** The join/quit menu's filter/sort choice and its return command, per player. */
  private final Map<UUID, dev.lovelace.loveessential.module.JoinQuitView.Filter> joinQuitFilter =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final Map<UUID, dev.lovelace.loveessential.module.JoinQuitView.Sort> joinQuitSort =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final Map<UUID, dev.lovelace.loveessential.module.DisplayView.Filter> displayFilter =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final Map<UUID, dev.lovelace.loveessential.module.DisplayView.Sort> displaySort =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final Map<UUID, dev.lovelace.loveessential.module.AchievementSort.Sort> achievementSort =
      new java.util.concurrent.ConcurrentHashMap<>();

  // LoveClans sort head, the same as the sort buttons of the clan lists.
  private static final String SORT_TEXTURE =
      "f57c7e96a802c27080c7f8053814368ea94df864459120e5155718b503c3ed7";

  private final Map<UUID, String> joinQuitBack = new java.util.concurrent.ConcurrentHashMap<>();

  /** Swaps the icon of an already placed tile for a textured head, keeping its name and lore. */
  private void retexture(Menu m, int slot, String texture) {
    var old = m.inventory.getItem(slot);
    if (old == null || !old.hasItemMeta()) return;
    var meta = old.getItemMeta();
    m.inventory.setItem(
        slot,
        MenuStyle.head(
            texture,
            meta.displayName(),
            meta.lore() == null ? List.of() : meta.lore()));
  }

  /** Components for {@code gui.toggle-lore}: the state now and the state after the click. */
  private Map<String, Component> toggleParts(boolean now, Map<String, Component> extra) {
    var parts = new HashMap<>(extra);
    parts.put("now", lang.render(now ? "gui.state-on" : "gui.state-off"));
    parts.put("next", lang.render(now ? "gui.state-off" : "gui.state-on"));
    return parts;
  }

  private void navigation(Menu m, Player p, int page, int total, IntConsumer pages, Runnable back) {
    navigation(m, p, page, total, MenuStyle.CONTENT.length, pages, back);
  }

  private void navigation(
      Menu m, Player p, int page, int total, int capacity, IntConsumer pages, Runnable back) {
    if (!m.root) put(m, 51, Material.ARROW, "common.back", "gui.click.open", c -> back.run());
    if (page > 0)
      put(m, 36, Material.ARROW, "gui.previous", "gui.click.open", c -> pages.accept(page - 1));
    if ((page + 1) * capacity < total)
      put(m, 44, Material.ARROW, "common.next", "gui.click.open", c -> pages.accept(page + 1));
    var badge = m.inventory.getItem(0);
    var badgeMeta = badge.getItemMeta();
    badgeMeta.lore(
        List.of(
            lang.render(
                    "gui.page",
                    Map.of(
                        "page",
                        "" + (page + 1),
                        "pages",
                        "" + Math.max(1, (total + capacity - 1) / capacity)))
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false)));
    badge.setItemMeta(badgeMeta);
    put(m, 52, Material.BARRIER, "gui.close", "gui.click.close", c -> p.closeInventory());
  }

  private void command(Player p, String command) {
    p.closeInventory();
    dispatching.add(p.getUniqueId());
    try {
      Bukkit.dispatchCommand(
          p,
          "loveessential:loveessential "
              // "lea" replaced "le" as the alias (2026-12-08); menu commands saved by admins with the old alias still work.
              + (command.startsWith("lea ")
                  ? command.substring(4)
                  : command.startsWith("le ") ? command.substring(3) : command));
    } finally {
      dispatching.remove(p.getUniqueId());
    }
  }

  public void home(Player p) {
    modules(p);
  }

  private dev.lovelace.loveessential.module.DisplayPreferences displayPrefs;

  public void display(dev.lovelace.loveessential.module.DisplayPreferences prefs) {
    this.displayPrefs = prefs;
  }

  /**
   * Six owner choices: clan and suffix in chat, TAB and nametags, for every viewer.
   */
  public void displayMenu(Player p) {
    // Whoever opens this menu (the command or a section switch): preferences still loading read as "all shown" and
    // clicks would not be saved, so the menu waits until they are loaded.
    if (!displayPrefs.loaded(p.getUniqueId())) throw new IllegalArgumentException("errors.starting");
    var m = menu(p, "display.gui-title", Map.of(), player -> plugin.module("display"));
    m.root = true;
    var id = p.getUniqueId();
    var scope = dev.lovelace.lovecore.api.display.DisplayPrefs.Scope.OWN;
    tile(
        m,
        50,
        Material.LIME_DYE,
        "display.all-on",
        "display.all-on-lore",
        Map.of(),
        Map.of(),
        c -> {
          displayPrefs.setAll(id, true);
          displayMenu(p);
        });
    long visible = Arrays.stream(dev.lovelace.lovecore.api.display.DisplayPrefs.Element.values())
        .flatMap(element -> Arrays.stream(dev.lovelace.lovecore.api.display.DisplayPrefs.Surface.values())
            .map(surface -> displayPrefs.shown(id, surface, element, scope)))
        .filter(Boolean::booleanValue).count();
    retexture(m, 50, visible == 6 ? DISPLAY_ALL_ON : DISPLAY_ALL_OFF);
    m.inventory.setItem(0, dev.lovelace.loveessential.module.PlayerProfiles.head(p,
        lang.renderText(lang.text("display.head"), Map.of("name", p.getName())),
        lang.lines("display.head-lore").stream()
            .map(line -> lang.renderText(line, Map.of("visible", String.valueOf(visible), "suffix", currentSuffix(p))))
            .toList()));
    var elements = dev.lovelace.lovecore.api.display.DisplayPrefs.Element.values();
    var surfaces = Arrays.asList(dev.lovelace.lovecore.api.display.DisplayPrefs.Surface.values());
    var filter =
        displayFilter.getOrDefault(id, dev.lovelace.loveessential.module.DisplayView.Filter.ALL);
    var sort =
        displaySort.getOrDefault(id, dev.lovelace.loveessential.module.DisplayView.Sort.ELEMENT);
    // Every (element, surface) pair, then the player's filter and sort; a fixed grid keeps the tiles in place.
    var pairs = new ArrayList<int[]>();
    for (int e = 0; e < elements.length; e++)
      for (int sf = 0; sf < surfaces.size(); sf++) pairs.add(new int[] {e, sf});
    var shownPairs =
        dev.lovelace.loveessential.module.DisplayView.apply(
            filter,
            sort,
            pairs,
            pair -> displayPrefs.shown(id, surfaces.get(pair[1]), elements[pair[0]], scope),
            pair -> pair[0],
            pair -> pair[1]);
    for (int index = 0; index < shownPairs.size() && index < MenuStyle.CONTENT.length; index++) {
      var element = elements[shownPairs.get(index)[0]];
      var surface = surfaces.get(shownPairs.get(index)[1]);
      int slot = MenuStyle.CONTENT[index];
      var vars =
          Map.of(
              "element", lang.text("display.element-" + element.name().toLowerCase(Locale.ROOT)),
              "surface", lang.text("display.surface-" + surface.name().toLowerCase(Locale.ROOT)),
              // Texts saved by the previous version still read <scope>; keep it filled.
              "scope", lang.text("display.scope-own"));
      boolean shown = displayPrefs.shown(id, surface, element, scope);
      tile(
          m,
          slot,
          shown ? Material.LIME_DYE : Material.RED_DYE,
          shown ? "display.tile-on" : "display.tile-off",
          "display.tile-lore",
          vars,
          toggleParts(shown, Map.of()),
          c -> {
            displayPrefs.set(id, surface, element, scope, !shown);
            displayMenu(p);
          });
      retexture(m, slot, shown ? DISPLAY_TOGGLE_ON : DISPLAY_TOGGLE_OFF);
    }
    personalizationHeader(m, p, PersonalizationSections.Section.DISPLAY);
    var filters = dev.lovelace.loveessential.module.DisplayView.Filter.values();
    cycleButton(
        m,
        PersonalizationSections.FILTER_SLOT,
        plugin.getConfig().getString("profile.gui.textures.profile-menu.filter", ""),
        "display",
        "filter",
        Arrays.stream(filters).map(f -> Map.of("name", f.id())).toList(),
        filter.ordinal(),
        next -> {
          displayFilter.put(id, filters[next]);
          displayMenu(p);
        });
    var sorts = dev.lovelace.loveessential.module.DisplayView.Sort.values();
    cycleButton(
        m,
        PersonalizationSections.SORT_SLOT,
        SORT_TEXTURE,
        "display",
        "sort",
        Arrays.stream(sorts).map(s2 -> Map.of("name", s2.id())).toList(),
        sort.ordinal(),
        next -> {
          displaySort.put(id, sorts[next]);
          displayMenu(p);
        });
    m.back = () -> profileBack(p);
    put(m, 52, Material.BARRIER, "gui.close", "gui.click.close", c -> p.closeInventory());
    MenuStyle.open(p, m.inventory);
  }

  private dev.lovelace.loveessential.module.JoinQuitStyles joinQuit;

  public void joinQuit(dev.lovelace.loveessential.module.JoinQuitStyles styles) {
    this.joinQuit = styles;
  }

  private static String plain(Component component) {
    return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
        .serialize(component);
  }

  /** Back of the join/quit menu: the opener's command when another plugin opened it, else the profile. */
  private void joinQuitBackAction(Player p) {
    String back = joinQuitBack.getOrDefault(p.getUniqueId(), "");
    if (back.isBlank()) profileBack(p);
    else {
      // Opened by another plugin: going back completes the way, this menu must not stay as a parent.
      MenuStyle.forget(p);
      Bukkit.dispatchCommand(p, back);
    }
  }

  /** Opens the join/quit menu as a child of another plugin's menu; Back runs {@code back} (blank = nickname menu). */
  public void joinQuitMenu(Player p, String back) {
    if (back == null || back.isBlank()) joinQuitBack.remove(p.getUniqueId());
    else joinQuitBack.put(p.getUniqueId(), back);
    joinQuitMenu(p, 0);
  }

  /** The player's choice of join and quit message from the administrator's catalogue (a child of the nickname menu). */
  public void joinQuitMenu(Player p, int page) {
    var m = menu(p, "joinquit.gui-title", Map.of(), player -> plugin.module("joinquit"));
    // Back must exist however the menu was reached and however often it is redrawn (a filter or quiet-mode click
    // opens it again): opened by a command (from the marks menu) it has no parent route, and without m.back the
    // standard layout draws no Back button at all.
    m.back = () -> joinQuitBackAction(p);
    var filter =
        joinQuitFilter.getOrDefault(
            p.getUniqueId(), dev.lovelace.loveessential.module.JoinQuitView.Filter.ALL);
    var sort =
        joinQuitSort.getOrDefault(
            p.getUniqueId(), dev.lovelace.loveessential.module.JoinQuitView.Sort.CATALOG);
    var catalog =
        dev.lovelace.loveessential.module.JoinQuitView.apply(
            filter,
            sort,
            joinQuit.catalog(),
            style -> joinQuit.allowed(p, style),
            style -> style.name());
    var current = joinQuit.chosen(p);
    int capacity = MenuStyle.CONTENT.length;
    int pages = Math.max(1, (catalog.size() + capacity - 1) / capacity);
    int shown = Math.max(0, Math.min(page, pages - 1));
    int from = shown * capacity;
    int to = Math.min(catalog.size(), from + capacity);
    m.inventory.setItem(
        0,
        dev.lovelace.loveessential.module.PlayerProfiles.head(
            p,
            lang.renderText(lang.text("joinquit.head"), Map.of("name", p.getName())),
            lang.lines("joinquit.head-lore").stream()
                .map(l -> lang.renderText(l, Map.of("current", current.name())))
                .toList()));
    for (int i = from; i < to; i++) {
      var style = catalog.get(i);
      // A fixed grid: the tiles do not move when a filter leaves fewer of them.
      int slot = MenuStyle.CONTENT[i - from];
      boolean selected = style.id().equals(current.id());
      boolean open = joinQuit.allowed(p, style);
      var parts = new HashMap<String, Component>();
      parts.put(
          "join", lang.renderText(style.join(), Map.of("player", p.getName())));
      parts.put(
          "quit", lang.renderText(style.quit(), Map.of("player", p.getName())));
      String lockedBy = joinQuit.achievementName(style);
      parts.put(
          "status",
          selected
              ? lang.render("joinquit.status-selected")
              : open
                  ? lang.render("joinquit.status-open")
                  : lockedBy.isBlank()
                      ? lang.render("joinquit.status-locked")
                      : lang.renderText(lang.text("joinquit.status-achievement"), Map.of("achievement", lockedBy)));
      String nameKey = selected ? "joinquit.tile-selected" : open ? "joinquit.tile" : "joinquit.tile-locked";
      tile(
          m,
          slot,
          style.icon(),
          nameKey,
          selected ? "joinquit.tile-selected-lore" : open ? "joinquit.tile-lore" : "joinquit.tile-locked-lore",
          Map.of("name", style.name()),
          parts,
          click -> {
            if (selected || !open) return;
            joinQuit
                .choose(p, style.id())
                .whenComplete(
                    (done, error) ->
                        main.execute(
                            () -> {
                              if (!p.isOnline()) return;
                              if (error == null) joinQuitMenu(p, shown);
                            }));
          });
      // The owner's heads by state (2026-11-12): chosen, free to choose, unavailable.
      retexture(m, slot, selected ? JOINQUIT_SELECTED : open ? JOINQUIT_AVAILABLE : JOINQUIT_UNAVAILABLE);
    }
    joinQuitHeader(m, p, filter, sort);
    // Administrators only: enter and leave without a message. An extra footer button (gui_gen): code slot 50 is the
    // one in front of Back once standard() has placed the footer, like "reset colour" in the nickname menu.
    if (p.hasPermission(dev.lovelace.loveessential.module.JoinQuitStyles.SILENT_PERMISSION)) {
      boolean quiet = joinQuit.silent(p);
      int slot = 50;
      m.inventory.setItem(
          slot,
          MenuStyle.head(
              quiet ? DISPLAY_TOGGLE_ON : DISPLAY_TOGGLE_OFF,
              lang.render(quiet ? "joinquit.silent-on" : "joinquit.silent-off"),
              lang.lines("joinquit.silent-lore").stream()
                  .map(l -> lang.renderText(l, Map.of()))
                  .toList()));
      m.actions.put(
          slot,
          click ->
              joinQuit
                  .setSilent(p, !quiet)
                  .whenComplete(
                      (done, error) ->
                          main.execute(
                              () -> {
                                if (p.isOnline()) joinQuitMenu(p, shown);
                              })));
    }
    navigation(m, p, shown, catalog.size(), capacity, target -> joinQuitMenu(p, target), m.back);
    MenuStyle.open(p, m.inventory);
  }

  /** Header of the join/quit menu: the four sections on their fixed slots, then the filter and the sort button. */
  private void joinQuitHeader(
      Menu m,
      Player p,
      dev.lovelace.loveessential.module.JoinQuitView.Filter filter,
      dev.lovelace.loveessential.module.JoinQuitView.Sort sort) {
    personalizationHeader(m, p, PersonalizationSections.Section.JOINQUIT);
    var filters = dev.lovelace.loveessential.module.JoinQuitView.Filter.values();
    cycleButton(
        m,
        PersonalizationSections.FILTER_SLOT,
        plugin.getConfig().getString("profile.gui.textures.profile-menu.filter", ""),
        "joinquit",
        "filter",
        java.util.Arrays.stream(filters).map(f -> Map.of("name", f.id())).toList(),
        filter.ordinal(),
        index -> {
          joinQuitFilter.put(p.getUniqueId(), filters[index]);
          joinQuitMenu(p, 0);
        });
    var sorts = dev.lovelace.loveessential.module.JoinQuitView.Sort.values();
    cycleButton(
        m,
        PersonalizationSections.SORT_SLOT,
        SORT_TEXTURE,
        "joinquit",
        "sort",
        java.util.Arrays.stream(sorts).map(s2 -> Map.of("name", s2.id())).toList(),
        sort.ordinal(),
        index -> {
          joinQuitSort.put(p.getUniqueId(), sorts[index]);
          joinQuitMenu(p, 0);
        });
  }

  // ------------------------------------------------------------------ personalization sections

  /** Back of every personalization menu: the player's profile (the sections are siblings, not a chain). */
  private void profileBack(Player p) {
    MenuStyle.forget(p);
    Bukkit.dispatchCommand(p, PersonalizationSections.PROFILE_COMMAND);
  }

  private boolean marksAvailable() {
    var command = Bukkit.getPluginCommand("lovesubnames:suffixes");
    return command != null
        && command.getPlugin().isEnabled()
        && command.getPlugin().getName().equalsIgnoreCase("LoveSubnames");
  }

  private boolean sectionAvailable(PersonalizationSections.Section section) {
    return switch (section) {
      case NICK -> plugin.module("nickname");
      case MARKS -> marksAvailable();
      case DISPLAY -> plugin.module("display");
      case JOINQUIT -> joinQuit != null && plugin.module("joinquit");
    };
  }

  private ItemStack sectionItem(Player p, PersonalizationSections.Section section, boolean here) {
    String texture;
    Component title;
    List<Component> lore;
    switch (section) {
      case NICK -> {
        texture = NICK_LABEL_TEXTURE;
        title = lang.render("nick.label");
        lore = lang.lines("nick.label-lore").stream().map(l -> lang.renderText(l, Map.of())).toList();
      }
      case MARKS -> {
        texture = NICK_SUFFIXES_TEXTURE;
        title = lang.render("nick.suffixes");
        lore =
            lang.lines("nick.suffixes-lore").stream()
                .map(l -> lang.renderText(l, Map.of("suffix", currentSuffix(p))))
                .toList();
      }
      case DISPLAY -> {
        texture = plugin.getConfig().getString("profile.gui.textures.profile-menu.display", "");
        title = lang.render("profile-menu.display");
        lore =
            lang.lines("profile-menu.display-lore").stream()
                .map(l -> lang.renderText(l, Map.of()))
                .toList();
      }
      default -> {
        texture = JOINQUIT_BUTTON;
        title = lang.render("nick.joinquit");
        lore =
            lang.lines("nick.joinquit-lore").stream()
                .map(l -> lang.renderText(l, Map.of("current", joinQuit.chosen(p).name())))
                .toList();
      }
    }
    if (here) {
      lore = new ArrayList<>(lore);
      lore.add(Component.empty());
      lore.add(lang.render("joinquit.here"));
    }
    var item = MenuStyle.head(texture, title, lore);
    if (here) {
      item.addUnsafeEnchantment(org.bukkit.enchantments.Enchantment.UNBREAKING, 1);
      var meta = item.getItemMeta();
      meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
      item.setItemMeta(meta);
    }
    return item;
  }

  /**
   * The four sections on their fixed header slots, the same in every personalization menu. The section the player is
   * in is lit and does nothing; a section that is not available leaves its slot as glass.
   */
  private void personalizationHeader(Menu m, Player p, PersonalizationSections.Section current) {
    for (var section : PersonalizationSections.Section.values()) {
      if (!sectionAvailable(section)) continue;
      m.inventory.setItem(section.slot(), sectionItem(p, section, section == current));
      if (section != current) m.actions.put(section.slot(), click -> openSection(p, section));
    }
  }

  /** Opens a section as a sibling: no parent chain is kept, so Back always leads to the profile. */
  private void openSection(Player p, PersonalizationSections.Section section) {
    MenuStyle.forget(p);
    switch (section) {
      case NICK -> nickname(p, PersonalizationSections.PROFILE_COMMAND);
      case MARKS -> {
        p.closeInventory();
        Bukkit.dispatchCommand(p, "lovesubnames:suffixes " + PersonalizationSections.PROFILE_COMMAND);
      }
      case DISPLAY -> displayMenu(p);
      case JOINQUIT -> joinQuitMenu(p, PersonalizationSections.PROFILE_COMMAND);
    }
  }

  /**
   * One header cycle button in the style of the clan lists: the current option in the title, all options in the
   * lore with the current one marked, LMB next and RMB previous. Texts are {@code <prefix>.<group>},
   * {@code -lore}, {@code -options}, {@code -current}, {@code -other}, {@code -next}, {@code -previous}; an option
   * is named by {@code <prefix>.<group>-<name>} unless it carries a {@code label} of its own. Extra variables of an
   * option (for example counters) reach the {@code -current} and {@code -other} templates.
   */
  private void cycleButton(
      Menu m,
      int slot,
      String texture,
      String prefix,
      String group,
      List<Map<String, String>> options,
      int index,
      IntConsumer onChange) {
    String base = prefix + "." + group;
    var names = new ArrayList<String>();
    for (var option : options)
      names.add(
          option.containsKey("label")
              ? option.get("label")
              : plainText(lang.render(base + "-" + option.get("name"))));
    var lore = new ArrayList<Component>();
    lore.add(lang.render(base + "-lore"));
    lore.add(Component.empty());
    lore.add(lang.render(base + "-options"));
    for (int i = 0; i < options.size(); i++) {
      var vars = new HashMap<>(options.get(i));
      vars.put("name", names.get(i));
      lore.add(lang.renderText(lang.text(base + (i == index ? "-current" : "-other")), vars));
    }
    lore.add(Component.empty());
    lore.add(lang.render("gui.separator"));
    lore.add(lang.render(base + "-next"));
    lore.add(lang.render(base + "-previous"));
    m.inventory.setItem(
        slot,
        MenuStyle.head(
            texture, lang.renderText(lang.text(base), Map.of("name", names.get(index))), lore));
    m.actions.put(
        slot,
        click ->
            onChange.accept(
                click == ClickType.RIGHT
                    ? dev.lovelace.loveessential.module.StatCycle.previous(index, options.size())
                    : dev.lovelace.loveessential.module.StatCycle.next(index, options.size())));
  }

  private dev.lovelace.loveessential.module.AchievementService achievements;

  public void achievements(dev.lovelace.loveessential.module.AchievementService service) {
    this.achievements = service;
  }

  private static final String ALL_CATEGORIES = "all";

  private static net.kyori.adventure.text.format.NamedTextColor rarityColor(
      dev.lovelace.lovecore.api.achievements.AchievementRarity rarity) {
    return switch (rarity) {
      case COMMON -> net.kyori.adventure.text.format.NamedTextColor.WHITE;
      case RARE -> net.kyori.adventure.text.format.NamedTextColor.AQUA;
      case EPIC -> net.kyori.adventure.text.format.NamedTextColor.LIGHT_PURPLE;
      case LEGENDARY -> net.kyori.adventure.text.format.NamedTextColor.GOLD;
    };
  }

  /** Category of event-only, super-rare achievements: invisible (button and entries) until the player owns one. */
  static final String SPECIAL_CATEGORY = "special";

  // Owner textures (2026-11-12) for achievement tiles by state; the config may override each one.
  private static final String ACH_TODO =
      "93a5c336794f33e551bb9677c1120a51d3c0131f005890ceb0208d0a699a993d";
  private static final String ACH_SECRET_DONE =
      "c2df944b47420a37dfa8232f74a6e57bc35beb27edb608d60f04710e4f2378dd";
  private static final String ACH_SPECIAL_DONE =
      "c89ffc4e66837cbcd45782346819648782c9af0567caf04ee1ba91cbb81e95b3";
  // Owner texture (2026-11-12) for slot 0 of the achievements menu.
  static final String ACH_MENU =
      "f97e2c8b8276276e38deca8850872d59ecc9c1f38f2adce40858edb9e634d7ba";
  private static final String ACH_RECEIVED =
      "df1365ecf11bdfaf15dab2ea80f1359d274ec6d425257be29095dd2c300e992e";

  private dev.lovelace.loveessential.module.AchievementFavorites favorites;

  public void favorites(dev.lovelace.loveessential.module.AchievementFavorites service) {
    this.favorites = service;
  }

  /** Whether the player sees this entry: special achievements stay invisible until they are unlocked. */
  private static boolean visibleTo(
      dev.lovelace.loveessential.module.AchievementCatalog.Def def, Map<String, Long> unlocked) {
    return !def.category().equals(SPECIAL_CATEGORY) || unlocked.containsKey(def.id());
  }

  /**
   * The categories shown as header controls: those of the config that the catalogue uses. The special one is
   * left out until the player owns a special achievement. They are the options of the one filter button.
   */
  private List<String> achievementCategories(Map<String, Long> unlocked) {
    var config = plugin.getConfig().getConfigurationSection("achievements.categories");
    var used = new java.util.HashSet<>(achievements.catalog().categories());
    boolean specialSeen =
        achievements.catalog().all().stream()
            .anyMatch(d -> d.category().equals(SPECIAL_CATEGORY) && unlocked.containsKey(d.id()));
    var result = new ArrayList<String>();
    if (config != null)
      for (String id : config.getKeys(false))
        if (used.contains(id) && (!id.equals(SPECIAL_CATEGORY) || specialSeen)) result.add(id);
    return List.copyOf(result);
  }

  private String categoryName(String category) {
    return category.equals(ALL_CATEGORIES)
        ? plainText(lang.render("achievements.category-all"))
        : plugin.getConfig().getString("achievements.categories." + category + ".name", category);
  }

  /** Achievements the player can see in a category (or in all), those they own or all of them. */
  private long categoryCount(
      dev.lovelace.loveessential.module.AchievementCatalog catalog,
      Map<String, Long> unlocked,
      String category,
      boolean ownedOnly) {
    return catalog.all().stream()
        .filter(d -> visibleTo(d, unlocked))
        .filter(d -> category.equals(ALL_CATEGORIES) || d.category().equals(category))
        .filter(d -> !ownedOnly || unlocked.containsKey(d.id()))
        .count();
  }

  private String achievementTexture(
      dev.lovelace.loveessential.module.AchievementCatalog.Def def, boolean done) {
    var config = plugin.getConfig();
    if (!done)
      return dev.lovelace.loveessential.module.TextureUpgrades.upgrade(
          "achievements.state-heads.todo", config.getString("achievements.state-heads.todo", ACH_TODO));
    if (!def.icon().isBlank()) return def.icon();
    if (def.category().equals(SPECIAL_CATEGORY))
      return config.getString("achievements.state-heads.special-done", ACH_SPECIAL_DONE);
    if (def.hidden() || def.category().equals("secret"))
      return config.getString("achievements.state-heads.secret-done", ACH_SECRET_DONE);
    String key = "achievements.rarity-heads." + def.rarity().name();
    return dev.lovelace.loveessential.module.TextureUpgrades.upgrade(key, config.getString(key, ""));
  }

  /** The achievements, one category or all of them; a child of nothing (opened by the command or from the profile). */
  public void achievementsMenu(Player p, String category, int page) {
    var m = menu(p, "achievements.gui-title", Map.of(), player -> plugin.module("achievements"));
    retexture(m, 0, plugin.getConfig().getString("achievements.state-heads.menu", ACH_MENU));
    var id = p.getUniqueId();
    var catalog = achievements.catalog();
    var unlocked = achievements.unlockedAt(id);
    var categories = achievementCategories(unlocked);
    String shownCategory = categories.contains(category) ? category : ALL_CATEGORIES;
    var defs =
        dev.lovelace.loveessential.module.AchievementSort.apply(
            achievementSort.getOrDefault(
                p.getUniqueId(), dev.lovelace.loveessential.module.AchievementSort.Sort.DEFAULT),
            catalog.all().stream()
                .filter(d -> visibleTo(d, unlocked))
                .filter(d -> shownCategory.equals(ALL_CATEGORIES) || d.category().equals(shownCategory))
                .toList(),
            d -> unlocked.containsKey(d.id()),
            d -> d.rarity().ordinal(),
            // A covered (hidden, not yet earned) entry sorts last by name: its real name must not leak.
            d -> d.hidden() && !unlocked.containsKey(d.id()) ? "\uFFFF" : d.name());
    int capacity = MenuStyle.CONTENT.length;
    int pages = Math.max(1, (defs.size() + capacity - 1) / capacity);
    int shown = Math.max(0, Math.min(page, pages - 1));
    int from = shown * capacity;
    int to = Math.min(defs.size(), from + capacity);
    // Two header controls like the clan lists: the section filter and, separately, the sort order.
    var options = new ArrayList<String>();
    options.add(ALL_CATEGORIES);
    options.addAll(categories);
    int index = Math.max(0, options.indexOf(shownCategory));
    var filterOptions = new ArrayList<Map<String, String>>();
    for (String option : options)
      filterOptions.add(
          Map.of(
              "name", option,
              "label", categoryName(option),
              "owned", "" + categoryCount(catalog, unlocked, option, true),
              "total", "" + categoryCount(catalog, unlocked, option, false)));
    cycleButton(
        m,
        MenuStyle.headerSlot(0, 2),
        plugin.getConfig().getString("profile.gui.textures.profile-menu.filter", ""),
        "achievements",
        "filter",
        filterOptions,
        index,
        next -> achievementsMenu(p, options.get(next), 0));
    var sorts = dev.lovelace.loveessential.module.AchievementSort.Sort.values();
    var currentSort =
        achievementSort.getOrDefault(
            p.getUniqueId(), dev.lovelace.loveessential.module.AchievementSort.Sort.DEFAULT);
    cycleButton(
        m,
        MenuStyle.headerSlot(1, 2),
        SORT_TEXTURE,
        "achievements",
        "sort",
        java.util.Arrays.stream(sorts).map(s2 -> Map.of("name", s2.id())).toList(),
        currentSort.ordinal(),
        next -> {
          achievementSort.put(p.getUniqueId(), sorts[next]);
          achievementsMenu(p, shownCategory, 0);
        });
    for (int i = from; i < to; i++) {
      var def = defs.get(i);
      // A fixed grid: the tiles do not move when a section or sort leaves fewer of them.
      int slot = MenuStyle.CONTENT[i - from];
      boolean done = unlocked.containsKey(def.id());
      boolean covered = def.hidden() && !done;
      var color = rarityColor(def.rarity());
      Component title =
          covered
              ? lang.render("achievements.hidden-name")
              : lang.renderText(
                  lang.text(done ? "achievements.tile-done" : "achievements.tile-todo"),
                  Map.of("name", def.name()));
      if (!covered && done) title = title.color(color);
      var lore = achievementLore(def, id, unlocked.get(def.id()), covered);
      String texture = achievementTexture(def, done);
      if (done && favorites != null) {
        boolean pinned = favorites.isFavorite(id, def.id());
        lore = new ArrayList<>(lore);
        lore.add(Component.empty());
        lore.add(lang.render("gui.separator"));
        lore.add(lang.render(pinned ? "achievements.tile-favorite-remove" : "achievements.tile-favorite-add"));
      }
      m.inventory.setItem(slot, MenuStyle.head(texture, title, lore));
      m.actions.put(
          slot,
          click -> {
            if (!done || favorites == null || click != ClickType.RIGHT) return;
            favorites
                .toggle(p, def.id())
                .whenComplete(
                    (result, error) ->
                        main.execute(
                            () -> {
                              if (!p.isOnline()) return;
                              if (error == null)
                                p.sendMessage(
                                    lang.renderText(
                                        lang.text(
                                            switch (result) {
                                              case ADDED -> "achievements.favorite-added";
                                              case REMOVED -> "achievements.favorite-removed";
                                              case FULL -> "achievements.favorite-full";
                                            }),
                                        Map.of("name", def.name())));
                              achievementsMenu(p, shownCategory, shown);
                            }));
          });
    }
    long total = catalog.all().stream().filter(d -> visibleTo(d, unlocked)).count();
    long owned = catalog.all().stream().filter(d -> unlocked.containsKey(d.id())).count();
    int filled = dev.lovelace.loveessential.module.SecretRules.filled((int) owned, (int) total);
    tile(
        m,
        50,
        Material.ENCHANTED_BOOK,
        "achievements.progress-name",
        "achievements.progress-lore",
        Map.of("owned", "" + owned, "total", "" + total),
        Map.of("bar", progressBar(filled)),
        c -> {});
    retexture(m, 50, plugin.getConfig().getString("achievements.state-heads.received", ACH_RECEIVED));
    navigation(
        m, p, shown, defs.size(), capacity, target -> achievementsMenu(p, shownCategory, target), () -> {});
    MenuStyle.open(p, m.inventory);
  }

  private static String plainText(Component component) {
    return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(component);
  }

  private static Component progressBar(int filled) {
    return Component.text("█".repeat(filled), net.kyori.adventure.text.format.NamedTextColor.GREEN)
        .append(
            Component.text(
                "░".repeat(dev.lovelace.loveessential.module.SecretRules.BAR - filled),
                net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
  }

  /** Lore of one achievement tile from the language lists; blocks that do not apply are left out. */
  private List<Component> achievementLore(
      dev.lovelace.loveessential.module.AchievementCatalog.Def def, UUID player, Long unlockedAt, boolean covered) {
    var lore = new ArrayList<Component>();
    var vars = new HashMap<String, String>();
    var rarity = lang.render("achievements.rarity-" + def.rarity().name().toLowerCase(Locale.ROOT));
    vars.put("reward", def.rewardText());
    vars.put(
        "date",
        unlockedAt == null
            ? ""
            : java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")
                .withZone(java.time.ZoneId.systemDefault())
                .format(java.time.Instant.ofEpochMilli(unlockedAt)));
    var progress = progressOf(def, player);
    String text = covered ? def.hint() : def.description();
    for (String line : lang.lines(covered ? "achievements.tile-hidden-lore" : "achievements.tile-lore")) {
      if (line.contains("<description>")) {
        for (String row : dev.lovelace.loveessential.module.SecretRules.wrap(text, 38))
          lore.add(lang.renderText(line.replace("<description>", row), vars, Map.of("rarity", rarity)));
      } else if (line.equals("<progress-block>")) {
        if (!covered && unlockedAt == null && progress != null) {
          vars.put("current", progress.current());
          vars.put("target", progress.target());
          for (String block : lang.lines("achievements.tile-progress"))
            lore.add(
                lang.renderText(
                    block, vars, Map.of("bar", progressBar(progress.filled()))));
        }
      } else if (line.equals("<reward-block>")) {
        if (!covered && !def.rewardText().isBlank())
          for (String block : lang.lines("achievements.tile-reward"))
            lore.add(lang.renderText(block, vars));
      } else if (line.equals("<status>")) {
        lore.add(
            lang.renderText(
                lang.text(unlockedAt == null ? "achievements.status-todo" : "achievements.status-done"), vars));
      } else lore.add(lang.renderText(line, vars, Map.of("rarity", rarity)));
    }
    return lore;
  }

  /** Numbers for the progress block of a tile; null when the achievement has no countable progress. */
  private record TileProgress(String current, String target, int filled) {}

  private TileProgress progressOf(dev.lovelace.loveessential.module.AchievementCatalog.Def def, UUID player) {
    var trigger = def.trigger();
    if (trigger instanceof dev.lovelace.loveessential.module.AchievementCatalog.Trigger.Counter c) {
      double value = Math.min(achievements.counter(player, c.key()), c.atLeast());
      return new TileProgress(number(value), number(c.atLeast()), barCells(value, c.atLeast()));
    }
    if (trigger instanceof dev.lovelace.loveessential.module.AchievementCatalog.Trigger.Collected c) {
      long have = c.values().stream().filter(achievements.collected(player, c.key())::contains).count();
      return new TileProgress("" + have, "" + c.values().size(), barCells(have, c.values().size()));
    }
    if (trigger instanceof dev.lovelace.loveessential.module.AchievementCatalog.Trigger.AllOf c) {
      var owned = achievements.unlockedIds(player);
      long have = c.ids().stream().filter(owned::contains).count();
      return new TileProgress("" + have, "" + c.ids().size(), barCells(have, c.ids().size()));
    }
    return null;
  }

  private static int barCells(double have, double total) {
    return dev.lovelace.loveessential.module.SecretRules.filled((int) Math.floor(have * 1000), (int) Math.floor(total * 1000));
  }

  private static String number(double value) {
    return value == Math.rint(value) ? Long.toString((long) value) : String.format(Locale.ROOT, "%.1f", value);
  }

  private static final String[] VANISH_FILTERS = {"all", "world", "near"};
  private final Map<UUID, Integer> vanishFilter = new HashMap<>();

  private boolean vanishAllowed(Player p) {
    return plugin.module("vanish")
        && p.hasPermission("loveessential.vanish")
        && p.hasPermission("loveessential.vanish.gui");
  }

  /** Online players the viewer may jump to under the chosen filter, sorted by name. */
  private List<Player> vanishTargets(Player p, int filter) {
    double radius = plugin.getConfig().getDouble("vanish.gui.near-radius", 64);
    return Bukkit.getOnlinePlayers().stream()
        .filter(t -> !t.equals(p) && p.canSee(t))
        .filter(
            t ->
                switch (filter) {
                  case 1 -> t.getWorld().equals(p.getWorld());
                  case 2 ->
                      t.getWorld().equals(p.getWorld())
                          && t.getLocation().distanceSquared(p.getLocation()) <= radius * radius;
                  default -> true;
                })
        .sorted(Comparator.comparing(t -> t.getName().toLowerCase(Locale.ROOT)))
        .map(t -> (Player) t)
        .toList();
  }

  /** Staff menu: every visible player as a head; a click moves the viewer there, hidden. */
  public void vanishMenu(Player p, int page) {
    var m = menu(p, "vanish.gui-title", Map.of(), this::vanishAllowed);
    m.root = true;
    int filter = vanishFilter.getOrDefault(p.getUniqueId(), 0);
    boolean hidden = gameplay.vanished(p);
    boolean flight = gameplay.vanishEffects().flight(p);
    tile(
        m,
        3,
        hidden ? Material.ENDER_EYE : Material.ENDER_PEARL,
        hidden ? "vanish.toggle-on" : "vanish.toggle-off",
        "gui.toggle-lore",
        Map.of(),
        toggleParts(hidden, Map.of()),
        c -> gameplay.setVanish(p, !hidden).thenRun(() -> vanishMenu(p, page)));
    tile(
        m,
        4,
        Material.COMPASS,
        "vanish.filter",
        "vanish.filter-lore",
        Map.of("filter", lang.text("vanish.filter-" + VANISH_FILTERS[filter])),
        Map.of(),
        c -> {
          vanishFilter.put(p.getUniqueId(), (filter + 1) % VANISH_FILTERS.length);
          vanishMenu(p, 0);
        });
    tile(
        m,
        5,
        Material.FEATHER,
        flight ? "vanish.fly-on" : "vanish.fly-off",
        "gui.toggle-lore",
        Map.of(),
        toggleParts(flight, Map.of()),
        c -> {
          gameplay.vanishEffects().flight(p, !flight);
          vanishMenu(p, page);
        });
    var targets = vanishTargets(p, filter);
    int from = page * MenuStyle.CONTENT.length;
    var shown = targets.subList(Math.min(from, targets.size()), Math.min(targets.size(), from + 21));
    if (shown.isEmpty())
      m.inventory.setItem(22, MenuStyle.button(lang, Material.BARRIER, "vanish.empty", "vanish.empty-help"));
    for (int i = 0; i < shown.size(); i++) vanishHead(m, p, shown.get(i), MenuStyle.slot(i, shown.size()), page);
    navigation(m, p, page, targets.size(), n -> vanishMenu(p, n), () -> {});
    MenuStyle.open(p, m.inventory);
  }

  private void vanishHead(Menu m, Player viewer, Player target, int slot, int page) {
    var loc = target.getLocation();
    var vars =
        Map.of(
            "player", target.getName(),
            "world", loc.getWorld().getName(),
            "x", Integer.toString(loc.getBlockX()),
            "y", Integer.toString(loc.getBlockY()),
            "z", Integer.toString(loc.getBlockZ()),
            "mode", lang.text("vanish.mode-" + target.getGameMode().name().toLowerCase(Locale.ROOT)),
            "afk", lang.text(gameplay.afk(target) ? "vanish.afk-yes" : "vanish.afk-no"));
    var item =
        dev.lovelace.loveessential.module.PlayerProfiles.head(
            target,
            lang.renderText(lang.text("vanish.player"), vars, Map.of()),
            lang.lines("vanish.player-lore").stream()
                .map(text -> lang.renderText(text, vars, Map.of()))
                .toList());
    m.inventory.setItem(slot, item);
    m.actions.put(
        slot,
        click -> {
          if (!target.isOnline()) {
            vanishMenu(viewer, page);
            return;
          }
          switch (click) {
            case LEFT -> jumpTo(viewer, target);
            case RIGHT -> command(viewer, "profile " + target.getName());
            case SHIFT_LEFT -> {
              if (viewer.hasPermission("loveessential.invsee"))
                command(viewer, "invsee " + target.getName());
              else throw new IllegalArgumentException("errors.permission");
            }
            default -> {}
          }
        });
  }

  private java.util.function.BiConsumer<Player, Location> jumper =
      (who, to) -> who.teleportAsync(to);

  /** Replaces the teleport used by the player menu (the mock server cannot teleport async). */
  public void jumper(java.util.function.BiConsumer<Player, Location> jumper) {
    this.jumper = Objects.requireNonNull(jumper);
  }

  /** Staff tool: instant jump, no warmup and no combat check, hiding the viewer first if asked. */
  private void jumpTo(Player viewer, Player target) {
    viewer.closeInventory();
    if (gameplay.vanished(viewer)
        || !plugin.getConfig().getBoolean("vanish.gui.auto-vanish", true)) {
      jumper.accept(viewer, target.getLocation());
      return;
    }
    // Hide first, so nobody sees the arrival; a failed save keeps the viewer where they are.
    gameplay
        .setVanish(viewer, true)
        .thenRun(() -> {
          if (viewer.isOnline() && target.isOnline()) jumper.accept(viewer, target.getLocation());
        });
  }

  private void locked(Menu m, int slot) {
    var item = m.inventory.getItem(slot);
    var meta = item.getItemMeta();
    meta.displayName(
        meta.displayName()
            .append(lang.render("gui.locked-suffix"))
            .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
    meta.lore(
        List.of(
                lang.render("gui.separator"),
                lang.render("gui.locked"),
                lang.render("gui.permission"),
                lang.render("gui.click.blocked"))
            .stream()
            .map(c -> c.decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false))
            .toList());
    item.setItemMeta(meta);
    m.actions.put(
        slot,
        c -> {
          throw new IllegalArgumentException("errors.permission");
        });
  }

  public void modules(Player p) {
    modules(p, 0);
  }

  private void modules(Player p, int page) {
    var m = menu(p, "module-menu.title", Map.of(), this::admin);
    m.root = true;
    var names = LoveEssentialPlugin.MODULES.stream().sorted().toList();
    int i = 0;
    for (String id : names.subList(page * 21, Math.min(names.size(), (page + 1) * 21))) {
      boolean enabled = plugin.module(id);
      entry(
          m,
          MenuStyle.slot(i++, Math.min(21, names.size() - page * 21)),
          switch (id) {
            case "npc", "profile" -> Material.PLAYER_HEAD;
            case "tab", "nickname" -> Material.NAME_TAG;
            case "home" -> Material.RED_BED;
            case "spawn" -> Material.RESPAWN_ANCHOR;
            case "portal" -> Material.ENDER_PEARL;
            case "messages" -> Material.WRITABLE_BOOK;
            case "inventory" -> Material.CHEST;
            case "afk" -> Material.CLOCK;
            case "vanish" -> Material.ENDER_EYE;
            case "skin" -> Material.LEATHER_HELMET;
            case "sitride" -> Material.SADDLE;
            case "nightskip" -> Material.LANTERN;
            case "hologram", "motd", "joinquit" -> Material.OAK_SIGN;
            case "traces" -> Material.FEATHER;
            case "calamities" -> Material.WITHER_ROSE;
            case "secrets" -> Material.ENCHANTED_BOOK;
            case "achievements" -> Material.NETHER_STAR;
            default -> Material.COMPARATOR;
          },
          lang.render("gui.module-names." + id),
          java.util.stream.Stream.concat(
                  lang.lines("module-menu.descriptions." + id).stream()
                      .map(
                          line ->
                              net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
                                  .deserialize(line)),
                  java.util.stream.Stream.of(
                      lang.render(enabled ? "gui.enabled" : "gui.disabled"),
                      lang.render("gui.file", Map.of("path", "modules/" + id + "/" + id + ".yml")),
                      lang.render("gui.separator"),
                      lang.render("gui.click.settings"),
                      lang.render("gui.click.toggle")))
              .toList(),
          c -> {
            if (c.isRightClick())
              complete(p, plugin.module(id, !plugin.module(id)), () -> modules(p, page), true);
            else settings(p, id, "", 0);
          });
    }
    navigation(m, p, page, names.size(), n -> modules(p, n), () -> home(p));
    MenuStyle.open(p, m.inventory);
  }

  private java.util.function.Consumer<Player> scoreboardEditor = p -> {};

  public void scoreboardEditor(java.util.function.Consumer<Player> opener) {
    scoreboardEditor = opener;
  }

  public void settings(Player p, String id, String path, int page) {
    if (!LoveEssentialPlugin.MODULES.contains(id))
      throw new IllegalArgumentException("errors.module");
    var snapshot = ModuleConfigs.view(plugin.getConfig(), id);
    var section = path.isEmpty() ? snapshot : snapshot.getConfigurationSection(path);
    if (section == null) throw new IllegalArgumentException("errors.not-found");
    var keys =
        section.getKeys(false).stream()
            .filter(
                k ->
                    !id.equals("tab")
                        || !path.isEmpty()
                        || !Set.of("engine", "external").contains(k))
            .sorted()
            .toList();
    var m =
        menu(
            p,
            "gui.settings-title",
            Map.of("module", lang.text("gui.module-labels." + id), "path", settingName(path)),
            this::admin);
    m.route = List.of("settings", id, path);
    if (id.equals("scoreboard"))
      entry(
          m,
          8,
          Material.WRITABLE_BOOK,
          lang.render("sidebar.admin-menu"),
          List.of(lang.render("sidebar.edit-help")),
          click -> scoreboardEditor.accept(p));
    for (int i = page * 21; i < Math.min(keys.size(), (page + 1) * 21); i++) {
      String key = keys.get(i), full = path.isEmpty() ? key : path + "." + key;
      Object value = section.get(key);
      boolean folder = section.isConfigurationSection(key);
      String labelKey = "gui.settings." + id + "." + full + "._label";
      if (full.equals("access") || full.startsWith("access."))
        labelKey = "access-editor." + full.replace("access.", "") + ".title";
      var title =
          lang.contains(labelKey)
              ? lang.render(labelKey)
              : lang.renderText("<gold>" + settingName(key), Map.of());
      var lore = new ArrayList<Component>();
      String helpKey = "module-help." + id + "." + full + "._description";
      if (full.equals("access") || full.startsWith("access."))
        helpKey = "access-editor." + full.replace("access.", "") + ".help";
      if (lang.contains(helpKey)) lore.addAll(MenuStyle.description(lang, helpKey));
      else
        lore.add(
            lang.render(
                folder
                    ? "settings-help.section"
                    : value instanceof Boolean
                        ? "settings-help.boolean"
                        : value instanceof Number
                            ? "settings-help.number"
                            : value instanceof List<?>
                                ? "settings-help.list"
                                : "settings-help.text"));

      if (!folder)
        lore.add(
            lang.render(
                "gui.value",
                Map.of(
                    "value",
                    (value instanceof List<?> values
                        ? lang.text("gui.list-count") + " " + values.size()
                        : value instanceof Boolean flag
                            ? lang.text(flag ? "players.yes" : "players.no")
                            : value == null || String.valueOf(value).isEmpty()
                                ? lang.text("gui.value-empty")
                                : String.valueOf(value)))));
      lore.add(lang.render("gui.separator"));
      lore.add(
          lang.render(
              folder || value instanceof List<?>
                  ? "gui.click.open"
                  : value instanceof Boolean ? "gui.click.switch" : "gui.click.edit"));
      if (value instanceof String text && full.endsWith("-key") && lang.contains(text))
        lore.add(lang.render("gui.click.text"));
      entry(
          m,
          MenuStyle.slot(i % 21, Math.min(21, keys.size() - page * 21)),
          folder
              ? Material.CHEST
              : value instanceof Boolean b
                  ? (b ? Material.LIME_DYE : Material.GRAY_DYE)
                  : value instanceof List<?> ? Material.WRITABLE_BOOK : Material.COMPARATOR,
          title,
          lore,
          c -> {
            if (folder) settings(p, id, full, 0);
            else if (value instanceof Boolean b)
              saveSetting(p, id, full, value, !b, () -> settings(p, id, path, page));
            else if (value instanceof List<?> list)
              list(p, id, full, list, 0, () -> settings(p, id, path, page));
            else if (!settingChoices(id, full).isEmpty())
              settingPicker(p, id, full, value, 0, () -> settings(p, id, path, page));
            else if (c.isRightClick()
                && value instanceof String text
                && full.endsWith("-key")
                && lang.contains(text))
              ask(
                  p,
                  "gui.prompt-text",
                  this::admin,
                  input ->
                      complete(
                          p,
                          plugin.asyncRun(
                              () -> {
                                try {
                                  lang.putAll(Map.of(text, input));
                                } catch (Exception e) {
                                  throw new CompletionException(e);
                                }
                              }),
                          () -> settings(p, id, path, page),
                          true),
                  () -> settings(p, id, path, page),
                  lang.render("gui.path", Map.of("path", text)),
                  lang.text(text),
                  lang.text(text));
            else if (value instanceof Number)
              number(p, id, full, value, () -> settings(p, id, path, page));
            else
              ask(
                  p,
                  "gui.prompt-value",
                  this::admin,
                  input ->
                      saveSetting(
                          p,
                          id,
                          full,
                          value,
                          parse(value, input),
                          () -> settings(p, id, path, page)),
                  () -> settings(p, id, path, page),
                  title,
                  text(value),
                  text(value));
          });
    }
    if (keys.isEmpty())
      m.inventory.setItem(22, MenuStyle.button(lang, Material.BOOK, "gui.empty-settings"));
    navigation(
        m,
        p,
        page,
        keys.size(),
        n -> settings(p, id, path, n),
        () -> {
          if (path.isEmpty()) modules(p);
          else
            settings(p, id, path.contains(".") ? path.substring(0, path.lastIndexOf('.')) : "", 0);
        });
    tile(
        m,
        4,
        plugin.module(id) ? Material.LIME_DYE : Material.GRAY_DYE,
        plugin.module(id) ? "gui.module-toggle-on" : "gui.module-toggle-off",
        "gui.toggle-lore",
        Map.of(),
        toggleParts(plugin.module(id), Map.of("module", lang.render("gui.module-names." + id))),
        c ->
            complete(
                p, plugin.module(id, !plugin.module(id)), () -> settings(p, id, path, page), true));
    MenuStyle.open(p, m.inventory);
  }

  private List<String> settingChoices(String module, String path) {
    if (module.equals("tab") && path.startsWith("bossbars.")) {
      if (path.endsWith(".color"))
        return Arrays.stream(net.kyori.adventure.bossbar.BossBar.Color.values())
            .map(Enum::name)
            .toList();
      if (path.endsWith(".overlay"))
        return Arrays.stream(net.kyori.adventure.bossbar.BossBar.Overlay.values())
            .map(Enum::name)
            .toList();
    }
    if (module.equals("profile") && path.startsWith("cards.") && path.endsWith(".material"))
      return Arrays.stream(Material.values())
          .filter(m -> m.isItem() && !m.isAir())
          .map(Enum::name)
          .sorted()
          .toList();
    return List.of();
  }

  private void settingPicker(
      Player p, String module, String path, Object expected, int page, Runnable back) {
    var menu =
        menu(p, "settings-help.choice-title", Map.of("path", settingName(path)), this::admin);
    var choices = settingChoices(module, path);
    int count = Math.max(0, Math.min(21, choices.size() - page * 21));
    for (int i = 0; i < count; i++) {
      String value = choices.get(page * 21 + i);
      Material icon = module.equals("profile") ? Material.matchMaterial(value) : Material.PAPER;
      Component title =
          lang.contains("settings-help.choices." + value)
              ? lang.render("settings-help.choices." + value)
              : module.equals("profile")
                  ? Component.translatable(icon.translationKey())
                  : lang.render("gui.label", Map.of("name", value));
      entry(
          menu,
          MenuStyle.slot(i, count),
          icon,
          title,
          List.of(lang.render("gui.click.select")),
          c -> saveSetting(p, module, path, expected, value, back));
    }
    navigation(
        menu,
        p,
        page,
        choices.size(),
        n -> settingPicker(p, module, path, expected, n, back),
        back);
    MenuStyle.open(p, menu.inventory);
  }

  private String settingName(String key) {
    var words = new ArrayList<String>();
    for (String word : key.split("[._-]+")) {
      String lookup = "settings-labels.words." + word.toLowerCase(Locale.ROOT);
      if (lang.contains(lookup)) words.add(lang.text(lookup));
    }
    if (words.isEmpty()) return lang.text("settings-labels.unknown");
    String result = String.join(" · ", words);
    return Character.toUpperCase(result.charAt(0)) + result.substring(1);
  }

  private static Object parse(Object previous, String input) {
    if (previous instanceof Map<?, ?> || previous instanceof List<?>)
      throw new IllegalArgumentException("errors.complex-setting");
    if (previous instanceof Integer) return Integer.parseInt(input);
    if (previous instanceof Long) return Long.parseLong(input);
    if (previous instanceof Number) {
      double n = Double.parseDouble(input);
      if (!Double.isFinite(n)) throw new IllegalArgumentException("errors.input");
      return n;
    }
    return input.equals("-") ? "" : input;
  }

  private List<String> accessChoices(String path) {
    if (!path.startsWith("access.")) return List.of();
    if (path.endsWith("states"))
      return dev.lovelace.loveessential.module.ModulePolicy.STATES.stream().sorted().toList();
    if (path.endsWith("gamemodes"))
      return Arrays.stream(org.bukkit.GameMode.values())
          .map(mode -> mode.name().toLowerCase(Locale.ROOT))
          .toList();
    return List.of();
  }

  private Component accessLabel(String path, String value) {
    if (path.startsWith("access.") && (path.endsWith("states") || path.endsWith("gamemodes")))
      return lang.render(
          "module-access."
              + (path.endsWith("states") ? "states." : "gamemodes.")
              + value.toLowerCase(Locale.ROOT));
    return lang.render("gui.label", Map.of("name", value));
  }

  private void accessPicker(
      Player p, String module, String path, List<?> values, int index, Runnable back) {
    var menu = menu(p, "access-editor.choice-title", Map.of(), this::admin);
    var choices = accessChoices(path);
    for (int i = 0; i < choices.size(); i++) {
      String choice = choices.get(i);
      entry(
          menu,
          MenuStyle.slot(i, choices.size()),
          Material.PAPER,
          accessLabel(path, choice),
          List.of(lang.render("gui.separator"), lang.render("gui.click.select")),
          click -> {
            var next = new ArrayList<Object>(values);
            if (index < 0) {
              if (!next.contains(choice)) next.add(choice);
            } else next.set(index, choice);
            saveSetting(p, module, path, values, next, back);
          });
    }
    navigation(menu, p, 0, choices.size(), ignored -> {}, back);
    MenuStyle.open(p, menu.inventory);
  }

  /** Text of a stored value for display and as the prefilled input; a missing value is empty, never "null". */
  private static String text(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  private void list(Player p, String module, String path, List<?> values, int page, Runnable back) {
    var m = menu(p, "gui.list-title", Map.of("path", settingName(path)), this::admin);
    for (int i = page * 21; i < Math.min(values.size(), (page + 1) * 21); i++) {
      int index = i;
      entry(
          m,
          MenuStyle.slot(i % 21, Math.min(21, values.size() - page * 21)),
          Material.PAPER,
          accessLabel(path, text(values.get(i))),
          List.of(
              lang.render("gui.separator"),
              lang.render("gui.click.edit"),
              lang.render("gui.click.remove")),
          c -> {
            if (c.isRightClick())
              confirm(
                  p,
                  "gui.remove",
                  () -> {
                    var next = new ArrayList<>(values);
                    next.remove(index);
                    saveSetting(p, module, path, values, next, back);
                  },
                  () -> list(p, module, path, values, page, back),
                  this::admin);
            else if (!accessChoices(path).isEmpty())
              accessPicker(
                  p, module, path, values, index, () -> list(p, module, path, values, page, back));
            else
              ask(
                  p,
                  "gui.prompt-value",
                  this::admin,
                  input -> {
                    var next = new ArrayList<Object>(values);
                    next.set(index, parse(values.get(index), input));
                    saveSetting(p, module, path, values, next, back);
                  },
                  () -> list(p, module, path, values, page, back),
                  lang.render("gui.path", Map.of("path", path + "[" + (index + 1) + "]")),
                  text(values.get(index)),
                  text(values.get(index)));
          });
    }
    navigation(m, p, page, values.size(), n -> list(p, module, path, values, n, back), back);
    put(
        m,
        50,
        Material.LIME_DYE,
        "gui.add",
        "gui.click.edit",
        c -> {
          if (!accessChoices(path).isEmpty()) {
            accessPicker(
                p, module, path, values, -1, () -> list(p, module, path, values, page, back));
            return;
          }
          ask(
              p,
              "gui.prompt-value",
              this::admin,
              input -> {
                var next = new ArrayList<Object>(values);
                next.add(values.isEmpty() ? input : parse(values.getFirst(), input));
                saveSetting(p, module, path, values, next, back);
              },
              () -> list(p, module, path, values, page, back),
              lang.render("gui.path", Map.of("path", path)),
              values.isEmpty() ? "" : text(values.getFirst()),
              "");
        });
    MenuStyle.open(p, m.inventory);
  }

  private void saveSetting(
      Player p, String module, String path, Object expected, Object value, Runnable back) {
    complete(p, plugin.editSetting(module, path, expected, value), back, true);
  }

  /** Which NPCs the list shows and in which order; kept per player so a page change or a return keeps the choice. */
  private enum NpcFilter {
    ALL,
    ENABLED,
    DISABLED,
    WORLD,
    /** Created by admins (the owner is a player). */
    OWN,
    /** Created by other plugins through the API (the nil-UUID owner). */
    PLUGIN
  }

  private static final UUID PLUGIN_OWNER = new UUID(0, 0);

  private static boolean pluginNpc(NpcDefinition n) {
    return PLUGIN_OWNER.equals(n.owner());
  }

  private enum NpcSort {
    NUMBER,
    NAME,
    DISTANCE
  }

  private final Map<UUID, NpcFilter> npcFilter = new HashMap<>();
  private final Map<UUID, NpcSort> npcSort = new HashMap<>();

  public void npcList(Player p, int page) {
    var m = menu(p, "gui.npcs", Map.of(), this::npcView);
    var filter = npcFilter.getOrDefault(p.getUniqueId(), NpcFilter.ALL);
    var sort = npcSort.getOrDefault(p.getUniqueId(), NpcSort.NUMBER);
    var here = p.getLocation();
    var list = new ArrayList<>(npcs.all().stream().filter(n -> switch (filter) {
      case ALL -> true;
      case ENABLED -> n.enabled();
      case DISABLED -> !n.enabled();
      case WORLD -> npcs.livePosition(n, p).world().equals(here.getWorld().getUID());
      case OWN -> !pluginNpc(n);
      case PLUGIN -> pluginNpc(n);
    }).toList());
    java.util.function.ToDoubleFunction<NpcDefinition> away = n -> {
      var s0 = npcs.livePosition(n, p);
      if (!s0.world().equals(here.getWorld().getUID())) return Double.MAX_VALUE;
      double dx = s0.x() - here.getX(), dy = s0.y() - here.getY(), dz = s0.z() - here.getZ();
      return dx * dx + dy * dy + dz * dz;
    };
    var byNumber = Comparator.comparingInt((NpcDefinition n) -> npcs.number(n.id()));
    list.sort(switch (sort) {
      case NUMBER -> byNumber;
      case NAME -> Comparator.comparing((NpcDefinition n) -> plainText(lang.render(n.nameKey())).toLowerCase(Locale.ROOT)).thenComparing(byNumber);
      case DISTANCE -> Comparator.comparingDouble(away).thenComparing(byNumber);
    });
    int capacity = MenuStyle.CONTENT.length;
    int actual = Math.clamp(page, 0, Math.max(0, (list.size() - 1) / capacity));
    int from = actual * capacity;
    int to = Math.min(list.size(), from + capacity);
    boolean canEdit = p.hasPermission("loveessential.npc.edit");
    boolean canCreate = canEdit && p.hasPermission("loveessential.npc.create");
    // Header controls, centred for their count: create, the draft (only while there is one), filter and sort.
    boolean draft = canEdit && wizard.editing(p);
    int controls = 3 + (draft ? 1 : 0);
    int next = 0;
    int create = MenuStyle.headerSlot(next++, controls);
    put(m, create, Material.LIME_DYE, "gui.create-npc", "gui.create-npc-help", c -> wizard.createNew(p, null));
    if (!canCreate) locked(m, create);
    if (draft) put(m, MenuStyle.headerSlot(next++, controls), Material.WRITABLE_BOOK, "gui.resume", "gui.click.open", c -> wizard.open(p));
    var filters = NpcFilter.values();
    var filterOptions = new ArrayList<Map<String, String>>();
    for (var f : filters) filterOptions.add(Map.of("name", f.name().toLowerCase(Locale.ROOT)));
    cycleButton(
        m,
        MenuStyle.headerSlot(next++, controls),
        plugin.getConfig().getString("profile.gui.textures.profile-menu.filter", ""),
        "npc",
        "list-filter",
        filterOptions,
        filter.ordinal(),
        index -> {
          npcFilter.put(p.getUniqueId(), filters[index]);
          npcList(p, 0);
        });
    var sorts = NpcSort.values();
    var sortOptions = new ArrayList<Map<String, String>>();
    for (var o : sorts) sortOptions.add(Map.of("name", o.name().toLowerCase(Locale.ROOT)));
    cycleButton(
        m,
        MenuStyle.headerSlot(next, controls),
        SORT_TEXTURE,
        "npc",
        "list-sort",
        sortOptions,
        sort.ordinal(),
        index -> {
          npcSort.put(p.getUniqueId(), sorts[index]);
          npcList(p, 0);
        });
    // A fixed grid: cards keep their slots when a filter leaves fewer of them.
    for (int i = from; i < to; i++) {
      var n = list.get(i);
      var lore = npcCardLore(p, n, filter != NpcFilter.PLUGIN);
      lore.add(lang.render("gui.separator"));
      // a player who may only view the list is not offered the editor
      if (canEdit) lore.add(lang.render("npc.card-click-edit"));
      lore.add(lang.render("npc.card-click-actions"));
      if (p.hasPermission("loveessential.npc.teleport")) lore.add(lang.render("npc.card-click-tp"));
      if (p.hasPermission("loveessential.npc.publish")) lore.add(lang.render("npc.card-click-toggle"));
      int pageNow = actual;
      card(
          m,
          MenuStyle.CONTENT[i - from],
          npcHead(n, lang.render(n.nameKey()), lore),
          click -> {
            switch (click) {
              case LEFT -> {
                if (canEdit) wizard.edit(p, n.id());
              }
              case RIGHT -> npcActions(p, n.id(), pageNow);
              case SHIFT_LEFT -> npcTeleportFromMenu(p, n);
              case SHIFT_RIGHT -> npcToggle(p, n, () -> npcList(p, pageNow));
              default -> {}
            }
          });
    }
    navigation(m, p, actual, list.size(), capacity, n -> npcList(p, n), () -> home(p));
    MenuStyle.open(p, m.inventory);
  }

  /** Card lore shared by the list and the action menu: ID, who made it, entity type, place and what is set up. */
  private List<Component> npcCardLore(Player p, NpcDefinition n, boolean showServer) {
    var spawn = npcs.livePosition(n, p);
    var world = Bukkit.getWorld(spawn.world());
    var details = new HashMap<String, String>();
    details.put("id", Integer.toString(npcs.number(n.id())));
    details.put("type", n.entityType() == null || n.entityType().isBlank() ? lang.text("npc.card-no-type") : n.entityType());
    details.put("world", world == null ? "?" : world.getName());
    details.put("x", Integer.toString((int) Math.floor(spawn.x())));
    details.put("y", Integer.toString((int) Math.floor(spawn.y())));
    details.put("z", Integer.toString((int) Math.floor(spawn.z())));
    details.put("points", Integer.toString(n.route() == null ? 0 : n.route().points().size()));
    details.put("nodes", Integer.toString(n.dialog() == null ? 0 : n.dialog().nodes().size()));
    var lore = new ArrayList<Component>();
    lore.add(lang.renderText(lang.text("npc.card-id"), details));
    if (showServer && pluginNpc(n)) lore.add(lang.render("npc.card-server"));
    lore.add(lang.renderText(lang.text("npc.card-type"), details));
    lore.add(lang.renderText(lang.text("npc.card-xyz"), details));
    lore.add(lang.renderText(lang.text("npc.card-world"), details));
    lore.add(lang.render(n.enabled() ? "gui.enabled" : "gui.disabled"));
    lore.add(lang.renderText(lang.text("npc.card-parts"), details));
    return lore;
  }

  /**
   * A player head wearing the NPC's own skin: the stored texture when the skin came from a plugin, the profile name otherwise
   * (the client resolves it, so nothing blocks here). An NPC without a skin keeps the plain head.
   */
  private ItemStack npcHead(NpcDefinition n, Component title, List<Component> lore) {
    var item = MenuStyle.item(Material.PLAYER_HEAD, title, lore);
    var settings = n.settings();
    String value = settings.getOrDefault("skin-value", "");
    String signature = settings.getOrDefault("skin-signature", "");
    String name = settings.getOrDefault("skin", "");
    if (value.isBlank() && (name.isBlank() || name.equals("-"))) return item;
    try {
      var meta = (org.bukkit.inventory.meta.SkullMeta) item.getItemMeta();
      com.destroystokyo.paper.profile.PlayerProfile profile;
      if (!value.isBlank()) {
        profile = Bukkit.createProfile(UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "LoveNpc");
        profile.setProperty(new com.destroystokyo.paper.profile.ProfileProperty("textures", value, signature.isBlank() ? null : signature));
      } else {
        profile = name.matches("[0-9a-fA-F-]{32,36}") ? Bukkit.createProfile(UUID.fromString(name.length() == 32 ? name.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5") : name)) : Bukkit.createProfile(name);
      }
      meta.setPlayerProfile(profile);
      item.setItemMeta(meta);
    } catch (RuntimeException invalidSkin) {
      // a malformed stored skin must not break the whole list: the plain head stays
    }
    return item;
  }

  private void card(Menu m, int slot, ItemStack item, Consumer<ClickType> click) {
    m.inventory.setItem(slot, item);
    m.actions.put(slot, click);
  }

  private void npcTeleportFromMenu(Player p, NpcDefinition n) {
    if (!p.hasPermission("loveessential.npc.teleport")) throw new IllegalArgumentException("errors.permission");
    p.closeInventory();
    gameplay.teleportService().teleport(p, npcs.approach(p, n), arrived -> {
      if (arrived) lang.send(p, "npc.teleported", Map.of("id", Integer.toString(npcs.number(n.id()))));
    });
  }

  private void npcToggle(Player p, NpcDefinition n, Runnable back) {
    if (!p.hasPermission("loveessential.npc.publish")) throw new IllegalArgumentException("errors.permission");
    complete(p, npcs.save(n.withEnabled(!n.enabled()), n.revision(), p.getUniqueId().toString()), back, false);
  }

  /** What can be done with one NPC, one click away from the list: the card of the NPC and its action buttons in the header. */
  private void npcActions(Player p, String id, int returnPage) {
    var found = npcs.get(id);
    if (found.isEmpty()) {
      npcList(p, returnPage);
      return;
    }
    var n = found.get();
    int number = npcs.number(n.id());
    boolean mayEdit = p.hasPermission("loveessential.npc.edit");
    var m = menu(p, "gui.npc-actions", Map.of("id", Integer.toString(number)), this::npcView);
    var back = (Runnable) () -> npcList(p, returnPage);
    var slots = new ArrayList<Object[]>();
    boolean edit = p.hasPermission("loveessential.npc.edit");
    if (p.hasPermission("loveessential.npc.teleport"))
      slots.add(new Object[] {Material.ENDER_PEARL, "npc.action-tp", (Consumer<ClickType>) c -> npcTeleportFromMenu(p, n)});
    if (edit) {
      slots.add(new Object[] {Material.COMPASS, "npc.action-move", (Consumer<ClickType>) c -> {
        if (!love.territorialAccess(p, p.getLocation())) throw new IllegalArgumentException("errors.territory");
        complete(p, npcs.save(n.withSpawn(Position.of(p.getLocation())), n.revision(), p.getUniqueId().toString()),
            () -> npcActions(p, id, returnPage), false);
      }});
      slots.add(new Object[] {Material.NAME_TAG, "npc.action-rename", (Consumer<ClickType>) c -> {
        p.closeInventory();
        p.sendMessage(lang.render("npc.rename-prompt").clickEvent(
            net.kyori.adventure.text.event.ClickEvent.suggestCommand("/npc rename " + number + " ")));
      }});
    }
    if (p.hasPermission("loveessential.npc.create"))
      slots.add(new Object[] {Material.PAPER, "npc.action-clone", (Consumer<ClickType>) c -> {
        String newId = dev.lovelace.loveessential.wizard.NpcDraft.create(p.getUniqueId(), Position.of(p.getLocation())).npc().id();
        wizard.imported(p, dev.lovelace.loveessential.npc.NpcBundle.export(n, lang).draft(newId, p.getUniqueId()));
      }});
    if (p.hasPermission("loveessential.npc.publish"))
      slots.add(new Object[] {n.enabled() ? Material.RED_DYE : Material.LIME_DYE,
          n.enabled() ? "npc.action-disable" : "npc.action-enable",
          (Consumer<ClickType>) c -> npcToggle(p, n, () -> npcActions(p, id, returnPage))});
    if (p.hasPermission("loveessential.npc.delete"))
      slots.add(new Object[] {Material.TNT, "npc.action-delete", (Consumer<ClickType>) c -> confirm(
          p,
          "gui.delete-npc",
          () -> complete(p, npcs.delete(n.id(), n.revision(), p.getUniqueId().toString()), () -> npcList(p, returnPage), false),
          () -> npcActions(p, id, returnPage),
          who -> plugin.module("npc") && who.hasPermission("loveessential.npc.delete"),
          "№" + number)});
    // The actions are the content of this menu (work zone, centred); the NPC itself is the menu head in slot 0.
    for (int i = 0; i < slots.size(); i++) {
      @SuppressWarnings("unchecked")
      var click = (Consumer<ClickType>) slots.get(i)[2];
      put(m, MenuStyle.slot(i, slots.size()), (Material) slots.get(i)[0], (String) slots.get(i)[1], "gui.click.run", click);
    }
    var cardLore = npcCardLore(p, n, true);
    if (mayEdit) {
      cardLore.add(lang.render("gui.separator"));
      cardLore.add(lang.render("npc.card-click-edit"));
    }
    card(m, 0, npcHead(n, lang.render(n.nameKey()), cardLore), click -> {
      if (click == ClickType.LEFT && mayEdit) wizard.edit(p, n.id());
    });
    put(m, 51, Material.ARROW, "common.back", "gui.click.open", c -> back.run());
    put(m, 52, Material.BARRIER, "gui.close", "gui.click.close", c -> p.closeInventory());
    MenuStyle.open(p, m.inventory);
  }

  public void hologramCommand(Player p, String[] args) {
    if (!admin(p) || !plugin.module("hologram"))
      throw new IllegalArgumentException("errors.permission");
    var service = gameplay.holograms();
    String op = args[0].toLowerCase(Locale.ROOT);
    if (op.equals("create")) {
      if (args.length == 1)
        ask(
            p,
            "holo.prompt-text",
            this::admin,
            text -> service.create(p, text, id -> hologram(p, id, 0, 0)),
            () -> places(p, "hologram", 0));
      else
        service.create(
            p,
            String.join(" ", Arrays.copyOfRange(args, 1, args.length)),
            id -> hologram(p, id, 0, 0));
      return;
    }
    if (args.length < 2) throw new IllegalArgumentException("holo.usage");
    var old =
        service.get(args[1]).orElseThrow(() -> new IllegalArgumentException("errors.not-found"));
    switch (op) {
      case "edit", "info" -> hologram(p, args[1], 0, 0);
      case "move" ->
          holoSave(
              p,
              old,
              dev.lovelace.loveessential.api.Position.of(p.getLocation().add(0, 2, 0)),
              old.value().pages(),
              old.value().background(),
              old.value().shadow(),
              old.value().spacing(),
              old.value().range(),
              () -> hologram(p, args[1], 0, 0));
      case "delete" ->
          confirm(
              p,
              "gui.remove",
              () -> service.remove(p, old, () -> places(p, "hologram", 0)),
              () -> hologram(p, args[1], 0, 0),
              this::admin,
              args[1]);
      case "addline" -> {
        if (args.length < 3) throw new IllegalArgumentException("holo.usage");
        holoText(
            p,
            old,
            0,
            -1,
            String.join(" ", Arrays.copyOfRange(args, 2, args.length)),
            () -> hologram(p, args[1], 0, 0));
      }
      default -> throw new IllegalArgumentException("holo.usage");
    }
  }

  private void holoSave(
      Player p,
      dev.lovelace.loveessential.api.HologramService.Snapshot old,
      dev.lovelace.loveessential.api.Position at,
      List<dev.lovelace.loveessential.api.HologramService.Page> pages,
      int background,
      boolean shadow,
      double spacing,
      double range,
      Runnable done) {
    var value =
        new dev.lovelace.loveessential.api.HologramService.Hologram(
            old.value().id(), at, pages, background, shadow, spacing, range);
    gameplay.holograms().mutate(p, value, old.revision(), done);
  }

  private void holoPages(
      Player p,
      dev.lovelace.loveessential.api.HologramService.Snapshot old,
      List<dev.lovelace.loveessential.api.HologramService.Page> pages,
      Runnable done) {
    var v = old.value();
    holoSave(p, old, v.position(), pages, v.background(), v.shadow(), v.spacing(), v.range(), done);
  }

  private void holoText(
      Player p,
      dev.lovelace.loveessential.api.HologramService.Snapshot old,
      int page,
      int line,
      String text,
      Runnable done) {
    String key =
        "holograms." + old.value().id() + ".text_" + UUID.randomUUID().toString().replace("-", "");
    var lines = new ArrayList<>(old.value().pages().get(page).lines());
    var value = new dev.lovelace.loveessential.api.HologramService.Line(key, "");
    if (line < 0) lines.add(value);
    else lines.set(line, value);
    var pages = new ArrayList<>(old.value().pages());
    pages.set(
        page,
        new dev.lovelace.loveessential.api.HologramService.Page(lines, pages.get(page).action()));
    gameplay.holograms().publishText(p, key, text, () -> holoPages(p, old, pages, done));
  }

  public void hologram(Player p, String id, int page, int scroll) {
    var old =
        gameplay
            .holograms()
            .get(id)
            .orElseThrow(() -> new IllegalArgumentException("errors.not-found"));
    var v = old.value();
    int selected = Math.clamp(page, 0, v.pages().size() - 1);
    var current = v.pages().get(selected);
    Predicate<Player> allowed =
        who ->
            admin(who)
                && plugin.module("hologram")
                && gameplay
                    .holograms()
                    .get(id)
                    .map(s -> s.revision() == old.revision())
                    .orElse(false);
    var m =
        menu(
            p,
            "holo.title",
            Map.of(
                "id",
                id,
                "page",
                Integer.toString(selected + 1),
                "pages",
                Integer.toString(v.pages().size())),
            allowed);
    Runnable reopen = () -> hologram(p, id, selected, scroll);
    m.reopen = reopen;
    // Lines come first; the two "add" tiles follow them as content, never as footer controls.
    boolean canAdd = current.lines().size() < 32;
    int total = current.lines().size() + (canAdd ? 2 : 0);
    for (int i = scroll * 21; i < Math.min(total, (scroll + 1) * 21); i++) {
      int index = i;
      if (i >= current.lines().size()) {
        if (i == current.lines().size())
          tile(
              m,
              MenuStyle.CONTENT[i % 21],
              Material.WRITABLE_BOOK,
              "holo.add-text",
              "holo.add-text-lore",
              Map.of(),
              c ->
                  ask(
                      p,
                      "holo.prompt-text",
                      allowed,
                      text -> holoText(p, old, selected, -1, text, reopen),
                      reopen));
        else
          tile(
              m,
              MenuStyle.CONTENT[i % 21],
              Material.ITEM_FRAME,
              "holo.add-item",
              "holo.add-item-lore",
              Map.of(),
              c -> {
                var lines = new ArrayList<>(current.lines());
                lines.add(
                    dev.lovelace.loveessential.module.Holograms.item(
                        p.getInventory().getItemInMainHand()));
                var pages = new ArrayList<>(v.pages());
                pages.set(
                    selected,
                    new dev.lovelace.loveessential.api.HologramService.Page(
                        lines, current.action()));
                holoPages(p, old, pages, reopen);
              });
        continue;
      }
      var line = current.lines().get(i);
      boolean item = !line.item().isBlank();
      var lore = new ArrayList<Component>();
      lore.add(item ? lang.render("holo.item-line") : gameplay.holograms().text(line, p));
      if (item) lore.add(dev.lovelace.loveessential.module.Holograms.decode(line).displayName());
      lore.add(lang.render("holo.line-help"));
      entry(
          m,
          MenuStyle.CONTENT[i % 21],
          item
              ? dev.lovelace.loveessential.module.Holograms.decode(line).getType()
              : Material.PAPER,
          lang.render("holo.line", Map.of("number", Integer.toString(i + 1))),
          lore,
          c -> {
            if (c == ClickType.SHIFT_LEFT || c == ClickType.SHIFT_RIGHT) {
              int to = index + (c == ClickType.SHIFT_LEFT ? -1 : 1);
              if (to < 0 || to >= current.lines().size()) return;
              var lines = new ArrayList<>(current.lines());
              Collections.swap(lines, index, to);
              var pages = new ArrayList<>(v.pages());
              pages.set(
                  selected,
                  new dev.lovelace.loveessential.api.HologramService.Page(lines, current.action()));
              holoPages(p, old, pages, reopen);
            } else holoLine(p, old, selected, index, scroll);
          });
    }
    navigation(
        m,
        p,
        scroll,
        total,
        n -> hologram(p, id, selected, n),
        () -> places(p, "hologram", 0));
    put(m, 4, Material.COMPARATOR, "holo.appearance", "holo.appearance-help",
        c -> hologramAppearance(p, id, selected, scroll));
    tile(
        m,
        8,
        Material.BOOK,
        "holo.pages",
        "holo.pages-lore",
        Map.of("count", Integer.toString(v.pages().size())),
        c -> hologramPages(p, id, selected));
    put(
        m,
        50,
        Material.BARRIER,
        "gui.remove",
        "gui.click.delete",
        c ->
            confirm(
                p,
                "gui.remove",
                () -> gameplay.holograms().remove(p, old, () -> places(p, "hologram", 0)),
                reopen,
                allowed,
                id));
    MenuStyle.open(p, m.inventory);
  }

  public void hologramAppearance(Player p, String id, int page, int scroll) {
    var old = gameplay.holograms().get(id)
        .orElseThrow(() -> new IllegalArgumentException("errors.not-found"));
    var v = old.value();
    int selected = Math.clamp(page, 0, v.pages().size() - 1);
    Predicate<Player> allowed = who -> admin(who) && plugin.module("hologram")
        && gameplay.holograms().get(id).map(s -> s.revision() == old.revision()).orElse(false);
    var m = menu(p, "holo.appearance-title", Map.of("id", id), allowed);
    Runnable reopen = () -> hologramAppearance(p, id, selected, scroll);
    m.reopen = reopen;
    entry(
        m,
        MenuStyle.slot(0, 5),
        Material.BLACK_DYE,
        lang.render("holo.background", Map.of("value", String.format("%08X", v.background()))),
        List.of(lang.render("holo.background-help"), lang.render("gui.separator"), lang.render("gui.click.edit")),
        c ->
            request(
                p,
                "holo.prompt-background",
                "80000000",
                String.format("%08X", v.background()),
                allowed,
                text -> {
                  if (!text.matches("[0-9a-fA-F]{8}"))
                    throw new IllegalArgumentException("errors.input");
                  holoSave(
                      p,
                      old,
                      v.position(),
                      v.pages(),
                      (int) Long.parseLong(text, 16),
                      v.shadow(),
                      v.spacing(),
                      v.range(),
                      reopen);
                },
                reopen));
    entry(
        m,
        MenuStyle.slot(1, 5),
        Material.GLOWSTONE_DUST,
        lang.render("holo.shadow", Map.of("value", lang.text(v.shadow() ? "holo.on" : "holo.off"))),
        List.of(lang.render("holo.shadow-help"), lang.render("gui.separator"), lang.render("gui.click.switch")),
        c ->
            holoSave(
                p,
                old,
                v.position(),
                v.pages(),
                v.background(),
                !v.shadow(),
                v.spacing(),
                v.range(),
                reopen));
    entry(
        m,
        MenuStyle.slot(2, 5),
        Material.STRING,
        lang.render("holo.spacing", Map.of("value", Double.toString(v.spacing()))),
        List.of(lang.render("holo.spacing-help"), lang.render("gui.separator"), lang.render("gui.click.edit")),
        c ->
            request(
                p,
                "holo.prompt-spacing",
                "0.3",
                Double.toString(v.spacing()),
                allowed,
                text ->
                    holoSave(
                        p,
                        old,
                        v.position(),
                        v.pages(),
                        v.background(),
                        v.shadow(),
                        Double.parseDouble(text),
                        v.range(),
                        reopen),
                reopen));
    entry(
        m,
        MenuStyle.slot(3, 5),
        Material.ENDER_EYE,
        lang.render("holo.range", Map.of("value", Double.toString(v.range()))),
        List.of(lang.render("holo.range-help"), lang.render("gui.separator"), lang.render("gui.click.edit")),
        c ->
            request(
                p,
                "holo.prompt-range",
                "48",
                Double.toString(v.range()),
                allowed,
                text ->
                    holoSave(
                        p,
                        old,
                        v.position(),
                        v.pages(),
                        v.background(),
                        v.shadow(),
                        v.spacing(),
                        Double.parseDouble(text),
                        reopen),
                reopen));
    entry(
        m,
        MenuStyle.slot(4, 5),
        Material.COMPASS,
        lang.render("gui.move"),
        List.of(
            lang.render(
                "holo.position",
                Map.of(
                    "x",
                    Double.toString(v.position().x()),
                    "y",
                    Double.toString(v.position().y()),
                    "z",
                    Double.toString(v.position().z()))),
            lang.render("holo.move-help"),
            lang.render("holo.move-adjust")),
        c -> {
          var at =
              c == ClickType.SHIFT_LEFT || c == ClickType.SHIFT_RIGHT
                  ? v.position().location().add(0, c == ClickType.SHIFT_LEFT ? .25 : -.25, 0)
                  : p.getLocation().add(0, 2, 0);
          holoSave(
              p,
              old,
              dev.lovelace.loveessential.api.Position.of(at),
              v.pages(),
              v.background(),
              v.shadow(),
              v.spacing(),
              v.range(),
              reopen);
        });
    navigation(m, p, 0, 0, n -> {}, () -> hologram(p, id, selected, scroll));
    MenuStyle.open(p, m.inventory);
  }

  /** Page manager: pages and their editing actions belong to the work zone. */
  public void hologramPages(Player p, String id, int selected) {
    var old =
        gameplay
            .holograms()
            .get(id)
            .orElseThrow(() -> new IllegalArgumentException("errors.not-found"));
    var v = old.value();
    int page = Math.clamp(selected, 0, v.pages().size() - 1);
    var current = v.pages().get(page);
    Predicate<Player> allowed =
        who ->
            admin(who)
                && plugin.module("hologram")
                && gameplay
                    .holograms()
                    .get(id)
                    .map(s -> s.revision() == old.revision())
                    .orElse(false);
    var m = menu(p, "holo.pages-title", Map.of("id", id), allowed);
    Runnable reopen = () -> hologramPages(p, id, page);
    m.reopen = reopen;
    int count = v.pages().size();
    int create = count < 16 ? 1 : 0;
    int total = count + create + 1 + (count > 1 ? 1 : 0);
    entry(
        m,
        MenuStyle.slot(count + create, total),
        Material.COMMAND_BLOCK,
        lang.render("holo.action"),
        List.of(
            lang.render(
                "holo.action-value",
                Map.of(
                    "value",
                    current.action() == null
                        ? lang.text("holo.page-next")
                        : current.action().type() + " " + current.action().args())),
            lang.render("holo.action-help")),
        c ->
            request(
                p,
                "holo.prompt-action",
                "recipes",
                current.action() != null ? current.action().args().getOrDefault("value", "") : "",
                allowed,
                text -> {
                  var pages = new ArrayList<>(v.pages());
                  var action =
                      text.equalsIgnoreCase("reset")
                          ? null
                          : new dev.lovelace.loveessential.api.Action(
                              "command", Map.of("value", text));
                  pages.set(
                      page,
                      new dev.lovelace.loveessential.api.HologramService.Page(
                          current.lines(), action));
                  holoPages(p, old, pages, reopen);
                },
                reopen));
    if (v.pages().size() > 1)
      put(
          m,
          MenuStyle.slot(count + create + 1, total),
          Material.RED_DYE,
          "holo.delete-page",
          "gui.click.delete",
          c ->
              confirm(
                  p,
                  "holo.delete-page",
                  () -> {
                    var pages = new ArrayList<>(v.pages());
                    pages.remove(page);
                    holoPages(
                        p, old, pages, () -> hologramPages(p, id, Math.max(0, page - 1)));
                  },
                  reopen,
                  allowed,
                  Integer.toString(page + 1)));
    for (int i = 0; i < v.pages().size(); i++) {
      int index = i;
      boolean chosen = i == page;
      tile(
          m,
          MenuStyle.slot(i, total),
          Material.PAPER,
          chosen ? "holo.page-entry-selected" : "holo.page-entry",
          chosen ? "holo.page-lore-selected" : "holo.page-lore",
          Map.of(
              "number", Integer.toString(i + 1),
              "count", Integer.toString(v.pages().get(i).lines().size())),
          c -> {
            if (!chosen) hologramPages(p, id, index);
            else {
              // Return through Back so the manager is not stacked under the editor, then open the
              // editor on the page that was chosen here.
              MenuStyle.back(p);
              hologram(p, id, page, 0);
            }
          });
    }
    if (v.pages().size() < 16)
      tile(
          m,
          MenuStyle.slot(count, total),
          Material.BOOK,
          "holo.add-page",
          "holo.add-page-lore",
          Map.of(),
          c -> {
            var pages = new ArrayList<>(v.pages());
            pages.add(new dev.lovelace.loveessential.api.HologramService.Page(List.of(), null));
            holoPages(p, old, pages, () -> hologramPages(p, id, pages.size() - 1));
          });
    navigation(m, p, 0, v.pages().size() + 1, n -> {}, () -> hologram(p, id, page, 0));
    MenuStyle.open(p, m.inventory);
  }

  private void holoLine(
      Player p,
      dev.lovelace.loveessential.api.HologramService.Snapshot old,
      int page,
      int index,
      int scroll) {
    var v = old.value();
    var current = v.pages().get(page);
    var line = current.lines().get(index);
    Runnable back = () -> hologram(p, v.id(), page, scroll);
    Predicate<Player> allowed =
        who ->
            admin(who)
                && plugin.module("hologram")
                && gameplay
                    .holograms()
                    .get(v.id())
                    .map(s -> s.revision() == old.revision())
                    .orElse(false);
    var m = menu(p, "holo.line-title", Map.of("number", Integer.toString(index + 1)), allowed);
    var preview =
        List.of(
            line.item().isBlank()
                ? gameplay.holograms().text(line, p)
                : lang.render("holo.item-line"));
    entry(m, 19, Material.PAPER, lang.render("holo.preview"), preview, c -> {});
    put(
        m,
        20,
        Material.WRITABLE_BOOK,
        "holo.edit-text",
        "holo.text-help",
        c ->
            request(
                p,
                "holo.prompt-text",
                lang.text("holo.text-example"),
                line.item().isBlank() ? lang.text(line.textKey()) : "",
                allowed,
                text -> holoText(p, old, page, index, text, back),
                back));
    put(
        m,
        22,
        Material.ITEM_FRAME,
        "holo.replace-item",
        "holo.item-help",
        c -> {
          var lines = new ArrayList<>(current.lines());
          lines.set(
              index,
              dev.lovelace.loveessential.module.Holograms.item(
                  p.getInventory().getItemInMainHand()));
          var pages = new ArrayList<>(v.pages());
          pages.set(
              page,
              new dev.lovelace.loveessential.api.HologramService.Page(lines, current.action()));
          holoPages(p, old, pages, back);
        });
    put(
        m,
        24,
        Material.BARRIER,
        "gui.remove",
        "gui.click.delete",
        c ->
            confirm(
                p,
                "gui.remove",
                () -> {
                  var lines = new ArrayList<>(current.lines());
                  lines.remove(index);
                  var pages = new ArrayList<>(v.pages());
                  pages.set(
                      page,
                      new dev.lovelace.loveessential.api.HologramService.Page(
                          lines, current.action()));
                  holoPages(p, old, pages, back);
                },
                back,
                allowed,
                Integer.toString(index + 1)));
    for (int direction : new int[] {-1, 1})
      if (index + direction >= 0 && index + direction < current.lines().size())
        put(
            m,
            direction < 0 ? 30 : 32,
            Material.ARROW,
            direction < 0 ? "holo.up" : "holo.down",
            "holo.reorder-help",
            c -> {
              var lines = new ArrayList<>(current.lines());
              Collections.swap(lines, index, index + direction);
              var pages = new ArrayList<>(v.pages());
              pages.set(
                  page,
                  new dev.lovelace.loveessential.api.HologramService.Page(lines, current.action()));
              holoPages(p, old, pages, back);
            });
    navigation(m, p, 0, 0, n -> {}, back);
    MenuStyle.open(p, m.inventory);
  }

  public void places(Player p, String kind, int page) {
    if (kind.equals("portal")) {
      gameplay.portals().list(p, page);
      return;
    }
    Predicate<Player> allowed =
        who -> plugin.module(kind) && (!Set.of("portal", "hologram").contains(kind) || admin(who));
    var m =
        menu(
            p, "gui.places-title", Map.of("kind", lang.text("gui.module-labels." + kind)), allowed);
    var names = gameplay.names(p, kind);
    for (int i = page * 21; i < Math.min(names.size(), (page + 1) * 21); i++) {
      String id = names.get(i);
      entry(
          m,
          MenuStyle.slot(i % 21, Math.min(21, names.size() - page * 21)),
          Material.ENDER_PEARL,
          lang.render("gui.label", Map.of("name", id)),
          List.of(lang.render("gui.separator"), lang.render("gui.click.open")),
          c -> {
            if (kind.equals("home") || kind.equals("spawn")) command(p, kind + " " + id);
            else if (kind.equals("hologram")) hologram(p, id, 0, 0);
            else place(p, kind, id);
          });
    }
    navigation(m, p, page, names.size(), n -> places(p, kind, n), () -> home(p));
    if (kind.equals("hologram"))
      put(
          m,
          50,
          Material.LIME_DYE,
          "gui.add",
          "holo.create-help",
          c -> hologramCommand(p, new String[] {"create"}));
    else if (kind.equals("portal"))
      put(
          m,
          50,
          Material.LIME_DYE,
          "gui.add",
          "holo.portal-create-help",
          c -> command(p, "portal create"));
    else if (!kind.equals("spawn") || admin(p))
      put(
          m,
          50,
          Material.LIME_DYE,
          "gui.add",
          "gui.click.edit",
          c ->
              ask(
                  p,
                  "gui.prompt-id",
                  allowed,
                  id -> {
                    if (!id.matches("[a-z0-9_-]{1,48}"))
                      throw new IllegalArgumentException("validation.id");
                    if (kind.equals("hologram"))
                      ask(
                          p,
                          "gui.prompt-text",
                          allowed,
                          text -> command(p, "hologram create " + text),
                          () -> places(p, kind, page));
                    else
                      command(
                          p,
                          switch (kind) {
                            case "home" -> "sethome " + id;
                            case "spawn" -> "setspawn " + id;
                            default -> "portal create " + id;
                          });
                  },
                  () -> places(p, kind, page)));
    if (kind.equals("portal"))
      put(m, 4, Material.WOODEN_AXE, "gui.pos1", "gui.click.run", c -> command(p, "portal pos1"));
    MenuStyle.open(p, m.inventory);
  }

  private void place(Player p, String kind, String id) {
    var m = menu(p, "gui.place-title", Map.of("id", id), who -> admin(who) && plugin.module(kind));
    put(
        m,
        20,
        Material.COMPASS,
        kind.equals("portal") ? "gui.destination" : "gui.move",
        "gui.click.run",
        c -> command(p, kind + (kind.equals("portal") ? " destination " : " move ") + id));
    put(
        m,
        24,
        Material.BARRIER,
        "gui.remove",
        "gui.click.delete",
        c ->
            confirm(
                p,
                "gui.remove",
                () -> command(p, kind + " delete " + id),
                () -> place(p, kind, id),
                this::admin,
                id));
    navigation(m, p, 0, 0, n -> {}, () -> places(p, kind, 0));
    MenuStyle.open(p, m.inventory);
  }

  public void skin(Player p) {
    Predicate<Player> allowed = who -> plugin.module("skin");
    var m = menu(p, "gui.skin-title", Map.of(), allowed);
    put(
        m,
        20,
        Material.PLAYER_HEAD,
        "gui.skin-name",
        "gui.click.edit",
        c -> ask(p, "gui.prompt-skin", allowed, name -> command(p, "skin " + name), () -> skin(p)));
    put(
        m,
        24,
        Material.SUNFLOWER,
        "gui.skin-reset",
        "gui.click.run",
        c -> command(p, "skin " + p.getName()));
    navigation(m, p, 0, 0, n -> {}, () -> commands(p, 0));
    MenuStyle.open(p, m.inventory);
  }

  /** The sixteen palette heads of the customization menu, in the order of its grid. */
  private static final java.util.LinkedHashMap<String, String> NICK_COLORS = nickColors();

  private static java.util.LinkedHashMap<String, String> nickColors() {
    var map = new java.util.LinkedHashMap<String, String>();
    map.put("black", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvY2ZhNGRkYTZkMTlhMWZlMmQ5ODhkNjVkZWM1MzQyOTUwNTMwODE2NmM5MDY3YjY4YTQ3NzBjYTVjNDM2Y2Y5NCJ9fX0=");
    map.put("dark_blue", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvM2YzZTQwNjI5MTE3NGQyNGNkZjBmOTUzZjhhMTc0YTgyYmIzNDg5ZGNlOGY2NzlhNDQzZWYxYWFlMDE2OTA2MSJ9fX0=");
    map.put("dark_green", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNmRlZDQxYjU4NTZiZjhiNWVmMDY2MGEyZmY2ZTA3ODA5NmQ5OTg1NzAxNjZiNzc2ZmQ2YjFiYTRjZDA5MDhmNCJ9fX0=");
    map.put("dark_aqua", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvMWZhZGY3NDFhYjc2Y2QzNjIwYWQxNjEzMDAyMDJkN2I1OWEzMzA1MWU1OTY3ZTRiNjE5NGJhYzQwYmIyODBmZiJ9fX0=");
    map.put("dark_red", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZTkxMjdjYjdiZDNhOTg5ZDcyYzJlNWM0MjZlMWNjMTQ0NmI1ZTZkZTc0MTRkNDI3ODNmMmZlNmJhZGIxNzdkNCJ9fX0=");
    map.put("dark_purple", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYmE5NGNiMjVkZTYyOGNhMzU5YjJmNmVhNWE4ODY4Y2JlMjY1OTVlZWRiMmJmZmI3NTA5NjdhZDFlZTE4NTAifX19");
    map.put("gold", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZWUzMDQ4MGVkMjgzNGY1YjdjYzgxZGNiMWRjN2U0NzY2NzkyNDMwYzQ5ZGFkNGRiY2QxMGE5M2M1ZTE0NTdiYyJ9fX0=");
    map.put("gray", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNTUyODhkZGM5MTFhNzVmNzdjM2E1ZDMzNjM2NWE4ZjhiMTM5ZmE1MzkzMGI0YjZlZTEzOTg3NWM4MGNlMzY2YyJ9fX0=");
    map.put("dark_gray", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYWRmMjFmNTMyMTIyNTY2YWY4OTNkYTI3ODgwYTFiNjA5NWMzNTcxMmYyOWEzNzhjZmVjYzdmZTJiMTMyOGFiNCJ9fX0=");
    map.put("blue", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZjFhZjQ2ZmViZDQ1YzBmNGQ4MWU4ZmExYjY2YjI3NWQ4OWUyNzJiMmFkNTVjOTc4NTUzYTk5YzczM2UxZmYifX19");
    map.put("green", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNzc0NzJkNjA4ODIxZjQ1YTg4MDUzNzZlYzBjNmZmY2I3ODExNzgyOWVhNWY5NjAwNDFjMmEwOWQxMGUwNGNiNCJ9fX0=");
    map.put("aqua", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvMTYzZTY2NDZmMWMwZDQxZmQzYmY1NTg0YTFjZTA0NGY1YzQ2ZDU5ODI1OGRiNDYyMTYxMTc4NTlmNTdhZjE5NyJ9fX0=");
    map.put("red", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNjk1M2IxMmEwOTQ2YjYyOWI0YzA4ODlkNDFmZDI2ZWQyNmZiNzI5ZDRkNTE0YjU5NzI3MTI0YzM3YmI3MGQ4ZCJ9fX0=");
    map.put("light_purple", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZjk3MDEyZWQ2YTkyYjA1ZWEwZjE5NDk1MDc0ODU0NGUwNzViYWEyODc4MWNhMzczZDFiMjdlMjhjMjY5NTNjIn19fQ==");
    map.put("yellow", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNGQ5MDUyNjlhY2NhYjI0YjExOTI0ZWJhOGJkOTI5OTFiOGQ4NWNlNDI3NjAyN2ExNjM2YzkzMWI2ZDA2Yzg5ZSJ9fX0=");
    map.put("white", "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvY2ZhNGRkYTZkMTlhMWZlMmQ5ODhkNjVkZWM1MzQyOTUwNTMwODE2NmM5MDY3YjY4YTQ3NzBjYTVjNDM2Y2Y5NCJ9fX0=");
    return map;
  }

  /** Grid of the palette: two rows of seven, then two heads on the last row. */
  private static final int[] NICK_COLOR_SLOTS = {
    19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34, 39, 41
  };

  /** The player's active mark from LoveSubnames, or a dash when that plugin or the mark is absent. */
  private static String currentSuffix(Player p) {
    if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return "Пометки недоступны";
    String value =
        me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(p, "%lovesubnames_current%");
    return value == null || value.isBlank() || value.startsWith("%") ? "Пометка не выбрана" : value;
  }

  /** Customization menu (the reference design): sixteen colours, the suffix catalogue and a reset. */
  /** The nickname menu opened on its own (/nick): no opener to go back to. */
  public void nickname(Player p) {
    nickname(p, "");
  }

  /** The command each player's nickname menu returns to, kept while they edit (colours, gradients, reset). */
  private final Map<UUID, String> nicknameBack = new java.util.concurrent.ConcurrentHashMap<>();

  /** Redraws the nickname menu after an edit or from a child menu, keeping the opener's Back. */
  private void nicknameAgain(Player p) {
    nickname(p, nicknameBack.getOrDefault(p.getUniqueId(), ""));
  }

  /**
   * The nickname menu. {@code back} is the command its Back button runs when another plugin opened it
   * (LoveSubnames' Personalization menu passes its own return command), so Back returns there, not to nothing.
   */
  public void nickname(Player p, String back) {
    nicknames.settings(p);
    var m = menu(p, "nick.title", Map.of(), nicknames::canUse);
    if (back.isBlank()) {
      nicknameBack.remove(p.getUniqueId());
      // Back is the profile whichever section the player came from.
      m.back = () -> profileBack(p);
    } else {
      nicknameBack.put(p.getUniqueId(), back);
      m.back = () -> {
        // Going back completes the way: the nickname menu must not stay behind as the opener's parent.
        MenuStyle.forget(p);
        Bukkit.dispatchCommand(p, back);
      };
    }
    // MenuNavigation supplies the profile parent only when it was actually opened.
    String plain = nicknames.values(p.getUniqueId()).getOrDefault("nickname_plain", p.getName());
    var preview = dev.lovelace.loveessential.module.Nicknames.render(plain, List.of());
    var current = nicknames.display(p);
    String suffix = currentSuffix(p);
    m.inventory.setItem(
        0,
        dev.lovelace.loveessential.module.PlayerProfiles.head(
            p,
            lang.renderText(lang.text("nick.head"), Map.of("name", p.getName())),
            lang.lines("nick.head-lore").stream()
                .map(line -> lang.renderText(line, Map.of("suffix", suffix), Map.of("preview", current)))
                .toList()));
    m.actions.put(0, click -> Bukkit.dispatchCommand(p, "loveessential:profile"));
    // The four personalization sections on their fixed slots (the nick colour has nothing to filter or sort).
    personalizationHeader(m, p, PersonalizationSections.Section.NICK);
    int index = 0;
    for (var color : NICK_COLORS.entrySet()) {
      String name = color.getKey();
      var shade = dev.lovelace.loveessential.module.Nicknames.color(name);
      var title = lang.render("nick.colors." + name).append(lang.render("nick.color-suffix")).color(shade);
      var sample = dev.lovelace.loveessential.module.Nicknames.render(plain, List.of(name));
      var lore =
          lang.lines("nick.color-lore").stream()
              .map(line -> lang.renderText(line, Map.of(), Map.of("preview", sample)))
              .toList();
      int slot = NICK_COLOR_SLOTS[index++];
      m.inventory.setItem(slot, MenuStyle.head(color.getValue(), title, lore));
      m.actions.put(slot, click -> nicknameChange(p, "color", name));
    }
    // Extra footer button: standard() moves it next to Back. Shown only while the player has a colour or a
    // gradient of their own (owner request 2026-11-08): with the default colour there is nothing to reset, and an
    // empty slot becomes glass.
    if (hasOwnColor(nicknames.values(p.getUniqueId()))) {
      m.inventory.setItem(
          50,
          MenuStyle.head(
              "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvOGVlN2I0YTMyMDJiNWI1OWVkYWMxNDk3N2IzMTg4OTBhNGM3NzVmMTFkNGJlZTA1MzQ4YjFhNmNiOTQyOWYxYiJ9fX0=",
              lang.render("nick.reset-color"),
              lang.lines("nick.reset-color-lore").stream().map(l -> lang.renderText(l, Map.of())).toList()));
      m.actions.put(50, click -> nicknameChange(p, "color", "reset"));
    }
    MenuStyle.open(p, m.inventory);
  }

  /** Whether the nickname values say the player picked a colour or gradient (the default colour is not "own"). */
  static boolean hasOwnColor(Map<String, String> values) {
    return values != null && !values.getOrDefault("nickname_colors", "").isBlank();
  }

  private void nicknameChange(Player p, String... args) {
    complete(p, nicknames.change(p, p, args), () -> nicknameAgain(p), false);
  }

  private void nicknameColors(Player p) {
    Predicate<Player> allowed = who -> nicknames.canUse(who);
    var m = menu(p, "nick.color", Map.of(), allowed);
    var colors =
        net.kyori.adventure.text.format.NamedTextColor.NAMES.keys().stream().sorted().toList();
    for (int i = 0; i < colors.size(); i++) {
      String color = colors.get(i);
      entry(
          m,
          MenuStyle.slot(i, colors.size()),
          Material.WHITE_DYE,
          lang.render("nick.colors." + color)
              .color(dev.lovelace.loveessential.module.Nicknames.color(color)),
          List.of(
              dev.lovelace.loveessential.module.Nicknames.render(
                  nicknames.values(p.getUniqueId()).getOrDefault("nickname_plain", p.getName()),
                  List.of(color)),
              lang.render("gui.separator"),
              lang.render("gui.click.run")),
          c -> nicknameChange(p, "color", color));
    }
    put(
        m,
        50,
        Material.WRITABLE_BOOK,
        "nick.custom-color",
        "gui.click.edit",
        c ->
            ask(
                p,
                "nick.prompt-color",
                allowed,
                value -> nicknameChange(p, "color", value),
                () -> nicknameColors(p)));
    navigation(m, p, 0, 0, n -> {}, () -> nicknameAgain(p));
    MenuStyle.open(p, m.inventory);
  }

  private void nicknameGradients(Player p, int page) {
    Predicate<Player> allowed = who -> nicknames.canUse(who);
    var m = menu(p, "nick.gradient", Map.of(), allowed);
    var section = plugin.getConfig().getConfigurationSection("nickname.gradients");
    var keys =
        section == null ? List.<String>of() : section.getKeys(false).stream().sorted().toList();
    int count = Math.max(0, Math.min(21, keys.size() - page * 21));
    for (int i = 0; i < count; i++) {
      String key = keys.get(page * 21 + i);
      var colors = section.getStringList(key);
      String plain = nicknames.values(p.getUniqueId()).getOrDefault("nickname_plain", p.getName());
      var preview = dev.lovelace.loveessential.module.Nicknames.render(plain, colors);
      entry(
          m,
          MenuStyle.slot(i, count),
          Material.FIREWORK_STAR,
          lang.contains("nick.gradients." + key)
              ? lang.render("nick.gradients." + key)
              : lang.render("gui.label", Map.of("name", key)),
          List.of(preview, lang.render("gui.separator"), lang.render("gui.click.run")),
          c -> {
            var args = new ArrayList<String>();
            args.add("gradient");
            args.addAll(colors);
            nicknameChange(p, args.toArray(String[]::new));
          });
    }
    put(
        m,
        50,
        Material.WRITABLE_BOOK,
        "nick.custom-gradient",
        "gui.click.edit",
        c ->
            ask(
                p,
                "nick.prompt-gradient",
                allowed,
                value -> {
                  var args = new ArrayList<>(List.of("gradient"));
                  args.addAll(Arrays.asList(value.trim().split("\\s+")));
                  nicknameChange(p, args.toArray(String[]::new));
                },
                () -> nicknameGradients(p, page)));
    navigation(m, p, page, keys.size(), n -> nicknameGradients(p, n), () -> nicknameAgain(p));
    MenuStyle.open(p, m.inventory);
  }

  public void commands(Player p, int page) {
    var names = plugin.getDescription().getCommands().keySet().stream().sorted().toList();
    var m = menu(p, "gui.commands", Map.of(), who -> true);
    for (int i = page * 21; i < Math.min(names.size(), (page + 1) * 21); i++) {
      String name = names.get(i);
      entry(
          m,
          MenuStyle.slot(i % 21, Math.min(21, names.size() - page * 21)),
          Material.BOOK,
          lang.render(
              "gui.command-name",
              Map.of("command", name.equals("loveessential") ? "lea" : "lea " + name)),
          List.of(
              lang.render("gui.command-help." + name),
              lang.render("gui.separator"),
              lang.render("gui.click.run")),
          c -> {
            switch (name) {
              case "loveessential" -> home(p);
              case "npc" -> npcList(p, 0);
              case "homes", "home", "delhome" -> {
                if (name.equals("delhome"))
                  ask(
                      p,
                      "gui.prompt-id",
                      who -> true,
                      id ->
                          confirm(
                              p,
                              "gui.remove",
                              () -> command(p, "delhome " + id),
                              () -> commands(p, page),
                              who -> true,
                              id),
                      () -> commands(p, page));
                else places(p, "home", 0);
              }
              case "portal", "hologram" -> places(p, name, 0);
              case "skin" -> skin(p);
              case "nick" -> nicknameAgain(p);
              case "speed", "gamemode" ->
                  request(
                      p,
                      name.equals("speed") ? "comfort.prompt-speed" : "comfort.prompt-mode",
                      name.equals("speed") ? "2" : "survival",
                      "",
                      who ->
                          plugin.module("utilities") && who.hasPermission("loveessential." + name),
                      value -> command(p, name + " " + value),
                      () -> commands(p, page));
              case "sethome", "setspawn", "reply" ->
                  ask(
                      p,
                      "gui.prompt-value",
                      who -> true,
                      input -> command(p, name + " " + input),
                      () -> commands(p, page));
              default -> command(p, name);
            }
          });
    }
    navigation(m, p, page, names.size(), n -> commands(p, n), () -> home(p));
    MenuStyle.open(p, m.inventory);
  }

  private void confirm(
      Player p, String title, Runnable action, Runnable back, Predicate<Player> allowed) {
    confirm(p, title, action, back, allowed, "");
  }

  private void confirm(
      Player p,
      String title,
      Runnable action,
      Runnable back,
      Predicate<Player> allowed,
      String object) {
    var m = menu(p, title, Map.of(), allowed);
    entry(
        m,
        22,
        Material.PAPER,
        lang.render("gui.label", Map.of("name", object)),
        List.of(lang.render("gui.confirm-warning")),
        c -> {});
    put(
        m,
        20,
        Material.LIME_CONCRETE,
        "gui.confirm",
        "gui.click.run",
        c -> {
          p.closeInventory();
          action.run();
        });
    put(m, 24, Material.RED_CONCRETE, "gui.cancel", "gui.click.open", c -> back.run());
    put(m, 52, Material.BARRIER, "gui.close", "gui.click.close", c -> p.closeInventory());
    MenuStyle.open(p, m.inventory);
  }

  public void clearInput(Player p) {
    cancelInput(p);
    wizard.cancelInput(p);
  }

  public void request(
      Player p,
      String key,
      String example,
      String current,
      Predicate<Player> allowed,
      Consumer<String> input,
      Runnable back) {
    ask(
        p,
        key,
        allowed,
        input,
        back,
        lang.render(
            key.startsWith("holo.")
                ? "input-extra.hologram-context"
                : key.startsWith("comfort.")
                    ? "input-extra.comfort-context"
                    : "content.recipe-input-context"),
        example,
        current);
  }

  private void ask(
      Player p, String key, Predicate<Player> allowed, Consumer<String> input, Runnable back) {
    ask(
        p,
        key,
        allowed,
        input,
        back,
        lang.render(
            key.startsWith("holo.")
                ? "input-extra.hologram-context"
                : "input.contexts." + key.replace('.', '-')),
        lang.contains("input.examples." + key.replace('.', '-'))
            ? lang.text("input.examples." + key.replace('.', '-'))
            : "",
        "");
  }

  private void ask(
      Player p,
      String key,
      Predicate<Player> allowed,
      Consumer<String> input,
      Runnable back,
      Component context,
      String example,
      String current) {
    if (!allowed.test(p) || !love.authenticated(p))
      throw new IllegalArgumentException("errors.permission");
    wizard.cancelInput(p);
    p.closeInventory();
    if (nativeUi != null) {
      nativeUi.show(
          p,
          context,
          lang.render(key),
          List.of(
              dev.lovelace.loveessential.dialog.NativeDialogs.Field.text(
                  "value", lang.render("gui.value", Map.of("value", example)), current, 2048)),
          List.of(
              new dev.lovelace.loveessential.dialog.NativeDialogs.Button(
                  "save",
                  lang.render("gui.confirm"),
                  v -> {
                    input.accept(v.get("value"));
                  }),
              new dev.lovelace.loveessential.dialog.NativeDialogs.Button(
                  "back", lang.render("common.back"), v -> back.run())),
          allowed);
      return;
    }
    var prompt =
        new Prompt(
            System.currentTimeMillis() + 180000,
            allowed,
            input,
            back,
            UUID.randomUUID().toString(),
            context,
            key,
            example,
            current);
    prompts.put(p.getUniqueId(), prompt);
    sendPrompt(p, prompt);
  }

  private void sendPrompt(Player p, Prompt prompt) {
    ChatPrompt.send(
        p,
        lang,
        prompt.token,
        prompt.context,
        lang.render(prompt.instructionKey),
        prompt.example,
        prompt.current);
  }

  public boolean cancelPrompt(Player p, String token) {
    var prompt = prompts.get(p.getUniqueId());
    if (prompt == null || !prompt.token.equals(token) || !ChatPrompt.owns(p.getUniqueId(), token))
      return false;
    return input(p, "cancel");
  }

  public boolean input(Player p, String value) {
    var prompt = prompts.remove(p.getUniqueId());
    if (prompt == null) return false;
    if (prompt.expires < System.currentTimeMillis()
        || !ChatPrompt.owns(p.getUniqueId(), prompt.token)) {
      lang.send(p, "input.expired");
      return true;
    }
    ChatPrompt.release(p.getUniqueId(), prompt.token);
    try {
      if (!plugin.ready() || !love.authenticated(p) || !prompt.allowed.test(p))
        throw new IllegalArgumentException("errors.permission");
      if (value.equalsIgnoreCase("cancel") || value.equalsIgnoreCase("отмена")) {
        lang.send(p, "input.cancelled");
        prompt.back.run();
      } else prompt.input.accept(value);
    } catch (RuntimeException failure) {
      error(p, failure);
      if (plugin.ready() && love.authenticated(p) && prompt.allowed.test(p)) {
        prompts.putIfAbsent(p.getUniqueId(), prompt);
        sendPrompt(p, prompts.get(p.getUniqueId()));
      }
    }
    return true;
  }

  private void number(Player p, String module, String path, Object value, Runnable back) {
    var m = menu(p, "settings-help.number-title", Map.of("path", settingName(path)), this::admin);
    m.inventory.setItem(
        22,
        MenuStyle.item(
            Material.COMPARATOR,
            lang.render("gui.label", Map.of("name", path)),
            List.of(
                lang.render("gui.value", Map.of("value", text(value))),
                lang.render("settings-help.number"))));
    double step = value instanceof Double || value instanceof Float ? .1 : 1;
    int[] changes = {-10, -5, -1, 1, 5, 10};
    for (int i = 0; i < changes.length; i++) {
      int delta = changes[i];
      entry(
          m,
          MenuStyle.slot(i, changes.length),
          delta < 0 ? Material.RED_DYE : Material.LIME_DYE,
          lang.render(
              "settings-help.change",
              Map.of(
                  "amount",
                  (delta > 0 ? "+" : "")
                      + java.math.BigDecimal.valueOf(delta * step)
                          .stripTrailingZeros()
                          .toPlainString())),
          List.of(lang.render("gui.click.run")),
          c -> {
            String next =
                java.math.BigDecimal.valueOf(((Number) value).doubleValue())
                    .add(java.math.BigDecimal.valueOf(delta * step))
                    .stripTrailingZeros()
                    .toPlainString();
            saveSetting(
                p,
                module,
                path,
                value,
                parse(value, next),
                () ->
                    number(
                        p,
                        module,
                        path,
                        dev.lovelace.loveessential.config.ModuleConfigs.view(
                                plugin.getConfig(), module)
                            .get(path),
                        back));
          });
    }
    put(
        m,
        50,
        Material.WRITABLE_BOOK,
        "gui.manual-input",
        "gui.click.edit",
        c ->
            ask(
                p,
                "gui.prompt-value",
                this::admin,
                input -> saveSetting(p, module, path, value, parse(value, input), back),
                () -> number(p, module, path, value, back),
                lang.render("gui.path", Map.of("path", path)),
                text(value),
                text(value)));
    navigation(m, p, 0, 0, n -> {}, back);
    MenuStyle.open(p, m.inventory);
  }

  private void complete(Player p, CompletableFuture<?> future, Runnable back, boolean adminOnly) {
    if (adminOnly && !admin(p)) throw new IllegalArgumentException("errors.permission");
    p.closeInventory();
    future.whenComplete(
        (v, e) ->
            main.execute(
                () -> {
                  if (!p.isOnline()) return;
                  if (e != null) error(p, e);
                  else lang.send(p, "gui.saved");
                  if (love.authenticated(p) && (!adminOnly || admin(p))) {
                    try {
                      back.run();
                    } catch (RuntimeException failure) {
                      error(p, failure);
                    }
                  }
                }));
  }

  private void error(Player p, Throwable e) {
    while (e.getCause() != null) e = e.getCause();
    lang.error(p, e);
    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, .4f, 1);
  }

  @EventHandler
  public void click(InventoryClickEvent e) {
    if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
    e.setCancelled(true);
    if (!(e.getWhoClicked() instanceof Player p)) return;
    if (e.getRawSlot() < 0 || e.getRawSlot() >= 54) return;
    var action = m.actions.get(e.getRawSlot());
    if (action == null) return;
    ClickType click = e.getClick();
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              if (!p.isOnline()
                  || p.getOpenInventory().getTopInventory() == null
                  || p.getOpenInventory().getTopInventory().getHolder() != m) return;
              try {
                if (!plugin.ready() || !love.authenticated(p) || !m.allowed.test(p))
                  throw new IllegalArgumentException("errors.permission");
                MenuStyle.action(p, () -> action.accept(click));
              } catch (RuntimeException ex) {
                error(p, ex);
              }
            });
  }

  @EventHandler
  public void drag(InventoryDragEvent e) {
    if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
  }

  @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
  public void chat(AsyncChatEvent e) {
    var prompt = prompts.get(e.getPlayer().getUniqueId());
    if (prompt == null) return;
    if (!ChatPrompt.owns(e.getPlayer().getUniqueId(), prompt.token)) {
      prompts.remove(e.getPlayer().getUniqueId(), prompt);
      return;
    }
    if (prompt.expires < System.currentTimeMillis()) {
      prompts.remove(e.getPlayer().getUniqueId(), prompt);
      e.setCancelled(true);
      main.execute(() -> lang.send(e.getPlayer(), "input.expired"));
      return;
    }
    e.setCancelled(true);
    String value = PlainTextComponentSerializer.plainText().serialize(e.message());
    main.execute(
        () -> {
          if (prompts.get(e.getPlayer().getUniqueId()) == prompt
              && ChatPrompt.owns(e.getPlayer().getUniqueId(), prompt.token))
            input(e.getPlayer(), value);
        });
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    cancelInput(e.getPlayer());
    roots.remove(e.getPlayer().getUniqueId());
    vanishFilter.remove(e.getPlayer().getUniqueId());
    direct.remove(e.getPlayer().getUniqueId());
    dispatching.remove(e.getPlayer().getUniqueId());
    nicknameBack.remove(e.getPlayer().getUniqueId());
    joinQuitBack.remove(e.getPlayer().getUniqueId());
    joinQuitFilter.remove(e.getPlayer().getUniqueId());
    joinQuitSort.remove(e.getPlayer().getUniqueId());
    achievementSort.remove(e.getPlayer().getUniqueId());
    displayFilter.remove(e.getPlayer().getUniqueId());
    displaySort.remove(e.getPlayer().getUniqueId());
    npcFilter.remove(e.getPlayer().getUniqueId());
    npcSort.remove(e.getPlayer().getUniqueId());
  }

  public void close() {
    HandlerList.unregisterAll(this);
    prompts.forEach((id, prompt) -> ChatPrompt.release(id, prompt.token));
    prompts.clear();
    roots.clear();
    vanishFilter.clear();
    direct.clear();
    dispatching.clear();
  }
}
