package dev.lovelace.loveessential.calamity.event;

import dev.lovelace.loveessential.calamity.sky.DeviceCourse;
import dev.lovelace.loveessential.calamity.sky.PointHunt;
import dev.lovelace.loveessential.calamity.sky.SignalMeter;
import dev.lovelace.loveessential.calamity.sky.StarCourse;
import dev.lovelace.loveessential.calamity.sky.TelescopeCourse;
import dev.lovelace.loveessential.gui.MenuStyle;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.LoveEssentialPlugin;
import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.scheduler.BukkitTask;

/**
 * The mini-games of the meteorologist (2026-12-14). By night (meteors): tuning the telescope by clicking it, and a star search in a
 * small window. By day (rifts): tuning a device with Space/Shift and a hunt for three hidden points. A won game pays a forecast (the
 * exact place of the nearest undiscovered quiet event of the right kind) and closeness points with the meteorologist. A lost game
 * costs only a pause. The games open for a day after a paid talk ({@link #open}).
 *
 * <p>Everything here runs on the main thread: one timer ticks every session once per tick. State per player lives in
 * {@link #sessions} and is dropped on quit, death, leaving the place or a world change.
 */
final class SkyGames implements Listener {
  private static final MiniMessage MM = MiniMessage.miniMessage();
  private static final String GAMES_KEY = "calamity:games-until";
  private static final String TELESCOPE_KEY = "calamity.telescope";
  private static final UUID STATE_ID = new UUID(0L, 0xCA1A0002L);
  /** Work-zone slots (row 10-16 of the 27-slot window) where a star may shine. */
  private static final int[] STAR_SLOTS = {10, 11, 12, 13, 14, 15, 16};
  private static final int SIZE = 27, CLOSE = 26, START = 14, INFO = 12;

  /** What the games need from the event module; implemented by {@link WorldEvents}. */
  interface Host {
    EventSettings settings();

    boolean isNight(World world);

    boolean claimed(Location at);

    /** The place of the nearest quiet undiscovered event of the kind in the world of {@code from}, if any. */
    java.util.Optional<Location> forecast(Location from, boolean meteor);

    dev.lovelace.loveessential.api.LoveEssentialService service();
  }

  /** CANCEL ends a game without blame (dawn or dusk came); ABORT is the player walking away or closing the window. */
  private enum Result { CONTINUE, WON, LOST, ABORT, CANCEL }

  private abstract class Session {
    final UUID id;
    final Location origin;
    final boolean meteor;

    Session(Player p, boolean meteor) {
      this.id = p.getUniqueId();
      this.origin = p.getLocation().clone();
      this.meteor = meteor;
    }

    abstract Result tick(Player p);

    /** Whether the play has really begun: leaving after that counts as a loss, so a prize cannot be retried at once. */
    abstract boolean committed();

    /** Called once when the session ends in any way. */
    void end(Player p) {}
  }

  private final LoveEssentialPlugin plugin;
  private final Lang lang;
  private final Host host;
  private final dev.lovelace.loveessential.storage.SqliteStore store;
  private final Random random = new Random();
  private final Map<UUID, Session> sessions = new HashMap<>();
  private final Map<UUID, Long> gamesUntil = new HashMap<>();
  private final Map<UUID, Long> pauseUntil = new HashMap<>();
  private final java.util.function.LongSupplier clock;
  private Location telescope;
  private BukkitTask task;
  private boolean closed;

  SkyGames(LoveEssentialPlugin plugin, Lang lang, Host host, dev.lovelace.loveessential.storage.SqliteStore store, java.util.function.LongSupplier clock) {
    this.plugin = plugin;
    this.lang = lang;
    this.host = host;
    this.store = store;
    this.clock = clock;
  }

  void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    store.profile(STATE_ID, TELESCOPE_KEY).thenAccept(v -> Bukkit.getScheduler().runTask(plugin, () -> v.ifPresent(this::readTelescope)));
    Bukkit.getOnlinePlayers().forEach(this::load);
  }

  void close() {
    closed = true;
    if (task != null) task.cancel();
    for (var s : List.copyOf(sessions.values())) {
      Player p = Bukkit.getPlayer(s.id);
      s.end(p);
      if (p != null && p.getOpenInventory().getTopInventory().getHolder() instanceof StarsHolder) p.closeInventory();
    }
    sessions.clear();
    org.bukkit.event.HandlerList.unregisterAll(this);
  }

  // ---------------------------------------------------------------- state

  Location telescope() {
    return telescope;
  }

  void telescope(Location at) {
    telescope = at;
    store.profile(STATE_ID, TELESCOPE_KEY, at == null ? "" : at.getWorld().getName() + ";" + at.getBlockX() + ";" + at.getBlockY() + ";" + at.getBlockZ());
  }

  private void readTelescope(String text) {
    var parts = text.split(";");
    if (parts.length != 4) return;
    var w = Bukkit.getWorld(parts[0]);
    if (w == null) return;
    try {
      telescope = new Location(w, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
    } catch (NumberFormatException ignored) {
      // An unreadable telescope is simply "not set".
    }
  }

  private void load(Player p) {
    var api = host.service();
    if (api == null) return;
    UUID id = p.getUniqueId();
    api.profile(id, GAMES_KEY)
        .whenComplete(
            (value, error) ->
                Bukkit.getScheduler()
                    .runTask(
                        plugin,
                        () -> {
                          if (closed || error != null || value.isEmpty() || Bukkit.getPlayer(id) == null) return;
                          try {
                            gamesUntil.merge(id, Long.parseLong(value.get().trim()), Math::max);
                          } catch (NumberFormatException ignored) {
                            // An unreadable value counts as "closed".
                          }
                        }));
  }

  /** Opens the games for {@code games-hours} (the paid talk). The expiry is stored, so a restart does not eat what was paid. */
  void open(Player p) {
    long until = clock.getAsLong() + (long) (host.settings().dm("games-hours", 24) * 3_600_000L);
    gamesUntil.put(p.getUniqueId(), until);
    var api = host.service();
    if (api != null)
      api.profile(p.getUniqueId(), GAMES_KEY, Long.toString(until))
          .exceptionally(
              error -> {
                plugin.getLogger().warning("calamity games: opening not saved: " + error);
                return null;
              });
    msg(p, "calamity.meteo-g-opened", Map.of("hours", String.format(Locale.ROOT, "%.0f", host.settings().dm("games-hours", 24))));
  }

  private boolean isOpen(Player p) {
    return gamesUntil.getOrDefault(p.getUniqueId(), 0L) > clock.getAsLong();
  }

  private void msg(Player p, String key) {
    msg(p, key, Map.of());
  }

  /** The meteorologist speaks without the server prefix of {@code Lang#send}: it is a character, not a system line. */
  private void msg(Player p, String key, Map<String, String> vars) {
    p.sendMessage(lang.render(key, vars));
  }

  // ---------------------------------------------------------------- starting

  /** Why {@code p} cannot start a game now (a lang key suffix), or null. */
  private String problem(Player p, boolean needNight, boolean needDay) {
    if (sessions.containsKey(p.getUniqueId())) return "busy";
    if (!isOpen(p)) return "closed";
    if (pauseUntil.getOrDefault(p.getUniqueId(), 0L) > clock.getAsLong()) return "pause";
    boolean night = host.isNight(p.getWorld());
    if (needNight && !night) return "not-night";
    if (needDay && night) return "not-day";
    return null;
  }

  private void pause(Player p) {
    // Pauses of players who left survive their quit, so the map is swept here instead (it only holds players who played).
    pauseUntil.values().removeIf(until -> until <= clock.getAsLong());
    pauseUntil.put(p.getUniqueId(), clock.getAsLong() + (long) (host.settings().dm("game-cooldown-minutes", 20) * 60_000L));
  }

  /** The command: by night a star search, by day the device or the point hunt. */
  void startByTime(Player p) {
    boolean night = host.isNight(p.getWorld());
    String problem = problem(p, false, false);
    if (problem != null) {
      tell(p, problem);
      return;
    }
    if (night) startStars(p);
    else if (random.nextBoolean()) startDevice(p);
    else startPoints(p);
  }

  private void tell(Player p, String problem) {
    long left = Math.max(1, (pauseUntil.getOrDefault(p.getUniqueId(), 0L) - clock.getAsLong()) / 60_000L);
    msg(p, "calamity.meteo-g-" + problem, Map.of("minutes", Long.toString(left)));
  }

  private void begin(Player p, Session s) {
    sessions.put(s.id, s);
    if (task == null) task = Bukkit.getScheduler().runTaskTimer(plugin, this::tickAll, 1, 1);
  }

  private void tickAll() {
    for (var it = sessions.values().iterator(); it.hasNext(); ) {
      Session s = it.next();
      Player p = Bukkit.getPlayer(s.id);
      Result r;
      if (p == null || p.isDead() || !p.getWorld().equals(s.origin.getWorld())) r = Result.ABORT;
      else {
        try {
          r = s.tick(p);
        } catch (RuntimeException error) {
          plugin.getLogger().warning("calamity games: session failed: " + error);
          r = Result.ABORT;
        }
      }
      if (r == Result.CONTINUE) continue;
      it.remove();
      finish(s, p, r);
    }
    if (sessions.isEmpty() && task != null) {
      task.cancel();
      task = null;
    }
  }

  private void finish(Session s, Player p, Result r) {
    s.end(p);
    // Walking away or closing the window after the play began is a loss with the usual pause; only a quit-free, blameless end is free.
    if (r == Result.ABORT && s.committed()) r = Result.LOST;
    if (p == null) return;
    closeWindow(p);
    switch (r) {
      case WON -> {
        pause(p);
        msg(p, "calamity.meteo-g-won");
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.2f);
        reward(p, s.meteor);
      }
      case LOST -> {
        pause(p);
        msg(p, "calamity.meteo-g-lost");
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.8f, 0.8f);
      }
      default -> msg(p, "calamity.meteo-g-abort");
    }
  }

  /** Closes the star window on the next tick: closing an inventory inside its own click or close event is unsafe. */
  private void closeWindow(Player p) {
    if (!(p.getOpenInventory().getTopInventory().getHolder() instanceof StarsHolder)) return;
    Bukkit.getScheduler().runTask(plugin, () -> {
      if (p.isOnline() && p.getOpenInventory().getTopInventory().getHolder() instanceof StarsHolder) p.closeInventory();
    });
  }

  /**
   * The prize: the exact place of the nearest undiscovered quiet event of the kind, and closeness points. The forecast does not
   * mark the event as found, so it stays a secret of the player who earned it. Closeness goes through LoveContracts' admin command
   * (no API dependency); without that plugin the forecast is still paid.
   */
  private void reward(Player p, boolean meteor) {
    var place = host.forecast(p.getLocation(), meteor);
    if (place.isPresent()) {
      var at = place.get();
      msg(p, "calamity.meteo-g-forecast", Map.of("kind", lang.text(meteor ? "calamity.meteo-kind-meteor" : "calamity.meteo-kind-rift"),
          "x", Integer.toString(at.getBlockX()), "y", Integer.toString(at.getBlockY()), "z", Integer.toString(at.getBlockZ())));
    } else msg(p, "calamity.meteo-g-forecast-none");
    var contracts = Bukkit.getPluginCommand("lovecontractsadmin");
    if (contracts != null)
      Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "lovecontractsadmin relate " + p.getName() + " meteorologist meteorologist-game Метеоролог");
  }

  // ---------------------------------------------------------------- bar

  private static Component bar(double marker, double centre, double half, boolean markerInZone) {
    int cells = 16;
    int at = Math.min(cells - 1, (int) (marker * cells));
    var sb = new StringBuilder();
    for (int i = 0; i < cells; i++) {
      double mid = (i + 0.5) / cells;
      String color = i == at ? (markerInZone ? "yellow" : "white") : Math.abs(mid - centre) <= half ? "green" : "dark_red";
      sb.append('<').append(color).append(">█</").append(color).append('>');
    }
    return MM.deserialize("<dark_gray>[</dark_gray>" + sb + "<dark_gray>]</dark_gray>");
  }

  private static Component signalBar(int signal) {
    int cells = 16, filled = Math.round(signal / 100f * cells);
    String color = signal >= 95 ? "green" : signal >= 50 ? "yellow" : "gold";
    var sb = new StringBuilder();
    for (int i = 0; i < cells; i++) sb.append(i < filled ? "<" + color + ">█</" + color + ">" : "<dark_gray>█</dark_gray>");
    return MM.deserialize("<dark_gray>[</dark_gray>" + sb + "<dark_gray>]</dark_gray> <gray>" + signal + "%");
  }

  private void actionBar(Player p, String key, Map<String, String> vars, Map<String, Component> parts) {
    p.sendActionBar(lang.renderText(lang.text(key), vars, parts));
  }

  // ---------------------------------------------------------------- telescope (night, click on the bound block)

  private final class TelescopeSession extends Session {
    final TelescopeCourse course;
    final double range;

    boolean pushed;

    @Override
    boolean committed() {
      return pushed;
    }

    TelescopeSession(Player p) {
      super(p, true);
      var e = host.settings();
      course = new TelescopeCourse(new TelescopeCourse.Rules(e.im("telescope.rounds-per-stage", 2), e.dm("telescope.half-width", 0.14),
          e.dm("telescope.shrink", 0.012), e.dm("telescope.min-half-width", 0.07), e.dm("telescope.friction", 0.88),
          e.dm("telescope.friction-step", 0.01), e.im("telescope.hold-ticks", 14), e.im("telescope.hold-step", 3),
          e.im("telescope.limit-ticks", 400), e.dm("telescope.impulse", 0.012)), random);
      range = e.dm("telescope.range", 6);
    }

    @Override
    Result tick(Player p) {
      if (!host.isNight(p.getWorld())) return Result.CANCEL;
      if (telescope == null || !p.getWorld().equals(telescope.getWorld()) || p.getLocation().distanceSquared(telescope) > range * range) return Result.ABORT;
      var outcome = course.tick();
      if (outcome == TelescopeCourse.Outcome.ROUND_WON) {
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.9f, 1.0f + course.round() * 0.08f);
        if (course.round() % Math.max(1, host.settings().im("telescope.rounds-per-stage", 2)) == 0)
          msg(p, "calamity.meteo-g-stage-" + course.stage());
      }
      if (outcome == TelescopeCourse.Outcome.WON) return Result.WON;
      if (outcome == TelescopeCourse.Outcome.LOST) return Result.LOST;
      if ((origin.getWorld().getGameTime() & 1) == 0) {
        boolean in = Math.abs(course.position() - course.centre()) <= course.halfWidth();
        actionBar(p, "calamity.meteo-g-telescope",
            Map.of("stage", lang.text("calamity.meteo-g-stage-name-" + course.stage()), "round", Integer.toString(course.round() + 1), "total", Integer.toString(course.total())),
            Map.of("bar", bar(course.position(), course.centre(), course.halfWidth(), in)));
      }
      return Result.CONTINUE;
    }
  }

  private boolean sameBlock(Location a, org.bukkit.block.Block b) {
    return a != null && a.getWorld().equals(b.getWorld()) && a.getBlockX() == b.getX() && a.getBlockY() == b.getY() && a.getBlockZ() == b.getZ();
  }

  /** Right click turns the telescope one way, left click the other; the first click of a closed game explains what is missing. */
  @EventHandler(priority = EventPriority.HIGH)
  public void telescopeClick(PlayerInteractEvent event) {
    if (closed || telescope == null || event.getHand() != EquipmentSlot.HAND) return;
    var block = event.getClickedBlock();
    if (block == null || !sameBlock(telescope, block)) return;
    boolean right = event.getAction() == Action.RIGHT_CLICK_BLOCK;
    if (!right && event.getAction() != Action.LEFT_CLICK_BLOCK) return;
    event.setCancelled(true);
    Player p = event.getPlayer();
    if (sessions.get(p.getUniqueId()) instanceof TelescopeSession s) {
      s.course.push(right ? 1 : -1);
      s.pushed = true;
      p.playSound(p.getLocation(), Sound.BLOCK_COPPER_BULB_TURN_ON, 0.4f, right ? 1.3f : 0.8f);
      return;
    }
    if (!right) return;
    String problem = problem(p, true, false);
    if (problem != null) {
      tell(p, problem);
      return;
    }
    begin(p, new TelescopeSession(p));
    msg(p, "calamity.meteo-g-telescope-start");
  }

  // ---------------------------------------------------------------- stars (night, small window)

  private final class StarsHolder implements InventoryHolder {
    private Inventory inventory;

    @Override
    public Inventory getInventory() {
      return inventory;
    }
  }

  private final class StarsSession extends Session {
    final StarsHolder holder = new StarsHolder();
    final Inventory inventory;
    StarCourse course;
    boolean playing;

    @Override
    boolean committed() {
      return playing;
    }

    StarsSession(Player p) {
      super(p, true);
      inventory = Bukkit.createInventory(holder, SIZE, lang.render("calamity.meteo-g-stars-title"));
      holder.inventory = inventory;
      tutorial();
    }

    /** First page: what to do and a start button (two work-zone elements: slots 12 and 14). */
    private void tutorial() {
      MenuStyle.frame(inventory);
      inventory.setItem(CLOSE, MenuStyle.button(lang, Material.BARRIER, "gui.close", "gui.click.close"));
      inventory.setItem(INFO, MenuStyle.button(lang, Material.BOOK, "calamity.meteo-g-stars-info", "calamity.meteo-g-stars-info-lore"));
      inventory.setItem(START, MenuStyle.button(lang, Material.NETHER_STAR, "calamity.meteo-g-stars-begin", "calamity.meteo-g-stars-begin-lore"));
    }

    void play() {
      var e = host.settings();
      course = new StarCourse(new StarCourse.Rules(e.im("stars.count", 3), e.im("stars.window-ticks", 30), e.im("stars.shrink", 6),
          e.im("stars.min-window", 10), e.im("stars.min-gap", 15), e.im("stars.max-gap", 35)), STAR_SLOTS.length, random);
      playing = true;
      for (int slot : STAR_SLOTS) inventory.setItem(slot, null);
      inventory.setItem(INFO, null);
      inventory.setItem(START, null);
    }

    @Override
    Result tick(Player p) {
      if (!(p.getOpenInventory().getTopInventory().getHolder() instanceof StarsHolder)) return Result.ABORT;
      if (!playing) return Result.CONTINUE;
      var outcome = course.tick();
      if (outcome == StarCourse.Outcome.STAR) {
        inventory.setItem(STAR_SLOTS[course.star()], MenuStyle.item(Material.NETHER_STAR, lang.render("calamity.meteo-g-star"), List.of()));
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.5f);
      } else if (outcome == StarCourse.Outcome.LOST) return Result.LOST;
      return Result.CONTINUE;
    }

    Result click(Player p, int slot) {
      if (!playing) {
        if (slot == START) play();
        return Result.CONTINUE;
      }
      int index = -1;
      for (int i = 0; i < STAR_SLOTS.length; i++) if (STAR_SLOTS[i] == slot) index = i;
      if (index < 0) return Result.CONTINUE;
      int star = course.star();
      var outcome = course.click(index);
      if (outcome == StarCourse.Outcome.LOST) return Result.LOST;
      inventory.setItem(STAR_SLOTS[star], null);
      p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 0.8f + course.found() * 0.3f);
      return outcome == StarCourse.Outcome.WON ? Result.WON : Result.CONTINUE;
    }
  }

  private void startStars(Player p) {
    var s = new StarsSession(p);
    begin(p, s);
    p.openInventory(s.inventory);
  }

  @EventHandler
  public void starsClick(InventoryClickEvent event) {
    if (!(event.getInventory().getHolder() instanceof StarsHolder holder)) return;
    event.setCancelled(true);
    if (!(event.getWhoClicked() instanceof Player p) || closed) return;
    if (event.getClickedInventory() != event.getInventory()) return;
    if (!(sessions.get(p.getUniqueId()) instanceof StarsSession s) || s.holder != holder) return;
    int slot = event.getRawSlot();
    if (slot == CLOSE) {
      closeWindow(p);
      return;
    }
    var result = s.click(p, slot);
    if (result != Result.CONTINUE) {
      sessions.remove(p.getUniqueId());
      finish(s, p, result);
    }
  }

  @EventHandler
  public void starsDrag(InventoryDragEvent event) {
    if (event.getInventory().getHolder() instanceof StarsHolder) event.setCancelled(true);
  }

  /** Closing the window ends the game without a pause and without a prize. */
  @EventHandler
  public void starsClose(InventoryCloseEvent event) {
    if (closed || !(event.getInventory().getHolder() instanceof StarsHolder holder)) return;
    var s = sessions.get(event.getPlayer().getUniqueId());
    if (s instanceof StarsSession stars && stars.holder == holder) {
      sessions.remove(event.getPlayer().getUniqueId());
      if (event.getPlayer() instanceof Player p) finish(stars, p, Result.ABORT);
    }
  }

  // ---------------------------------------------------------------- device (day)

  private final class DeviceSession extends Session {
    final DeviceCourse course;

    @Override
    boolean committed() {
      return true;
    }

    DeviceSession(Player p) {
      super(p, false);
      var e = host.settings();
      course = new DeviceCourse(new DeviceCourse.Rules(e.im("device.rounds", 5), e.im("device.period", 40), e.im("device.period-step", 4),
          e.im("device.min-period", 16), e.dm("device.half-width", 0.12), e.dm("device.shrink", 0.012), e.dm("device.min-half-width", 0.06),
          e.im("device.misses", 2)), random);
    }

    @Override
    Result tick(Player p) {
      if (host.isNight(p.getWorld())) return Result.CANCEL;
      double dx = p.getLocation().getX() - origin.getX(), dz = p.getLocation().getZ() - origin.getZ();
      if (dx * dx + dz * dz > 100) return Result.ABORT;
      course.tick();
      double marker = course.marker();
      boolean in = Math.abs(marker - course.centre()) <= course.halfWidth();
      actionBar(p, "calamity.meteo-g-device",
          Map.of("button", lang.text("calamity.meteo-g-key-" + course.key().name().toLowerCase(Locale.ROOT)), "round", Integer.toString(course.round() + 1),
              "total", Integer.toString(course.rounds()), "misses", Integer.toString(course.missed())),
          Map.of("bar", bar(marker, course.centre(), course.halfWidth(), in)));
      return Result.CONTINUE;
    }

    Result press(Player p, DeviceCourse.Key key) {
      var outcome = course.press(key);
      switch (outcome) {
        case HIT -> p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.9f, 1.0f + course.round() * 0.1f);
        case MISS -> p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.7f, 0.8f);
        default -> {}
      }
      return outcome == DeviceCourse.Outcome.WON ? Result.WON : outcome == DeviceCourse.Outcome.LOST ? Result.LOST : Result.CONTINUE;
    }
  }

  private void startDevice(Player p) {
    begin(p, new DeviceSession(p));
    msg(p, "calamity.meteo-g-device-start");
  }

  private void press(Player p, DeviceCourse.Key key) {
    if (closed || !(sessions.get(p.getUniqueId()) instanceof DeviceSession s)) return;
    var result = s.press(p, key);
    if (result != Result.CONTINUE) {
      sessions.remove(p.getUniqueId());
      finish(s, p, result);
    }
  }

  @EventHandler
  public void jump(PlayerJumpEvent event) {
    press(event.getPlayer(), DeviceCourse.Key.JUMP);
  }

  @EventHandler
  public void sneak(PlayerToggleSneakEvent event) {
    if (event.isSneaking()) press(event.getPlayer(), DeviceCourse.Key.SNEAK);
  }

  // ---------------------------------------------------------------- three points (day)

  private final class PointsSession extends Session {
    final PointHunt hunt;
    final List<Location> points;
    final long limit;
    long age;
    final double range;

    @Override
    boolean committed() {
      return true;
    }

    PointsSession(Player p, List<Location> points) {
      super(p, false);
      var e = host.settings();
      this.points = points;
      this.hunt = new PointHunt(new PointHunt.Rules(points.size(), e.im("points.hold-ticks", 40), e.im("points.signal-to-hold", 95)));
      this.limit = e.im("points.limit-ticks", 3600);
      this.range = e.dm("points.signal-range", 40);
    }

    @Override
    Result tick(Player p) {
      if (host.isNight(p.getWorld())) return Result.CANCEL;
      if (++age > limit) return Result.LOST;
      Location target = points.get(hunt.reached());
      double dx = p.getLocation().getX() - target.getX(), dz = p.getLocation().getZ() - target.getZ();
      int signal = SignalMeter.strength(Math.sqrt(dx * dx + dz * dz), range, 3);
      var outcome = hunt.tick(signal, p.isSneaking());
      if (outcome == PointHunt.Outcome.POINT) {
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.0f, 1.4f);
        msg(p, "calamity.meteo-g-point", Map.of("n", Integer.toString(hunt.reached()), "total", Integer.toString(hunt.points())));
      }
      if (outcome == PointHunt.Outcome.WON) return Result.WON;
      if ((age & 1) == 0)
        actionBar(p, "calamity.meteo-g-points",
            Map.of("n", Integer.toString(hunt.reached() + 1), "total", Integer.toString(hunt.points()), "hold", Integer.toString(hunt.held() * 100 / Math.max(1, hunt.holdTicks())),
                "seconds", Long.toString(Math.max(0, (limit - age) / 20))),
            Map.of("bar", signalBar(signal)));
      // A faint tick sound that quickens near the point: the signal can be heard as well as seen.
      if (signal > 0 && age % Math.max(4, 24 - signal / 5) == 0) p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 0.3f, 0.6f + signal / 100f);
      return Result.CONTINUE;
    }
  }

  private void startPoints(Player p) {
    var e = host.settings();
    int count = Math.max(1, e.im("points.count", 3));
    double min = e.dm("points.min-distance", 25), max = Math.max(min + 1, e.dm("points.max-distance", 60));
    var places = new ArrayList<Location>();
    World world = p.getWorld();
    for (int i = 0, attempts = 0; i < count && attempts < 40; attempts++) {
      double angle = random.nextDouble() * Math.PI * 2, dist = min + random.nextDouble() * (max - min);
      int x = (int) Math.round(p.getLocation().getX() + Math.cos(angle) * dist), z = (int) Math.round(p.getLocation().getZ() + Math.sin(angle) * dist);
      // Only loaded chunks: asking the height of an unloaded one would load it on the tick.
      if (!world.isChunkLoaded(x >> 4, z >> 4) || !world.getWorldBorder().isInside(new Location(world, x, 64, z))) continue;
      var at = new Location(world, x + 0.5, world.getHighestBlockYAt(x, z) + 1, z + 0.5);
      if (host.claimed(at)) continue;
      places.add(at);
      i++;
    }
    if (places.size() < count) {
      msg(p, "calamity.meteo-g-no-place");
      return;
    }
    begin(p, new PointsSession(p, places));
    msg(p, "calamity.meteo-g-points-start", Map.of("total", Integer.toString(count)));
  }

  // ---------------------------------------------------------------- lifecycle events

  @EventHandler
  public void join(org.bukkit.event.player.PlayerJoinEvent event) {
    load(event.getPlayer());
  }

  @EventHandler
  public void quit(PlayerQuitEvent event) {
    UUID id = event.getPlayer().getUniqueId();
    var left = sessions.remove(id);
    // Leaving in the middle of a game is a loss too; an unexpired pause survives a relog (it only forgets what has run out).
    if (left != null && left.committed()) pause(event.getPlayer());
    gamesUntil.remove(id);
    if (pauseUntil.getOrDefault(id, 0L) <= clock.getAsLong()) pauseUntil.remove(id);
  }
}
