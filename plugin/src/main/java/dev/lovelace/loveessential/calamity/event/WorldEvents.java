package dev.lovelace.loveessential.calamity.event;

import dev.lovelace.loveessential.gui.OwnContent;
import com.google.gson.Gson;
import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.MainThread;
import dev.lovelace.loveessential.api.*;
import dev.lovelace.loveessential.api.HologramService.*;
import dev.lovelace.loveessential.calamity.CalamityRules;
import dev.lovelace.loveessential.calamity.CalamitySettings;
import dev.lovelace.loveessential.calamity.event.EventRules.*;
import dev.lovelace.loveessential.calamity.event.EventState.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.storage.SqliteStore;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

/**
 * Meteorites and rifts: world events in a quiet and a loud flavour. All world access is on the main
 * thread and bounded: one place of work per event (a crater of radius 3-5 or a crack of 5-7 blocks,
 * plain setBlock, no FAWE), checks every 20-40 ticks, effects only for players within 35-50 blocks,
 * and every event has a lifetime after which its blocks go back and its mobs are removed.
 *
 * <p>Nothing here is allowed to leave the world changed: each block's original is recorded before the
 * change and saved before it is made ({@link BlockLedger}); on shutdown and on the next start the
 * originals are restored. Chance and limit arithmetic is in {@link EventRules}.
 */
public final class WorldEvents implements Listener, AutoCloseable {
  private static final Gson GSON = new Gson();
  private static final UUID STATE_ID = new UUID(0L, 0xCA1A0002L);
  private static final String STATE_KEY = "calamity.events";
  private static final String OBSERVATION_KEY = "calamity:astrologer-observation";
  private static final String ROLE_TAG = "tag.calamity-role";
  private static final String HOLO_PREFIX = "calamity-rift-";

  // ---------------------------------------------------------------- runtime model

  /** One live event. */
  abstract static class Ev {
    final String id;
    final Flavour flavour;
    final World world;
    int x, y, z;
    final BlockLedger ledger = new BlockLedger();
    final Set<UUID> participants = new HashSet<>();
    final Set<UUID> mobs = new HashSet<>();
    final Set<String> paid = new HashSet<>();
    final double offX, offZ;
    /** A mega event: summoned by a ritual only, much bigger, with a boss at its end. */
    boolean mega;
    long age;
    /** The plan has been written to the store; nothing is placed before that. */
    boolean armed;
    boolean found;
    /** Floating name tag and the glowing core marker (display entities, never saved with the world). */
    UUID labelId, markerId;
    long announceAt = -1;
    boolean announced;
    /** Chunks of the footprint, computed once from the ledger. */
    long[] chunks;

    Ev(String id, Flavour flavour, World world, int x, int y, int z, Random random) {
      this.id = id;
      this.flavour = flavour;
      this.world = world;
      this.x = x;
      this.y = y;
      this.z = z;
      this.offX = random.nextDouble() * 100 - 50;
      this.offZ = random.nextDouble() * 100 - 50;
    }

    abstract String kind();

    abstract String stageName();

    Location center() {
      return new Location(world, x + 0.5, y + 1, z + 0.5);
    }
  }

  static final class Meteor extends Ev {
    MeteorStage stage = MeteorStage.INCOMING;
    long warnMs, fallMs, lifetimeMs;
    long cooledAge = -1, endAge = -1;
    long wetCheckAge, nextFxAge;
    /** Cooling progress: grows while a large enough share of the body is wet. */
    EventRules.ProgressMeter cool;
    int coreX, coreY, coreZ;
    long nextJetAge, jetUntil;
    Location jetFrom;
    org.bukkit.util.Vector jetWay;
    final Set<UUID> jetHit = new HashSet<>();
    /** The visible body of the meteorite (a ball of hot blocks); the core is its highest block. */
    final List<int[]> body = new ArrayList<>();
    /** Blocks of the body with open air or water beside them: only these can ever be wet. Recomputed after a mega phase carves the body. */
    List<int[]> shell;
    boolean impacted, lootGiven, raidPlanned, raidStarted, raidDone;
    long raidAt, raidEndAge;
    int raidRemaining;
    int fires;
    int rim;
    int megaPhase, megaPhases;
    /** Radius of the meteorite ball: how big the falling fireball is drawn. */
    int bodyR = 5;
    long nextPhaseAge;
    UUID witherId;
    boolean witherDead;
    BukkitTask fall;

    Meteor(String id, Flavour f, World w, int x, int y, int z, Random r) {
      super(id, f, w, x, y, z, r);
    }

    @Override
    String kind() {
      return "meteor";
    }

    @Override
    String stageName() {
      return stage.name().toLowerCase(Locale.ROOT);
    }
  }

  static final class Rift extends Ev {
    RiftStage stage = RiftStage.INCOMING;
    long warnMs, lifetimeMs, wavesMs, closingMs, lingerMs;
    long sealedAge = -1;
    boolean axisX;
    final List<int[]> cells = new ArrayList<>();
    long nextWaveAge, nextGroanAge, nextShakeAge, nextGuardAge;
    /** The core of the rift on its floor: {x, y, z}. It splits only after every guard is dead. */
    int[] core;
    int coreHits, coreMax;
    long lastHitAge = -100_000;
    /** Guards of the core: ids of the living, and how many have died (a missing entity is not a dead one). */
    final List<UUID> guards = new ArrayList<>();
    int guardsTotal, guardsDead;
    boolean finalWave;
    int baseY, seed, growths, maxGrowths;
    long nextEruptionAge;
    boolean wardensOut;
    /** Columns already dug, {@code (x << 32) ^ z}, so growth never digs one twice. */
    final Set<Long> columns = new HashSet<>();
    org.bukkit.block.data.BlockData floorData;
    /** The block of the whole bottom of the pit: the same as the heart, so the core is no longer the only different block. */
    org.bukkit.block.data.BlockData bottomData;
    CompletableFuture<?> holo = CompletableFuture.completedFuture(null);

    Rift(String id, Flavour f, World w, int x, int y, int z, Random r) {
      super(id, f, w, x, y, z, r);
    }

    @Override
    String kind() {
      return "rift";
    }

    @Override
    String stageName() {
      return stage.name().toLowerCase(Locale.ROOT);
    }
  }

  private record Chain(String kind, Location near, long dueAt, Flavour flavour) {}

  // ---------------------------------------------------------------- fields

  private final LoveEssentialPlugin plugin;
  private final MainThread main;
  private final SqliteStore store;
  private final Lang lang;
  private final LoveBridge love;
  private final Supplier<CalamitySettings> settings;
  private final NamespacedKey tagKey;
  private final Random random = new Random();
  private final List<Meteor> meteors = new ArrayList<>();
  private final List<Rift> rifts = new ArrayList<>();
  private final List<Chain> chains = new ArrayList<>();
  private final Map<UUID, Long> observed = new HashMap<>();
  private final Set<UUID> afk = new HashSet<>();
  private final Set<UUID> vanished = new HashSet<>();
  private final Map<UUID, Long> warnedAt = new HashMap<>();
  private final List<Snap> orphans = new ArrayList<>();
  /** One ordered thread for encoding the state; daemon, so a crash never waits for it. */
  private final java.util.concurrent.ExecutorService encoder =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            var t = new Thread(r, "calamity-state-encoder");
            t.setDaemon(true);
            return t;
          });
  private LongSupplier clock = System::currentTimeMillis;
  private LoveEssentialService.Registration interaction;
  private BukkitTask task, fxTask;
  private boolean closed;
  private boolean loaded;
  private boolean swept;
  private long lastRun;
  private long lastSpawnCheck;
  private int sequence;
  /** The ritual altar (a block at the meteorologist) and the time of the last ritual; both survive restarts. */
  private Location altar;
  private long lastRitual;
  /** Mini-games of the meteorologist; created in start(), closed in close(). */
  private SkyGames games;
  private static final String ALTAR_KEY = "calamity.altar";
  private static final String RITUAL_KEY = "calamity.ritual";

  public WorldEvents(
      LoveEssentialPlugin plugin,
      MainThread main,
      SqliteStore store,
      Lang lang,
      LoveBridge love,
      Supplier<CalamitySettings> settings) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.love = love;
    this.settings = settings;
    this.tagKey = new NamespacedKey(plugin, "calamity_event");
  }

  private EventSettings cfg() {
    return settings.get().events;
  }

  // ---------------------------------------------------------------- lifecycle

  public void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    store
        .profile(STATE_ID, STATE_KEY)
        .whenComplete(
            (value, error) ->
                main.execute(
                    () -> {
                      if (closed) return;
                      if (error != null)
                        plugin.getLogger().warning("calamity events: state not loaded: " + error);
                      else value.ifPresent(this::recover);
                      sweepTagged();
                      loaded = true;
                    }));
    store.profile(STATE_ID, ALTAR_KEY).thenAccept(v -> main.execute(() -> v.ifPresent(this::readAltar)));
    store.profile(STATE_ID, RITUAL_KEY).thenAccept(v -> main.execute(() -> v.ifPresent(t -> {
      try {
        lastRitual = Long.parseLong(t.trim());
      } catch (NumberFormatException ignored) {
        // A damaged value only means "no cooldown".
      }
    })));
    var api = Bukkit.getServicesManager().load(LoveEssentialService.class);
    if (api != null)
      interaction = api.registerInteraction("calamity:astrologer", 100, this::meteorologistClick);
    Bukkit.getOnlinePlayers().forEach(this::loadObservation);
    games =
        new SkyGames(
            plugin,
            lang,
            new SkyGames.Host() {
              @Override
              public EventSettings settings() {
                return cfg();
              }

              @Override
              public boolean isNight(World world) {
                return EventRules.isNight(world.getTime());
              }

              @Override
              public boolean claimed(Location at) {
                return love.claimed(at);
              }

              @Override
              public java.util.Optional<Location> forecast(Location from, boolean meteor) {
                return forecastPlace(from, meteor);
              }

              @Override
              public LoveEssentialService service() {
                return WorldEvents.this.service();
              }
            },
            store,
            () -> clock.getAsLong());
    games.start();
    // NPCs bound while the role was still called "astrologer" are retagged once the NPC service has loaded.
    Bukkit.getScheduler().runTaskLater(plugin, this::retagMeteorologists, 100L);
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::run, 40, cfg().checkTicks);
    // 2026-12-15: the check above runs every 1.5 s, so particles tied to it looked sparse (owner); the effects get their own fast timer.
    fxTask = Bukkit.getScheduler().runTaskTimer(plugin, this::fx, 60, 4);
  }

  /** After a crash or restart nothing resumes: every recorded original goes back and the record is cleared. */
  private void recover(String json) {
    try {
      var read = GSON.fromJson(json, Saved.class);
      if (read == null) return;
      read.repair();
      for (Rec rec : read.events) {
        orphans.addAll(BlockLedger.restore(rec.blocks));
        // The hologram of a crashed rift is swept by id prefix once holograms have loaded.
      }
      var pending = BlockLedger.restore(read.orphans);
      orphans.addAll(pending);
      persist();
    } catch (RuntimeException e) {
      plugin.getLogger().warning("calamity events: stored state is unreadable: " + e);
    }
  }

  @Override
  public void close() {
    closed = true;
    if (task != null) task.cancel();
    if (fxTask != null) fxTask.cancel();
    if (interaction != null) interaction.close();
    if (games != null) games.close();
    for (var ev : all()) finish(ev, false);
    sweepTagged();
    org.bukkit.event.HandlerList.unregisterAll(this);
    if (loaded) {
      try {
        store.profile(STATE_ID, STATE_KEY, GSON.toJson(snapshot())).get(2, TimeUnit.SECONDS);
      } catch (Exception e) {
        plugin.getLogger().warning("calamity events: state not saved on shutdown: " + e);
      }
    }
    encoder.shutdown();
  }

  void clock(LongSupplier c) {
    this.clock = c;
  }

  private List<Ev> all() {
    var out = new ArrayList<Ev>(meteors);
    out.addAll(rifts);
    return out;
  }

  private Saved snapshot() {
    var saved = new Saved();
    for (Ev ev : all()) {
      var rec = new Rec();
      rec.id = ev.id;
      rec.kind = ev.kind();
      rec.world = ev.world.getName();
      rec.blocks = copyOf(ev.ledger.snaps());
      if (ev instanceof Rift) rec.hologram = HOLO_PREFIX + ev.id;
      saved.events.add(rec);
    }
    saved.orphans = copyOf(orphans);
    return saved;
  }

  /** Deep copy: a Snap is mutable (its owned list grows while an event runs), so a shallow list copy is not safe to encode on another thread. */
  private static List<Snap> copyOf(java.util.Collection<Snap> snaps) {
    var out = new ArrayList<Snap>(snaps.size());
    for (Snap s : snaps) {
      var c = new Snap();
      c.world = s.world;
      c.x = s.x;
      c.y = s.y;
      c.z = s.z;
      c.original = s.original;
      c.owned = new ArrayList<>(s.owned);
      c.custom = s.custom;
      out.add(c);
    }
    return out;
  }

  /**
   * Writes the record now; the returned future completes when it is stored. The copy is taken on the calling (main)
   * thread, the JSON encoding of thousands of blocks happens on one ordered thread: a second thread could finish a
   * later snapshot first and let an older state overwrite it in the store.
   */
  private CompletableFuture<Void> persist() {
    if (closed) return CompletableFuture.completedFuture(null);
    var snapshot = snapshot();
    return CompletableFuture.supplyAsync(() -> GSON.toJson(snapshot), encoder)
        .thenCompose(json -> store.profile(STATE_ID, STATE_KEY, json));
  }

  /** Saves the plan without placing anything; {@code after} runs once it is stored. An event whose plan cannot be saved is dropped. */
  private void persistThen(Ev ev, Runnable after) {
    persist()
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (closed || !all().contains(ev)) return;
                      if (error != null) {
                        plugin.getLogger().warning("calamity events: plan not saved, event dropped: " + error);
                        finish(ev, true);
                        return;
                      }
                      after.run();
                    }));
  }

  /** Saves the plan, then places the planned blocks and runs {@code after}; an event whose plan cannot be saved is dropped untouched. */
  private void commit(Ev ev, Runnable after) {
    persist()
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (closed || !all().contains(ev)) {
                        ev.ledger.discardPlanned();
                        return;
                      }
                      if (error != null) {
                        plugin.getLogger().warning("calamity events: plan not saved, event dropped: " + error);
                        ev.ledger.discardPlanned();
                        finish(ev, true);
                        return;
                      }
                      ev.ledger.applyPlanned();
                      after.run();
                    }));
  }

  // ---------------------------------------------------------------- players

  private List<Player> active() {
    var out = new ArrayList<Player>();
    for (Player p : Bukkit.getOnlinePlayers())
      if (p.getGameMode() != GameMode.SPECTATOR
          && !vanished.contains(p.getUniqueId())
          && !afk.contains(p.getUniqueId())
          && settings.get().worldAllowed(p.getWorld().getName())) out.add(p);
    return out;
  }

  private List<Player> near(World w, double x, double z, double radius) {
    var out = new ArrayList<Player>();
    double r2 = radius * radius;
    for (Player p : w.getPlayers()) {
      double dx = p.getLocation().getX() - x, dz = p.getLocation().getZ() - z;
      if (dx * dx + dz * dz <= r2 && !vanished.contains(p.getUniqueId())) out.add(p);
    }
    return out;
  }

  private boolean warned(Player p) {
    return EventRules.observationValid(
        observed.getOrDefault(p.getUniqueId(), 0L),
        clock.getAsLong(),
        cfg().dm("valid-hours", 6));
  }

  private boolean playerNear(Ev ev, double radius) {
    return !near(ev.world, ev.x, ev.z, radius).isEmpty();
  }

  // ---------------------------------------------------------------- main timer

  private void run() {
    if (closed || !plugin.ready() || !loaded) return;
    if (!plugin.module("calamities") || !cfg().enabled) {
      if (!all().isEmpty()) all().forEach(ev -> finish(ev, true));
      return;
    }
    try {
      long now = clock.getAsLong();
      long dt = lastRun == 0 ? 0 : Math.clamp(now - lastRun, 0, 5000);
      lastRun = now;
      var players = active();
      if (players.isEmpty()) return; // Time does not pass for events nobody can see.
      if (!swept) sweepHolograms();
      if (now - lastSpawnCheck >= cfg().i("spawn-check-seconds", 60) * 1000L) {
        lastSpawnCheck = now;
        spawnCheck(players);
      }
      for (var ev : all()) {
        if (!all().contains(ev)) continue;
        if (ev instanceof Meteor m) advance(m, dt, players);
        else if (ev instanceof Rift r) advance(r, dt, players);
        if (all().contains(ev)) found(ev, players);
      }
      chains.removeIf(c -> now >= c.dueAt && startChain(c, players));
    } catch (RuntimeException e) {
      plugin.getLogger().warning("calamity events: check failed: " + e);
    }
  }

  private void spawnCheck(List<Player> players) {
    var e = cfg();
    long checkMs = e.i("spawn-check-seconds", 60) * 1000L;
    for (String kind : List.of("meteor", "rift")) {
      for (boolean loud : List.of(true, false)) {
        if (!EventRules.canStart(count(kind), kind.equals("meteor") ? e.maxMeteors : e.maxRifts)) continue;
        double rate = e.rate(kind, loud);
        if (loud) rate *= EventRules.loudRateScale(players.size(), e.minOnlineLoud);
        if (!CalamityRules.roll(EventRules.chancePerCheck(rate, checkMs), random)) continue;
        create(kind, loud ? Flavour.LOUD : Flavour.QUIET, null, players, false);
      }
    }
  }

  private int count(String kind) {
    return kind.equals("meteor") ? meteors.size() : rifts.size();
  }

  private boolean startChain(Chain c, List<Player> players) {
    var e = cfg();
    if (!EventRules.canStart(count(c.kind), c.kind.equals("meteor") ? e.maxMeteors : e.maxRifts)) return true;
    if (c.near.getWorld() == null || !settings.get().worldAllowed(c.near.getWorld().getName())) return true;
    create(c.kind, c.flavour, c.near, players, false);
    return true;
  }

  // ---------------------------------------------------------------- creating events

  /** Result of an attempt to start an event: the event, or the lang key of why not. */
  public record Started(String id, String problem) {}

  private String nextId() {
    return Integer.toString(++sequence, 36) + Integer.toString(random.nextInt(1296), 36);
  }

  private Ev create(String kind, Flavour flavour, Location anchor, List<Player> players, boolean now) {
    return create(kind, flavour, anchor, players, now, false);
  }

  private Ev create(String kind, Flavour flavour, Location anchor, List<Player> players, boolean now, boolean mega) {
    var e = cfg();
    for (int attempt = 0; attempt < 24; attempt++) {
      Location spot = pickSpot(flavour, anchor, players, attempt, mega);
      if (spot == null) continue;
      Ev ev =
          kind.equals("meteor")
              ? planMeteor(spot.getWorld(), spot.getBlockX(), spot.getBlockZ(), flavour, now, mega)
              : planRift(spot.getWorld(), spot.getBlockX(), spot.getBlockZ(), flavour, now, mega);
      if (ev == null) continue;
      if (ev instanceof Meteor m) meteors.add(m);
      else rifts.add((Rift) ev);
      persistThen(ev, () -> ev.armed = true);
      if (ev instanceof Meteor m) enterMeteor(m, MeteorStage.INCOMING);
      else enterRift((Rift) ev, RiftStage.INCOMING);
      return ev;
    }
    return null;
  }

  private Location pickSpot(Flavour flavour, Location anchor, List<Player> players, int attempt, boolean mega) {
    var e = cfg();
    double min = e.d("site.min-distance", 25), max = e.d("site.max-distance", 45);
    if (anchor != null) {
      // 2026-12-12: the ring widens with every failed attempt, so a crowded area still finds some free ground.
      // A mega event reaches 28+ blocks from its middle, so its ring starts farther: the altar must not end up inside the gash.
      double angle = random.nextDouble() * Math.PI * 2, d = (mega ? 60 : 28) + random.nextDouble() * (20 + attempt * 4);
      return new Location(
          anchor.getWorld(), anchor.getX() + Math.cos(angle) * d, 64, anchor.getZ() + Math.sin(angle) * d);
    }
    if (players.isEmpty()) return null;
    if (flavour == Flavour.QUIET) {
      // 2026-12-14: quiet events appear only near a player (owner): he can stumble on them, nobody else hears of them for a while.
      var p = players.get(random.nextInt(players.size()));
      double angle = random.nextDouble() * Math.PI * 2, d = min + random.nextDouble() * (max - min + attempt * 3);
      var at = p.getLocation();
      return new Location(p.getWorld(), at.getX() + Math.cos(angle) * d, 64, at.getZ() + Math.sin(angle) * d);
    }
    // Loud: anywhere in a chunk that is already loaded (nothing is generated or loaded for it), far from every player.
    var p = players.get(random.nextInt(players.size()));
    var chunks = p.getWorld().getLoadedChunks();
    if (chunks.length == 0) return null;
    var chunk = chunks[random.nextInt(chunks.length)];
    int x = chunk.getX() * 16 + 4 + random.nextInt(8), z = chunk.getZ() * 16 + 4 + random.nextInt(8);
    if (!near(p.getWorld(), x, z, e.d("site.loud-min-distance", 100)).isEmpty()) return null;
    return new Location(p.getWorld(), x, 64, z);
  }

  private boolean chunksLoaded(World w, int minX, int minZ, int maxX, int maxZ) {
    for (int cx = minX >> 4; cx <= maxX >> 4; cx++)
      for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) if (!w.isChunkLoaded(cx, cz)) return false;
    return true;
  }

  private boolean claimedBox(World w, int minX, int minZ, int maxX, int maxZ) {
    int midX = (minX + maxX) / 2, midZ = (minZ + maxZ) / 2;
    int[][] points = {
      {minX, minZ}, {maxX, minZ}, {minX, maxZ}, {maxX, maxZ}, {midX, midZ}, {midX, minZ}, {midX, maxZ}, {minX, midZ}, {maxX, midZ}
    };
    for (int[] pt : points) {
      int y = w.getHighestBlockYAt(pt[0], pt[1]);
      if (love.claimed(new Location(w, pt[0], y, pt[1]))) return true;
    }
    return false;
  }

  /** Whether the place is free: clear of players, other events and claims. */
  private boolean freeSite(World w, int cx, int cz, int area) {
    var e = cfg();
    if (!settings.get().worldAllowed(w.getName())) return false;
    if (!chunksLoaded(w, cx - area, cz - area, cx + area, cz + area)) return false;
    if (!near(w, cx, cz, e.d("site.player-clearance", 20)).isEmpty()) return false;
    double gap = e.d("site.event-gap", 80);
    for (Ev other : all())
      if (other.world.equals(w) && Math.hypot(other.x - cx, other.z - cz) < gap) return false;
    return !claimedBox(w, cx - area, cz - area, cx + area, cz + area);
  }

  private static int top(World w, int x, int z) {
    return w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
  }

  private static boolean ground(Block b) {
    var m = b.getType();
    return m.isSolid() && !b.isLiquid() && !Tag.LOGS.isTagged(m) && !Tag.LEAVES.isTagged(m)
        && !(b.getState(false) instanceof TileState);
  }

  private static boolean removable(Block b) {
    return !b.isLiquid() && b.getType().getHardness() >= 0 && !(b.getState(false) instanceof TileState);
  }

  /** Clears a plant that stands on the ground; false when something else (liquid, a block) is in the way. */
  private static boolean clearAbove(Block above, BlockLedger ledger) {
    var m = above.getType();
    if (m.isAir()) return true;
    if (above.isLiquid() || !above.isPassable() || above.getState(false) instanceof TileState) return false;
    ledger.plan(above, Material.AIR.createBlockData());
    return true;
  }

  private Meteor planMeteor(World w, int cx, int cz, Flavour flavour, boolean now, boolean mega) {
    var e = cfg();
    int r = EventRules.craterRadius(mega ? e.i("mega.meteor.crater-radius", 10) : e.i("meteor.crater-radius", 8));
    int fire = Math.clamp(e.i("meteor.ignite-radius", 3), 1, EventRules.DEGRADE_MAX);
    // The ring of scorched ground is checked for claims too: nothing is touched outside the checked area.
    int zone = Math.clamp(e.i("meteor.scorch-radius", 6), 0, 10);
    if (!freeSite(w, cx, cz, r + Math.max(fire, zone) + 1)) return null;
    int topC = top(w, cx, cz);
    var m = new Meteor(nextId(), flavour, w, cx, topC, cz, random);
    m.mega = mega;
    m.rim = r;
    int maxDepth = (int) Math.ceil(r * 0.6);
    // A column that cannot be dug (water, a tree, a chest) is skipped instead of cancelling the whole crater;
    // only a crater that lost too much of its area, or its middle, is refused.
    int total = 0, skipped = 0;
    for (int dx = -r; dx <= r; dx++)
      for (int dz = -r; dz <= r; dz++) {
        double d = Math.hypot(dx, dz);
        if (d > r + 0.3) continue;
        total++;
        int x = cx + dx, z = cz + dz, t = top(w, x, z);
        int depth = Math.max(1, (int) Math.round(maxDepth * (1 - Math.pow(Math.min(1, d / r), 2))));
        if (!diggable(w, x, t, z, depth)) {
          if (d < 2) return null;
          skipped++;
          continue;
        }
        for (int k = 0; k < depth; k++) m.ledger.plan(w.getBlockAt(x, t - k, z), Material.AIR.createBlockData());
        clearAbove(w.getBlockAt(x, t + 1, z), m.ledger);
      }
    if (skipped > total * 0.2) return null;
    // 2026-12-13: the meteorite itself is a ball about 10 blocks across, half buried in the crater; its top block is the core.
    int br = mega ? EventRules.megaBody(e.i("mega.meteor.body-radius", 10)) : Math.clamp(e.i("meteor.body-radius", 5), 2, 8);
    // 2026-12-15 (owner): the ball sat on top of the crater. Its centre now lies below the surface, so about half of it is buried.
    int bcy = topC - (int) Math.round(br * 0.45);
    m.bodyR = br;
    var hotBody = Material.matchMaterial(e.s("meteor.hot-material", "MAGMA_BLOCK"));
    var shellData = (hotBody != null && hotBody.isBlock() ? hotBody : Material.MAGMA_BLOCK).createBlockData();
    var rock = Material.BLACKSTONE.createBlockData();
    for (int dx = -br; dx <= br; dx++)
      for (int dy = -br; dy <= br; dy++)
        for (int dz = -br; dz <= br; dz++) {
          double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
          if (d > br + 0.2) continue;
          var b = w.getBlockAt(cx + dx, bcy + dy, cz + dz);
          if (!removable(b)) continue;
          m.ledger.plan(b, d > br - 1.5 && random.nextInt(3) > 0 ? shellData : random.nextInt(3) == 0 ? shellData : rock);
          m.body.add(new int[] {b.getX(), b.getY(), b.getZ()});
        }
    m.coreX = cx;
    // 2026-12-20 (owner): the core lies INSIDE the meteorite, in the middle of the ball, and glows by pulses (see meteorFx).
    m.coreY = bcy;
    m.coreZ = cz;
    // 2026-12-22 (owner): the core is several blocks, a cross of seven exactly in the middle of the ball.
    for (int[] c : coreCells(m)) {
      var core = w.getBlockAt(c[0], c[1], c[2]);
      if (!removable(core)) return null;
      m.ledger.plan(core, shellData);
    }
    impactZone(m, topC, zone);
    boolean loud = flavour == Flavour.LOUD;
    m.warnMs = loud && !now ? (mega ? e.i("mega.warn-seconds", 30) : e.i("meteor.warn-seconds", 75)) * 1000L : 0;
    m.fallMs = loud ? (mega ? 7000 : 4000) : 0;
    m.lifetimeMs = m.warnMs + (mega ? e.i("mega.meteor.lifetime-minutes", 30) : e.i("meteor.lifetime-minutes", 25)) * 60_000L;
    m.megaPhases = mega ? Math.clamp(e.i("mega.meteor.phases", 5), 2, 10) : 0;
    m.cool = new EventRules.ProgressMeter(EventRules.coolMillis(e.i("meteor.cool-seconds", 14)));
    return m;
  }

  /** A column whose surface and the {@code depth} blocks under it can all be removed, with a clear block above. */
  private static boolean diggable(World w, int x, int t, int z, int depth) {
    if (!ground(w.getBlockAt(x, t, z))) return false;
    for (int k = 0; k < depth; k++) if (!removable(w.getBlockAt(x, t - k, z))) return false;
    var above = w.getBlockAt(x, t + 1, z);
    return above.getType().isAir() || (!above.isLiquid() && above.isPassable() && !(above.getState(false) instanceof TileState));
  }

  private Rift planRift(World w, int x0, int z0, Flavour flavour, boolean now, boolean mega) {
    var e = cfg();
    int lengthMax = mega ? EventRules.MEGA_LENGTH_MAX : EventRules.RIFT_LENGTH_MAX;
    int lo = Math.clamp(mega ? e.i("mega.rift.length-min", 54) : e.i("rift.length-min", 24), EventRules.RIFT_LENGTH_MIN, lengthMax);
    int hi = Math.clamp(mega ? e.i("mega.rift.length-max", 72) : e.i("rift.length-max", 34), lo, lengthMax);
    int length = lo + random.nextInt(hi - lo + 1);
    boolean axisX = random.nextBoolean();
    int scorch = EventRules.scorchRadius(mega ? e.i("mega.rift.scorch-radius", 14) : e.i("rift.scorch-radius", 6));
    int area = scorch + length / 2 + 6;
    if (!freeSite(w, x0, z0, area)) return null;
    var floor = floorData(e);
    int t0 = top(w, x0, z0);
    var r = new Rift(nextId(), flavour, w, x0, t0, z0, random);
    r.axisX = axisX;
    r.mega = mega;
    r.baseY = t0;
    r.floorData = floor;
    r.bottomData = bottomData(e);
    int seed = random.nextInt();
    r.seed = seed;
    int wide = mega ? 6 : 3;
    // 2026-12-12: a jagged gash, not a one-block line: 3-5 blocks wide, deepest in the middle. A random walk of the centre
    // line bends it; a column that cannot be dug is skipped, the rift is refused only if too little is left.
    // 2026-12-14: the depth is no longer a smooth slope (owner: "looks even"): noise and pits, 3..12 blocks.
    var seen = new HashSet<Long>();
    int lateral = 0, wanted = 0;
    for (int i = -length / 2; i <= length / 2; i++) {
      lateral = Math.clamp(lateral + random.nextInt(3) - 1, -wide, wide);
      double along = 1 - Math.abs(i) / (length / 2.0 + 1);
      int half = mega ? 3 + random.nextInt(2) : random.nextInt(4) == 0 ? 2 : 1;
      for (int k = -half; k <= half; k++) {
        if (Math.abs(k) == half && half >= 2 && random.nextBoolean()) continue;
        int x = x0 + (axisX ? i : lateral + k), z = z0 + (axisX ? lateral + k : i);
        if (!seen.add(((long) x << 32) ^ (z & 0xffffffffL))) continue;
        wanted++;
        int d = riftColumnDepth(seed, along, i, k, half, mega);
        if (digColumn(r, x, z, d, t0)) r.columns.add(((long) x << 32) ^ (z & 0xffffffffL));
      }
    }
    if (r.cells.size() < Math.max(10, wanted * 0.6)) return null;
    // 2026-12-15 (owner): an ordinary rift has neither guards nor a core and closes by itself when its time is up;
    // only a mega rift is closed by fighting: the guards first, then the core at the bottom of a deep pit in the middle third.
    if (mega) {
      int from = r.cells.size() / 3, to = Math.max(from + 1, r.cells.size() * 2 / 3);
      int[] deepest = r.cells.get(from);
      for (int c = from; c < to; c++) if (r.cells.get(c)[3] - r.cells.get(c)[1] > deepest[3] - deepest[1]) deepest = r.cells.get(c);
      var coreMaterial = Material.matchMaterial(e.s("rift.heart-material", "MAGMA_BLOCK"));
      var coreBlock = w.getBlockAt(deepest[0], deepest[1] - 1, deepest[2]);
      r.ledger.plan(coreBlock, (coreMaterial != null && coreMaterial.isBlock() ? coreMaterial : Material.MAGMA_BLOCK).createBlockData());
      r.core = new int[] {coreBlock.getX(), coreBlock.getY(), coreBlock.getZ()};
      r.coreMax = EventRules.coreHits(e.i("mega.rift.core-hits", 14));
      r.guardsTotal = EventRules.guards(e.i("mega.rift.guards", 4));
      r.maxGrowths = Math.clamp(e.i("mega.rift.growths", 8), 1, 20);
    }
    blackenWalls(w, r, r.cells);
    scorchGround(w, r, scorch, r.cells);
    // The hologram, the groans and waves use the middle of the cells, not the first column tried.
    var mid = r.cells.get(r.cells.size() / 2);
    r.x = mid[0];
    r.y = mid[3];
    r.z = mid[2];
    boolean loud = flavour == Flavour.LOUD;
    r.warnMs = loud && !now ? (mega ? e.i("mega.warn-seconds", 30) : e.i("rift.warn-seconds", 60)) * 1000L : 0;
    r.lifetimeMs = mega ? Math.round(e.d("mega.rift.lifetime-minutes", 30) * 60_000) : minutes(e, "rift.lifetime-minutes", 8, 12);
    r.wavesMs = Math.min(r.lifetimeMs, mega ? r.lifetimeMs * 3 / 4 : minutes(e, "rift.waves-minutes", 5, 10));
    r.closingMs = 20_000;
    r.lingerMs = e.i("rift.sealed-linger-seconds", 60) * 1000L;
    return r;
  }

  /**
   * 2026-12-15 (owner): the floor was black but the walls of the pit stayed as they were. Every solid block beside a dug column, from the
   * floor up to the surface, turns into the scorch palette (two thirds of them, so it looks burnt and not painted). Planned in the
   * ledger, so the walls come back with the rift.
   */
  private void blackenWalls(World w, Rift r, List<int[]> cells) {
    var dug = new HashSet<Long>();
    for (int[] c : r.cells) dug.add(((long) c[0] << 32) ^ (c[2] & 0xffffffffL));
    for (int[] c : cells)
      for (int[] d : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
        int x = c[0] + d[0], z = c[2] + d[1];
        if (dug.contains(((long) x << 32) ^ (z & 0xffffffffL)) || !w.isChunkLoaded(x >> 4, z >> 4)) continue;
        for (int y = c[1] - 1; y <= c[3]; y++) {
          var b = w.getBlockAt(x, y, z);
          // The walls are made of the same material as the floor, every natural solid block of them (ores included).
          if (!b.getType().isSolid() || !removable(b) || Tag.LOGS.isTagged(b.getType()) || Tag.LEAVES.isTagged(b.getType())) continue;
          r.ledger.plan(b, r.floorData);
        }
      }
  }

  private List<org.bukkit.block.data.BlockData> scorchPalette() {
    var palette = new ArrayList<org.bukkit.block.data.BlockData>();
    for (String name : cfg().list("rift.scorch-palette", List.of("BLACKSTONE", "BLACKSTONE", "COBBLED_DEEPSLATE"))) {
      var m = Material.matchMaterial(name);
      if (m != null && m.isBlock()) palette.add(m.createBlockData());
    }
    return palette;
  }

  /**
   * 2026-12-14: the land around the gash goes black everywhere, not just on its floor (owner): ground within
   * {@code radius} of any cell turns into the scorch palette, thinning out with distance. Planned in the same
   * ledger, so it comes back with the rift.
   */
  private void scorchGround(World w, Rift r, int radius, List<int[]> from) {
    var cellColumns = new HashSet<Long>();
    for (int[] c : r.cells) cellColumns.add(((long) c[0] << 32) ^ (c[2] & 0xffffffffL));
    scorch(w, r.ledger, cellColumns, from, radius);
  }

  /** Scorches the ground within {@code radius} of any point of {@code from} ({x, _, z, surface y}), except the skipped columns. */
  private void scorch(World w, BlockLedger ledger, Set<Long> skip, List<int[]> from, int radius) {
    if (radius <= 0) return;
    var palette = scorchPalette();
    if (palette.isEmpty()) return;
    // Nearest cell of every column in reach: {distance, surface y of that cell}.
    var reach = new HashMap<Long, double[]>();
    for (int[] c : from)
      for (int dx = -radius; dx <= radius; dx++)
        for (int dz = -radius; dz <= radius; dz++) {
          int x = c[0] + dx, z = c[2] + dz;
          long key = ((long) x << 32) ^ (z & 0xffffffffL);
          if (skip.contains(key)) continue;
          double d = Math.hypot(dx, dz);
          var known = reach.get(key);
          if (known == null || d < known[0]) reach.put(key, new double[] {d, c[3]});
        }
    for (var entry : reach.entrySet()) {
      int x = (int) (entry.getKey() >> 32), z = (int) (long) entry.getKey();
      double[] at = entry.getValue();
      if (!CalamityRules.roll(EventRules.scorchChance(at[0], radius), random)) continue;
      if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
      int t = top(w, x, z);
      if (Math.abs(t - at[1]) > 3) continue;
      var block = w.getBlockAt(x, t, z);
      if (!EventRules.scorchable(block.getType().name()) || block.getState(false) instanceof TileState) continue;
      if (!clearAbove(w.getBlockAt(x, t + 1, z), ledger)) continue;
      ledger.plan(block, palette.get(random.nextInt(palette.size())));
    }
  }

  /** Depth of one column; a mega rift is deeper and, as before, its outer edge column is a block shallower. */
  private static int riftColumnDepth(int seed, double along, int i, int k, int half, boolean mega) {
    int d = EventRules.riftDepth(seed, along, i, k) + (mega ? 4 : 0) - (Math.abs(k) == half && half == 2 ? 1 : 0);
    return Math.clamp(d, EventRules.RIFT_DEPTH_MIN, mega ? EventRules.MEGA_DEPTH_MAX : EventRules.RIFT_DEPTH_MAX);
  }

  /** Plans one column of the gash; false when it cannot be dug (too steep, liquid next to it, no floor). */
  private boolean digColumn(Rift r, int x, int z, int d, int baseY) {
    var w = r.world;
    int t = top(w, x, z);
    if (Math.abs(t - baseY) > 3 || !diggable(w, x, t, z, d) || !solidFloor(w, x, t - d, z) || nearLiquid(w, x, t, z, d)) return false;
    for (int dy = 0; dy < d; dy++) r.ledger.plan(w.getBlockAt(x, t - dy, z), Material.AIR.createBlockData());
    r.ledger.plan(w.getBlockAt(x, t - d, z), r.bottomData);
    // 2026-12-22 (owner): magma over plain stone looked like a sticker, so the floor's block goes down a few layers.
    for (int k = 1; k < floorDepth(); k++) {
      var below = w.getBlockAt(x, t - d - k, z);
      if (removable(below) && !below.getType().isAir()) r.ledger.plan(below, r.bottomData);
    }
    clearAbove(w.getBlockAt(x, t + 1, z), r.ledger);
    // {x, lowest air y, z, surface y}: the floor is at [1] - 1 and the open pit spans [1]..[3].
    r.cells.add(new int[] {x, t - d + 1, z, t});
    return true;
  }

  private int floorDepth() {
    return Math.clamp(cfg().i("rift.floor-depth", 3), 1, 5);
  }

  private static boolean solidFloor(World w, int x, int y, int z) {
    var b = w.getBlockAt(x, y, z);
    return removable(b) && !b.getType().isAir();
  }

  /** Water or lava beside the pit would flood it as soon as the wall is gone. */
  private static boolean nearLiquid(World w, int x, int t, int z, int depth) {
    for (int dy = 0; dy < depth; dy++)
      for (int[] d : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}})
        if (w.getBlockAt(x + d[0], t - dy, z + d[1]).isLiquid()) return true;
    return false;
  }

  private long minutes(EventSettings e, String path, int lo, int hi) {
    double min = e.d(path + "-min", lo), max = Math.max(min, e.d(path + "-max", hi));
    return Math.round((min + random.nextDouble() * (max - min)) * 60_000);
  }

  /**
   * 2026-12-20 (owner): only the core in the middle of a rift looked different, the rest of the bottom was plain blackstone. The whole
   * bottom is now made of the heart's block ({@code rift.heart-material}), the walls keep the scorch palette. No ItemsAdder involved.
   */
  private org.bukkit.block.data.BlockData bottomData(EventSettings e) {
    var m = Material.matchMaterial(e.s("rift.heart-material", "MAGMA_BLOCK"));
    return (m != null && m.isBlock() ? m : Material.MAGMA_BLOCK).createBlockData();
  }

  private org.bukkit.block.data.BlockData floorData(EventSettings e) {
    var m = Material.matchMaterial(e.s("rift.floor-material", "BLACKSTONE"));
    return (m != null && m.isBlock() ? m : Material.BLACKSTONE).createBlockData();
  }

  // ---------------------------------------------------------------- volume effects, name tags and core markers (2026-12-15)

  private static final String LABEL_TAG = "loveessential_calamity_label";
  private int fxTick;

  /** Particles spread over a box ({@code sx/sy/sz} apart), so a plume can be tall and a cloud wide. */
  private void volume(Location at, Particle type, int count, double sx, double sy, double sz, double speed) {
    for (Player p : near(at.getWorld(), at.getX(), at.getZ(), cfg().fxRadius)) p.spawnParticle(type, at, count, sx, sy, sz, speed);
  }

  /** Fast effects timer (every 4 ticks): plumes, embers, core beams, name tags and the darkness of a pit; only where players are. */
  private void fx() {
    if (closed || !plugin.ready() || !loaded || !plugin.module("calamities") || !cfg().enabled) return;
    fxTick++;
    try {
      for (var ev : all()) {
        if (!all().contains(ev) || !ev.armed) continue;
        if (near(ev.world, ev.x, ev.z, cfg().fxRadius + 24).isEmpty() || !siteLoaded(ev)) continue;
        if (ev instanceof Meteor m) meteorFx(m);
        else if (ev instanceof Rift r) riftFx(r);
      }
    } catch (RuntimeException e) {
      plugin.getLogger().warning("calamity events: effects failed: " + e);
    }
  }

  private void meteorFx(Meteor m) {
    if (!m.impacted || m.stage == MeteorStage.INCOMING || m.stage == MeteorStage.FALLING) return;
    var centre = new Location(m.world, m.coreX + 0.5, m.coreY + 0.5, m.coreZ + 0.5);
    var core = new Location(m.world, m.coreX + 0.5, m.coreY + m.bodyR + 0.5, m.coreZ + 0.5); // above the top of the ball: beam and smoke start there
    // The core glows in pulses and goes dark again: two seconds on, three off. Everything that shows where it is follows the pulse.
    boolean glow = EventRules.corePulse(m.age);
    boolean hot = m.stage == MeteorStage.HOT && m.cooledAge < 0;
    if (hot) {
      // 2026-12-22 (owner): low down mostly dark smoke and only a little fire; the fire is up in the air, as a trail.
      double k = (m.mega ? 1.7 : 1.0) * (1 + 0.35 * m.megaPhase);
      int plumes = (int) Math.round(4 * k);
      for (int i = 0; i < plumes; i++) {
        double angle = random.nextDouble() * Math.PI * 2, lift = random.nextDouble() * Math.PI * 0.35;
        double reach = m.bodyR + 0.6;
        var at = centre.clone().add(Math.cos(lift) * Math.cos(angle) * reach, Math.sin(lift) * reach, Math.cos(lift) * Math.sin(angle) * reach);
        volume(at, Particle.LARGE_SMOKE, 5, 0.6, 0.3, 0.6, 0.02);
        volume(at, Particle.SMOKE, 8, 0.6, 0.4, 0.6, 0.03);
        if (random.nextInt(3) == 0) volume(at, Particle.CAMPFIRE_COSY_SMOKE, 1, 0.3, 0.1, 0.3, 0.03);
        if (random.nextInt(8) == 0) volume(at, Particle.FLAME, 2, 0.3, 0.1, 0.3, 0.02);
      }
      // The trail: fire climbing from the body along the path it came down, thinning and smoking out higher up.
      double way = (m.coreX * 31 + m.coreZ) % 628 / 100.0;
      for (double h = 1; h <= 16; h += 1.5) {
        var at = core.clone().add(Math.cos(way) * h * 0.35, h, Math.sin(way) * h * 0.35);
        if (h < 11 || random.nextInt(2) == 0) volume(at, Particle.FLAME, h < 7 ? 4 : 2, 0.25, 0.35, 0.25, 0.01);
        if (h > 6) volume(at, Particle.LARGE_SMOKE, 2, 0.4, 0.4, 0.4, 0.01);
      }
      steam(m, centre);
    }
    // After cooling a quiet beam still shows where the loot is; gone once it has been taken.
    if (glow && !hot && (m.cooledAge < 0 || !m.lootGiven)) {
      for (int h = 0; h <= 10; h += 2) volume(core.clone().add(0, h, 0), Particle.END_ROD, 1, 0.12, 0.2, 0.12, 0.01);
      volume(centre, Particle.END_ROD, 3, 0.9, 0.9, 0.9, 0.02);
    }
    if (fxTick % 5 == 0) {
      var coreBlock = m.world.getBlockAt(m.coreX, m.coreY, m.coreZ);
      if (coreBlock.getType().isAir() || !glow) removeMarker(m);
      else refreshMarker(m, coreBlock.getLocation(), coreBlock.getBlockData(), m.cooledAge >= 0 ? Color.LIME : Color.ORANGE);
      refreshLabel(m, new Location(m.world, m.coreX + 0.5, m.coreY + m.bodyR + 3.2, m.coreZ + 0.5), meteorLabel(m));
    }
  }

  /**
   * 2026-12-22 (owner): the meteorite spits jets of steam that hurt. Now and then one bursts from a point of the body,
   * upwards and outwards, for about a second; everyone the jet passes through is hit once.
   */
  private void steam(Meteor m, Location centre) {
    var e = cfg();
    if (m.age >= m.nextJetAge) {
      double angle = random.nextDouble() * Math.PI * 2;
      m.jetWay = new org.bukkit.util.Vector(Math.cos(angle), 0.45 + random.nextDouble() * 0.4, Math.sin(angle)).normalize();
      m.jetFrom = centre.clone().add(m.jetWay.clone().multiply(m.bodyR + 0.3));
      m.jetUntil = m.age + 1200;
      m.jetHit.clear();
      m.nextJetAge = m.age + Math.max(2, e.i("meteor.steam-interval-seconds", 6)) * 1000L + random.nextInt(2000);
      sound(m.jetFrom, Sound.BLOCK_FIRE_EXTINGUISH, 2.5f, 0.5f);
    }
    if (m.jetFrom == null || m.age > m.jetUntil) return;
    double length = 7;
    double damage = e.d("meteor.steam-damage", 3);
    for (double d = 0; d <= length; d += 0.7) {
      var at = m.jetFrom.clone().add(m.jetWay.clone().multiply(d));
      volume(at, Particle.CLOUD, 3, 0.15 + d * 0.05, 0.15 + d * 0.05, 0.15 + d * 0.05, 0.02);
    }
    if (damage <= 0) return;
    for (Player p : near(m.world, m.jetFrom.getX(), m.jetFrom.getZ(), length + 2)) {
      if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
      var to = p.getLocation().add(0, 1, 0).toVector().subtract(m.jetFrom.toVector());
      double along = to.dot(m.jetWay);
      if (along < 0 || along > length || to.subtract(m.jetWay.clone().multiply(along)).length() > 1.4) continue;
      if (m.jetHit.add(p.getUniqueId())) {
        p.damage(damage);
        p.setVelocity(p.getVelocity().add(m.jetWay.clone().multiply(0.4)));
      }
    }
  }

  private void riftFx(Rift r) {
    if (r.cells.isEmpty() || r.stage == RiftStage.INCOMING) return;
    boolean active = r.stage == RiftStage.OPEN || r.stage == RiftStage.CLOSING;
    if (active) {
      int n = Math.min(r.cells.size(), r.mega ? 10 : 6);
      for (int i = 0; i < n; i++) {
        var cell = r.cells.get(random.nextInt(r.cells.size()));
        var top = new Location(r.world, cell[0] + 0.5, cell[3] + 1, cell[2] + 0.5);
        volume(top, Particle.CAMPFIRE_COSY_SMOKE, 2, 0.6, 0.25, 0.6, 0.05);
        // Embers inside the pit, at a random depth: the gash glows from within.
        double depth = cell[1] + random.nextDouble() * Math.max(1, cell[3] - cell[1]);
        var inside = new Location(r.world, cell[0] + 0.5, depth, cell[2] + 0.5);
        volume(inside, Particle.FLAME, 2, 0.3, 0.5, 0.3, 0.02);
        if (random.nextInt(2) == 0) volume(inside, Particle.SOUL_FIRE_FLAME, 2, 0.3, 0.6, 0.3, 0.05);
        if (random.nextInt(3) == 0) volume(top, Particle.ASH, 14, 1.4, 1.6, 1.4, 0);
        if (random.nextInt(4) == 0) volume(top, Particle.FALLING_LAVA, 2, 0.6, 0.2, 0.6, 0);
        if (r.mega && random.nextInt(3) == 0) volume(top, Particle.LARGE_SMOKE, 3, 0.8, 0.5, 0.8, 0.03);
      }
      if (r.core != null && r.guardsDead >= r.guardsTotal && r.sealedAge < 0) {
        var core = new Location(r.world, r.core[0] + 0.5, r.core[1] + 0.5, r.core[2] + 0.5);
        int top = r.cells.get(0)[3];
        for (double y = core.getY() + 1; y <= top + 8; y += 2) volume(new Location(r.world, core.getX(), y, core.getZ()), Particle.END_ROD, 1, 0.1, 0.2, 0.1, 0.01);
      }
      int darkness = cfg().i("rift.darkness-ticks", 100);
      if (darkness > 0 && fxTick % 10 == 0)
        for (Player p : near(r.world, r.x, r.z, Math.max(20, r.cells.size() / 2.0 + 10)))
          if (insidePit(r, p)) p.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, darkness, 0, true, false, false));
    }
    if (fxTick % 5 == 0) {
      if (r.core != null && active) {
        var coreBlock = r.world.getBlockAt(r.core[0], r.core[1], r.core[2]);
        refreshMarker(r, coreBlock.getLocation(), coreBlock.getBlockData(), r.guardsDead >= r.guardsTotal ? Color.LIME : Color.PURPLE);
      } else {
        removeMarker(r);
      }
      var mid = r.cells.get(r.cells.size() / 2);
      refreshLabel(r, new Location(r.world, mid[0] + 0.5, mid[3] + 3.2, mid[2] + 0.5), riftLabel(r));
    }
  }

  /** Whether the player stands in the gash itself (below its lip, within a block of a dug column). */
  private static boolean insidePit(Rift r, Player p) {
    var at = p.getLocation();
    int bx = at.getBlockX(), by = at.getBlockY(), bz = at.getBlockZ();
    for (int[] c : r.cells) if (Math.abs(c[0] - bx) <= 1 && Math.abs(c[2] - bz) <= 1 && by < c[3] && by >= c[1] - 1) return true;
    return false;
  }

  private static String mmss(long millis) {
    long seconds = Math.max(0, millis / 1000);
    return String.format("%d:%02d", seconds / 60, seconds % 60);
  }

  private Component joinLines(List<Component> lines) {
    Component out = Component.empty();
    for (int i = 0; i < lines.size(); i++) out = i == 0 ? out.append(lines.get(i)) : out.append(Component.newline()).append(lines.get(i));
    return out;
  }

  private Component meteorLabel(Meteor m) {
    var lines = new ArrayList<Component>();
    lines.add(lang.render(m.mega ? "calamity.label-meteor-mega" : "calamity.label-meteor"));
    lines.add(lang.render("calamity.label-meteor-" + m.stage.name().toLowerCase(Locale.ROOT)));
    if (m.mega && !m.witherDead && m.cooledAge < 0) {
      if (m.megaPhase < m.megaPhases)
        lines.add(lang.render("calamity.label-phase", Map.of("phase", Integer.toString(m.megaPhase), "phases", Integer.toString(m.megaPhases))));
      else lines.add(lang.render("calamity.label-wither"));
    }
    if (m.stage == MeteorStage.HOT && m.cooledAge < 0 && (!m.mega || m.witherDead))
      lines.add(lang.render("calamity.label-cool", Map.of("percent", Integer.toString((int) Math.round(m.cool.fraction() * 100)))));
    long end = m.cooledAge >= 0 && m.endAge >= 0 ? m.endAge : m.lifetimeMs;
    lines.add(lang.render("calamity.label-expires", Map.of("time", mmss(end - m.age))));
    return joinLines(lines);
  }

  private Component riftLabel(Rift r) {
    var lines = new ArrayList<Component>();
    lines.add(lang.render(r.mega ? "calamity.label-rift-mega" : "calamity.label-rift"));
    lines.add(lang.render("calamity.label-rift-" + r.stage.name().toLowerCase(Locale.ROOT)));
    if (r.mega && r.sealedAge < 0) {
      if (r.guardsTotal > 0 && r.guardsDead < r.guardsTotal)
        lines.add(lang.render("calamity.label-guards", Map.of("alive", Integer.toString(Math.max(0, r.guardsTotal - r.guardsDead)), "total", Integer.toString(r.guardsTotal))));
      else lines.add(lang.render("calamity.label-core", Map.of("hits", Integer.toString(r.coreHits), "max", Integer.toString(r.coreMax))));
      if (r.maxGrowths > 0) lines.add(lang.render("calamity.label-growth", Map.of("n", Integer.toString(r.growths), "max", Integer.toString(r.maxGrowths))));
    }
    if (r.stage == RiftStage.OPEN || r.stage == RiftStage.CLOSING) {
      long left = r.warnMs + r.lifetimeMs + r.closingMs - r.age;
      lines.add(lang.render(r.mega ? "calamity.label-expires" : "calamity.label-closes", Map.of("time", mmss(left))));
    }
    return joinLines(lines);
  }

  /** Creates the floating tag of an event on first use and rewrites its text afterwards; never loads a chunk. */
  private void refreshLabel(Ev ev, Location at, Component text) {
    var known = ev.labelId == null ? null : Bukkit.getEntity(ev.labelId);
    if (known instanceof TextDisplay display && display.isValid()) {
      display.text(text);
      return;
    }
    if (!ev.world.isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return;
    var display =
        ev.world.spawn(at, TextDisplay.class, d -> {
          d.setPersistent(false);
          d.setBillboard(Display.Billboard.CENTER);
          d.setViewRange(1.6f);
          d.setShadowed(true);
          d.setBackgroundColor(Color.fromARGB(120, 0, 0, 0));
          d.setLineWidth(220);
          d.setTransformation(new org.bukkit.util.Transformation(
              new org.joml.Vector3f(), new org.joml.AxisAngle4f(), new org.joml.Vector3f(1.4f, 1.4f, 1.4f), new org.joml.AxisAngle4f()));
          d.text(text);
          d.addScoreboardTag(LABEL_TAG);
          d.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, ev.id);
        });
    ev.labelId = display.getUniqueId();
  }

  /** The glowing core: a block display exactly over the core block with an outline that shines through the rock. */
  private void refreshMarker(Ev ev, Location block, org.bukkit.block.data.BlockData data, Color glow) {
    var known = ev.markerId == null ? null : Bukkit.getEntity(ev.markerId);
    if (known instanceof BlockDisplay display && display.isValid()) {
      // The block under the marker changes (magma cools to obsidian): the copy must change with it.
      display.setBlock(data);
      display.setGlowColorOverride(glow);
      return;
    }
    if (!ev.world.isChunkLoaded(block.getBlockX() >> 4, block.getBlockZ() >> 4)) return;
    var display =
        ev.world.spawn(block.clone(), BlockDisplay.class, d -> {
          d.setPersistent(false);
          d.setBlock(data);
          d.setGlowing(true);
          d.setGlowColorOverride(glow);
          d.setBrightness(new Display.Brightness(15, 15));
          d.setViewRange(1.6f);
          d.setTransformation(new org.bukkit.util.Transformation(
              new org.joml.Vector3f(-0.03f, -0.03f, -0.03f), new org.joml.AxisAngle4f(), new org.joml.Vector3f(1.06f, 1.06f, 1.06f), new org.joml.AxisAngle4f()));
          d.addScoreboardTag(LABEL_TAG);
          d.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, ev.id);
        });
    ev.markerId = display.getUniqueId();
  }

  private void removeMarker(Ev ev) {
    if (ev.markerId == null) return;
    var known = Bukkit.getEntity(ev.markerId);
    if (known != null) known.remove();
    ev.markerId = null;
  }

  private void removeDisplays(Ev ev) {
    removeMarker(ev);
    if (ev.labelId != null) {
      var known = Bukkit.getEntity(ev.labelId);
      if (known != null) known.remove();
      ev.labelId = null;
    }
  }

  /** The speaker is the meteorologist: no "Сервер »" prefix; one line per recipient. */
  private void narrate(Ev ev, Player to, String key, Map<String, String> vars) {
    if (ev.mega) to.sendMessage(lang.render(megaKey(key), vars));
    else lang.send(to, key, vars);
  }

  /** A shared line has its own mega variant that opens with the speaker ({@code rift-sealed} -> {@code mega-rift-sealed}). */
  private static String megaKey(String key) {
    return key.startsWith("calamity.mega-") ? key : "calamity.mega-" + key.substring("calamity.".length());
  }

  /** A mega event is announced to the whole server by the herald, in the meteorologist's words. */
  private void heraldAnnounce(String key, Map<String, String> vars) {
    HeraldBridge.announce(plugin.getLogger(), lang.render(key, vars));
  }

  // ---------------------------------------------------------------- effects (near players only)

  private void particles(Location at, Particle type, int count, double spread, double speed) {
    for (Player p : near(at.getWorld(), at.getX(), at.getZ(), cfg().fxRadius))
      p.spawnParticle(type, at, count, spread, spread, spread, speed);
  }

  private void sound(Location at, Sound sound, float volume, float pitch) {
    for (Player p : near(at.getWorld(), at.getX(), at.getZ(), cfg().fxRadius)) p.playSound(at, sound, volume, pitch);
  }

  /** 2026-12-13: screen shake for everyone within {@code radius}: a few alternating hurt tilts, a tremor of the camera. */
  private void shake(Location at, double radius, int pulses) {
    for (Player p : near(at.getWorld(), at.getX(), at.getZ(), radius))
      for (int i = 0; i < pulses; i++) {
        final float yaw = i % 2 == 0 ? 25f : -25f;
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) p.sendHurtAnimation(yaw); }, i * 4L);
      }
  }

  /**
   * Like {@link #commit} but the planned blocks appear in {@code steps} batches {@code stepTicks} apart (in {@code order}), calling
   * {@code step} after each batch with (index, steps) and {@code after} once the last one is in. An event that ends in the middle
   * simply stops: blocks not yet placed are restored from the ledger as usual.
   */
  private void commitStaged(Ev ev, java.util.Comparator<int[]> order, int steps, long stepTicks,
      java.util.function.BiConsumer<Integer, Integer> step, Runnable after) {
    persist()
        .whenComplete(
            (v, error) ->
                main.execute(
                    () -> {
                      if (closed || !all().contains(ev)) {
                        ev.ledger.discardPlanned();
                        return;
                      }
                      if (error != null) {
                        plugin.getLogger().warning("calamity events: plan not saved, event dropped: " + error);
                        ev.ledger.discardPlanned();
                        finish(ev, true);
                        return;
                      }
                      var batches = ev.ledger.stagedApply(order, steps);
                      for (int i = 0; i < batches.size(); i++) {
                        final int index = i;
                        Bukkit.getScheduler().runTaskLater(plugin, () -> {
                          if (closed || !all().contains(ev)) return;
                          batches.get(index).run();
                          step.accept(index, batches.size());
                          if (index == batches.size() - 1) after.run();
                        }, i * stepTicks);
                      }
                    }));
  }

  private Map<String, String> where(Ev ev) {
    int grid = cfg().im("hint-grid", 100);
    return Map.of(
        "x", Integer.toString(EventRules.approximate(ev.x, grid, ev.offX)),
        "z", Integer.toString(EventRules.approximate(ev.z, grid, ev.offZ)),
        "world", ev.world.getName());
  }

  private Map<String, String> where(Ev ev, String key, String value) {
    var map = new HashMap<>(where(ev));
    map.put(key, value);
    return map;
  }

  /** Players who helped the astrologer recently, plus anybody close, hear of a loud event. */
  private void announceLoud(Ev ev, String key) {
    var told = new HashSet<UUID>();
    double radius = cfg().d("announce-radius", 150);
    for (Player p : active())
      if (warned(p) || p.getWorld().equals(ev.world) && near(ev.world, ev.x, ev.z, radius).contains(p))
        if (told.add(p.getUniqueId())) lang.send(p, key, where(ev));
  }

  private void announceWarned(Ev ev, String key, long millis) {
    for (Player p : active())
      if (warned(p)) lang.send(p, key, where(ev, "time", Long.toString(Math.max(1, millis / 1000))));
  }

  private void announceQuiet(Ev ev) {
    String key = ev instanceof Meteor ? "calamity.meteor-quiet-found" : "calamity.rift-quiet-found";
    for (Player p : active()) lang.send(p, key, where(ev));
  }

  /** A quiet event stays secret until a player walks up to it; the server hears 1-2 minutes later. */
  private void found(Ev ev, List<Player> players) {
    if (ev.flavour != Flavour.QUIET || ev.announced) return;
    boolean placed =
        ev instanceof Meteor m ? m.impacted : ((Rift) ev).stage != RiftStage.INCOMING;
    if (!placed) return;
    if (!ev.found) {
      if (near(ev.world, ev.x, ev.z, cfg().d("discover-radius", 24)).isEmpty()) return;
      ev.found = true;
      ev.announceAt =
          ev.age
              + EventRules.announceDelayMillis(
                  cfg().i("quiet-announce-min-seconds", 60), cfg().i("quiet-announce-max-seconds", 120), random);
    } else if (ev.age >= ev.announceAt) {
      ev.announced = true;
      announceQuiet(ev);
    }
  }

  // ---------------------------------------------------------------- meteorite

  /** Whether every chunk of the footprint is loaded: nothing is placed or polled otherwise, so no chunk is ever forced to load. */
  private boolean siteLoaded(Ev ev) {
    if (ev.chunks == null) {
      var keys = new TreeSet<Long>();
      for (Snap s : ev.ledger.snaps()) keys.add(((long) (s.x >> 4) << 32) | ((s.z >> 4) & 0xFFFFFFFFL));
      ev.chunks = keys.stream().mapToLong(Long::longValue).toArray();
    }
    for (long k : ev.chunks) if (!ev.world.isChunkLoaded((int) (k >> 32), (int) k)) return false;
    return true;
  }

  private void advance(Meteor m, long dt, List<Player> players) {
    m.age += dt;
    var next = EventRules.meteorStage(m.age, m.warnMs, m.fallMs, m.lifetimeMs, m.cooledAge, m.endAge);
    if (next == MeteorStage.ENDING) {
      finish(m, true);
      return;
    }
    // Nothing falls until the plan is stored and the whole site is loaded.
    if (!m.armed || !m.impacted && !siteLoaded(m)) next = MeteorStage.INCOMING;
    while (m.stage.ordinal() < next.ordinal()) {
      m.stage = MeteorStage.values()[m.stage.ordinal() + 1];
      enterMeteor(m, m.stage);
    }
    if (!m.impacted || !siteLoaded(m)) return; // An unloaded site is not polled: that would load it.
    if (m.stage == MeteorStage.HOT) {
      heat(m);
      ambient(m);
      // 2026-12-14: one splash no longer cools it (owner): a share of the whole body (meteor.cool-wet-fraction) has to stay
      // wet for meteor.cool-seconds, checked once a second; the meter melts when the water goes.
      if (m.mega) megaTick(m, players);
      // A mega meteorite does not cool while its Wither lives: the fight comes first.
      if (m.cooledAge < 0 && (!m.mega || m.witherDead) && m.age - m.wetCheckAge >= 1000) {
        long step = m.age - m.wetCheckAge;
        m.wetCheckAge = m.age;
        int wet = wetBlocks(m);
        m.cool.advance(Math.min(step, 5000), EventRules.wetEnough(wet, shellOf(m).size() + 1, cfg().d("meteor.cool-wet-fraction", 0.3)));
        coolBar(m, wet);
        if (m.cool.done()) extinguish(m);
      }
    } else if (m.stage == MeteorStage.COOLED && !m.lootGiven) {
      Block core = m.world.getBlockAt(m.coreX, m.coreY, m.coreZ);
      if (core.getType().isAir()) lootMeteor(m, null, core.getLocation()); // broken without a break event (custom block)
    }
    raid(m, players);
  }

  private void enterMeteor(Meteor m, MeteorStage stage) {
    switch (stage) {
      case INCOMING -> {
        if (m.warnMs > 0 && m.mega) heraldAnnounce("calamity.mega-meteor-warn", where(m, "time", Long.toString(Math.max(1, m.warnMs / 1000))));
        else if (m.warnMs > 0) announceWarned(m, "calamity.meteor-warn", m.warnMs);
      }
      case FALLING -> {
        if (m.fallMs > 0) animateFall(m);
      }
      case HOT -> impact(m);
      case COOLED -> {
        for (UUID id : m.participants) {
          var p = Bukkit.getPlayer(id);
          if (p != null) lang.send(p, "calamity.meteor-cooled");
        }
        var e = cfg();
        if (EventRules.chain(e.d("chain.rift-after-meteor", 0.12), rifts.size(), e.maxRifts, random))
          chains.add(new Chain("rift", m.center(), clock.getAsLong() + 20_000 + random.nextInt(40_000), m.flavour));
      }
      default -> {}
    }
  }

  private void animateFall(Meteor m) {
    final Location target = m.center();
    final double sx = (random.nextDouble() - 0.5) * 50, sz = (random.nextDouble() - 0.5) * 50;
    final int steps = Math.max(1, (int) (m.fallMs / 100));
    m.fall =
        new org.bukkit.scheduler.BukkitRunnable() {
          int i;

          @Override
          public void run() {
            if (closed || !meteors.contains(m) || ++i > steps) {
              cancel();
              return;
            }
            double t = i / (double) steps;
            var at = target.clone().add(sx * (1 - t), 70 * (1 - t), sz * (1 - t));
            // 2026-12-15 (owner): more particles the closer it gets, spread over the size of the ball, with a smoky tail behind it.
            double size = Math.max(1.0, m.bodyR * (0.35 + 0.65 * t));
            int dense = Math.min(110, (int) Math.round((m.mega ? 2.2 : 1.4) * (12 + 110 * t * t)));
            // 2026-12-20 (owner): other particles for the falling meteorite. A cold blue-white comet instead of the orange fireball:
            // soul fire and end-rod glow in the head, electric sparks around it, an ashy tail that thickens towards the ground.
            volume(at, Particle.SOUL_FIRE_FLAME, dense, size * 0.6, size * 0.6, size * 0.6, 0.03);
            volume(at, Particle.END_ROD, dense / 3, size * 0.7, size * 0.7, size * 0.7, 0.04);
            volume(at, Particle.ELECTRIC_SPARK, 4 + (int) (14 * t), size * 0.8, size * 0.8, size * 0.8, 0.5);
            for (int tail = 1; tail <= 4; tail++) {
              var back = at.clone().add(sx * 0.04 * tail, 4.0 * tail, sz * 0.04 * tail);
              volume(back, Particle.ASH, 8 + (int) (16 * t), size * 0.5, 0.4, size * 0.5, 0.02);
              volume(back, Particle.SOUL_FIRE_FLAME, 1 + (int) (3 * t), size * 0.3, 0.3, size * 0.3, 0.01);
            }
            if (i == 1 && m.flavour == Flavour.LOUD) sound(target, Sound.ENTITY_BLAZE_SHOOT, 3f, 0.5f);
            if (m.flavour == Flavour.LOUD && i % 6 == 0) sound(at, Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 3f, 0.5f);
            if (m.flavour == Flavour.LOUD && t > 0.6 && i % 5 == 0) shake(target, 40, 1);
          }
        }.runTaskTimer(plugin, 0, 2);
  }

  private void impact(Meteor m) {
    m.ledger.applyPlanned();
    m.impacted = true;
    var e = cfg();
    var core = m.world.getBlockAt(m.coreX, m.coreY, m.coreZ);
    String custom = e.s("meteor.hot-itemsadder-id", "");
    if (!custom.isBlank() && CustomBlocks.place(custom, core.getLocation())) m.ledger.markCustom(core);
    var at = m.center();
    particles(at, Particle.EXPLOSION_EMITTER, 1, 0, 0);
    particles(at, Particle.LAVA, 30, 2, 0);
    particles(at, Particle.LARGE_SMOKE, 40, 2.5, 0.05);
    impactShow(m, at);
    if (m.flavour == Flavour.LOUD) sound(at, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.6f);
    boolean loud = m.flavour == Flavour.LOUD;
    m.raidPlanned = CalamityRules.roll(e.d(loud ? "meteor.raid-chance-loud" : "meteor.raid-chance-quiet", loud ? 1 : 0.5), random);
    // 2026-12-15 (owner): the raiders of a mega meteorite showed up at once. Now the first phase and the raid come later.
    if (m.mega) m.nextPhaseAge = m.age + e.i("mega.meteor.first-phase-seconds", 90) * 1000L;
    m.raidAt = m.age + (m.mega ? e.i("mega.meteor.raid-delay-seconds", 150) : e.i("meteor.raid-delay-seconds", 5)) * 1000L;
    m.raidEndAge = m.raidAt + e.i("meteor.raid-duration-seconds", 240) * 1000L;
    if (loud && m.mega) heraldAnnounce("calamity.mega-meteor-impact", where(m));
    else if (loud) announceLoud(m, "calamity.meteor-impact");
  }

  private static final List<org.bukkit.block.BlockFace> SIDES = List.of(org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.DOWN,
      org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH, org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST);

  private static boolean wet(Block block) {
    for (var face : SIDES) if (block.getRelative(face).getType() == Material.WATER) return true;
    return false;
  }

  /**
   * 2026-12-15: half of the ball is buried now, and the cooling share counted the WHOLE body (interior and buried half included), which no
   * amount of water could ever touch. The share is of the exposed shell: body blocks with air or water beside them.
   */
  private List<int[]> shellOf(Meteor m) {
    if (m.shell == null) {
      var inside = new HashSet<Long>();
      for (int[] b : m.body) inside.add(EventRules.blockKey(b[0], b[1], b[2]));
      m.shell = EventRules.shell(m.body, inside, at -> {
        var type = m.world.getBlockAt(at[0], at[1], at[2]).getType();
        return type.isAir() || type == Material.WATER;
      });
    }
    return m.shell;
  }

  /** How many exposed blocks of the meteorite (core included) touch water. */
  private int wetBlocks(Meteor m) {
    int n = wet(m.world.getBlockAt(m.coreX, m.coreY, m.coreZ)) ? 1 : 0;
    for (int[] b : shellOf(m)) if (wet(m.world.getBlockAt(b[0], b[1], b[2]))) n++;
    return n;
  }

  /** Cooling progress in the action bar of everyone close, so it is clear how much more water it needs. */
  private void coolBar(Meteor m, int wet) {
    if (m.cool.progress() <= 0 && wet == 0) return;
    int percent = (int) Math.round(m.cool.fraction() * 100);
    for (Player p : near(m.world, m.coreX, m.coreZ, 24))
      p.sendActionBar(lang.render("calamity.meteor-cooling", Map.of("percent", Integer.toString(percent), "wet", Integer.toString(wet))));
  }

  /** The hot body smokes, spits lava and now and then shakes the ground, so the meteorite looks alive from afar. */
  private void ambient(Meteor m) {
    if (m.cooledAge >= 0 || m.body.isEmpty()) return;
    var b = m.body.get(random.nextInt(m.body.size()));
    var at = new Location(m.world, b[0] + 0.5, b[1] + 1, b[2] + 0.5);
    particles(at, Particle.LAVA, 2, 0.4, 0);
    particles(at, Particle.FALLING_LAVA, 3, 0.4, 0);
    particles(at, Particle.CAMPFIRE_COSY_SMOKE, 2, 0.3, 0.04);
    if (random.nextInt(3) == 0) particles(at, Particle.FLAME, 8, 0.3, 0.1);
    if (m.age >= m.nextFxAge) {
      m.nextFxAge = m.age + 9000 + random.nextInt(9000);
      sound(m.center(), Sound.BLOCK_LAVA_POP, 2f, 0.6f);
      sound(m.center(), random.nextBoolean() ? Sound.ENTITY_GENERIC_EXPLODE : Sound.BLOCK_LAVA_AMBIENT, 1.2f, 0.5f);
      particles(m.center().add(0, m.rim * 0.4, 0), Particle.EXPLOSION, 3, 2.5, 0);
      shake(m.center(), 24, 2);
    }
  }

  /** The hot core burns people close to it and now and then sets fire to something flammable on the crater rim. */
  private void heat(Meteor m) {
    if (m.cooledAge >= 0) return;
    var e = cfg();
    var core = new Location(m.world, m.coreX + 0.5, m.coreY + 1, m.coreZ + 0.5);
    // The core sits in the middle of the ball: the radius is counted from the ball's surface, so a big meteorite burns
    // the people standing next to it as hard as a small one.
    double radius = e.d("meteor.heat-radius", 5) + m.bodyR;
    for (Player p : near(m.world, core.getX(), core.getZ(), radius)) {
      if (Math.abs(p.getLocation().getY() - core.getY()) > 4 + m.bodyR) continue;
      if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
      if (p.hasPotionEffect(PotionEffectType.FIRE_RESISTANCE)) continue;
      p.setFireTicks(Math.max(p.getFireTicks(), 80));
      double damage = e.d("meteor.heat-damage", 1);
      if (damage > 0) p.damage(damage);
    }
    particles(core, Particle.SMOKE, 6, 0.5, 0.02);
    if (random.nextInt(4) == 0) particles(core, Particle.FLAME, 5, 0.4, 0.02);
    if (m.fires < 3 && CalamityRules.roll(e.d("meteor.ignite-chance", 0.06), random)) ignite(m);
  }

  /**
   * Fire goes only on a burnable block in the ring just outside the rim (inside the area checked for claims), with nothing else
   * burnable around it, and the base block is recorded so whatever the fire eats is put back.
   */
  private void ignite(Meteor m) {
    int extra = Math.clamp(cfg().i("meteor.ignite-radius", 3), 1, EventRules.DEGRADE_MAX);
    double angle = random.nextDouble() * Math.PI * 2, d = m.rim + 1 + random.nextInt(extra);
    int x = m.coreX + (int) Math.round(Math.cos(angle) * d), z = m.coreZ + (int) Math.round(Math.sin(angle) * d);
    if (!m.world.isChunkLoaded((x - 2) >> 4, (z - 2) >> 4) || !m.world.isChunkLoaded((x + 2) >> 4, (z + 2) >> 4)) return;
    int t = top(m.world, x, z);
    var below = m.world.getBlockAt(x, t, z);
    var spot = m.world.getBlockAt(x, t + 1, z);
    if (!below.getType().isBurnable() || !spot.getType().isAir() || below.getState(false) instanceof TileState) return;
    if (love.claimed(spot.getLocation())) return;
    for (var face : List.of(org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH,
        org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST))
      if (spot.getRelative(face).getType().isBurnable()) return;
    m.fires++;
    m.ledger.plan(below, below.getBlockData());
    m.ledger.plan(spot, Material.FIRE.createBlockData());
    commit(m, () -> {});
  }

  private void extinguish(Meteor m) {
    m.cooledAge = m.age;
    for (UUID id : m.participants) {
      var p = Bukkit.getPlayer(id);
      if (p != null) love.stat(p, "meteor.cooled", 1);
    }
    var core = m.world.getBlockAt(m.coreX, m.coreY, m.coreZ);
    String custom = cfg().s("meteor.cooled-itemsadder-id", "");
    var cooled = Material.matchMaterial(cfg().s("meteor.cooled-material", "OBSIDIAN"));
    for (int[] c : coreCells(m))
      m.ledger.plan(m.world.getBlockAt(c[0], c[1], c[2]), (cooled != null && cooled.isBlock() ? cooled : Material.OBSIDIAN).createBlockData());
    // The whole body cools: hot blocks turn to crying obsidian and stone to obsidian, so the cooling is visible from afar.
    for (int[] b : m.body) {
      var block = m.world.getBlockAt(b[0], b[1], b[2]);
      if (isCore(m, block)) continue;
      if (block.getType() == Material.MAGMA_BLOCK) m.ledger.plan(block, Material.CRYING_OBSIDIAN.createBlockData());
      else if (block.getType() == Material.BLACKSTONE) m.ledger.plan(block, Material.OBSIDIAN.createBlockData());
    }
    // 2026-12-13: the cooling runs down the body from the top in six batches, with steam, a hiss and splashes at every step.
    commitStaged(
        m,
        (a, c) -> Integer.compare(c[1], a[1]),
        6,
        6,
        (i, n) -> {
          var at = m.center().add(0, m.rim * 0.5 - i * (m.rim * 0.5 / n), 0);
          particles(at, Particle.CLOUD, 40, 2.2, 0.06);
          particles(at, Particle.SPLASH, 60, 2.4, 0.2);
          particles(at, Particle.FALLING_WATER, 40, 2.2, 0);
          sound(at, Sound.BLOCK_FIRE_EXTINGUISH, 2.5f, 0.6f + i * 0.08f);
          if (i % 2 == 0) sound(at, Sound.ENTITY_GENERIC_SPLASH, 2f, 0.7f);
          shake(m.center(), 16, 1);
        },
        () -> {
          if (!custom.isBlank() && CustomBlocks.place(custom, core.getLocation())) m.ledger.markCustom(core);
          var at = core.getLocation().add(0.5, 1, 0.5);
          particles(at, Particle.CLOUD, 60, 1.5, 0.08);
          particles(at, Particle.EXPLOSION, 6, 2.5, 0);
          sound(at, Sound.BLOCK_FIRE_EXTINGUISH, 3f, 0.5f);
          sound(at, Sound.BLOCK_BEACON_DEACTIVATE, 2f, 1.2f);
        });
  }

  /** Netherite scrap from the cooled core: the more distinct players took part, the likelier; quiet ones pay more. */
  private void lootMeteor(Meteor m, Player breaker, Location at) {
    if (m.lootGiven) return;
    m.lootGiven = true;
    var e = cfg();
    boolean quiet = m.flavour == Flavour.QUIET;
    double chance =
        EventRules.scrapChance(
            e.d("loot.meteor-base", 0.15),
            e.d("loot.per-participant", 0.06),
            e.d("loot.participant-cap", 0.5),
            m.participants.size(),
            EventRules.flavourLoot(m.flavour, e.d("loot.quiet-multiplier", 1.6)));
    int rolls = Math.max(1, e.i(quiet ? "loot.meteor-rolls-quiet" : "loot.meteor-rolls-loud", quiet ? 2 : 1));
    int scrap = 0;
    for (int i = 0; i < rolls; i++) if (CalamityRules.roll(chance, random)) scrap++;
    if (scrap > 0) m.world.dropItemNaturally(at.clone().add(0.5, 0.5, 0.5), new ItemStack(Material.NETHERITE_SCRAP, scrap));
    giveExtra("loot.meteor-extra", m, breaker, at.clone().add(0.5, 0.5, 0.5));
    if (breaker != null)
      lang.send(breaker, scrap > 0 ? "calamity.meteor-loot" : "calamity.meteor-loot-none", Map.of("n", Integer.toString(scrap)));
    long linger = e.i("meteor.loot-linger-seconds", 60) * 1000L;
    m.endAge = Math.max(m.age + linger, m.raidPlanned && !m.raidDone ? m.raidEndAge : 0);
  }

  // ---------------------------------------------------------------- raid on the meteorite

  private void raid(Meteor m, List<Player> players) {
    if (!m.raidPlanned || m.raidDone) return;
    var e = cfg();
    if (!m.raidStarted) {
      if (m.age < m.raidAt) return;
      m.raidStarted = true;
      m.raidRemaining =
          EventRules.raiders(
              e.i("meteor.raiders-min", 8),
              e.i("meteor.raiders-max", 12),
              m.participants.size(),
              players.size(),
              settings.get().i("online-full-strength", 8));
      for (Player p : near(m.world, m.x, m.z, e.d("announce-radius", 150))) narrate(m, p, "calamity.meteor-raid", Map.of());
    }
    if (m.age >= m.raidEndAge) {
      m.raidDone = true;
      removeMobs(m);
      return;
    }
    prune(m);
    if (m.raidRemaining <= 0 && m.mobs.isEmpty()) {
      m.raidDone = true;
      return;
    }
    if (!playerNear(m, 80)) return;
    int n = Math.min(EventRules.topUp(m.mobs.size(), e.mobCap, m.raidRemaining), globalRoom());
    for (int i = 0; i < n; i++) {
      var at = spawnSpot(m.world, m.x, m.z, 6, 12);
      if (at == null) continue;
      if (spawnRaider(m, at)) m.raidRemaining--;
    }
  }

  /**
   * 2026-12-12: the owner called the impact boring. Scattered debris (falling blocks that never land as terrain),
   * three shockwave rings, a push for everyone close and a first handful of raiders right away.
   */
  private void impactShow(Meteor m, Location at) {
    int r = m.rim;
    for (int ring = 1; ring <= 3; ring++) {
      double radius = r * ring * 0.45;
      for (int i = 0; i < 28; i++) {
        double angle = i * Math.PI * 2 / 28;
        var p = at.clone().add(Math.cos(angle) * radius, 1.2, Math.sin(angle) * radius);
        particles(p, Particle.EXPLOSION, 1, 0.1, 0);
        particles(p, Particle.CAMPFIRE_COSY_SMOKE, 2, 0.3, 0.05);
        if (ring == 3) particles(p, Particle.FLAME, 3, 0.4, 0.06);
      }
    }
    sound(at, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 4f, 0.5f);
    sound(at, Sound.BLOCK_ANVIL_LAND, 3f, 0.4f);
    // 2026-12-13: a chain of secondary blasts over the crater, lava geysers and a long shake of the ground.
    shake(at, r * 6.0, 12);
    for (int i = 0; i < 8; i++) {
      final int index = i;
      Bukkit.getScheduler().runTaskLater(plugin, () -> {
        if (closed || !meteors.contains(m)) return;
        double a = random.nextDouble() * Math.PI * 2, d = random.nextDouble() * r;
        var blast = at.clone().add(Math.cos(a) * d, 1 + random.nextInt(3), Math.sin(a) * d);
        particles(blast, Particle.EXPLOSION_EMITTER, 1, 0, 0);
        particles(blast, Particle.FLAME, 40, 0.5, 0.35);
        particles(blast, Particle.LAVA, 16, 1.2, 0);
        particles(blast, Particle.FALLING_LAVA, 20, 1.5, 0);
        particles(blast, Particle.SPLASH, 30, 1.5, 0.3);
        sound(blast, Sound.ENTITY_GENERIC_EXPLODE, 3f, 0.5f + random.nextFloat() * 0.4f);
        if (index % 2 == 0) sound(blast, Sound.ENTITY_GENERIC_SPLASH, 2f, 0.6f);
      }, 8L + i * 5L);
    }
    Material[] pieces = {Material.DIRT, Material.COBBLESTONE, Material.BLACKSTONE, Material.MAGMA_BLOCK, Material.COBBLED_DEEPSLATE, Material.NETHERRACK};
    int debris = 16 + r * 2;
    for (int i = 0; i < debris; i++) {
      double angle = random.nextDouble() * Math.PI * 2, speed = 0.35 + random.nextDouble() * 0.55;
      var from = at.clone().add(0, 2, 0);
      var falling = m.world.spawn(from, FallingBlock.class, fb -> {
        fb.setBlockData(pieces[random.nextInt(pieces.length)].createBlockData());
        fb.setDropItem(false);
        fb.setHurtEntities(false);
        fb.addScoreboardTag(DEBRIS_TAG);
        fb.setVelocity(new org.bukkit.util.Vector(Math.cos(angle) * speed, 0.7 + random.nextDouble() * 0.7, Math.sin(angle) * speed));
      });
      // A block stuck in the air or lost on a chunk edge must not live on.
      Bukkit.getScheduler().runTaskLater(plugin, falling::remove, 120);
    }
    for (Player p : near(m.world, m.x, m.z, r * 2.5)) {
      var away = p.getLocation().toVector().subtract(at.toVector()).setY(0);
      if (away.lengthSquared() < 0.01) away = new org.bukkit.util.Vector(1, 0, 0);
      p.setVelocity(away.normalize().multiply(0.9).setY(0.45));
    }
    if (m.flavour == Flavour.LOUD && !m.mega && playerNear(m, 80)) {
      int burst = Math.min(6 + r / 2, globalRoom());
      for (int i = 0; i < burst; i++) {
        var spot = spawnSpot(m.world, m.x, m.z, r + 2, r + 8);
        if (spot != null) spawnRaider(m, spot);
      }
    }
  }

  private static final String DEBRIS_TAG = "loveessential_calamity_debris";

  /** Debris blocks vanish where they land instead of becoming terrain. */
  @EventHandler(ignoreCancelled = true)
  public void debrisLands(EntityChangeBlockEvent event) {
    if (event.getEntity() instanceof FallingBlock fb && fb.getScoreboardTags().contains(DEBRIS_TAG)) {
      event.setCancelled(true);
      fb.remove();
    }
  }

  /** Calamity mobs are tougher than ordinary ones: more health and damage, a little faster, with a short resistance. */
  private void buff(LivingEntity living, double health, double damage) {
    var key = new NamespacedKey(plugin, "calamity_buff");
    var mult = org.bukkit.attribute.AttributeModifier.Operation.MULTIPLY_SCALAR_1;
    var hp = living.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
    if (hp != null && hp.getModifier(key) == null) {
      hp.addModifier(new org.bukkit.attribute.AttributeModifier(key, health, mult));
      living.setHealth(hp.getValue());
    }
    var dmg = living.getAttribute(org.bukkit.attribute.Attribute.ATTACK_DAMAGE);
    if (dmg != null && dmg.getModifier(key) == null) dmg.addModifier(new org.bukkit.attribute.AttributeModifier(key, damage, mult));
    var speed = living.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
    if (speed != null && speed.getModifier(key) == null) speed.addModifier(new org.bukkit.attribute.AttributeModifier(key, 0.12, mult));
    living.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, PotionEffect.INFINITE_DURATION, 0, false, false));
  }

  private static final Map<String, EntityType> RAIDERS =
      Map.of(
          "pillager", EntityType.PILLAGER,
          "vindicator", EntityType.VINDICATOR,
          "ravager", EntityType.RAVAGER,
          "illusioner", EntityType.ILLUSIONER);

  /** Raider mix from {@code meteor.raid-mix} (weights per type); the owner's 2026-12-14 wish: pillagers with ravagers and illusioners. */
  private EntityType raiderType() {
    var weights = new LinkedHashMap<String, Integer>();
    for (String name : RAIDERS.keySet()) weights.put(name, cfg().i("meteor.raid-mix." + name, switch (name) {
      case "pillager" -> 45;
      case "vindicator" -> 20;
      case "ravager" -> 20;
      default -> 15;
    }));
    String pick = EventRules.pickWeighted(weights, random);
    return RAIDERS.getOrDefault(pick, EntityType.PILLAGER);
  }

  private boolean spawnRaider(Meteor m, Location at) {
    var type = raiderType();
    var entity = m.world.spawnEntity(at, type, CreatureSpawnEvent.SpawnReason.CUSTOM);
    if (!(entity instanceof org.bukkit.entity.Raider raider)) {
      entity.remove();
      return false;
    }
    tag(m, raider);
    // A ravager already has 100 health and no hands: a lighter boost and no armour.
    boolean heavy = type == EntityType.RAVAGER;
    buff(raider, heavy ? 0.7 : 1.4, heavy ? 0.4 : 0.6);
    raider.setPatrolLeader(false);
    raider.setCanJoinRaid(false);
    if (!heavy) {
      var gear = raider.getEquipment();
      gear.setHelmet(new ItemStack(random.nextBoolean() ? Material.IRON_HELMET : Material.DIAMOND_HELMET));
      gear.setChestplate(new ItemStack(random.nextInt(3) == 0 ? Material.IRON_CHESTPLATE : Material.CHAINMAIL_CHESTPLATE));
    }
    noDrops(raider);
    particles(at, Particle.SOUL_FIRE_FLAME, 16, 0.5, 0.06);
    if (random.nextInt(3) == 0)
      raider.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, PotionEffect.INFINITE_DURATION, 0, false, false));
    raider.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, PotionEffect.INFINITE_DURATION, 0, false, false));
    var target = nearestPlayer(at, 40);
    if (target != null) raider.setTarget(target);
    return true;
  }


  // ---------------------------------------------------------------- mega meteorite

  private static final String BOSS_TAG = "loveessential_calamity_boss";

  /**
   * 2026-12-14: a mega meteorite breaks apart in phases (owner): every {@code phase-seconds} a blast, a push, a wedge of its body
   * gone (through the ledger, so it all comes back) and a burst of raiders; the last phase splits it and a Wither climbs out.
   */
  private void megaTick(Meteor m, List<Player> players) {
    if (m.witherDead || m.cooledAge >= 0) return;
    if (m.megaPhase >= m.megaPhases) {
      // All phases are over: only keep the boss alive (a chunk unload removes it without a death).
      if (m.age >= m.nextPhaseAge) {
        m.nextPhaseAge = m.age + 5000;
        var boss = m.witherId == null ? null : Bukkit.getEntity(m.witherId);
        if (boss == null || !boss.isValid()) spawnWither(m);
      }
      return;
    }
    if (m.age < m.nextPhaseAge || !playerNear(m, 120)) return;
    var e = cfg();
    m.megaPhase++;
    m.nextPhaseAge = m.age + Math.max(5, e.i("mega.meteor.phase-seconds", 40)) * 1000L;
    boolean last = m.megaPhase >= m.megaPhases;
    var at = m.center().add(0, m.rim * 0.3, 0);
    particles(at, Particle.EXPLOSION_EMITTER, 3, m.rim * 0.4, 0);
    // 2026-12-15 (owner): the phases were thin; a blast now fills the volume of the ball, and more with every phase.
    int bursts = 6 + 2 * m.megaPhase;
    for (int i = 0; i < bursts; i++) {
      var spot = at.clone().add((random.nextDouble() - 0.5) * m.bodyR * 1.6, random.nextDouble() * m.bodyR, (random.nextDouble() - 0.5) * m.bodyR * 1.6);
      volume(spot, Particle.EXPLOSION, 2, 1.0, 1.0, 1.0, 0);
      volume(spot, Particle.LAVA, 14, 1.5, 1.5, 1.5, 0);
      volume(spot, Particle.LARGE_SMOKE, 18, 1.8, 1.8, 1.8, 0.05);
      volume(spot, Particle.FLAME, 20, 1.5, 1.5, 1.5, 0.12);
    }
    sound(at, Sound.ENTITY_GENERIC_EXPLODE, 5f, 0.5f);
    sound(at, Sound.ENTITY_WARDEN_SONIC_BOOM, 4f, 0.6f);
    shake(m.center(), m.rim * 6.0, 8);
    for (Player p : near(m.world, m.coreX, m.coreZ, m.rim + 8)) {
      var away = p.getLocation().toVector().subtract(m.center().toVector()).setY(0);
      if (away.lengthSquared() < 0.01) away = new org.bukkit.util.Vector(1, 0, 0);
      p.setVelocity(away.normalize().multiply(1.0).setY(0.5));
      if (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE) p.damage(e.d("mega.meteor.shock-damage", 4));
    }
    // A wedge of the body goes: the planned blocks are saved first, then removed bottom-up in three batches.
    int n = EventRules.phaseBlocks(m.body.size(), m.megaPhase, m.megaPhases);
    var pool = new ArrayList<>(m.body);
    pool.removeIf(b -> isCore(m, m.world.getBlockAt(b[0], b[1], b[2])));
    Collections.shuffle(pool, random);
    for (int i = 0; i < Math.min(n, pool.size()); i++) {
      int[] b = pool.get(i);
      m.ledger.plan(m.world.getBlockAt(b[0], b[1], b[2]), Material.AIR.createBlockData());
      m.body.remove(b);
    }
    m.shell = null;
    commitStaged(m, (a, c) -> Integer.compare(c[1], a[1]), 3, 4,
        (i, steps) -> {
          particles(m.center().add(0, m.rim * 0.5, 0), Particle.EXPLOSION, 6, m.rim * 0.5, 0);
          sound(m.center(), Sound.BLOCK_DEEPSLATE_BREAK, 3f, 0.5f);
        },
        () -> {});
    int burst = Math.min(e.i("mega.meteor.phase-raiders", 5), globalRoom());
    for (int i = 0; i < burst; i++) {
      var spot = spawnSpot(m.world, m.coreX, m.coreZ, m.rim + 2, m.rim + 10);
      if (spot != null) spawnRaider(m, spot);
    }
    for (Player p : near(m.world, m.x, m.z, e.d("announce-radius", 150)))
      narrate(m, p, last ? "calamity.mega-meteor-split" : "calamity.mega-meteor-phase",
          Map.of("phase", Integer.toString(m.megaPhase), "phases", Integer.toString(m.megaPhases)));
    if (last) {
      m.nextPhaseAge = m.age + 6000;
      Bukkit.getScheduler().runTaskLater(plugin, () -> {
        if (!closed && meteors.contains(m) && !m.witherDead) spawnWither(m);
      }, 40);
    }
  }

  private void spawnWither(Meteor m) {
    var at = m.center().add(0, 4, 0);
    var entity = m.world.spawnEntity(at, EntityType.WITHER, CreatureSpawnEvent.SpawnReason.CUSTOM);
    tag(m, entity);
    entity.addScoreboardTag(BOSS_TAG);
    m.witherId = entity.getUniqueId();
    particles(at, Particle.EXPLOSION_EMITTER, 2, 1, 0);
    sound(at, Sound.ENTITY_WITHER_SPAWN, 4f, 0.7f);
    if (entity instanceof LivingEntity living) {
      noDrops(living);
      living.setRemoveWhenFarAway(false);
      living.customName(lang.render("calamity.mega-wither-name", Map.of()));
      buff(living, cfg().d("mega.meteor.wither-health-bonus", 0.5), cfg().d("mega.meteor.wither-damage-bonus", 0.3));
    }
    if (entity instanceof Mob mob) {
      var target = nearestPlayer(at, 60);
      if (target != null) mob.setTarget(target);
    }
    for (Player p : near(m.world, m.x, m.z, cfg().d("announce-radius", 150))) narrate(m, p, "calamity.mega-wither", Map.of());
  }

  /** The boss drops nothing of its own; its death pays everyone who fought near the meteorite from the mega table. */
  @EventHandler(priority = EventPriority.HIGHEST)
  public void bossDeath(EntityDeathEvent event) {
    var entity = event.getEntity();
    if (!entity.getScoreboardTags().contains(BOSS_TAG)) return;
    event.getDrops().clear();
    event.setDroppedExp(0);
    for (Meteor m : meteors) {
      if (!entity.getUniqueId().equals(m.witherId) || m.witherDead) continue;
      m.witherDead = true;
      m.mobs.remove(entity.getUniqueId());
      var killer = entity.getKiller();
      if (killer != null) m.participants.add(killer.getUniqueId());
      var e = cfg();
      double radius = Math.pow(e.d("loot.seal-radius", 24) * 2, 2);
      int max = Math.max(1, e.i("loot.seal-max-players", 4)), given = 0;
      for (UUID id : m.participants) {
        var p = Bukkit.getPlayer(id);
        if (p == null || !p.getWorld().equals(m.world) || p.getLocation().distanceSquared(m.center()) > radius) continue;
        if (given++ >= max) break;
        int scrap = e.i("mega.loot-scrap", 3);
        p.getInventory().addItem(new ItemStack(Material.NETHERITE_SCRAP, scrap)).values()
            .forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
        p.giveExp(e.i("mega.loot-xp", 200));
        giveExtra("loot.mega-meteor-extra", m, p, null);
      }
      for (Player p : near(m.world, m.x, m.z, e.d("announce-radius", 150))) narrate(m, p, "calamity.mega-wither-dead", Map.of());
    }
  }

  /**
   * Whether an entity (or the shooter of a projectile) belongs to an event: such a thing never breaks blocks. The Wither of a mega
   * meteorite would otherwise tear holes in the world that the ledger knows nothing about.
   */
  private boolean eventBorn(Entity entity) {
    if (entity == null) return false;
    if (entity.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING)) return true;
    return entity instanceof Projectile projectile
        && projectile.getShooter() instanceof Entity shooter
        && shooter.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING);
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void bornExplodes(EntityExplodeEvent event) {
    if (eventBorn(event.getEntity())) event.blockList().clear();
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void bornChanges(EntityChangeBlockEvent event) {
    if (event.getEntity() instanceof Wither && eventBorn(event.getEntity())) event.setCancelled(true);
  }

  // ---------------------------------------------------------------- mega rift

  /**
   * 2026-12-14: a mega rift erupts every {@code eruption-seconds}: a blast and lava debris burn whoever stands near, and every eruption
   * may tear the gash wider (lengthwise or to the side). Once it has grown to its limit, Wardens climb out and join the guards.
   */
  private void megaRift(Rift r) {
    if (r.sealedAge >= 0 || r.age < r.nextEruptionAge || !siteLoaded(r) || r.cells.isEmpty()) return;
    var e = cfg();
    r.nextEruptionAge = r.age + EventRules.waveDelayMillis(e.i("mega.rift.eruption-seconds-min", 14), e.i("mega.rift.eruption-seconds-max", 26), random);
    var cell = r.cells.get(random.nextInt(r.cells.size()));
    var top = new Location(r.world, cell[0] + 0.5, cell[3] + 1, cell[2] + 0.5);
    particles(top, Particle.EXPLOSION_EMITTER, 2, 1, 0);
    volume(top.clone().add(0, 3, 0), Particle.LAVA, 90, 3, 3.5, 3, 0);
    volume(top.clone().add(0, 3, 0), Particle.FLAME, 140, 2.5, 4, 2.5, 0.35);
    volume(top.clone().add(0, 5, 0), Particle.LARGE_SMOKE, 120, 3, 5, 3, 0.1);
    volume(top.clone().add(0, 2, 0), Particle.ASH, 160, 5, 3, 5, 0);
    sound(top, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.5f);
    sound(top, Sound.ENTITY_ENDER_DRAGON_GROWL, 2f, 0.5f);
    shake(top, 48, 4);
    for (Player p : near(r.world, top.getX(), top.getZ(), 7)) {
      if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
      p.setFireTicks(Math.max(p.getFireTicks(), 100));
      p.damage(e.d("mega.rift.eruption-damage", 6));
      p.setVelocity(new org.bukkit.util.Vector(0, 0.9, 0));
    }
    for (int i = 0; i < 10; i++) {
      double angle = random.nextDouble() * Math.PI * 2, speed = 0.3 + random.nextDouble() * 0.5;
      var falling = r.world.spawn(top, FallingBlock.class, fb -> {
        fb.setBlockData((random.nextBoolean() ? Material.MAGMA_BLOCK : Material.BLACKSTONE).createBlockData());
        fb.setDropItem(false);
        fb.setHurtEntities(true);
        fb.addScoreboardTag(DEBRIS_TAG);
        fb.setVelocity(new org.bukkit.util.Vector(Math.cos(angle) * speed, 0.8 + random.nextDouble() * 0.6, Math.sin(angle) * speed));
      });
      Bukkit.getScheduler().runTaskLater(plugin, falling::remove, 100);
    }
    if (r.growths < r.maxGrowths && CalamityRules.roll(e.d("mega.rift.grow-chance", 0.7), random)) {
      r.growths++;
      growRift(r);
      if (r.growths >= r.maxGrowths) releaseWardens(r);
    }
  }

  /**
   * 2026-12-15 (owner): growth looked like a rectangle bitten out of the ground. Now the crack creeps on: from an end of the gash (or from a
   * point of its side) a wandering line is dug whose width and depth fade out towards its tip, and the new blocks appear from the root
   * outwards, as if the ground were tearing along it. Through the ledger, so sealing and rollback still cover it.
   */
  private void growRift(Rift r) {
    int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
    int[] first = null, last = null;
    for (int[] c : r.cells) {
      int along = r.axisX ? c[0] : c[2];
      if (along < min) {
        min = along;
        first = c;
      }
      if (along > max) {
        max = along;
        last = c;
      }
    }
    if (first == null || last == null) return;
    boolean lengthwise = random.nextInt(3) > 0;
    int dir = random.nextBoolean() ? 1 : -1;
    int[] root = lengthwise ? (dir > 0 ? last : first) : r.cells.get(random.nextInt(r.cells.size()));
    int rootAlong = r.axisX ? root[0] : root[2], rootAcross = r.axisX ? root[2] : root[0];
    int length = lengthwise ? 9 + random.nextInt(8) : 6 + random.nextInt(6);
    // Sideways growth leaves the gash at a slant: the walk drifts to one side as well as wandering.
    int slant = lengthwise ? 0 : (random.nextBoolean() ? 1 : -1);
    int before = r.cells.size();
    int across = rootAcross, along = rootAlong;
    for (int i = 1; i <= length; i++) {
      int step = lengthwise ? dir : slant;
      if (lengthwise) {
        along += step;
        across += random.nextInt(3) - 1;
      } else {
        across += step;
        along += random.nextInt(3) - 1;
      }
      int half = EventRules.growthHalfWidth(i, length, 3, random);
      for (int k = -half; k <= half; k++) {
        if (Math.abs(k) == half && half >= 2 && random.nextBoolean()) continue;
        // (A, B) are the coordinates along and across the gash; lengthwise the width is added across, sideways along.
        int alongAt = lengthwise ? along : along + k, acrossAt = lengthwise ? across + k : across;
        growColumn(r, r.axisX ? alongAt : acrossAt, r.axisX ? acrossAt : alongAt, i, k, half, 1 - i / (double) (length + 1));
      }
    }
    var fresh = new ArrayList<int[]>(r.cells.subList(before, r.cells.size()));
    if (fresh.isEmpty()) return;
    r.chunks = null; // the footprint grew: the loaded-chunk cache must be rebuilt
    blackenWalls(r.world, r, fresh);
    scorchGround(r.world, r, EventRules.scorchRadius(cfg().i("mega.rift.scorch-radius", 14)), fresh);
    final int rx = root[0], rz = root[2];
    commitStaged(r, (x, y) -> Double.compare(Math.hypot(x[0] - rx, x[2] - rz), Math.hypot(y[0] - rx, y[2] - rz)), 8, 4,
        (i, steps) -> {
          var c = fresh.get(Math.min(fresh.size() - 1, i * fresh.size() / Math.max(1, steps)));
          var at = new Location(r.world, c[0] + 0.5, c[3] + 1, c[2] + 0.5);
          particles(at, Particle.EXPLOSION, 2, 1.2, 0);
          volume(at, Particle.LAVA, 14, 1.2, 1.0, 1.2, 0);
          volume(at, Particle.LARGE_SMOKE, 16, 1.4, 1.0, 1.4, 0.05);
          if (i % 2 == 0) sound(at, Sound.BLOCK_DEEPSLATE_BREAK, 2.5f, 0.5f);
        },
        () -> {});
    for (Player p : near(r.world, r.x, r.z, cfg().d("announce-radius", 150))) narrate(r, p, "calamity.mega-rift-grows", Map.of());
  }

  /** {@code a}/{@code b} are the coordinates along and across the gash (swapped back to x/z by the axis). */
  private void growColumn(Rift r, int x, int z, int i, int k, int half, double along) {
    if (!r.columns.add(((long) x << 32) ^ (z & 0xffffffffL))) return;
    if (!r.world.isChunkLoaded((x - 1) >> 4, (z - 1) >> 4) || !r.world.isChunkLoaded((x + 1) >> 4, (z + 1) >> 4)) return;
    if (love.claimed(new Location(r.world, x, r.baseY, z))) return;
    // The tip is shallower than the root: the crack fades out instead of ending in a wall.
    int d = riftColumnDepth(r.seed, Math.max(0.15, along), i, k, half, true);
    digColumn(r, x, z, d, r.baseY);
  }

  /** At its largest the rift lets out several Wardens: they are guards too, so the core stays shut until they are dead. */
  private void releaseWardens(Rift r) {
    if (r.wardensOut || r.sealedAge >= 0) return;
    r.wardensOut = true;
    int n = EventRules.wardens(cfg().i("mega.rift.wardens", 2));
    int out = 0;
    for (int i = 0; i < n && !r.cells.isEmpty(); i++) {
      var cell = r.cells.get(random.nextInt(r.cells.size()));
      var at = spawnSpot(r.world, cell[0], cell[2], 0, 5);
      if (at == null) continue;
      var entity = r.world.spawnEntity(at, EntityType.WARDEN, CreatureSpawnEvent.SpawnReason.CUSTOM);
      tag(r, entity);
      entity.addScoreboardTag(GUARD_TAG);
      r.guards.add(entity.getUniqueId());
      if (entity instanceof LivingEntity living) {
        noDrops(living);
        living.setRemoveWhenFarAway(false);
        living.customName(lang.render("calamity.guard-warden-name"));
        living.setCustomNameVisible(true);
      }
      if (entity instanceof Mob mob) {
        var target = nearestPlayer(at, 60);
        if (target != null) mob.setTarget(target);
      }
      particles(at, Particle.SOUL_FIRE_FLAME, 40, 1, 0.1);
      sound(at, Sound.ENTITY_WARDEN_EMERGE, 4f, 0.8f);
      out++;
    }
    r.guardsTotal += out;
    for (Player p : near(r.world, r.x, r.z, cfg().d("announce-radius", 150))) narrate(r, p, "calamity.mega-rift-wardens", Map.of());
  }

  // ---------------------------------------------------------------- rift

  private void advance(Rift r, long dt, List<Player> players) {
    r.age += dt;
    var next = EventRules.riftStage(r.age, r.warnMs, r.lifetimeMs, r.closingMs, r.sealedAge, r.lingerMs);
    if (next == RiftStage.ENDING) {
      finish(r, true);
      return;
    }
    if ((!r.armed || r.stage == RiftStage.INCOMING && !siteLoaded(r)) && next != RiftStage.SEALED) next = RiftStage.INCOMING;
    if (next != r.stage) {
      r.stage = next;
      enterRift(r, next);
      if (!rifts.contains(r)) return;
    }
    if (r.stage != RiftStage.OPEN && r.stage != RiftStage.CLOSING) return;
    if (!siteLoaded(r)) return;
    var e = cfg();
    var cell = r.cells.get(random.nextInt(r.cells.size()));
    particles(new Location(r.world, cell[0] + 0.5, cell[3] + 1, cell[2] + 0.5), Particle.CAMPFIRE_COSY_SMOKE, 4, 0.3, 0.03);
    particles(new Location(r.world, cell[0] + 0.5, cell[1] + 0.5, cell[2] + 0.5), Particle.LAVA, 1, 0.4, 0);
    if (random.nextInt(4) == 0) particles(new Location(r.world, cell[0] + 0.5, cell[3] + 1.5, cell[2] + 0.5), Particle.FLAME, 6, 0.4, 0.04);
    // 2026-12-13: a rift breathes: souls and portal sparks rise out of it, lava pops, and now and then the ground shakes.
    var rise = new Location(r.world, cell[0] + 0.5, cell[3] + 0.5, cell[2] + 0.5);
    particles(rise, Particle.SOUL_FIRE_FLAME, 4, 0.4, 0.09);
    particles(rise, Particle.REVERSE_PORTAL, 10, 0.7, 0.3);
    particles(rise, Particle.FALLING_LAVA, 3, 0.5, 0);
    // 2026-12-15 (owner): the sounds of the gash were too frequent; roars and groans are now several times rarer.
    if (random.nextInt(30) == 0) sound(rise, Sound.BLOCK_LAVA_POP, 1.2f, 0.7f);
    if (r.age >= r.nextShakeAge) {
      r.nextShakeAge = r.age + 9000 + random.nextInt(9000);
      shake(r.center(), 26, 2);
      if (random.nextInt(3) == 0) sound(r.center(), Sound.ENTITY_RAVAGER_ROAR, 1.0f, 0.4f);
      particles(r.center(), Particle.EXPLOSION, 4, 3.5, 0);
    }
    if (r.age >= r.nextGroanAge) {
      sound(r.center(), random.nextBoolean() ? Sound.ENTITY_WARDEN_NEARBY_CLOSE : Sound.BLOCK_DEEPSLATE_BREAK, 1.2f, 0.5f);
      r.nextGroanAge = r.age + 60_000 + random.nextInt(60_000);
    }
    if (r.age - r.warnMs < r.wavesMs && r.age >= r.nextWaveAge) {
      wave(r, false, players);
      r.nextWaveAge = r.age + EventRules.waveDelayMillis(e.i("rift.wave-seconds-min", 20), e.i("rift.wave-seconds-max", 30), random);
    }
    if (r.core != null && r.age >= r.nextGuardAge) {
      r.nextGuardAge = r.age + 5000;
      keepGuards(r);
    }
    if (r.mega) megaRift(r);
  }

  private void enterRift(Rift r, RiftStage stage) {
    switch (stage) {
      case INCOMING -> {
        if (r.warnMs > 0 && r.mega) heraldAnnounce("calamity.mega-rift-warn", where(r, "time", Long.toString(Math.max(1, r.warnMs / 1000))));
        else if (r.warnMs > 0) announceWarned(r, "calamity.rift-warn", r.warnMs);
      }
      case OPEN -> openRift(r);
      case CLOSING -> {
        r.finalWave = true;
        wave(r, true, active());
        for (Player p : near(r.world, r.x, r.z, cfg().d("announce-radius", 150))) narrate(r, p, "calamity.rift-closing", Map.of());
        // 2026-12-15 (owner): an ordinary rift closes by itself; whoever fought its waves or dug its floor is paid as it does.
        if (!r.mega && r.sealedAge < 0) {
          reward(r);
          for (UUID id : r.participants) {
            var p = Bukkit.getPlayer(id);
            if (p != null) love.stat(p, "rift.sealed", 1);
          }
        }
      }
      default -> {}
    }
  }

  private void openRift(Rift r) {
    var e = cfg();
    r.nextWaveAge = r.age + 6000 + EventRules.waveDelayMillis(e.i("rift.wave-seconds-min", 20), e.i("rift.wave-seconds-max", 30), random);
    r.nextGroanAge = r.age + 20_000;
    r.nextGuardAge = r.age + 3000;
    if (r.mega) r.nextEruptionAge = r.age + 12_000 + EventRules.waveDelayMillis(e.i("mega.rift.eruption-seconds-min", 14), e.i("mega.rift.eruption-seconds-max", 26), random);
    boolean loud = r.flavour == Flavour.LOUD;
    if (loud) sound(r.center(), Sound.ENTITY_WARDEN_NEARBY_CLOSER, 3f, 0.5f);
    // 2026-12-13: the ground tears open in stages: twelve batches from the middle outwards and top down, every one with a
    // crack, a blast, a plume of smoke and lava and a shake; lightning strikes at three of them.
    int steps = 12;
    var centre = new int[] {r.x, r.z};
    java.util.Comparator<int[]> fromMiddle = (a, c) -> {
      int byDistance = Double.compare(Math.hypot(a[0] - centre[0], a[2] - centre[1]), Math.hypot(c[0] - centre[0], c[2] - centre[1]));
      return byDistance != 0 ? byDistance : Integer.compare(c[1], a[1]);
    };
    commitStagedOpen(r, fromMiddle, steps);
    if (loud && r.mega) heraldAnnounce("calamity.mega-rift-open", where(r));
    else if (loud) announceLoud(r, "calamity.rift-open");
    if (EventRules.chain(e.d("chain.meteor-near-rift", 0.2), meteors.size(), e.maxMeteors, random))
      chains.add(new Chain("meteor", r.center(), clock.getAsLong() + 60_000 + random.nextInt(80_000), Flavour.QUIET));
  }

  /** The plan is already saved (the rift was created through {@link #commit}), so the batches can go straight into the world. */
  private void commitStagedOpen(Rift r, java.util.Comparator<int[]> order, int steps) {
    var batches = r.ledger.stagedApply(order, steps);
    for (int i = 0; i < batches.size(); i++) {
      final int index = i;
      Bukkit.getScheduler().runTaskLater(plugin, () -> {
        if (closed || !rifts.contains(r)) return;
        batches.get(index).run();
        if (r.cells.isEmpty()) return;
        var c = r.cells.get(Math.min(r.cells.size() - 1, index * r.cells.size() / batches.size()));
        var top = new Location(r.world, c[0] + 0.5, c[3] + 1, c[2] + 0.5);
        particles(top, Particle.EXPLOSION, 3, 0.8, 0);
        particles(top, Particle.LARGE_SMOKE, 25, 1.2, 0.08);
        particles(top, Particle.LAVA, 14, 0.9, 0);
        particles(top, Particle.FLAME, 20, 0.6, 0.25);
        particles(top, Particle.REVERSE_PORTAL, 30, 1.0, 0.4);
        sound(top, Sound.BLOCK_DEEPSLATE_BREAK, 3f, 0.5f);
        sound(top, Sound.ENTITY_GENERIC_EXPLODE, 1.6f, 0.6f + (index % 3) * 0.15f);
        if (index % 4 == 1) r.world.strikeLightningEffect(top);
        shake(top, 36, 2);
        if (index == batches.size() - 1) {
          String custom = cfg().s("rift.floor-itemsadder-id", "");
          if (!custom.isBlank())
            for (int[] cell : r.cells) {
              var floor = r.world.getBlockAt(cell[0], cell[1] - 1, cell[2]);
              if (!isHeart(r, floor) && CustomBlocks.place(custom, floor.getLocation())) r.ledger.markCustom(floor);
            }
          particles(r.center(), Particle.LARGE_SMOKE, 40, 2.5, 0.06);
          sound(r.center(), Sound.ENTITY_ENDER_DRAGON_GROWL, 3f, 0.6f);
        }
      }, 4L + i * 6L);
    }
  }

  /** A mega rift's whole floor, every layer of it, is its core (owner, 2026-12-22): no single block hidden somewhere. */
  private boolean isHeart(Rift r, Block b) {
    if (r.core == null) return false;
    int depth = floorDepth();
    for (int[] c : r.cells)
      if (c[0] == b.getX() && c[2] == b.getZ() && b.getY() <= c[1] - 1 && b.getY() >= c[1] - depth) return true;
    return false;
  }

  private void wave(Rift r, boolean last, List<Player> players) {
    var e = cfg();
    int size =
        EventRules.waveSize(
            e.i("rift.wave-size-min", 3),
            e.i("rift.wave-size-max", 6),
            CalamityRules.onlineScale(Math.max(1, players.size()), settings.get().i("online-full-strength", 8)),
            last);
    prune(r);
    int n = Math.min(EventRules.topUp(r.mobs.size(), e.mobCap, size), globalRoom());
    if (!playerNear(r, 80)) return;
    var types = new ArrayList<EntityType>();
    for (String name : e.riftMobs)
      try {
        types.add(EntityType.valueOf(name.toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException ignored) {
        // Validation reports unknown names; a stale value never breaks a wave.
      }
    if (types.isEmpty()) return;
    for (int i = 0; i < n; i++) {
      // Mobs appear on the lip of the pit and inside it, so they climb out at the very players trying to seal it.
      var cell = r.cells.get(random.nextInt(r.cells.size()));
      var at = spawnSpot(r.world, cell[0], cell[2], 0, 4);
      if (at == null) at = spawnSpot(r.world, r.x, r.z, 4, 10);
      if (at == null) continue;
      var entity = r.world.spawnEntity(at, types.get(random.nextInt(types.size())), CreatureSpawnEvent.SpawnReason.CUSTOM);
      tag(r, entity);
      particles(at, Particle.SOUL_FIRE_FLAME, 14, 0.5, 0.05);
      particles(at, Particle.LARGE_SMOKE, 8, 0.4, 0.03);
      if (i % 3 == 0) sound(at, Sound.ENTITY_WITHER_SPAWN, 0.6f, 1.6f);
      if (i == 0) shake(at, 30, 2);
      if (entity instanceof LivingEntity living) {
        noDrops(living);
        // 2026-12-13: "stronger" (owner): ordinary wave mobs get +120% health / +50% damage, the last wave +200% / +90% and Strength.
        buff(living, last ? 3.0 : 2.2, last ? 0.9 : 0.5);
        living.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, PotionEffect.INFINITE_DURATION, last ? 1 : 0, false, false));
      }
      if (entity instanceof Mob mob) {
        var target = nearestPlayer(at, 40);
        if (target != null) mob.setTarget(target);
      }
    }
  }

  // ---------------------------------------------------------------- guards and core of a rift

  private static final String GUARD_TAG = "loveessential_calamity_guard";

  /** Whether a guard of any rift made this entity: the guard's death is counted and nothing it carries drops. */
  private static boolean isGuard(Entity e) {
    return e.getScoreboardTags().contains(GUARD_TAG);
  }

  private int guardsAlive(Rift r) {
    int n = 0;
    for (UUID id : r.guards) {
      var e = Bukkit.getEntity(id);
      if (e != null && e.isValid() && !e.isDead()) n++;
    }
    return n;
  }

  /**
   * 2026-12-14: the owner wanted a rift closed by fighting, not by a block: 2-4 very strong armoured guards stand by the core and
   * nothing of theirs drops. A guard whose entity vanished (unloaded chunk) without dying is replaced, so the core cannot be
   * stuck behind guards nobody can reach.
   */
  private void keepGuards(Rift r) {
    if (r.core == null || r.sealedAge >= 0 || !siteLoaded(r)) return;
    r.guards.removeIf(id -> {
      var e = Bukkit.getEntity(id);
      return e == null || !e.isValid();
    });
    int living = guardsAlive(r);
    int missing = r.guardsTotal - r.guardsDead - living;
    for (int i = 0; i < missing; i++) {
      var at = spawnSpot(r.world, r.core[0], r.core[2], 1, 5);
      if (at == null) at = spawnSpot(r.world, r.x, r.z, 3, 8);
      if (at == null) return;
      spawnGuard(r, at);
    }
    // The core's pit is lit and the guards stand near it, so a fight is the thing to do first.
    if (living > 0) particles(new Location(r.world, r.core[0] + 0.5, r.core[1] + 1.2, r.core[2] + 0.5), Particle.SOUL_FIRE_FLAME, 3, 0.3, 0.02);
  }

  private void spawnGuard(Rift r, Location at) {
    boolean skeleton = random.nextBoolean();
    var entity = r.world.spawnEntity(at, skeleton ? EntityType.SKELETON : EntityType.ZOMBIE, CreatureSpawnEvent.SpawnReason.CUSTOM);
    tag(r, entity);
    entity.addScoreboardTag(GUARD_TAG);
    r.guards.add(entity.getUniqueId());
    if (!(entity instanceof LivingEntity living)) return;
    var gear = living.getEquipment();
    boolean netherite = random.nextInt(3) == 0;
    gear.setHelmet(new ItemStack(netherite ? Material.NETHERITE_HELMET : Material.DIAMOND_HELMET));
    gear.setChestplate(new ItemStack(netherite ? Material.NETHERITE_CHESTPLATE : Material.DIAMOND_CHESTPLATE));
    gear.setLeggings(new ItemStack(netherite ? Material.NETHERITE_LEGGINGS : Material.DIAMOND_LEGGINGS));
    gear.setBoots(new ItemStack(netherite ? Material.NETHERITE_BOOTS : Material.DIAMOND_BOOTS));
    gear.setItemInMainHand(new ItemStack(skeleton ? Material.BOW : netherite ? Material.NETHERITE_SWORD : Material.DIAMOND_SWORD));
    noDrops(living);
    buff(living, 5.0, 0.9);
    // 2026-12-15 (owner): a name over the head, so the guards of the core are told from the ordinary mobs of the rift.
    living.customName(lang.render("calamity.guard-name"));
    living.setCustomNameVisible(true);
    // Zombies burn in daylight and a rift is mostly daylight: a guard must not melt before it is fought.
    living.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, PotionEffect.INFINITE_DURATION, 0, false, false));
    living.setRemoveWhenFarAway(false);
    if (entity instanceof Mob mob) {
      var target = nearestPlayer(at, 40);
      if (target != null) mob.setTarget(target);
    }
    particles(at, Particle.SOUL_FIRE_FLAME, 20, 0.5, 0.06);
    sound(at, Sound.ENTITY_WITHER_SPAWN, 0.5f, 1.8f);
  }

  /** 2026-12-15: whoever kills a mob of an event takes part in it, so an ordinary rift that closes by itself still pays its fighters. */
  @EventHandler(priority = EventPriority.MONITOR)
  public void eventMobDeath(EntityDeathEvent event) {
    var killer = event.getEntity().getKiller();
    if (killer == null) return;
    String id = event.getEntity().getPersistentDataContainer().get(tagKey, PersistentDataType.STRING);
    if (id == null) return;
    for (Ev ev : all()) if (ev.id.equals(id)) ev.participants.add(killer.getUniqueId());
  }

  /** Guards drop nothing and give no experience; their death is what lets the core split. */
  @EventHandler(priority = EventPriority.HIGHEST)
  public void guardDeath(EntityDeathEvent event) {
    var entity = event.getEntity();
    if (!isGuard(entity)) return;
    event.getDrops().clear();
    event.setDroppedExp(0);
    for (Rift r : rifts)
      if (r.guards.remove(entity.getUniqueId())) {
        r.guardsDead++;
        r.mobs.remove(entity.getUniqueId());
        var killer = event.getEntity().getKiller();
        if (killer != null) r.participants.add(killer.getUniqueId());
        if (r.guardsDead >= r.guardsTotal && r.sealedAge < 0)
          for (Player p : near(r.world, r.x, r.z, 40)) narrate(r, p, "calamity.rift-core-open", Map.of());
      }
  }

  /** One strike on the core: refused while a guard lives; otherwise counted and shown as cracks, and the last one seals the rift. */
  private void hitCore(Rift r, Player p, Block b) {
    sound(b.getLocation(), Sound.BLOCK_ANVIL_LAND, 1f, 0.5f);
    particles(b.getLocation().add(0.5, 1, 0.5), Particle.FLAME, 10, 0.3, 0.05);
    if (r.guardsDead < r.guardsTotal || guardsAlive(r) > 0) {
      if (!quiet(p)) narrate(r, p, "calamity.rift-guards", Map.of("n", Integer.toString(Math.max(1, r.guardsTotal - r.guardsDead))));
      return;
    }
    int hits = EventRules.coreHit(r.coreHits, r.age, r.lastHitAge, cfg().i("rift.core-hit-cooldown-ms", 500));
    if (hits == r.coreHits) return; // a strike inside the cooldown does not count
    r.coreHits = hits;
    r.lastHitAge = r.age;
    r.participants.add(p.getUniqueId());
    float cracked = Math.min(1f, (float) r.coreHits / r.coreMax);
    for (Player watcher : near(r.world, r.core[0], r.core[2], 30)) watcher.sendBlockDamage(b.getLocation(), cracked);
    particles(b.getLocation().add(0.5, 1, 0.5), Particle.LAVA, 12, 0.5, 0);
    sound(b.getLocation(), Sound.BLOCK_DEEPSLATE_BREAK, 2f, 0.5f + cracked * 0.5f);
    shake(b.getLocation(), 16, 1);
    p.sendActionBar(lang.render("calamity.rift-core-hit", Map.of("hits", Integer.toString(r.coreHits), "max", Integer.toString(r.coreMax))));
    if (r.coreHits >= r.coreMax) seal(r, p);
  }

  /** The core splitting ends the waves for good: the pit turns to obsidian from the bottom up, a guaranteed reward, then the rift fades. */
  private void seal(Rift r, Player by) {
    if (r.sealedAge >= 0 || r.stage == RiftStage.INCOMING || r.stage == RiftStage.ENDING) return;
    var e = cfg();
    r.sealedAge = r.age;
    if (by != null) r.participants.add(by.getUniqueId());
    var sealed = Material.matchMaterial(e.s("rift.sealed-material", "OBSIDIAN"));
    String custom = e.s("rift.sealed-itemsadder-id", "");
    var sealData = (sealed != null && sealed.isBlock() ? sealed : Material.OBSIDIAN).createBlockData();
    // The floor (the core with it) turns to obsidian and so does a cap on the surface, so the sealed pit is visible from afar.
    for (int[] c : r.cells) {
      r.ledger.plan(r.world.getBlockAt(c[0], c[1] - 1, c[2]), sealData);
      r.ledger.plan(r.world.getBlockAt(c[0], c[3], c[2]), sealData);
    }
    commitStaged(
        r,
        java.util.Comparator.comparingInt(a -> a[1]),
        8,
        5,
        (step, steps) -> {
          if (r.cells.isEmpty()) return;
          var c = r.cells.get(Math.min(r.cells.size() - 1, step * r.cells.size() / steps));
          var at = new Location(r.world, c[0] + 0.5, c[3] + 1, c[2] + 0.5);
          particles(at, Particle.END_ROD, 12, 0.8, 0.1);
          particles(at, Particle.CLOUD, 10, 0.8, 0.05);
          sound(at, Sound.BLOCK_ANVIL_PLACE, 1.4f, 0.5f + step * 0.1f);
        },
        () -> {
          if (!custom.isBlank())
            for (int[] c : r.cells) {
              var b = r.world.getBlockAt(c[0], c[1] - 1, c[2]);
              if (CustomBlocks.place(custom, b.getLocation())) r.ledger.markCustom(b);
            }
        });
    sound(r.center(), Sound.BLOCK_BEACON_ACTIVATE, 2f, 1.2f);
    sound(r.center(), Sound.BLOCK_END_PORTAL_SPAWN, 1.5f, 1.4f);
    particles(r.center(), Particle.CLOUD, 30, 1.5, 0.05);
    for (int[] c : r.cells) particles(new Location(r.world, c[0] + 0.5, c[3] + 1, c[2] + 0.5), Particle.END_ROD, 4, 0.5, 0.08);
    shake(r.center(), 30, 3);
    reward(r);
    // Achievements: every participant (and the one who sealed it) gets one sealed rift, even when out of reward range.
    for (UUID id : r.participants) {
      var p = Bukkit.getPlayer(id);
      if (p != null) love.stat(p, "rift.sealed", 1);
    }
    for (Player p : near(r.world, r.x, r.z, e.d("announce-radius", 150))) narrate(r, p, "calamity.rift-sealed", Map.of());
  }

  /** Guaranteed: 1-2 scrap and experience for each of up to a few participants standing near. */
  private void reward(Rift r) {
    var e = cfg();
    int max = Math.max(1, e.i("loot.seal-max-players", 4));
    int given = 0;
    for (UUID id : r.participants) {
      var p = Bukkit.getPlayer(id);
      if (p == null || !p.getWorld().equals(r.world)) continue;
      if (p.getLocation().distanceSquared(r.center()) > Math.pow(e.d("loot.seal-radius", 24), 2)) continue;
      if (given++ >= max) break;
      p.giveExp(e.i("loot.seal-xp", 40));
      // 2027-01-02: netherite is a lucky find for an ordinary rift; the mega one still always pays.
      if (r.mega || CalamityRules.roll(e.d("loot.seal-scrap-chance", 0.25), random)) {
        int scrap = e.i("loot.seal-scrap-min", 1) + random.nextInt(Math.max(1, e.i("loot.seal-scrap-max", 2) - e.i("loot.seal-scrap-min", 1) + 1));
        if (r.mega) scrap *= 3;
        var drop = p.getInventory().addItem(new ItemStack(Material.NETHERITE_SCRAP, scrap));
        drop.values().forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
        lang.send(p, "calamity.rift-reward", Map.of("n", Integer.toString(scrap)));
      }
      giveExtra("loot.rift-extra", r, p, null);
      if (r.mega) giveExtra("loot.mega-rift-extra", r, p, null);
    }
  }

  /** A floor block of an open rift may hold something; late in the rift's life finds are more frequent. */
  private void lootRiftFloor(Rift r, Player p, Block b) {
    if (r.stage != RiftStage.OPEN && r.stage != RiftStage.CLOSING) return;
    r.participants.add(p.getUniqueId());
    find(r, "loot.rift-find", p, b,
        EventRules.riftLateLoot(r.age - r.warnMs, r.lifetimeMs, cfg().d("loot.rift-late-bonus", 1.0)));
  }

  /**
   * 2027-01-02: digging an event block is searching a vanilla chest: sometimes nothing, mostly junk, rarely something good.
   * One line of the weighted pool is taken; every block answers once, so putting it back gives nothing.
   */
  private void find(Ev ev, String path, Player p, Block b, double bonus) {
    if (!ev.paid.add(b.getX() + ":" + b.getY() + ":" + b.getZ())) return;
    double chance =
        Math.clamp(
            cfg().d("loot.find-chance", 0.3)
                * EventRules.flavourLoot(ev.flavour, cfg().d("loot.quiet-multiplier", 1.6)) * bonus,
            0, 1);
    if (!CalamityRules.roll(chance, random)) return;
    var pool = EventLoot.parse(cfg().maps(path), msg -> plugin.getLogger().warning("calamity events: " + path + ": " + msg));
    var drop = EventLoot.pick(pool, random);
    if (drop == null) return;
    var name = give(drop, ev, p, b.getLocation().add(0.5, 0.5, 0.5));
    if (name != null) lang.send(p, "calamity.loot-extra", Map.of("items", name));
  }

  // ---------------------------------------------------------------- extra rewards (tables in calamities.yml)

  /**
   * 2026-12-14: besides netherite scrap the events pay what the owner lists under {@code loot.*-extra}: gems of LoveClaims, gear,
   * experience. {@code to} gets it in the inventory (the overflow falls at their feet); without a player it falls at {@code at}.
   */
  private void giveExtra(String path, Ev ev, Player to, Location at) {
    var table = EventLoot.parse(cfg().maps(path), msg -> plugin.getLogger().warning("calamity events: " + path + ": " + msg));
    if (table.isEmpty()) return;
    double multiplier = EventRules.flavourLoot(ev.flavour, cfg().d("loot.quiet-multiplier", 1.6));
    var names = new ArrayList<String>();
    for (var drop : EventLoot.roll(table, Math.max(1, ev.participants.size()), multiplier, random)) {
      var name = give(drop, ev, to, at);
      if (name != null) names.add(name);
    }
    if (to != null && !names.isEmpty()) lang.send(to, "calamity.loot-extra", Map.of("items", String.join(", ", names)));
  }

  /** Hands out one rolled line and names it for the chat; {@code null} when it could not be built. */
  private String give(EventLoot.Drop drop, Ev ev, Player to, Location at) {
    var entry = drop.entry();
    switch (entry.kind()) {
      case XP -> {
        if (to != null) to.giveExp(drop.amount());
        return drop.amount() + " XP";
      }
      case GEM -> {
        var gem = LoveClaimsGems.basicGem(entry.id(), drop.amount());
        if (gem == null) return null;
        deliver(gem, to, at, ev);
        return drop.amount() + "x " + gem.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
      }
      case ITEM -> {
        var material = Material.matchMaterial(entry.id());
        if (material == null || !material.isItem()) return null;
        var stack = new ItemStack(material, Math.min(drop.amount(), material.getMaxStackSize()));
        for (var enchant : entry.enchants().entrySet()) {
          var type = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(enchant.getKey()));
          if (type != null) stack.addUnsafeEnchantment(type, enchant.getValue());
        }
        deliver(stack, to, at, ev);
        return stack.getAmount() + "x " + material.name().toLowerCase(Locale.ROOT).replace('_', ' ');
      }
    }
    return null;
  }

  private void deliver(ItemStack stack, Player to, Location at, Ev ev) {
    if (to != null) {
      to.getInventory().addItem(stack).values().forEach(left -> to.getWorld().dropItemNaturally(to.getLocation(), left));
    } else {
      ev.world.dropItemNaturally(at != null ? at : ev.center(), stack);
    }
  }

  // ---------------------------------------------------------------- hologram

  private HologramService holograms() {
    return Bukkit.getServicesManager().load(HologramService.class);
  }

  private void removeHologram(Rift r) {
    var hs = holograms();
    if (hs == null) return;
    String id = HOLO_PREFIX + r.id;
    r.holo =
        r.holo
            .handle((v, error) -> null)
            .thenCompose(
                v ->
                    main.call(() -> hs.get(id).map(s -> hs.delete(id, s.revision())).orElse(CompletableFuture.completedFuture(null)))
                        .thenCompose(f -> f))
            .exceptionally(error -> null);
  }

  /** Holograms are stored in SQLite: one left by a crashed rift would say "open" forever, so they are swept by id prefix. */
  private void sweepHolograms() {
    var hs = holograms();
    if (hs == null) return;
    swept = true;
    var live = new HashSet<String>();
    for (Rift r : rifts) live.add(HOLO_PREFIX + r.id);
    for (Snapshot s : List.copyOf(hs.all()))
      if (s.value().id().startsWith(HOLO_PREFIX) && !live.contains(s.value().id()))
        hs.delete(s.value().id(), s.revision()).exceptionally(error -> null);
  }

  // ---------------------------------------------------------------- mobs

  private void tag(Ev ev, Entity entity) {
    entity.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, ev.id);
    entity.setPersistent(false);
    ev.mobs.add(entity.getUniqueId());
    if (entity instanceof Mob mob) mob.setCanPickupItems(false);
  }

  private static void noDrops(LivingEntity living) {
    var gear = living.getEquipment();
    if (gear == null) return;
    for (EquipmentSlot slot : EquipmentSlot.values())
      try {
        gear.setDropChance(slot, 0f);
      } catch (IllegalArgumentException ignored) {
        // Slots a mob cannot wear (body) have no drop chance.
      }
  }

  private void prune(Ev ev) {
    ev.mobs.removeIf(
        id -> {
          var e = Bukkit.getEntity(id);
          return e == null || !e.isValid();
        });
  }

  private int liveMobs() {
    int n = 0;
    for (Ev ev : all()) n += ev.mobs.size();
    return n;
  }

  private int globalRoom() {
    return Math.max(0, cfg().i("global-mob-cap", 28) - liveMobs());
  }

  private Player nearestPlayer(Location at, double radius) {
    Player best = null;
    double bestD = radius * radius;
    for (Player p : at.getWorld().getPlayers()) {
      if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
      double d = p.getLocation().distanceSquared(at);
      if (d < bestD) {
        bestD = d;
        best = p;
      }
    }
    return best;
  }

  private void removeMobs(Ev ev) {
    for (UUID id : ev.mobs) {
      var e = Bukkit.getEntity(id);
      if (e != null) e.remove();
    }
    ev.mobs.clear();
  }

  /** Removes tagged leftovers (a crash, a reload) from the loaded worlds. */
  private void sweepTagged() {
    for (World w : Bukkit.getWorlds())
      for (Entity entity : w.getEntitiesByClasses(Mob.class, Display.class))
        if (entity.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING)) entity.remove();
  }

  private Location spawnSpot(World w, int cx, int cz, double min, double max) {
    for (int attempt = 0; attempt < 8; attempt++) {
      double angle = random.nextDouble() * Math.PI * 2, d = min + random.nextDouble() * (max - min);
      int x = (int) Math.floor(cx + Math.cos(angle) * d), z = (int) Math.floor(cz + Math.sin(angle) * d);
      if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
      int y = top(w, x, z);
      var ground = w.getBlockAt(x, y, z);
      if (!ground.getType().isSolid() || !w.getBlockAt(x, y + 1, z).isPassable() || !w.getBlockAt(x, y + 2, z).isPassable()) continue;
      var at = new Location(w, x + 0.5, y + 1, z + 0.5);
      if (love.claimed(at)) continue;
      return at;
    }
    return null;
  }

  // ---------------------------------------------------------------- ending an event

  /** Takes an event out of the world: mobs, hologram and every changed block go back. */
  private void finish(Ev ev, boolean save) {
    if (!all().contains(ev)) return;
    meteors.remove(ev);
    rifts.remove(ev);
    if (ev instanceof Meteor m && m.fall != null) m.fall.cancel();
    removeMobs(ev);
    removeDisplays(ev);
    if (ev instanceof Rift r) removeHologram(r);
    var around = near(ev.world, ev.x, ev.z, 12);
    orphans.addAll(ev.ledger.restoreAll());
    for (Player p : around) {
      var at = p.getLocation();
      if (at.getBlock().getType().isSolid() || at.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
        // Refilled ground under someone's feet (they stood in the crater): lift them to the surface.
        p.teleport(new Location(ev.world, at.getX(), top(ev.world, at.getBlockX(), at.getBlockZ()) + 1, at.getZ(), at.getYaw(), at.getPitch()));
      }
    }
    if (save) persist();
  }

  @EventHandler
  public void chunkLoad(ChunkLoadEvent event) {
    if (orphans.isEmpty() || closed) return;
    var world = event.getChunk().getWorld().getName();
    int cx = event.getChunk().getX(), cz = event.getChunk().getZ();
    if (orphans.stream().noneMatch(s -> in(s, world, cx, cz))) return;
    // Soulshale cannot always read blocks inside the load event, so the work waits one tick.
    Bukkit.getScheduler().runTask(plugin, () -> restoreOrphans(world, cx, cz));
  }

  private static boolean in(Snap s, String world, int cx, int cz) {
    return s.world.equals(world) && s.x >> 4 == cx && s.z >> 4 == cz;
  }

  /** A record leaves the list only after its block was dealt with; a refused read keeps it. */
  private void restoreOrphans(String world, int cx, int cz) {
    if (closed) return;
    var mine = new ArrayList<Snap>();
    for (Snap s : orphans) if (in(s, world, cx, cz)) mine.add(s);
    if (mine.isEmpty()) return;
    List<Snap> pending;
    try {
      pending = BlockLedger.restore(mine);
    } catch (IllegalStateException e) {
      plugin.getLogger().log(java.util.logging.Level.WARNING, "Calamity blocks not restored yet", e);
      return;
    }
    orphans.removeAll(mine);
    orphans.addAll(pending);
    persist();
  }

  // ---------------------------------------------------------------- protection of event blocks

  private Ev at(Block b) {
    for (Ev ev : all()) if (ev.world.equals(b.getWorld()) && ev.ledger.has(b)) return ev;
    return null;
  }

  private static boolean isCore(Meteor m, Block b) {
    return Math.abs(b.getX() - m.coreX) + Math.abs(b.getY() - m.coreY) + Math.abs(b.getZ() - m.coreZ) <= 1;
  }

  private static boolean isBody(Meteor m, Block b) {
    for (int[] c : m.body) if (c[0] == b.getX() && c[1] == b.getY() && c[2] == b.getZ()) return true;
    return false;
  }

  /** The core: the middle block of the ball and its six neighbours. */
  private static List<int[]> coreCells(Meteor m) {
    var out = new ArrayList<int[]>(7);
    out.add(new int[] {m.coreX, m.coreY, m.coreZ});
    for (int[] d : new int[][] {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}})
      out.add(new int[] {m.coreX + d[0], m.coreY + d[1], m.coreZ + d[2]});
    return out;
  }

  /**
   * 2026-12-22 (owner): around the crater it has to be visible that something fell: the ground is scorched in a ring that
   * thins outwards, and thrown-out rocks lie on it. Everything is in the ledger, so it comes back with the meteorite.
   */
  private void impactZone(Meteor m, int topC, int zone) {
    if (zone <= 0) return;
    var w = m.world;
    var crater = new HashSet<Long>();
    for (int dx = -m.rim; dx <= m.rim; dx++)
      for (int dz = -m.rim; dz <= m.rim; dz++)
        if (Math.hypot(dx, dz) <= m.rim + 0.3) crater.add(((long) (m.coreX + dx) << 32) ^ ((m.coreZ + dz) & 0xffffffffL));
    var edge = new ArrayList<int[]>();
    for (int i = 0; i < 48; i++) {
      double a = i * Math.PI / 24;
      edge.add(new int[] {m.coreX + (int) Math.round(Math.cos(a) * m.rim), 0, m.coreZ + (int) Math.round(Math.sin(a) * m.rim), topC});
    }
    scorch(w, m.ledger, crater, edge, zone);
    var rock = Material.BLACKSTONE.createBlockData();
    for (int i = 0; i < m.rim * 2; i++) {
      double a = random.nextDouble() * Math.PI * 2, d = m.rim + 1 + random.nextDouble() * (zone - 1);
      int x = m.coreX + (int) Math.round(Math.cos(a) * d), z = m.coreZ + (int) Math.round(Math.sin(a) * d);
      if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
      int t = top(w, x, z);
      var above = w.getBlockAt(x, t + 1, z);
      if (Math.abs(t - topC) > 3 || !ground(w.getBlockAt(x, t, z)) || !above.getType().isAir()) continue;
      m.ledger.plan(above, rock);
    }
  }

  private static boolean isFloor(Rift r, Block b) {
    for (int[] c : r.cells) if (c[0] == b.getX() && c[2] == b.getZ() && c[1] - 1 == b.getY()) return true;
    return false;
  }

  private final Map<UUID, Long> warnedAtMessage = new HashMap<>();

  /** One reply per few seconds, so a player hammering a protected block is not spammed. */
  private boolean quiet(Player p) {
    long now = clock.getAsLong();
    if (now - warnedAtMessage.getOrDefault(p.getUniqueId(), 0L) < 3000) return true;
    warnedAtMessage.put(p.getUniqueId(), now);
    return false;
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void breakBlock(BlockBreakEvent event) {
    var b = event.getBlock();
    var ev = at(b);
    if (ev == null) return;
    var p = event.getPlayer();
    if (ev instanceof Meteor m && m.impacted && isCore(m, b)) {
      if (m.cooledAge < 0) {
        event.setCancelled(true);
        p.setFireTicks(Math.max(p.getFireTicks(), 100));
        p.damage(cfg().d("meteor.break-damage", 2));
        if (!quiet(p)) lang.send(p, "calamity.meteor-hot");
        return;
      }
      if (event.isCancelled()) return;
      event.setDropItems(false);
      lootMeteor(m, p, b.getLocation());
      return;
    }
    if (ev instanceof Rift r && (r.stage == RiftStage.OPEN || r.stage == RiftStage.CLOSING) && isHeart(r, b)) {
      // The core is never broken by a player's tool: every completed break is a strike that is counted (or refused while guards live).
      event.setCancelled(true);
      hitCore(r, p, b);
      return;
    }
    if (event.isCancelled()) return;
    event.setDropItems(false); // Event blocks never drop their own material.
    if (ev instanceof Rift r && isFloor(r, b)) lootRiftFloor(r, p, b);
    // A cooled meteorite can be searched too; hot rock gives nothing, cooling it is still the job.
    if (ev instanceof Meteor m && m.cooledAge >= 0 && isBody(m, b)) find(m, "loot.meteor-find", p, b, 1);
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void placeBlock(BlockPlaceEvent event) {
    var b = event.getBlockPlaced();
    var p = event.getPlayer();
    if (at(b) == null) return;
    event.setCancelled(true);
    if (!quiet(p)) lang.send(p, "calamity.event-no-build");
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void water(PlayerBucketEmptyEvent event) {
    if (event.getBucket() != Material.WATER_BUCKET) return;
    var b = event.getBlock();
    var id = event.getPlayer().getUniqueId();
    for (Meteor m : meteors)
      if (m.impacted && m.cooledAge < 0 && m.world.equals(b.getWorld())
          && Math.abs(b.getX() - m.coreX) <= 9 && Math.abs(b.getZ() - m.coreZ) <= 9 && Math.abs(b.getY() - m.coreY) <= 12)
        m.participants.add(id);
    for (Rift r : rifts)
      if (r.world.equals(b.getWorld()))
        for (int[] c : r.cells)
          if (Math.abs(b.getX() - c[0]) <= 3 && Math.abs(b.getZ() - c[2]) <= 3 && b.getY() >= c[1] - 3 && b.getY() <= c[3] + 3) {
            r.participants.add(id);
            break;
          }
  }

  @EventHandler(ignoreCancelled = true)
  public void explode(EntityExplodeEvent event) {
    if (!all().isEmpty()) event.blockList().removeIf(b -> at(b) != null);
  }

  @EventHandler(ignoreCancelled = true)
  public void explode(BlockExplodeEvent event) {
    if (!all().isEmpty()) event.blockList().removeIf(b -> at(b) != null);
  }

  @EventHandler(ignoreCancelled = true)
  public void piston(BlockPistonExtendEvent event) {
    if (!all().isEmpty() && event.getBlocks().stream().anyMatch(b -> at(b) != null)) event.setCancelled(true);
  }

  @EventHandler(ignoreCancelled = true)
  public void piston(BlockPistonRetractEvent event) {
    if (!all().isEmpty() && event.getBlocks().stream().anyMatch(b -> at(b) != null)) event.setCancelled(true);
  }

  /** Whoever hurts an event's mob counts as a defender: it widens the scrap chance of that event. */
  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void defend(EntityDamageByEntityEvent event) {
    String id = event.getEntity().getPersistentDataContainer().get(tagKey, PersistentDataType.STRING);
    if (id == null) return;
    Entity damager = event.getDamager();
    if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Entity shooter) damager = shooter;
    if (!(damager instanceof Player p)) return;
    for (Ev ev : all()) if (ev.id.equals(id)) ev.participants.add(p.getUniqueId());
  }

  @EventHandler
  public void join(PlayerJoinEvent event) {
    loadObservation(event.getPlayer());
  }

  @EventHandler
  public void quit(PlayerQuitEvent event) {
    var id = event.getPlayer().getUniqueId();
    observed.remove(id);
    afk.remove(id);
    vanished.remove(id);
    warnedAtMessage.remove(id);
    warnedAt.remove(id);
  }

  @EventHandler
  public void afk(AfkChangeEvent event) {
    if (event.isAfk()) afk.add(event.getPlayer().getUniqueId());
    else afk.remove(event.getPlayer().getUniqueId());
  }

  @EventHandler
  public void vanish(VanishChangeEvent event) {
    if (event.isVanished()) vanished.add(event.getPlayer().getUniqueId());
    else vanished.remove(event.getPlayer().getUniqueId());
  }

  // ---------------------------------------------------------------- meteorologist

  private LoveEssentialService service() {
    return Bukkit.getServicesManager().load(LoveEssentialService.class);
  }

  /** Old NPCs keep the tag "astrologer" until the startup retag has saved them; both count. */
  private static boolean meteorologist(NpcDefinition npc) {
    String role = npc.option(ROLE_TAG, "");
    return "meteorologist".equals(role) || "astrologer".equals(role);
  }

  /**
   * The nearest quiet event of the kind that nobody has found yet, in the world of {@code from}: the prize of a won mini-game. The
   * event stays unfound (the prize is the winner's secret) and an event that is already ending is not offered.
   */
  private java.util.Optional<Location> forecastPlace(Location from, boolean meteor) {
    var places = new ArrayList<Location>();
    if (meteor) {
      for (Meteor m : meteors)
        if (m.flavour == Flavour.QUIET && !m.found && m.world.equals(from.getWorld()) && m.stage != EventRules.MeteorStage.ENDING) places.add(m.center());
    } else {
      for (Rift r : rifts)
        if (r.flavour == Flavour.QUIET && !r.found && r.world.equals(from.getWorld()) && r.stage != EventRules.RiftStage.ENDING) places.add(r.center());
    }
    var pairs = new ArrayList<double[]>();
    for (Location l : places) pairs.add(new double[] {l.getX(), l.getZ()});
    int index = dev.lovelace.loveessential.calamity.sky.SignalMeter.nearest(from.getX(), from.getZ(), pairs);
    return index < 0 ? java.util.Optional.empty() : java.util.Optional.of(places.get(index));
  }

  /** The paid talk: the meteorologist names the district of the nearest undiscovered quiet event, and the games open. */
  private void paidTalk(Player p) {
    var e = cfg();
    int grid = e.im("zone-grid", 150);
    Ev nearest = null;
    double best = Double.MAX_VALUE;
    for (Ev ev : all()) {
      if (ev.flavour != Flavour.QUIET || ev.found || !ev.world.equals(p.getWorld())) continue;
      double dx = ev.x - p.getLocation().getX(), dz = ev.z - p.getLocation().getZ(), sq = dx * dx + dz * dz;
      if (sq < best) {
        best = sq;
        nearest = ev;
      }
    }
    if (nearest == null) p.sendMessage(lang.render("calamity.meteo-paid-calm"));
    else
      p.sendMessage(
          lang.render(
              "calamity.meteo-paid-zone",
              Map.of(
                  "kind", lang.text(nearest instanceof Meteor ? "calamity.meteo-kind-meteor" : "calamity.meteo-kind-rift"),
                  "x", Integer.toString(EventRules.approximate(nearest.x, grid, nearest.offX)),
                  "z", Integer.toString(EventRules.approximate(nearest.z, grid, nearest.offZ)),
                  "world", nearest.world.getName())));
    games.open(p);
    ack(p);
  }

  /** Metadata a calling plugin (LoveContracts) reads right after a console dispatch: "the command really did its job". */
  static final String ACK_KEY = "calamity_cmd_ok";

  private void ack(Player p) {
    p.setMetadata(ACK_KEY, new org.bukkit.metadata.FixedMetadataValue(plugin, true));
  }

  /** Saves the new role tag on NPCs that still carry the old one; the old tag stays readable meanwhile. */
  private void retagMeteorologists() {
    var api = service();
    if (closed || api == null) return;
    for (var npc : api.npcs())
      if ("astrologer".equals(npc.option(ROLE_TAG, "")))
        api.save(npc.withSetting(ROLE_TAG, "meteorologist"), npc.revision())
            .exceptionally(
                error -> {
                  plugin.getLogger().warning("calamity events: role tag of " + npc.id() + " not saved: " + error);
                  return null;
                });
  }

  private boolean meteorologistClick(Player p, NpcDefinition npc) {
    if (closed || !meteorologist(npc) || !plugin.module("calamities")) return false;
    observe(p);
    return true;
  }

  private void loadObservation(Player p) {
    var api = service();
    if (api == null) return;
    UUID id = p.getUniqueId();
    api.profile(id, OBSERVATION_KEY)
        .whenComplete(
            (value, error) ->
                main.execute(
                    () -> {
                      if (closed || Bukkit.getPlayer(id) == null || error != null || value.isEmpty()) return;
                      try {
                        observed.put(id, Long.parseLong(value.get().trim()));
                      } catch (NumberFormatException ignored) {
                        // An unreadable value counts as no observation.
                      }
                    }));
  }

  /**
   * Helping the astrologer: the player stands next to the astrologer and watches the sky with him. The
   * time is stored in the profile; for the configured number of hours the player hears early warnings
   * of loud events. Once per cooldown, so it cannot be done from afar or kept running.
   */
  private void observe(Player p) {
    var e = cfg();
    long now = clock.getAsLong();
    long last = observed.getOrDefault(p.getUniqueId(), 0L);
    long cooldown = (long) (e.dm("cooldown-minutes", 30) * 60_000);
    if (last > 0 && now - last < cooldown) {
      lang.send(p, "calamity.meteo-cooldown", Map.of("minutes", Long.toString(Math.max(1, (cooldown - (now - last)) / 60_000))));
      return;
    }
    observed.put(p.getUniqueId(), now);
    var api = service();
    if (api != null)
      api.profile(p.getUniqueId(), OBSERVATION_KEY, Long.toString(now))
          .exceptionally(
              error -> {
                plugin.getLogger().warning("calamity events: observation not saved: " + error);
                return null;
              });
    lang.send(p, "calamity.meteo-observed", Map.of("hours", String.format(Locale.ROOT, "%.0f", e.dm("valid-hours", 6))));
    if (!CalamityRules.roll(e.dm("zone-hint-chance", 0.5), random)) return;
    int grid = e.im("zone-grid", 150);
    for (Rift r : rifts)
      if (r.flavour == Flavour.LOUD || r.found) {
        lang.send(
            p,
            "calamity.meteo-zone",
            Map.of(
                "x", Integer.toString(EventRules.approximate(r.x, grid, r.offX)),
                "z", Integer.toString(EventRules.approximate(r.z, grid, r.offZ)),
                "world", r.world.getName()));
        return;
      }
    lang.send(p, "calamity.meteo-calm");
  }

  private void observeCommand(Player p) {
    var api = service();
    double range = cfg().dm("range", 6);
    if (api != null)
      for (var npc : api.npcs())
        if (meteorologist(npc)) {
          var body = api.entity(npc.id());
          if (body.isPresent()
              && body.get().getWorld().equals(p.getWorld())
              && body.get().getLocation().distanceSquared(p.getLocation()) <= range * range) {
            observe(p);
            return;
          }
        }
    lang.send(p, "calamity.meteo-far");
  }

  private void meteorologistCommand(CommandSender sender, String[] args) {
    String op = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "observe";
    if (op.equals("observe")) {
      if (!(sender instanceof Player p)) throw new IllegalArgumentException("errors.input");
      observeCommand(p);
      return;
    }
    if (op.equals("game") && args.length < 3) {
      // A player starts a game for themselves; the games must have been opened by a paid talk.
      if (!(sender instanceof Player p)) throw new IllegalArgumentException("errors.input");
      games.startByTime(p);
      return;
    }
    admin(sender);
    switch (op) {
      case "paid", "game" -> {
        if (args.length < 3) throw new IllegalArgumentException("calamity.usage-events");
        var target = Bukkit.getPlayerExact(args[2]);
        if (target == null) throw new IllegalArgumentException("calamity.player-offline");
        if (op.equals("paid")) paidTalk(target);
        else games.startByTime(target);
        return;
      }
      case "telescope" -> {
        telescopeCommand(sender, args);
        return;
      }
      default -> {}
    }
    var api = service();
    if (api == null) throw new IllegalArgumentException("errors.module-disabled");
    switch (op) {
      case "create" -> {
        if (!(sender instanceof Player p)) throw new IllegalArgumentException("errors.input");
        String id = "meteorologist-" + Integer.toString(random.nextInt(0xFFFFFF), 16);
        var definition =
            NpcDefinition.create(id, p.getUniqueId(), "calamity.meteo-name", "MANNEQUIN", Position.of(p.getLocation()))
                .withSettings(Map.of(ROLE_TAG, "meteorologist", "look-at", "true"));
        api.save(definition, 0)
            .whenComplete(
                (saved, error) ->
                    main.execute(
                        () -> {
                          if (closed) return;
                          if (error != null) lang.send(sender, "errors.input");
                          else lang.send(sender, "calamity.meteo-created", Map.of("number", Integer.toString(api.number(id))));
                        }));
      }
      case "bind", "unbind" -> {
        NpcDefinition target = null;
        if (args.length > 2) {
          try {
            target = api.byNumber(Integer.parseInt(args[2])).flatMap(api::npc).orElse(null);
          } catch (NumberFormatException ignored) {
            // Falls through to the "no NPC" reply.
          }
        } else if (sender instanceof Player p && p.getTargetEntity(6) != null) {
          target = api.identify(p.getTargetEntity(6)).flatMap(api::npc).orElse(null);
        }
        if (target == null) throw new IllegalArgumentException("calamity.meteo-nonpc");
        boolean bind = op.equals("bind");
        var changed = target.withSetting(ROLE_TAG, bind ? "meteorologist" : null);
        api.save(changed, target.revision())
            .whenComplete(
                (saved, error) ->
                    main.execute(
                        () -> {
                          if (closed) return;
                          lang.send(sender, error != null ? "errors.input" : bind ? "calamity.meteo-bound" : "calamity.meteo-unbound");
                        }));
      }
      default -> throw new IllegalArgumentException("calamity.usage-events");
    }
  }


  // ---------------------------------------------------------------- meteor compass (2026-12-20, owner)

  /**
   * An item that finds quiet meteorites. Charged by a scrap of ancient debris (netherite scrap, the loot of a cooled meteorite) held in the
   * off hand: sneak + right click. A right click spends one charge, names the side of the world and a rounded distance of the nearest quiet
   * meteorite nobody has found yet, draws a beam of particles that way and, on a vanilla compass, turns its needle to the (blurred) place.
   * With {@code meteor-compass.itemsadder-id} set the item is a custom ItemsAdder one; the charge lives in its PDC either way.
   */
  private NamespacedKey compassKey() {
    return new NamespacedKey(plugin, "meteor_compass");
  }

  private NamespacedKey compassChargeKey() {
    return new NamespacedKey(plugin, "meteor_compass_charge");
  }

  private boolean isCompass(ItemStack item) {
    return item != null && item.hasItemMeta() && item.getItemMeta().getPersistentDataContainer().has(compassKey(), PersistentDataType.BYTE);
  }

  private int compassCharge(ItemStack item) {
    var value = item.getItemMeta().getPersistentDataContainer().get(compassChargeKey(), PersistentDataType.INTEGER);
    return value == null ? 0 : Math.max(0, value);
  }

  private int compassMax() {
    return Math.clamp(cfg().i("meteor-compass.max-charges", 5), 1, 20);
  }

  /** Writes the charge into the item (its PDC and its lore); the rest of the item stays as it is. */
  private void compassWrite(ItemStack item, int charge) {
    var meta = item.getItemMeta();
    int max = compassMax();
    meta.getPersistentDataContainer().set(compassChargeKey(), PersistentDataType.INTEGER, charge);
    var none = net.kyori.adventure.text.format.TextDecoration.ITALIC;
    meta.lore(List.of(
        lang.render("calamity.compass-lore-find", Map.of()).decoration(none, false),
        lang.render("calamity.compass-lore-charge",
            Map.of("bar", MeteorCompass.bar(charge, max), "charge", Integer.toString(charge), "max", Integer.toString(max))).decoration(none, false),
        lang.render("calamity.compass-lore-how", Map.of("item", compassFuel().name())).decoration(none, false)));
    item.setItemMeta(meta);
  }

  private Material compassFuel() {
    var m = Material.matchMaterial(cfg().s("meteor-compass.charge-material", "NETHERITE_SCRAP"));
    return m != null && m.isItem() ? m : Material.NETHERITE_SCRAP;
  }

  /** A new compass with {@code charge} charges. */
  public ItemStack compass(int charge) {
    ItemStack item = null;
    String custom = cfg().s("meteor-compass.itemsadder-id", "");
    if (OwnContent.active()) {
      item = OwnContent.item(custom);
    } else if (!custom.isBlank() && CustomBlocks.available()) {
      try {
        var type = Class.forName("dev.lone.itemsadder.api.CustomStack");
        Object stack = type.getMethod("getInstance", String.class).invoke(null, custom);
        if (stack != null) item = (ItemStack) type.getMethod("getItemStack").invoke(stack);
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        item = null; // The id or the API is not there: the vanilla compass below.
      }
    }
    if (item == null) item = new ItemStack(Material.COMPASS);
    var meta = item.getItemMeta();
    if (custom.isBlank() || !meta.hasDisplayName())
      meta.displayName(lang.render("calamity.compass-name", Map.of()).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
    meta.getPersistentDataContainer().set(compassKey(), PersistentDataType.BYTE, (byte) 1);
    item.setItemMeta(meta);
    compassWrite(item, Math.clamp(charge, 0, compassMax()));
    return item;
  }

  /** {@code compass give <player> [charge]}: admin issue; the item is also what the owner sells or crafts later. */
  private void compassCommand(CommandSender sender, String[] args) {
    if (args.length < 3 || !args[1].equalsIgnoreCase("give")) throw new IllegalArgumentException("calamity.usage-events");
    var target = Bukkit.getPlayerExact(args[2]);
    if (target == null) throw new IllegalArgumentException("calamity.player-offline");
    int charge = 0;
    if (args.length > 3) {
      try {
        charge = Integer.parseInt(args[3]);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("calamity.usage-events");
      }
    }
    target.getInventory().addItem(compass(charge)).values().forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
    lang.send(target, "calamity.compass-given");
    lang.send(sender, "calamity.compass-sent", Map.of("player", target.getName()));
  }

  /** Sneak + right click charges with the fuel of the off hand; right click uses a charge. */
  @EventHandler(priority = EventPriority.HIGH)
  public void compassClick(PlayerInteractEvent event) {
    if (closed || event.getHand() != EquipmentSlot.HAND || !cfg().b("meteor-compass.enabled", true)) return;
    var action = event.getAction();
    if (action != org.bukkit.event.block.Action.RIGHT_CLICK_AIR && action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return;
    var p = event.getPlayer();
    var item = p.getInventory().getItemInMainHand();
    if (!isCompass(item)) return;
    event.setCancelled(true);
    if (p.hasCooldown(item)) return;
    int charge = compassCharge(item);
    if (p.isSneaking()) compassCharge(p, item, charge);
    else compassUse(p, item, charge);
  }

  private void compassCharge(Player p, ItemStack item, int charge) {
    int max = compassMax(), per = Math.clamp(cfg().i("meteor-compass.charges-per-scrap", 1), 1, 5);
    var off = p.getInventory().getItemInOffHand();
    if (charge >= max) {
      lang.send(p, "calamity.compass-full");
      return;
    }
    if (off.getType() != compassFuel() || off.getAmount() <= 0) {
      lang.send(p, "calamity.compass-no-fuel", Map.of("item", compassFuel().name()));
      return;
    }
    int add = MeteorCompass.added(charge, off.getAmount(), per, max);
    off.setAmount(off.getAmount() - MeteorCompass.scrapFor(add, per));
    p.getInventory().setItemInOffHand(off.getAmount() <= 0 ? null : off);
    compassWrite(item, charge + add);
    p.getInventory().setItemInMainHand(item);
    p.getWorld().playSound(p.getLocation(), Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, 0.7f, 1.4f);
    p.spawnParticle(Particle.REVERSE_PORTAL, p.getLocation().add(0, 1.2, 0), 30, 0.4, 0.5, 0.4, 0.1);
    p.setCooldown(item, 10);
    lang.send(p, "calamity.compass-charged", Map.of("charge", Integer.toString(charge + add), "max", Integer.toString(max)));
  }

  /** The nearest quiet meteorite of the player's world that nobody found, within the compass range. */
  private Optional<Meteor> compassTarget(Player p) {
    double range = Math.clamp(cfg().i("meteor-compass.range", 1500), 100, 10_000), best = range * range;
    Meteor nearest = null;
    for (Meteor m : meteors) {
      if (m.flavour != Flavour.QUIET || m.found || m.stage == EventRules.MeteorStage.ENDING || !m.world.equals(p.getWorld())) continue;
      double dx = m.x - p.getLocation().getX(), dz = m.z - p.getLocation().getZ(), sq = dx * dx + dz * dz;
      if (sq < best) {
        best = sq;
        nearest = m;
      }
    }
    return Optional.ofNullable(nearest);
  }

  private void compassUse(Player p, ItemStack item, int charge) {
    if (charge <= 0) {
      lang.send(p, "calamity.compass-empty", Map.of("item", compassFuel().name()));
      return;
    }
    var target = compassTarget(p);
    p.setCooldown(item, Math.clamp(cfg().i("meteor-compass.cooldown-seconds", 20), 1, 600) * 20);
    if (target.isEmpty()) { // Nothing to find: the charge stays.
      p.getWorld().playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 0.6f);
      lang.send(p, "calamity.compass-calm");
      return;
    }
    var m = target.get();
    int grid = Math.clamp(cfg().i("meteor-compass.grid", 60), 10, 500);
    double ax = EventRules.approximate(m.x, grid, m.offX), az = EventRules.approximate(m.z, grid, m.offZ);
    double dx = ax - p.getLocation().getX(), dz = az - p.getLocation().getZ(), distance = Math.hypot(dx, dz);
    compassWrite(item, charge - 1);
    if (item.getType() == Material.COMPASS && item.getItemMeta() instanceof org.bukkit.inventory.meta.CompassMeta meta) {
      meta.setLodestone(new Location(p.getWorld(), ax, p.getLocation().getY(), az));
      meta.setLodestoneTracked(false);
      item.setItemMeta(meta);
    }
    p.getInventory().setItemInMainHand(item);
    if (distance < grid) lang.send(p, "calamity.compass-near", Map.of("radius", Integer.toString(grid)));
    else
      lang.send(p, "calamity.compass-found", Map.of("side", MeteorCompass.side(dx, dz),
          "distance", Integer.toString(MeteorCompass.roundedDistance(distance, Math.max(10, grid / 3))), "left", Integer.toString(charge - 1)));
    compassShow(p, dx, dz);
  }

  /** A ring that spreads from the player and a beam of light that shoots towards the meteorite; seen only by the one who used it. */
  private void compassShow(Player p, double dx, double dz) {
    double length = Math.hypot(dx, dz);
    if (length < 1) return;
    final double ux = dx / length, uz = dz / length;
    final var base = p.getLocation().clone();
    p.getWorld().playSound(base, Sound.ITEM_LODESTONE_COMPASS_LOCK, 1f, 0.8f);
    p.getWorld().playSound(base, Sound.BLOCK_BEACON_POWER_SELECT, 0.6f, 1.6f);
    new org.bukkit.scheduler.BukkitRunnable() {
      int i;

      @Override
      public void run() {
        if (!p.isOnline() || closed || ++i > 16) {
          cancel();
          return;
        }
        var origin = p.getLocation().add(0, 1.0, 0);
        double ring = 0.6 + i * 0.28;
        for (int k = 0; k < 28; k++) {
          double a = k * Math.PI * 2 / 28;
          p.spawnParticle(Particle.END_ROD, origin.getX() + Math.cos(a) * ring, origin.getY() - 0.4, origin.getZ() + Math.sin(a) * ring, 1, 0, 0.02, 0, 0);
        }
        for (int d = 2; d <= 3 + i * 3; d++) {
          double rise = 0.15 * d / 3.0;
          p.spawnParticle(Particle.SOUL_FIRE_FLAME, origin.getX() + ux * d, origin.getY() + rise, origin.getZ() + uz * d, 1, 0.05, 0.05, 0.05, 0);
          if (d % 4 == 0) p.spawnParticle(Particle.ELECTRIC_SPARK, origin.getX() + ux * d, origin.getY() + rise, origin.getZ() + uz * d, 2, 0.2, 0.2, 0.2, 0.2);
        }
      }
    }.runTaskTimer(plugin, 0, 2);
  }

  // ---------------------------------------------------------------- ritual of summoning (mega events)

  private NamespacedKey sealKey() {
    return new NamespacedKey(plugin, "calamity_seal");
  }

  private void readAltar(String text) {
    var parts = text.split(";");
    if (parts.length != 4) return;
    var w = Bukkit.getWorld(parts[0]);
    if (w == null) return;
    try {
      altar = new Location(w, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
    } catch (NumberFormatException ignored) {
      // An unreadable altar is simply "not set".
    }
  }

  private void saveAltar() {
    store.profile(STATE_ID, ALTAR_KEY, altar == null ? "" : altar.getWorld().getName() + ";" + altar.getBlockX() + ";" + altar.getBlockY() + ";" + altar.getBlockZ());
  }

  /** A seal for one kind of mega event ({@code meteor} or {@code rift}); spent on the altar. */
  public ItemStack seal(String kind) {
    var item = new ItemStack(Material.NETHER_STAR);
    var meta = item.getItemMeta();
    meta.displayName(lang.render("calamity.seal-name-" + kind, Map.of()).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
    meta.lore(List.of(
        lang.render("calamity.seal-lore-" + kind, Map.of()).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false),
        lang.render("calamity.seal-lore-use", Map.of()).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false)));
    meta.setEnchantmentGlintOverride(true);
    meta.getPersistentDataContainer().set(sealKey(), PersistentDataType.STRING, kind);
    item.setItemMeta(meta);
    return item;
  }

  private String sealKind(ItemStack item) {
    if (item == null || !item.hasItemMeta()) return null;
    String kind = item.getItemMeta().getPersistentDataContainer().get(sealKey(), PersistentDataType.STRING);
    return "meteor".equals(kind) || "rift".equals(kind) ? kind : null;
  }

  private int megaCount() {
    int n = 0;
    for (Ev ev : all()) if (ev instanceof Meteor m ? m.mega : ((Rift) ev).mega) n++;
    return n;
  }

  private boolean sameBlock(Location a, Block b) {
    return a != null && a.getWorld().equals(b.getWorld()) && a.getBlockX() == b.getX() && a.getBlockY() == b.getY() && a.getBlockZ() == b.getZ();
  }

  /** A right click on the altar with a seal starts the ritual; without a seal it only tells what is needed. */
  @EventHandler(priority = EventPriority.HIGH)
  public void altarClick(PlayerInteractEvent event) {
    if (closed || altar == null || event.getHand() != EquipmentSlot.HAND || event.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return;
    var block = event.getClickedBlock();
    if (block == null || !sameBlock(altar, block)) return;
    var p = event.getPlayer();
    String kind = sealKind(event.getItem());
    event.setCancelled(true);
    if (kind == null) {
      if (!quiet(p)) lang.send(p, "calamity.altar-hint");
      return;
    }
    ritual(p, kind, event.getItem());
  }

  /**
   * Order matters (a refused ritual costs nothing): every condition is checked first, then the event is created, and only after that
   * the coins, the items and the seal are taken. If the charge fails after all, the just-created event is undone.
   */
  private void ritual(Player p, String kind, ItemStack seal) {
    var e = cfg();
    if (!plugin.module("calamities")) return;
    long now = clock.getAsLong();
    var denominations = love.economy().map(dev.lovelace.lovecore.api.economy.LoveEconomy::allDenominations).orElse(null);
    long coins = 0;
    try {
      coins = Math.max(0, dev.lovelace.lovecore.api.economy.MoneyParser.parse(e.s("ritual.cost-coins", "20g"), denominations == null ? dev.lovelace.lovecore.api.economy.MoneyParser.STANDARD : denominations));
    } catch (IllegalArgumentException | ArithmeticException bad) {
      plugin.getLogger().warning("calamity events: ritual.cost-coins is unreadable: " + bad.getMessage());
      lang.send(p, "errors.input");
      return;
    }
    boolean meteor = kind.equals("meteor");
    boolean fits = megaCount() < e.i("mega.max-active", 1) && EventRules.canStart(count(kind), meteor ? e.maxMeteors : e.maxRifts);
    int helpers = near(p.getWorld(), altar.getX(), altar.getZ(), e.d("ritual.radius", 8)).size();
    String problem =
        EventRules.ritualProblem(p.getWorld().equals(altar.getWorld()), now, lastRitual, e.i("ritual.cooldown-minutes", 180) * 60_000L,
            helpers, e.i("ritual.min-players", 2), meteor, p.getWorld().getTime(), fits);
    if (problem != null) {
      lang.send(p, "calamity." + problem);
      return;
    }
    var items = new LinkedHashMap<Material, Integer>();
    for (var raw : e.maps("ritual.cost-items")) {
      var material = Material.matchMaterial(String.valueOf(raw.get("material")));
      int amount = raw.get("amount") instanceof Number n ? n.intValue() : 1;
      if (material != null && material.isItem() && amount > 0) items.merge(material, amount, Integer::sum);
    }
    var economy = love.economy().orElse(null);
    if (coins > 0 && economy == null) {
      lang.send(p, "calamity.ritual-no-economy");
      return;
    }
    for (var need : items.entrySet())
      if (!p.getInventory().containsAtLeast(new ItemStack(need.getKey()), need.getValue())) {
        lang.send(p, "calamity.ritual-cost", Map.of("need", costText(items, coins)));
        return;
      }
    if (coins > 0 && !economy.has(p, coins)) {
      lang.send(p, "calamity.ritual-cost", Map.of("need", costText(items, coins)));
      return;
    }
    var ev = create(kind, Flavour.LOUD, altar, active(), false, true);
    if (ev == null) {
      lang.send(p, "calamity.events-nosite");
      return;
    }
    if (coins > 0 && !economy.charge(p, coins)) {
      finish(ev, true);
      lang.send(p, "calamity.ritual-cost", Map.of("need", costText(items, coins)));
      return;
    }
    for (var need : items.entrySet()) p.getInventory().removeItem(new ItemStack(need.getKey(), need.getValue()));
    seal.setAmount(seal.getAmount() - 1);
    lastRitual = now;
    store.profile(STATE_ID, RITUAL_KEY, Long.toString(now));
    ev.participants.add(p.getUniqueId());
    var at = altar.clone().add(0.5, 1.2, 0.5);
    particles(at, Particle.SOUL_FIRE_FLAME, 80, 1.2, 0.2);
    particles(at, Particle.REVERSE_PORTAL, 120, 1.5, 0.5);
    sound(at, Sound.BLOCK_BEACON_ACTIVATE, 3f, 0.5f);
    sound(at, Sound.ENTITY_WITHER_SPAWN, 2f, 0.6f);
    r(ev);
    for (Player each : near(p.getWorld(), altar.getX(), altar.getZ(), e.d("announce-radius", 150)))
      each.sendMessage(lang.render("calamity.ritual-done", Map.of("name", p.getName())));
  }

  /** Marks the event of a ritual as joined by everyone at the altar, so they share the reward. */
  private void r(Ev ev) {
    for (Player near : near(altar.getWorld(), altar.getX(), altar.getZ(), cfg().d("ritual.radius", 8))) ev.participants.add(near.getUniqueId());
  }

  private String costText(Map<Material, Integer> items, long coins) {
    var parts = new ArrayList<String>();
    for (var need : items.entrySet()) parts.add(need.getValue() + "x " + need.getKey().name().toLowerCase(Locale.ROOT).replace('_', ' '));
    if (coins > 0) parts.add(cfg().s("ritual.cost-coins", "20g"));
    return String.join(", ", parts);
  }

  private void telescopeCommand(CommandSender sender, String[] args) {
    String op = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "show";
    switch (op) {
      case "bind" -> {
        if (!(sender instanceof Player p)) throw new IllegalArgumentException("errors.input");
        var target = p.getTargetBlockExact(6);
        if (target == null) throw new IllegalArgumentException("calamity.altar-look");
        games.telescope(target.getLocation());
        lang.send(sender, "calamity.telescope-bound", Map.of("x", Integer.toString(target.getX()), "y", Integer.toString(target.getY()), "z", Integer.toString(target.getZ())));
      }
      case "unbind" -> {
        games.telescope(null);
        lang.send(sender, "calamity.telescope-unbound");
      }
      case "show" -> {
        var at = games.telescope();
        lang.send(sender, at == null ? "calamity.telescope-none" : "calamity.telescope-bound",
            at == null ? Map.of() : Map.of("x", Integer.toString(at.getBlockX()), "y", Integer.toString(at.getBlockY()), "z", Integer.toString(at.getBlockZ())));
      }
      default -> throw new IllegalArgumentException("calamity.usage-events");
    }
  }

  private void altarCommand(CommandSender sender, String[] args) {
    String op = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "show";
    switch (op) {
      case "bind" -> {
        if (!(sender instanceof Player p)) throw new IllegalArgumentException("calamity.players-only");
        var target = p.getTargetBlockExact(6);
        if (target == null) throw new IllegalArgumentException("calamity.altar-look");
        altar = target.getLocation();
        saveAltar();
        lang.send(sender, "calamity.altar-bound", Map.of("x", Integer.toString(target.getX()), "y", Integer.toString(target.getY()), "z", Integer.toString(target.getZ())));
      }
      case "unbind" -> {
        altar = null;
        saveAltar();
        lang.send(sender, "calamity.altar-unbound");
      }
      case "show" -> lang.send(sender, altar == null ? "calamity.altar-none" : "calamity.altar-bound",
          altar == null ? Map.of() : Map.of("x", Integer.toString(altar.getBlockX()), "y", Integer.toString(altar.getBlockY()), "z", Integer.toString(altar.getBlockZ())));
      default -> throw new IllegalArgumentException("calamity.usage-events");
    }
  }

  /** {@code ritual give <player> meteor|rift}: the seal of the meteorologist; LoveContracts runs it once per player. */
  private void ritualCommand(CommandSender sender, String[] args) {
    if (args.length < 4 || !args[1].equalsIgnoreCase("give")) throw new IllegalArgumentException("calamity.usage-events");
    var target = Bukkit.getPlayerExact(args[2]);
    String kind = args[3].toLowerCase(Locale.ROOT);
    if (target == null) throw new IllegalArgumentException("calamity.player-offline");
    if (!kind.equals("meteor") && !kind.equals("rift")) throw new IllegalArgumentException("calamity.usage-events");
    target.getInventory().addItem(seal(kind)).values().forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
    lang.send(target, "calamity.seal-given");
    ack(target);
    lang.send(sender, "calamity.seal-sent", Map.of("player", target.getName(), "kind", kind));
  }

  // ---------------------------------------------------------------- commands

  private void admin(CommandSender sender) {
    if (!sender.hasPermission("loveessential.calamities.admin")) throw new IllegalArgumentException("errors.permission");
  }

  /** The subcommands of this module; returns false when {@code sub} is not one of them. */
  public boolean command(CommandSender sender, String sub, String[] args) {
    switch (sub) {
      case "meteor", "rift" -> {
        admin(sender);
        kindCommand(sender, sub, args);
      }
      case "clear" -> {
        admin(sender);
        int n = clear(null);
        lang.send(sender, "calamity.events-cleared", Map.of("n", Integer.toString(n)));
      }
      case "list" -> {
        admin(sender);
        list(sender);
      }
      case "altar" -> {
        admin(sender);
        altarCommand(sender, args);
      }
      case "ritual" -> {
        admin(sender);
        ritualCommand(sender, args);
      }
      case "compass" -> {
        admin(sender);
        compassCommand(sender, args);
      }
      case "meteorologist", "astrologer" -> meteorologistCommand(sender, args);
      default -> {
        return false;
      }
    }
    return true;
  }

  private void kindCommand(CommandSender sender, String kind, String[] args) {
    String op = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "list";
    switch (op) {
      case "start" -> start(sender, kind, args);
      case "clear" -> lang.send(sender, "calamity.events-cleared", Map.of("n", Integer.toString(clear(kind))));
      case "list" -> list(sender);
      default -> throw new IllegalArgumentException("calamity.usage-events");
    }
  }

  private Flavour flavourOf(String word) {
    if (word == null) return Flavour.LOUD;
    return switch (word.toLowerCase(Locale.ROOT)) {
      case "quiet", "тихий", "тихое" -> Flavour.QUIET;
      case "loud", "общий", "общее" -> Flavour.LOUD;
      default -> throw new IllegalArgumentException("calamity.usage-events");
    };
  }

  private void start(CommandSender sender, String kind, String[] args) {
    Flavour flavour = Flavour.LOUD;
    boolean now = false, mega = false;
    for (int i = 2; i < args.length; i++) {
      switch (args[i].toLowerCase(Locale.ROOT)) {
        case "now" -> now = true;
        case "mega" -> mega = true;
        default -> flavour = flavourOf(args[i]);
      }
    }
    var e = cfg();
    if (mega) flavour = Flavour.LOUD; // a mega event is never a secret
    if (mega && megaCount() >= e.i("mega.max-active", 1) || !EventRules.canStart(count(kind), kind.equals("meteor") ? e.maxMeteors : e.maxRifts)) {
      lang.send(sender, "calamity.events-limit");
      return;
    }
    var players = active();
    if (players.isEmpty()) {
      lang.send(sender, "calamity.events-noplayers");
      return;
    }
    Location anchor = sender instanceof Player p ? p.getLocation() : players.get(random.nextInt(players.size())).getLocation();
    var ev = create(kind, flavour, anchor, players, now, mega);
    if (ev == null) {
      lang.send(sender, "calamity.events-nosite");
      return;
    }
    lang.send(sender, "calamity.events-started", Map.of("kind", kind, "flavour", flavour.name().toLowerCase(Locale.ROOT), "id", ev.id,
        "x", Integer.toString(ev.x), "z", Integer.toString(ev.z)));
    long warnMs = ev instanceof Meteor m ? m.warnMs : ((Rift) ev).warnMs;
    if (warnMs > 0) lang.send(sender, "calamity.events-warned", Map.of("seconds", Long.toString(warnMs / 1000)));
  }

  /** Ends every event (of one kind, or all) and puts the world back. */
  public int clear(String kind) {
    int n = 0;
    for (Ev ev : all())
      if (kind == null || ev.kind().equals(kind)) {
        finish(ev, true);
        n++;
      }
    return n;
  }

  private void list(CommandSender sender) {
    var all = all();
    if (all.isEmpty()) lang.send(sender, "calamity.events-empty");
    for (Ev ev : all)
      lang.send(sender, "calamity.events-line", Map.of(
          "kind", ev.kind(), "flavour", ev.flavour.name().toLowerCase(Locale.ROOT), "stage", ev.stageName(), "id", ev.id,
          "age", Long.toString(ev.age / 1000), "x", Integer.toString(ev.x), "z", Integer.toString(ev.z), "world", ev.world.getName()));
    for (Ev ev : all) {
      String why = waitingReason(ev);
      if (why != null) lang.send(sender, "calamity.events-wait", Map.of("id", ev.id, "why", lang.text("calamity.wait-" + why)));
    }
  }

  /**
   * Why an event is still "incoming" (2026-12-12: an owner saw "incoming" and nothing else, with no way to tell a normal warning
   * from a stuck event). Null when it is not waiting. The warning is the normal wait of a loud event started without {@code now};
   * the other two reasons are the guards of {@link #advance(Meteor, long, List)}.
   */
  private String waitingReason(Ev ev) {
    boolean incoming = ev instanceof Meteor m ? m.stage == MeteorStage.INCOMING : ev instanceof Rift r && r.stage == RiftStage.INCOMING;
    if (!incoming) return null;
    long warnMs = ev instanceof Meteor m ? m.warnMs : ((Rift) ev).warnMs;
    boolean armed = ev instanceof Meteor m ? m.armed : ((Rift) ev).armed;
    if (!armed) return "plan";
    if (ev.age < warnMs) return "warning";
    if (!siteLoaded(ev)) return "chunks";
    return null;
  }

  // ---------------------------------------------------------------- read access

  /** Active events as {@code kind:flavour:stage}, for tests and other modules. */
  public List<String> describe() {
    var out = new ArrayList<String>();
    for (Ev ev : all()) out.add(ev.kind() + ":" + ev.flavour.name().toLowerCase(Locale.ROOT) + ":" + ev.stageName());
    return out;
  }

  public int meteors() {
    return meteors.size();
  }

  public int rifts() {
    return rifts.size();
  }
}
