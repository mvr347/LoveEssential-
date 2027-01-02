package dev.lovelace.loveessential.npc;

import dev.lovelace.loveessential.module.Bypass;
import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.*;
import dev.lovelace.loveessential.api.LoveEssentialService.*;
import dev.lovelace.loveessential.condition.*;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.storage.SqliteStore;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class NpcService implements Listener, AutoCloseable {
  private final JavaPlugin plugin;
  private final MainThread main;
  private final SqliteStore store;
  private final Lang lang;
  private final ConditionEngine conditions;
  private final ActionEngine actions;
  private final LoveBridge love;
  private final ConcurrentHashMap<String, NpcDefinition> definitions = new ConcurrentHashMap<>();
  private final Map<String, Integer> numbers = new ConcurrentHashMap<>();

  public int number(String id) {
    return numbers.getOrDefault(id, 0);
  }

  public Optional<String> byNumber(int number) {
    return numbers.entrySet().stream()
        .filter(e -> e.getValue() == number)
        .map(Map.Entry::getKey)
        .findFirst();
  }

  /** Lets an integration veto a spawn (schedules, provider contract); true allows it. */
  private volatile Predicate<NpcDefinition> spawnGate = n -> true;
  /** Told when an NPC changed its place (see {@link NpcPlaces}): the provider moves the hologram with it. */
  private volatile Consumer<String> relocated = id -> {};

  public void relocated(Consumer<String> listener) {
    relocated = Objects.requireNonNull(listener);
  }

  /** Where the NPC stands now: its active place, or its spawn point. */
  public Position placeOf(String id) {
    var n = definitions.get(id);
    if (n == null) return null;
    var slot = slot(n);
    return slot != null ? slot.at() : n.spawn();
  }

  public void spawnGate(Predicate<NpcDefinition> gate) {
    spawnGate = Objects.requireNonNull(gate);
  }

  /** NPC ids hidden by an integration (LoveCore spawn/despawn); they are never spawned into the world. */
  private final Set<String> hidden = ConcurrentHashMap.newKeySet();

  /**
   * Hides an NPC: removes its live entities, and later world spawns are refused until {@link
   * #show(String)}. Editor previews are not affected. Main thread only.
   */
  public void hide(String id) {
    hidden.add(id);
    remove(id);
  }

  /**
   * Allows the NPC to spawn again. The next NPC tick spawns it if a player is in range; the
   * spawn failure backoff is cleared so that tick is not delayed. Main thread only.
   */
  public void show(String id) {
    hidden.remove(id);
    spawnFailures.remove(id);
  }

  /** Whether the NPC is currently hidden by {@link #hide(String)}. */
  public boolean hidden(String id) {
    return hidden.contains(id);
  }

  public String resolve(String id) {
    return numbers.entrySet().stream()
        .filter(e -> e.getValue().toString().equals(id))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(id);
  }

  private final Map<String, Live> live = new HashMap<>();
  private final Map<UUID, Long> clicked = new HashMap<>();
  private final Map<String, Long> spawnFailures = new HashMap<>();
  private final Map<String, Hook> hooks = new ConcurrentHashMap<>();

  private record Hook(int priority, InteractionProvider provider) {}

  private enum Trigger {
    RIGHT_CLICK,
    LEFT_CLICK
  }

  private final ExecutorService paths;
  private final NamespacedKey entityKey;
  private final Random random = new Random();
  private BukkitTask task;
  private long tick;
  private boolean closed;
  private int plansThisTick;
  private final Semaphore pathSlots;
  private final ArrayDeque<Capture> captures = new ArrayDeque<>();

  private static final class Capture {
    final Live live;
    final int generation;
    final NpcDefinition definition;
    final World world;
    final PathSearch.Cell start, target;
    PathSearch.Cell goal;
    double goalDistance;
    final int x, y, z, width, height;
    final BitSet cells = new BitSet();
    int cursor;

    Capture(Live live, NpcDefinition definition, Location destination, int radius) {
      this.live = live;
      generation = live.movementGeneration;
      this.definition = definition;
      var at = live.entity.getLocation();
      world = at.getWorld();
      start = new PathSearch.Cell(at.getBlockX(), at.getBlockY(), at.getBlockZ());
      target =
          new PathSearch.Cell(
              destination.getBlockX(), destination.getBlockY(), destination.getBlockZ());
      goal = start;
      goalDistance =
          Math.pow(start.x() - target.x(), 2)
              + Math.pow(start.y() - target.y(), 2)
              + Math.pow(start.z() - target.z(), 2);
      x = start.x() - radius;
      z = start.z() - radius;
      y = Math.max(world.getMinHeight() + 1, start.y() - 4);
      height = Math.min(world.getMaxHeight() - 3, start.y() + 4) - y + 1;
      width = radius * 2 + 1;
    }
  }

  private void cancelCaptures() {
    for (var capture : captures) {
      capture.live.planning = false;
      pathSlots.release();
    }
    captures.clear();
  }

  private DialogService dialogs;
  private List<? extends Player> eligiblePlayers = List.of();
  private final Map<String, Long> trackingFailures = new HashMap<>();
  private Predicate<Player> vanished = p -> false;

  public void vanish(Predicate<Player> check) {
    vanished = check;
  }

  private static final class Live {
    final String key;
    final String id;
    final UUID viewer;
    final long revision;
    final LivingEntity entity;
    final boolean preview;
    final NpcDefinition previewDefinition;
    int point, direction = 1, wait, stuck, failures;
    /** Index of the trajectory being walked (0 = the main route). */
    int traj;
    /**
     * Where the feet were when the NPC took a temporary seat (a point's pose or a cushion it stopped on), null otherwise. Such a
     * seat is left as soon as the NPC has somewhere to go.
     */
    Location seatedAt;
    /** {@link #travelling}: it is on its way somewhere; {@link #holdStanding}: the point it waits at says "stand". */
    boolean travelling, holdStanding;
    /** Ticks spent standing still since the last walk. */
    int still;
    long pauseUntil;
    boolean planning, finished;
    List<PathSearch.Cell> path = List.of();
    int pathIndex;
    Location last;
    NpcRoutine.State routine;
    int movementGeneration;
    /** The place the NPC was last sent to (see {@link NpcPlaces}); {@link #placeKnown} is false until the first look. */
    NpcPlaces.Slot place;

    boolean placeKnown;

    Live(String key, NpcDefinition n, UUID viewer, LivingEntity e, boolean preview) {
      this.key = key;
      id = n.id();
      revision = n.revision();
      this.viewer = viewer;
      entity = e;
      last = e.getLocation();
      this.preview = preview;
      this.previewDefinition = n;
    }
  }

  public NpcService(
      JavaPlugin plugin,
      MainThread main,
      SqliteStore store,
      Lang lang,
      ConditionEngine conditions,
      ActionEngine actions,
      LoveBridge love) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.conditions = conditions;
    this.actions = actions;
    this.love = love;
    entityKey = new NamespacedKey(plugin, "npc");
    pathSlots =
        new Semaphore(
            Math.clamp(plugin.getConfig().getInt("npc.pathfinding.max-pending", 8), 1, 32));
    int threads = Math.max(1, Math.min(4, plugin.getConfig().getInt("npc.pathfinding.threads", 2)));
    paths =
        new ThreadPoolExecutor(
            threads,
            threads,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64),
            Thread.ofPlatform().name("love-path-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());
  }

  public void dialogs(DialogService d) {
    dialogs = d;
  }

  public CompletableFuture<Void> load() {
    return store
        .list("npc", NpcDefinition.class)
        .thenCompose(
            list ->
                store
                    .npcNumbers(list.stream().map(SqliteStore.Document::id).toList())
                    .thenApply(
                        allocated -> {
                          numbers.clear();
                          numbers.putAll(allocated);
                          return list;
                        }))
        .thenCompose(
            list ->
                main.call(
                    () -> {
                      definitions.clear();
                      list.forEach(d -> definitions.put(d.id(), d.value().revision(d.revision())));
                      return null;
                    }));
  }

  public void start() {
    MainThread.require();
    if (task != null) task.cancel();
    HandlerList.unregisterAll(this);
    Bukkit.getPluginManager().registerEvents(this, plugin);
    for (var w : Bukkit.getWorlds()) {
      for (var c : w.getLoadedChunks()) sweepOrphans(c);
    }
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
  }

  public void enabled(boolean value) {
    MainThread.require();
    if (value) {
      start();
      return;
    }
    if (task != null) {
      task.cancel();
      task = null;
    }
    HandlerList.unregisterAll(this);
    live.values().forEach(l -> l.entity.remove());
    live.clear();
    placed.values().forEach(p -> { if (p.seat() != null) p.seat().remove(); });
    placed.clear();
    clicked.clear();
    eligiblePlayers = List.of();
    trackingFailures.clear();
    spawnFailures.clear();
    cancelCaptures();
  }

  public Optional<NpcDefinition> get(String id) {
    var exact = definitions.get(id);
    return Optional.ofNullable(exact != null ? exact : definitions.get(resolve(id)));
  }

  public Collection<NpcDefinition> all() {
    return List.copyOf(definitions.values());
  }

  /** Same resolved text as the entity name, including names published by the NPC editor. */
  public net.kyori.adventure.text.Component displayName(NpcDefinition definition) {
    return lang.render(definition.nameKey());
  }

  public NpcValidator validator(Predicate<String> text) {
    return new NpcValidator(text, conditions::known, actions::known);
  }

  public CompletableFuture<NpcDefinition> save(NpcDefinition npc, long expected) {
    return save(npc, expected, "api");
  }

  private Optional<String> pinnedSkin(NpcDefinition n) {
    var section = plugin.getConfig().getConfigurationSection("npc.pinned-skins");
    if (section == null) return Optional.empty();
    return NpcSkins.pinned(
        section.getValues(false),
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(displayName(n)),
        n.settings());
  }

  public CompletableFuture<NpcDefinition> save(NpcDefinition npc, long expected, String actor) {
    MainThread.require();
    // Another plugin recreates its NPC with whatever skin it remembers: the pinned one wins then.
    if ("provider".equals(actor) && !definitions.containsKey(npc.id()))
      npc = NpcSkins.apply(npc, pinnedSkin(npc));
    var checked = npc;
    validate(checked, Bypass.activeActor(actor));
    return store
        .saveNpc(checked.id(), expected, checked.revision(expected + 1), actor)
        .thenCompose(
            result ->
                main.call(
                    () -> {
                      var saved = checked.revision(result.revision());
                      numbers.put(checked.id(), result.number());
                      var previous = definitions.put(checked.id(), saved);
                      remove(checked.id());
                      Bukkit.getPluginManager().callEvent(new NpcChangedEvent(previous, saved));
                      return saved;
                    }));
  }

  public void validate(NpcDefinition n) {
    validate(n, false);
  }

  /** {@code bypassCount}: an administrator in {@code /lea bypass} may exceed {@code npc.max-definitions}. */
  public void validate(NpcDefinition n, boolean bypassCount) {
    var errors =
        validator(lang::contains)
            .validate(n, plugin.getConfig().getInt("npc.max-route-points", 128));
    if (!errors.isEmpty()) throw new IllegalArgumentException(errors.getFirst());
    if (!plugin.getConfig().getStringList("npc.allowed-types").contains(n.entityType()))
      throw new IllegalArgumentException("validation.entity");
    var type = EntityType.valueOf(n.entityType());
    if (!type.isAlive() || type == EntityType.PLAYER)
      throw new IllegalArgumentException("validation.entity");
    var at = n.spawn().location();
    if (!at.getWorld().getWorldBorder().isInside(at)
        || at.getY() < at.getWorld().getMinHeight()
        || at.getY() >= at.getWorld().getMaxHeight() - 2)
      throw new IllegalArgumentException("validation.position");
    if (!bypassCount
        && !definitions.containsKey(n.id())
        && definitions.size() >= plugin.getConfig().getInt("npc.max-definitions", 1000))
      throw new IllegalArgumentException("validation.limit");
  }

  public CompletableFuture<Void> delete(String id, long revision) {
    return delete(id, revision, "api");
  }

  public CompletableFuture<Void> delete(String id, long revision, String actor) {
    return store
        .delete("npc", id, revision, actor)
        .thenCompose(
            v ->
                main.call(
                    () -> {
                      deleted(id);
                      return null;
                    }));
  }

  /** Persistence must finish even when shutdown discards the optional main-thread cleanup. */
  public CompletableFuture<Void> deleteLatest(String id, String actor) {
    MainThread.require();
    hide(id);
    return store.deleteNpcLatest(id, actor);
  }

  /** Runs after the provider's earlier saves have settled, never on the SQLite writer. */
  public void finishRemoval(String id, boolean saved) {
    MainThread.require();
    if (saved) deleted(id);
    else show(id);
  }

  private void deleted(String id) {
                      var previous = definitions.remove(id);
                      numbers.remove(id);
                      spawnFailures.remove(id);
                      trackingFailures
                          .keySet()
                          .removeIf(key -> key.equals(id) || key.startsWith(id + ":"));
                      remove(id);
                      Bukkit.getPluginManager().callEvent(new NpcChangedEvent(previous, null));
    hidden.remove(id);
  }

  public Registration interaction(String id, int priority, InteractionProvider p) {
    var hook = new Hook(priority, p);
    if (hooks.putIfAbsent(id, hook) != null)
      throw new IllegalArgumentException("duplicate-interaction");
    return () -> hooks.remove(id, hook);
  }

  public Optional<String> identify(Entity e) {
    MainThread.require();
    return Optional.ofNullable(
        e.getPersistentDataContainer().get(entityKey, PersistentDataType.STRING));
  }

  public Optional<Entity> entity(String id) {
    return entity(id, null);
  }

  /** Distance along the view ray to a body widened by 0.3 blocks, or infinity when it is missed. */
  static double sightDistance(
      org.bukkit.util.BoundingBox body,
      org.bukkit.util.Vector from,
      org.bukkit.util.Vector direction,
      double range) {
    var hit = body.clone().expand(0.3).rayTrace(from, direction, range);
    return hit == null ? Double.POSITIVE_INFINITY : hit.getHitPosition().distance(from);
  }

  /**
   * The NPC the player is looking at. The nearest NPC whose body (a little widened) crosses the
   * view ray, so an invisible entity of a hologram or a hitbox in front cannot hide it the way it
   * hides it from {@code Player#getTargetEntity}; falls back to that call for NPCs of other plugins.
   */
  /**
   * Where the NPC is right now for {@code viewer}: its live body (the personal instance of that viewer included), or the
   * stored spawn when it is not spawned. The spawn is only the home of an NPC that walks a route or follows a player.
   */
  public Position livePosition(NpcDefinition npc, Player viewer) {
    return entity(npc.id(), viewer).map(e -> Position.of(e.getLocation())).orElse(npc.spawn());
  }

  /**
   * Where a player should stand to meet the NPC: 1.5 blocks in front of it, facing it, when that spot has free space and a
   * floor; otherwise the NPC's own spot. Uses the live body when the NPC walks, the stored spawn otherwise.
   * A personal NPC exists per viewer, so the lookup is made for {@code viewer}.
   */
  public Position approach(Player viewer, NpcDefinition npc) {
    var base = livePosition(npc, viewer);
    try {
      var loc = base.location();
      var forward = loc.getDirection().setY(0);
      if (forward.lengthSquared() > 1e-6) {
        var front = loc.clone().add(forward.normalize().multiply(1.5));
        front.setYaw(loc.getYaw() + 180f);
        front.setPitch(0f);
        if (front.getBlock().isPassable()
            && front.clone().add(0, 1, 0).getBlock().isPassable()
            && !front.clone().add(0, -1, 0).getBlock().isPassable()) return Position.of(front);
      }
    } catch (IllegalStateException worldUnavailable) {
      throw new IllegalArgumentException("worlds.not-loaded");
    }
    return base;
  }

  public Optional<String> lookedAt(Player player, double range) {
    var eye = player.getEyeLocation();
    var from = eye.toVector();
    var direction = eye.getDirection();
    String best = null;
    double bestDistance = Double.POSITIVE_INFINITY;
    for (var l : live.values()) {
      if (l.preview
          || l.viewer != null && !l.viewer.equals(player.getUniqueId())
          || !l.entity.isValid()
          || !l.entity.getWorld().equals(player.getWorld())) continue;
      double distance = sightDistance(l.entity.getBoundingBox(), from, direction, range);
      if (distance < bestDistance) {
        bestDistance = distance;
        best = l.id;
      }
    }
    if (best != null) return Optional.of(best);
    var target = player.getTargetEntity((int) range);
    return target == null ? Optional.empty() : identify(target);
  }

  public Optional<Entity> entity(String id, Player viewer) {
    MainThread.require();
    return live.values().stream()
        .filter(
            l ->
                l.id.equals(id)
                    && !l.preview
                    && (l.viewer == null
                        || viewer != null && l.viewer.equals(viewer.getUniqueId())))
        .map(l -> (Entity) l.entity)
        .findFirst();
  }

  public void preview(Player p, NpcDefinition n) {
    preview(p, n, Map.of());
  }

  public void preview(Player p, NpcDefinition n, Map<String, String> texts) {
    MainThread.require();
    String key = "preview:" + p.getUniqueId();
    var old = live.remove(key);
    if (old != null) old.entity.remove();
    var entity = spawn(n, p.getUniqueId(), true);
    if (entity == null) return;
    if (texts.containsKey(n.nameKey()))
      entity.customName(
          net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
              .deserialize(texts.get(n.nameKey())));
    var instance = new Live(key, n, p.getUniqueId(), entity, true);
    live.put(key, instance);
    Bukkit.getScheduler()
        .runTaskLater(
            plugin,
            () -> {
              if (live.remove(key, instance)) entity.remove();
            },
            400);
  }

  public void controlPreview(Player p, String op) {
    var l = live.get("preview:" + p.getUniqueId());
    if (l == null) throw new IllegalArgumentException("errors.not-found");
    switch (op) {
      case "pause" -> l.pauseUntil = Long.MAX_VALUE;
      case "resume" -> l.pauseUntil = 0;
      case "step" -> {
        move(l, l.previewDefinition);
        l.pauseUntil = Long.MAX_VALUE;
      }
      default -> throw new IllegalArgumentException("errors.input");
    }
  }

  public void removePreview(Player p) {
    var old = live.remove("preview:" + p.getUniqueId());
    if (old != null) old.entity.remove();
  }

  private LivingEntity spawn(NpcDefinition n, UUID viewer, boolean preview) {
    if (spawnFailures.getOrDefault(n.id(), 0L) > tick) return null;
    try {
      return spawn0(n, viewer, preview);
    } catch (RuntimeException e) {
      spawnFailures.put(n.id(), tick + 200);
      plugin
          .getLogger()
          .log(
              java.util.logging.Level.WARNING,
              lang.text("logs.npc-failed") + " [" + n.id() + "/" + n.entityType() + "]",
              e);
      return null;
    }
  }

  private LivingEntity spawn0(NpcDefinition n, UUID viewer, boolean preview) {
    Location at = home(n);
    if (!at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4) || !safe(n, at))
      return null;
    if (!preview && hidden.contains(n.id())) return null;
    if (!preview && !spawnGate.test(n)) {
      spawnFailures.put(n.id(), tick + 40);
      return null;
    }
    sweepOrphans(at.getChunk());
    var entity =
        at.getWorld()
            .spawnEntity(
                at,
                EntityType.valueOf(n.entityType()),
                CreatureSpawnEvent.SpawnReason.CUSTOM,
                created -> {
                  if (created instanceof LivingEntity living) configure(living, n);
                });
    if (!(entity instanceof LivingEntity e)) {
      entity.remove();
      return null;
    }
    if (preview && viewer != null) {
      var player = Bukkit.getPlayer(viewer);
      if (player != null) player.showEntity(plugin, e);
    }
    place(e, n);
    return e;
  }

  /** An NPC that sits or lies on a block: the seat entity that carries it, or just the lying flag. */
  private record Placed(Entity seat, NpcPose.Kind kind) {}

  private final Map<UUID, Placed> placed = new HashMap<>();

  /**
   * Resolves {@code pose: AUTO} against the block the NPC stands in or on. The chunk is loaded (spawn0 checked it), so
   * {@code getBlock} does not load anything.
   */
  private void place(LivingEntity e, NpcDefinition n) {
    String pose = NpcPoses.canonical(n.option("pose", "STANDING"));
    bodyPose(e, n, pose);
    var kind =
        switch (pose) {
          case "SITTING" -> NpcPose.Kind.SIT;
          // Lying needs no gravity too, or the body slides off the spot it was put on.
          case "SLEEPING" -> NpcPose.Kind.LIE;
          // AUTO and plain standing adapt once the NPC has stood still for a moment, see settle(): a seat taken here would never
          // be left, and the NPC would stop walking and changing places.
          default -> NpcPose.Kind.STAND;
        };
    if (kind == NpcPose.Kind.STAND) return;
    seatAs(e, kind);
  }

  /**
   * The pose the body itself is drawn in. 2026-12-28: set on the spawned entity, never in the spawn consumer: Soulshale
   * replays consumer changes after the consumer returns, so a pose the mannequin cannot draw (a stored USING_TONGUE) threw
   * out of spawnEntity and the NPC never appeared, retrying every 10 seconds. Sitting is a seat, AUTO comes from the block.
   */
  private void bodyPose(LivingEntity e, NpcDefinition n, String pose) {
    if (pose.equals("STANDING") || pose.equals("SITTING") || pose.equals(NpcPose.AUTO)) return;
    Pose wanted;
    try {
      wanted = Pose.valueOf(pose);
    } catch (IllegalArgumentException unknown) {
      return;
    }
    if (!NpcPoses.apply(e, wanted, true))
      plugin.getLogger().warning("NPC " + n.id() + ": поза " + pose + " не поддерживается сервером, NPC стоит обычно");
  }

  /** What the block the entity stands in or on invites: a bed lies, a cushion sits, anything else stands. */
  private static NpcPose.Kind autoKind(LivingEntity e) {
    var block = e.getLocation().getBlock();
    var kind = NpcPose.forBlock(block.getType().name());
    if (kind == NpcPose.Kind.STAND) kind = NpcPose.forBlock(block.getRelative(org.bukkit.block.BlockFace.DOWN).getType().name());
    return kind;
  }

  private void seatAs(LivingEntity e, NpcPose.Kind kind) {
    if (kind == NpcPose.Kind.LIE) {
      e.setGravity(false);
      NpcPoses.apply(e, Pose.SLEEPING, true);
      placed.put(e.getUniqueId(), new Placed(null, kind));
      return;
    }
    // 2026-12-13: an explicit SITTING pose sits the NPC too (before, only AUTO on a cushion did, and Pose.SITTING alone draws nothing on
    // a mannequin), and a seat that lost its rider is rebuilt by sweepSeats instead of leaving the NPC standing for good.
    placed.put(e.getUniqueId(), new Placed(mount(e), kind));
  }

  /** Sitting: a mannequin has no sitting pose of its own, so it rides an invisible marker that is never saved. */
  private Entity mount(LivingEntity rider) {
    var seat =
        rider
            .getWorld()
            .spawn(
                rider.getLocation(),
                org.bukkit.entity.ArmorStand.class,
                stand -> {
                  stand.setVisible(false);
                  stand.setMarker(true);
                  stand.setGravity(false);
                  stand.setPersistent(false);
                  stand.setSilent(true);
                });
    if (!seat.addPassenger(rider))
      plugin.getLogger().warning("NPC " + rider.getUniqueId() + ": не удалось посадить на сиденье (addPassenger отказал)");
    return seat;
  }

  /** Drops seats whose rider is gone (the NPC was removed from many places) and forgets their bookkeeping. */
  private void sweepSeats() {
    var it = placed.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      var rider = Bukkit.getEntity(entry.getKey());
      if (rider != null && rider.isValid()) {
        var seat = entry.getValue().seat();
        // A rider knocked off its seat (teleport, a plugin dismount) is put back; a lost seat is rebuilt.
        if (seat != null && rider instanceof LivingEntity living && !seat.getPassengers().contains(rider)) {
          if (seat.isValid() && seat.getWorld().equals(rider.getWorld())) {
            seat.teleport(rider.getLocation());
            seat.addPassenger(rider);
          } else {
            seat.remove();
            entry.setValue(new Placed(mount(living), entry.getValue().kind()));
          }
        }
        continue;
      }
      if (entry.getValue().seat() != null) entry.getValue().seat().remove();
      it.remove();
    }
  }

  private void configure(LivingEntity e, NpcDefinition n) {
    e.setPersistent(false);
    e.setRemoveWhenFarAway(false);
    e.getPersistentDataContainer().set(entityKey, PersistentDataType.STRING, n.id());
    e.setAI(false);
    e.setInvulnerable(n.flag("invulnerable", true));
    e.setCollidable(n.flag("collidable", false));
    e.setGravity(n.flag("gravity", true));
    e.setGlowing(n.flag("glowing", false));
    e.setSilent(n.flag("silent", true));
    e.customName(displayName(n));
    e.setCustomNameVisible(n.flag("name-visible", true));
    // 2026-12-22 (owner: the wanderer's nick showed through walls). The client draws a sneaking entity's name only when it
    // is in sight; the flag does not change the pose, which is set separately.
    e.setSneaking(!plugin.getConfig().getBoolean("npc.name-through-walls", false));
    e.setVisibleByDefault(false);
    if (e instanceof Mannequin m) {
      m.setImmovable(false);
      m.setDescription(
          n.settings().containsKey("description-key")
              ? lang.render(n.option("description-key", ""))
              : null);
      String skin = n.option("skin", "");
      // An NPC that was created without any skin (the LoveShops landlord) takes the pinned one.
      if (skin.isBlank() && n.option("skin-value", "").isBlank()) skin = pinnedSkin(n).orElse("");
      if (!n.option("skin-value", "").isBlank()) {
        var profile = ResolvableProfile.resolvableProfile();
        profile.addProperty(
            new com.destroystokyo.paper.profile.ProfileProperty(
                "textures",
                n.option("skin-value", ""),
                n.option("skin-signature", "").isBlank() ? null : n.option("skin-signature", "")));
        m.setProfile(profile.build());
      } else if (!skin.isBlank()) {
        var profile = ResolvableProfile.resolvableProfile();
        try {
          profile.uuid(UUID.fromString(skin));
        } catch (IllegalArgumentException ignored) {
          profile.name(skin);
        }
        m.setProfile(profile.build());
      }
    }
    var scale = e.getAttribute(Attribute.SCALE);
    if (scale != null) scale.setBaseValue(n.number("scale", 1));
    if (e instanceof Ageable age) {
      if (n.flag("baby", false)) age.setBaby();
      else age.setAdult();
    }
    equip(e, n);
  }

  static void equip(LivingEntity e, NpcDefinition n) {
    for (var slot :
        Map.of(
                "main-hand",
                EquipmentSlot.HAND,
                "off-hand",
                EquipmentSlot.OFF_HAND,
                "helmet",
                EquipmentSlot.HEAD,
                "chestplate",
                EquipmentSlot.CHEST,
                "leggings",
                EquipmentSlot.LEGS,
                "boots",
                EquipmentSlot.FEET)
            .entrySet()) {
      String material = n.option(slot.getKey(), "AIR");
      var mat = Material.matchMaterial(material);
      if (mat != null && e.getEquipment() != null) {
        e.getEquipment().setItem(slot.getValue(), new ItemStack(mat));
        // Paper rejects drop chances on non-Mob entities (Mannequin / ArmorStand).
        if (e instanceof Mob) e.getEquipment().setDropChance(slot.getValue(), 0);
      }
    }
  }

  private void tick() {
    if (closed) return;
    tick++;
    plansThisTick = 0;
    if (tick % 20 == 0 && !placed.isEmpty()) sweepSeats();
    capturePaths();
    eligiblePlayers =
        Bukkit.getOnlinePlayers().stream()
            .filter(love::authenticated)
            .filter(p -> !(plugin instanceof LoveEssentialPlugin le) || le.allows("npc", p))
            .filter(p -> !vanished.test(p))
            .toList();
    if (tick % 10 == 0) {
      for (var n : definitions.values()) {
        if (!n.enabled() || !scheduled(n)) continue;
        Location at;
        try {
          at = home(n);
        } catch (IllegalStateException e) {
          continue;
        }
        double range = n.number("activation-range", 48);
        if (n.flag("personal", false)) {
          for (var p : at.getWorld().getPlayers())
            if (p.getLocation().distanceSquared(at) <= range * range && visible(p, n)) {
              String key = n.id() + ":" + p.getUniqueId();
              if (!live.containsKey(key)
                  && live.size() < plugin.getConfig().getInt("npc.max-active", 200)) {
                var e = spawn(n, p.getUniqueId(), false);
                if (e != null) live.put(key, new Live(key, n, p.getUniqueId(), e, false));
              }
            }
        } else if (!live.containsKey(n.id())
            && live.size() < plugin.getConfig().getInt("npc.max-active", 200)
            && at.getWorld().getPlayers().stream()
                .anyMatch(
                    p -> p.getLocation().distanceSquared(at) <= range * range && visible(p, n))) {
          var e = spawn(n, null, false);
          if (e != null) live.put(n.id(), new Live(n.id(), n, null, e, false));
        }
      }
    }
    var iterator = live.values().iterator();
    while (iterator.hasNext()) {
      Live l = iterator.next();
      var n = definitions.get(l.id);
      if (l.preview) {
        if (!l.entity.isValid()) {
          iterator.remove();
          continue;
        }
        if (l.pauseUntil <= tick) move(l, l.previewDefinition);
        settle(l, l.previewDefinition);
        look(l, l.previewDefinition);
        continue;
      }
      if (n == null
          || n.revision() != l.revision
          || !n.enabled()
          || !l.entity.isValid()
          || !scheduled(n)) {
        l.entity.remove();
        iterator.remove();
        continue;
      }
      if (tick % 10 == 0) {
        boolean any = false;
        double range = n.number("activation-range", 48);
        for (var p : Bukkit.getOnlinePlayers()) {
          boolean show =
              p.getWorld().equals(l.entity.getWorld())
                  && p.getLocation().distanceSquared(l.entity.getLocation()) <= range * range
                  && (l.viewer == null || l.viewer.equals(p.getUniqueId()))
                  && visible(p, n);
          if (show) {
            p.showEntity(plugin, l.entity);
            any = true;
          } else p.hideEntity(plugin, l.entity);
        }
        if (!any) {
          l.entity.remove();
          iterator.remove();
          continue;
        }
      }
      // A temporary seat does not stop the route or the change of places; only the NPC's own fixed pose does.
      if (l.pauseUntil <= tick && (l.seatedAt != null || !placed.containsKey(l.entity.getUniqueId()))) move(l, n);
      settle(l, n);
      look(l, n);
    }
  }

  private void look(Live instance, NpcDefinition definition) {
    int interval = Math.max(1, plugin.getConfig().getInt("npc.tracking.update-ticks", 2));
    if (!definition.flag("look-at", true)
        || tick % interval != 0
        || trackingFailures.getOrDefault(instance.key, 0L) > tick) return;
    try {
      Player player = target(instance, definition.number("look-range", 8));
      if (player != null)
        NpcLook.update(
            instance.entity,
            player.getEyeLocation(),
            (float) plugin.getConfig().getDouble("npc.tracking.max-turn-degrees", 30));
    } catch (RuntimeException error) {
      trackingFailures.put(instance.key, tick + 200);
      plugin
          .getLogger()
          .log(
              java.util.logging.Level.WARNING,
              lang.text("logs-ui.npc-tracking-failed") + " [" + definition.id() + "]",
              error);
    }
  }

  /**
   * Where the NPC stands now: the place whose hours hold the world time (see {@link NpcPlaces}), or its own spawn
   * when it has no places or none of them is active.
   */
  private Location home(NpcDefinition n) {
    var slot = slot(n);
    if (slot != null) {
      try {
        return slot.at().location();
      } catch (IllegalStateException ignored) {
        // a place in an unloaded world falls back to the spawn point
      }
    }
    return n.spawn().location();
  }

  /** Parsed places by their raw setting: the value is read every tick for every live NPC, so it is parsed once. */
  private final Map<String, List<NpcPlaces.Slot>> placeCache = new ConcurrentHashMap<>();

  private List<NpcPlaces.Slot> parsedPlaces(String raw) {
    var cached = placeCache.get(raw);
    if (cached != null) return cached;
    var parsed = NpcPlaces.parse(raw);
    if (placeCache.size() > 256) placeCache.clear();
    placeCache.put(raw, parsed);
    return parsed;
  }

  /** The place whose hours hold the world time, or null (no places, none active, or a broken value). */
  private NpcPlaces.Slot slot(NpcDefinition n) {
    String raw = n.option(NpcPlaces.KEY, "");
    if (raw.isEmpty()) return null;
    try {
      var slots = parsedPlaces(raw);
      if (slots.isEmpty()) return null;
      var world = Bukkit.getWorld(slots.get(0).at().world());
      var index = NpcPlaces.active(slots, world == null ? 0 : world.getTime());
      return index.map(slots::get).orElse(null);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private NpcRoutine.State routine(NpcDefinition n) {
    var world = Bukkit.getWorld(n.spawn().world());
    return NpcRoutine.state(world == null ? 0 : world.getTime(),
        (int) n.number("work-from", 0), (int) n.number("work-to", 12000),
        n.option("off-duty", "away").equals("walk"));
  }

  private boolean scheduled(NpcDefinition n) {
    if (n.flag("routine-enabled", false) && routine(n) == NpcRoutine.State.AWAY) return false;
    var windows = n.option("windows", "");
    if (!windows.isBlank()) {
      var w = Bukkit.getWorld(n.spawn().world());
      if (w == null || !NpcWindows.active(NpcWindows.parse(windows), w.getTime())) return false;
    }
    if (!n.flag("enabled-hours", false)) return true;
    var world = Bukkit.getWorld(n.spawn().world());
    if (world == null) return false;
    long time = world.getTime();
    double from = n.number("hour-from", 0), to = n.number("hour-to", 23999);
    return from <= to ? time >= from && time <= to : time >= from || time <= to;
  }

  public boolean visible(Player p, NpcDefinition n) {
    return (!(plugin instanceof LoveEssentialPlugin le) || le.allows("npc", p))
        && (!n.flag("require-auth", true) || love.authenticated(p))
        && conditions.test(p, n.visibility()) == Verdict.ALLOW;
  }

  public boolean accessible(Player p, NpcDefinition n) {
    return scheduled(n) && visible(p, n)
        && conditions.test(p, n.access()) == Verdict.ALLOW
        && p.getWorld().getUID().equals(n.spawn().world());
  }

  private Player target(Live l, double range) {
    Player best = null;
    double distance = range * range;
    Location origin = l.entity.getLocation();
    for (var p : eligiblePlayers) {
      if (!p.isOnline() || !p.getWorld().equals(origin.getWorld())) continue;
      if (l.viewer != null && !l.viewer.equals(p.getUniqueId())) continue;
      double d = p.getLocation().distanceSquared(origin);
      if (d >= distance || !p.canSee(l.entity)) continue;
      if (d < distance) {
        best = p;
        distance = d;
      }
    }
    return best;
  }

  /** When the hours of another place begin, the NPC walks off the stage: it is moved there (once per change). */
  private void relocate(Live l, NpcDefinition n) {
    if (tick % 20 != 0 || n.option(NpcPlaces.KEY, "").isEmpty()) return;
    try {
      var now = slot(n);
      Location to = home(n);
      if (!l.placeKnown) {
        // First look after the NPC appeared. It was spawned at the active place, unless a boundary fell between the
        // spawn and this look: then it is moved at once. Either way the hologram is put where the NPC stands.
        l.placeKnown = true;
        l.place = now;
        if (to.getWorld().equals(l.entity.getWorld()) && to.distanceSquared(l.entity.getLocation()) > 4) {
          moveTo(l, n, to);
        }
        relocated.accept(n.id());
        return;
      }
      if (java.util.Objects.equals(now, l.place)) return;
      // The destination must be loaded and safe: the NPC stays where it is (and is tried again a second later) otherwise;
      // a chunk is never loaded here just for an NPC nobody stands next to.
      if (!to.getWorld().isChunkLoaded(to.getBlockX() >> 4, to.getBlockZ() >> 4) || !safe(n, to)) return;
      l.place = now;
      moveTo(l, n, to);
      relocated.accept(n.id());
    } catch (RuntimeException failure) {
      // A broken place must not stop the tick of every other NPC.
      plugin.getLogger().warning("NPC " + n.id() + ": не удалось сменить место: " + failure.getMessage());
    }
  }

  /** Two seconds without walking: long enough that a cushion merely walked over is ignored. */
  private static final int SETTLE_TICKS = 40;

  /** An NPC that stopped on a cushion or a straw bed sits or lies on it until it has somewhere to go again. */
  private void settle(Live l, NpcDefinition n) {
    if (l.travelling
        || l.holdStanding
        || placed.containsKey(l.entity.getUniqueId())
        || !NpcPose.adapts(n.option("pose", "STANDING"))) {
      l.still = 0;
      return;
    }
    if (++l.still % SETTLE_TICKS != 0) return;
    var kind = autoKind(l.entity);
    if (kind != NpcPose.Kind.STAND) takeSeat(l, kind);
  }

  private void takeSeat(Live l, NpcPose.Kind kind) {
    l.seatedAt = l.entity.getLocation();
    seatAs(l.entity, kind);
  }

  /**
   * 2026-12-14: a trajectory point may carry a pose (sit on a cushion, lie on a bed). It is held for the wait at that point and
   * dropped by {@link #standUp} before the NPC walks on. An NPC whose own pose is already fixed (sitting NPCs) is left alone.
   */
  private void applyPose(Live l, String pose) {
    l.holdStanding = false;
    if (pose == null || pose.isBlank()) return;
    var kind =
        switch (NpcPoses.canonical(pose)) {
          case "SITTING" -> NpcPose.Kind.SIT;
          case "SLEEPING" -> NpcPose.Kind.LIE;
          case NpcPose.AUTO -> autoKind(l.entity);
          default -> NpcPose.Kind.STAND;
        };
    if (kind == NpcPose.Kind.STAND) {
      l.holdStanding = NpcPoses.canonical(pose).equals("STANDING");
      if (l.holdStanding && l.seatedAt != null) standUp(l);
      return;
    }
    if (!placed.containsKey(l.entity.getUniqueId())) takeSeat(l, kind);
  }

  private void standUp(Live l) {
    Location feet = l.seatedAt;
    l.seatedAt = null;
    l.still = 0;
    var held = placed.remove(l.entity.getUniqueId());
    if (held == null) return;
    if (held.seat() != null) held.seat().remove();
    l.entity.setGravity(true);
    NpcPoses.apply(l.entity, Pose.STANDING, false);
    // Dismounting drops the rider next to the seat: put it back where it stood, the path starts from there.
    if (feet != null) l.entity.teleport(feet);
  }

  /** Moves on to the next trajectory when the route has several; false (nothing changed) with a single one. */
  private boolean nextTrajectory(Live l, NpcDefinition n) {
    if (n.route().trajectories() <= 1) return false;
    l.traj = n.route().next(l.traj, random);
    l.point = 0;
    l.direction = 1;
    l.finished = false;
    return true;
  }

  /** HOP: no walking; when nobody is close nothing happens, otherwise the NPC appears at another point and waits there. */
  private void hop(Live l, NpcDefinition n, List<Route.Point> points) {
    Player actor = target(l, n.number("activation-range", 48));
    if (actor == null) return;
    int next = points.size() == 1 ? 0 : (l.point + 1 + random.nextInt(points.size() - 1)) % points.size();
    var point = points.get(next);
    var to = point.position().location();
    if (!to.getWorld().equals(l.entity.getWorld()) || conditions.test(actor, point.condition()) != Verdict.ALLOW) return;
    l.point = next;
    moveTo(l, n, to);
    l.entity.setRotation(point.position().yaw(), point.position().pitch());
    l.wait = point.waitTicks();
    if (!l.preview) actions.execute(actor, point.actions());
    applyPose(l, point.pose());
  }

  private void moveTo(Live l, NpcDefinition n, Location to) {
    if (l.seatedAt != null) standUp(l);
    l.still = 0;
    l.holdStanding = false;
    l.entity.teleport(to);
    l.last = to;
    l.path = List.of();
    l.pathIndex = 0;
    l.wait = 0;
    l.finished = false;
    l.movementGeneration++;
  }

  private void move(Live l, NpcDefinition n) {
    // Stays false on every early return below (arrived, waiting, nothing to walk to); set when a path is followed.
    l.travelling = false;
    relocate(l, n);
    NpcRoutine.State state = n.flag("routine-enabled", false) ? routine(n) : null;
    if (state != l.routine) {
      l.routine = state;
      l.movementGeneration++;
      l.wait = 0;
      l.finished = false;
      l.path = List.of();
      l.pathIndex = 0;
    }
    if (l.wait > 0) {
      l.wait--;
      return;
    }
    if (l.finished) return;
    // A seated body is a little off the spot it stood on, distances are measured from the spot.
    Location here = l.seatedAt != null ? l.seatedAt : l.entity.getLocation();
    var route = n.route();
    if (l.traj >= route.trajectories()) {
      l.traj = 0; // the route was edited and the trajectory is gone
      l.point = 0;
    }
    var points = route.pointsOf(l.traj);
    var mode = route.modeOf(l.traj);
    String movement = state == null ? n.option("movement", "route")
        : state == NpcRoutine.State.WORK ? "home" : "route";
    boolean follow = movement.equals("follow");
    Location destination;
    Route.Point point = null;
    if (movement.equals("home")) {
      destination = home(n);
      if (destination.distanceSquared(here) <= .64) {
        l.entity.setRotation(destination.getYaw(), destination.getPitch());
        return;
      }
    } else if (follow) {
      Player p =
          !n.option("follow-player", "").isBlank()
              ? Bukkit.getPlayerExact(n.option("follow-player", ""))
              : target(l, n.number("activation-range", 48));
      if (p == null
          || !p.isOnline()
          || !p.getWorld().equals(l.entity.getWorld())
          || !love.authenticated(p)
          || vanished.test(p)
          || !p.canSee(l.entity)
          || l.viewer != null && !l.viewer.equals(p.getUniqueId())) return;
      destination = p.getLocation();
      if (destination.distanceSquared(here)
          <= Math.pow(n.number("follow-distance", 3), 2)) return;
    } else {
      if (points.isEmpty() || movement.equals("stationary")) return;
      if (mode == Route.Mode.HOP) {
        hop(l, n, points);
        return;
      }
      point = points.get(Math.min(l.point, points.size() - 1));
      destination = point.position().location();
      if (!destination.getWorld().equals(l.entity.getWorld())) return;
      Player actor = target(l, n.number("activation-range", 48));
      if (actor == null || conditions.test(actor, point.condition()) != Verdict.ALLOW) return;
      if (destination.distanceSquared(here) <= point.radius() * point.radius()) {
        l.entity.setRotation(point.position().yaw(), point.position().pitch());
        l.wait = point.waitTicks();
        // Arrival is allowed a little short of the point; for a long wait on a cushion or a bed, finish the last step onto it.
        if (point.pose().isBlank()
            && point.waitTicks() >= SETTLE_TICKS
            && l.seatedAt == null
            && NpcPose.adapts(n.option("pose", "STANDING"))
            && NpcPose.forBlock(destination.getBlock().getType().name()) != NpcPose.Kind.STAND) l.entity.teleport(destination);
        if (!l.preview) actions.execute(actor, point.actions());
        l.path = List.of();
        l.pathIndex = 0;
        applyPose(l, point.pose());
        switch (mode) {
          case ONCE -> {
            if (l.point == points.size() - 1) {
              if (!nextTrajectory(l, n)) l.finished = true;
            } else l.point++;
          }
          case LOOP -> {
            l.point = (l.point + 1) % points.size();
            if (l.point == 0) nextTrajectory(l, n);
          }
          case RANDOM, HOP -> l.point = random.nextInt(points.size());
          case PING_PONG -> {
            if (points.size() > 1) {
              boolean back = l.point == 0 && l.direction == -1;
              if (l.point == points.size() - 1) l.direction = -1;
              else if (l.point == 0) l.direction = 1;
              l.point += l.direction;
              if (back) nextTrajectory(l, n);
            } else nextTrajectory(l, n);
          }
        }
        return;
      }
    }
    l.travelling = true;
    l.holdStanding = false;
    if (l.seatedAt != null) standUp(l);
    if (l.pathIndex >= l.path.size()) {
      if (!l.planning
          && tick % 10 == 0
          && plansThisTick < plugin.getConfig().getInt("npc.pathfinding.plans-per-tick", 1)) {
        plan(l, n, destination);
        plansThisTick++;
      }
      return;
    }
    var cell = l.path.get(l.pathIndex);
    Location next = new Location(l.entity.getWorld(), cell.x() + .5, cell.y(), cell.z() + .5);
    Location current = l.entity.getLocation();
    var diff = next.toVector().subtract(current.toVector());
    double speed = .10 * (point == null ? n.number("speed", 1) : point.speed());
    if (diff.lengthSquared() < speed * speed) {
      l.pathIndex++;
      return;
    }
    var proposed = current.clone().add(diff.normalize().multiply(speed));
    proposed.setDirection(diff);
    if (cell.y() > current.getY()) proposed.setY(cell.y());
    else if (cell.y() < current.getY()
        && (proposed.getBlockX() != cell.x() || proposed.getBlockZ() != cell.z()))
      proposed.setY(current.getY());
    double lift = lowHeight(proposed.getBlock());
    if (lift > 0) proposed.setY(proposed.getBlockY() + lift); // stand on the carpet/slab/step, not inside it
    if (safe(n, proposed) && territory(n, proposed)) {
      openDoor(proposed.getBlock(), n);
      openDoor(proposed.clone().add(0, 1, 0).getBlock(), n);
      l.entity.teleport(proposed);
      l.stuck = 0;
    } else if (++l.stuck > n.number("stuck-ticks", 100)) {
      l.path = List.of();
      l.stuck = 0;
      if (++l.failures >= 3) stuck(l, n);
    }
  }

  private void plan(Live l, NpcDefinition n, Location destination) {
    if (!pathSlots.tryAcquire()) return;
    try {
      int radius = Math.clamp(plugin.getConfig().getInt("npc.pathfinding.radius", 16), 4, 24);
      captures.add(new Capture(l, n, destination, radius));
      l.planning = true;
    } catch (RuntimeException error) {
      pathSlots.release();
      throw error;
    }
  }

  private void capturePaths() {
    long budget =
        (long)
            (Math.clamp(
                    plugin.getConfig().getDouble("npc.pathfinding.capture-budget-ms", 2), 0.25, 10)
                * 1_000_000);
    long deadline = System.nanoTime() + budget;
    while (!captures.isEmpty() && System.nanoTime() < deadline) {
      var c = captures.peek();
      if (live.get(c.live.key) != c.live || !c.live.entity.isValid() || c.generation != c.live.movementGeneration) {
        captures.remove();
        c.live.planning = false;
        pathSlots.release();
        continue;
      }
      try {
        int total = c.width * c.width * c.height;
        while (c.cursor < total && System.nanoTime() < deadline) {
          int i = c.cursor++,
              x = c.x + i / (c.width * c.height),
              z = c.z + (i / c.height) % c.width,
              y = c.y + i % c.height;
          if (!c.world.isChunkLoaded(x >> 4, z >> 4)) continue;
          var at = new Location(c.world, x + .5, y, z + .5);
          if (safe(c.definition, at)
              && territory(c.definition, at)
              && (c.world.getBlockAt(x, y - 1, z).getType().isSolid()
                  || !c.definition.flag("avoid-water", true)
                      && c.world.getBlockAt(x, y, z).getType() == Material.WATER)) {
            c.cells.set(i);
            double dx = x - c.target.x(),
                dy = y - c.target.y(),
                dz = z - c.target.z(),
                distance = dx * dx + dy * dy + dz * dz;
            if (distance < c.goalDistance) {
              c.goal = new PathSearch.Cell(x, y, z);
              c.goalDistance = distance;
            }
          }
        }
        if (c.cursor < total) return;
        captures.remove();
        c.cells.set(
            ((c.start.x() - c.x) * c.width + c.start.z() - c.z) * c.height + c.start.y() - c.y);
        var snapshot = new PathSearch.Snapshot(c.x, c.y, c.z, c.width, c.height, c.width, c.cells);
        int limit =
            Math.clamp(plugin.getConfig().getInt("npc.pathfinding.max-nodes", 4096), 64, 16384);
        try {
          paths.execute(
              () -> {
                try {
                  var result = PathSearch.find(snapshot, c.start, c.goal, limit);
                  main.execute(
                      () -> {
                        c.live.planning = false;
                        if (live.get(c.live.key) != c.live || !c.live.entity.isValid() || c.generation != c.live.movementGeneration) return;
                        c.live.path = result;
                        c.live.pathIndex = Math.min(1, result.size());
                        if (result.size() < 2) {
                          if (++c.live.failures >= 3) stuck(c.live, c.definition);
                        } else c.live.failures = 0;
                      });
                } finally {
                  pathSlots.release();
                }
              });
        } catch (RejectedExecutionException error) {
          c.live.planning = false;
          pathSlots.release();
        }
      } catch (RuntimeException error) {
        if (captures.peek() == c) captures.remove();
        c.live.planning = false;
        pathSlots.release();
      }
    }
  }

  private boolean territory(NpcDefinition n, Location at) {
    return love.service(dev.lovelace.lovecore.api.territory.TerritoryOracle.class)
        .map(t -> !t.hostileFor(n.owner(), at))
        .orElse(!love.installed("LoveClaims"));
  }

  private void stuck(Live l, NpcDefinition n) {
    switch (n.option("stuck-policy", "PAUSE")) {
      case "SKIP" -> {
        if (!n.route().points().isEmpty()) l.point = (l.point + 1) % n.route().points().size();
        l.failures = 0;
      }
      case "RETURN_HOME" -> {
        var home = home(n);
        if (n.flag("teleport-on-stuck", false) && safe(n, home) && territory(n, home))
          l.entity.teleport(home);
        l.finished = true;
      }
      default -> l.finished = true;
    }
  }

  private static boolean passable(org.bukkit.block.Block block, NpcDefinition n) {
    if (block.getType() == Material.WATER) return !n.flag("avoid-water", true);
    // A cushion or a straw bed is what the NPC sits or lies on: a player standing on one has feet inside that block, and the
    // block has a collision shape, so without this the spawn check refused the point and the NPC moved "here" was never spawned.
    if (NpcPose.forBlock(block.getType().name()) != NpcPose.Kind.STAND) return true;
    // Carpets, paths, slabs, snow layers and stairs have a collision shape but are walked ON, not blocked by: the NPC's feet
    // are inside such a cell (a point saved while standing on a carpet is in the carpet's cell).
    if (!block.isPassable() && lowHeight(block) >= 0) return true;
    return block.isPassable()
        || n.flag("can-open-doors", false)
            && block.getBlockData() instanceof org.bukkit.block.data.type.Door;
  }

  /**
   * Height of the surface an NPC stands on inside a partial block (carpet 0.0625, slab 0.5, path 0.9375), 0.5 for stairs
   * (their lower step), 0 for passable blocks and -1 for anything that really blocks (full cubes, fences, walls).
   */
  static double lowHeight(org.bukkit.block.Block block) {
    if (block.isPassable()) return 0;
    if (block.getBlockData() instanceof org.bukkit.block.data.type.Stairs) return .5;
    double top = 0;
    for (var box : block.getCollisionShape().getBoundingBoxes()) top = Math.max(top, box.getMaxY());
    return top > 0 && top <= .9375 + 1e-4 ? top : -1;
  }

  private static void openDoor(org.bukkit.block.Block block, NpcDefinition n) {
    if (!n.flag("can-open-doors", false)
        || !(block.getBlockData() instanceof org.bukkit.block.data.type.Door door)) return;
    if (!door.isOpen()) {
      door.setOpen(true);
      block.setBlockData(door);
    }
  }

  private static boolean passableDoor(org.bukkit.block.Block block, NpcDefinition n) {
    return n.flag("can-open-doors", false) && block.getBlockData() instanceof org.bukkit.block.data.type.Door;
  }

  private static boolean safe(NpcDefinition n, Location at) {
    World w = at.getWorld();
    if (at.getY() <= w.getMinHeight()
        || at.getY() + 2 >= w.getMaxHeight()
        || !w.isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return false;
    var feet = w.getBlockAt(at);
    var head = w.getBlockAt(at.clone().add(0, 1, 0));
    // The head cell must be really open: a stair or slab above the feet (two stairs stacked in one column) is "walkable" for
    // the feet check but blocks a 1.8-block body, which wedged the NPC between them.
    return passable(feet, n)
        && passable(head, n)
        && (head.isPassable() || NpcPose.forBlock(head.getType().name()) != NpcPose.Kind.STAND || passableDoor(head, n))
        && !Set.of(Material.LAVA, Material.FIRE, Material.SOUL_FIRE, Material.POWDER_SNOW)
            .contains(feet.getType())
        && !Set.of(
                Material.LAVA,
                Material.FIRE,
                Material.CACTUS,
                Material.MAGMA_BLOCK,
                Material.CAMPFIRE,
                Material.SOUL_CAMPFIRE)
            .contains(w.getBlockAt(at.clone().subtract(0, 1, 0)).getType());
  }

  public void interact(Player p, Entity e) {
    interact(p, e, Trigger.RIGHT_CLICK);
  }

  private void interact(Player p, Entity e, Trigger trigger) {
    String id = identify(e).orElse(null);
    if (id == null) return;
    var n = definitions.get(id);
    if (n == null) return;
    var instance = live.values().stream().filter(l -> l.entity.equals(e)).findFirst().orElse(null);
    if (instance == null
        || instance.preview
        || (instance.viewer != null && !instance.viewer.equals(p.getUniqueId()))) return;
    String mode = n.option("interaction-mode", "BOTH");
    if (mode.equals("RIGHT_CLICK") && trigger != Trigger.RIGHT_CLICK
        || mode.equals("LEFT_CLICK") && trigger != Trigger.LEFT_CLICK) return;
    if (!accessible(p, n)
        || !p.canSee(e)
        || n.flag("line-of-sight", false) && !p.hasLineOfSight(e)
        || p.getLocation().distanceSquared(e.getLocation())
            > Math.pow(n.number("interaction-range", 4), 2)) {
      lang.send(p, "errors.access");
      return;
    }
    long now = System.currentTimeMillis();
    if (now - clicked.getOrDefault(p.getUniqueId(), 0L) < n.number("cooldown-ms", 500)) return;
    clicked.put(p.getUniqueId(), now);
    var event =
        new NpcInteractEvent(
            p,
            n,
            trigger == Trigger.LEFT_CLICK
                ? NpcInteractEvent.Click.LEFT
                : NpcInteractEvent.Click.RIGHT,
            e);
    if (n.flag("pause-on-interact", true)) instance.pauseUntil = tick + 200;
    Bukkit.getPluginManager().callEvent(event);
    if (event.isCancelled()) return;
    perform(p, n, e);
  }

  /**
   * What an NPC does once its click is accepted: sound, statistic, then the hooks of other plugins and finally its own
   * dialog or actions. Also run for a click replayed by the dialog window of LoveContracts (2026-11-30): a button
   * "the NPC's own occupation" must start the NPC's configured actions, which no NpcClickEvent listener runs.
   */
  public void replay(Player p, String id) {
    var n = definitions.get(id);
    if (n == null) return;
    var instance =
        live.values().stream()
            .filter(l -> !l.preview && l.id.equals(id))
            .filter(l -> l.viewer == null || l.viewer.equals(p.getUniqueId()))
            .findFirst()
            .orElse(null);
    // The dialog window can stay open while the player walks away: the NPC's own actions need the same access and
    // closeness a direct click needs (a little more tolerance, the player stood in front of it a moment ago).
    if (!accessible(p, n)
        || instance != null
            && p.getLocation().getWorld().equals(instance.entity.getWorld())
            && p.getLocation().distanceSquared(instance.entity.getLocation())
                > Math.pow(n.number("interaction-range", 4) * 2, 2)) {
      lang.send(p, "errors.access");
      return;
    }
    perform(p, n, instance == null ? null : instance.entity);
  }

  private void perform(Player p, NpcDefinition n, Entity e) {
    String soundName = n.option("interaction-sound", "");
    if (!soundName.isBlank()) {
      try {
        p.playSound(
            e != null ? e.getLocation() : p.getLocation(),
            Sound.valueOf(soundName.toUpperCase(Locale.ROOT)),
            (float) n.number("interaction-volume", 1),
            (float) n.number("interaction-pitch", 1));
      } catch (IllegalArgumentException ignored) {
        plugin.getLogger().warning(lang.text("logs.npc-sound-failed") + " [" + n.id() + "]");
      }
    }
    love.stat(p, "essential.npc.interactions", 1);
    for (var hook :
        hooks.entrySet().stream()
            .sorted(
                Comparator.<Map.Entry<String, Hook>>comparingInt(h -> h.getValue().priority())
                    .reversed()
                    .thenComparing(Map.Entry::getKey))
            .toList()) {
      try {
        if (hook.getValue().provider().interact(p, n)) return;
      } catch (RuntimeException ex) {
        lang.send(p, "errors.action-unavailable", Map.of("type", hook.getKey()));
        return;
      }
    }
    if (!n.dialog().start().isEmpty()) dialogs.open(p, n);
    else actions.execute(p, n.actions());
  }

  @EventHandler
  public void click(PlayerInteractEntityEvent e) {
    if (identify(e.getRightClicked()).isPresent()) {
      e.setCancelled(true);
      if (e.getHand() == EquipmentSlot.HAND)
        interact(e.getPlayer(), e.getRightClicked(), Trigger.RIGHT_CLICK);
    }
  }

  @EventHandler
  public void damage(EntityDamageEvent e) {
    if (identify(e.getEntity()).isPresent()) {
      var npc = identify(e.getEntity()).flatMap(this::get).orElse(null);
      if (npc == null || npc.flag("invulnerable", true)) e.setCancelled(true);
      if (e instanceof EntityDamageByEntityEvent by && by.getDamager() instanceof Player p)
        interact(p, e.getEntity(), Trigger.LEFT_CLICK);
    }
  }

  @EventHandler
  public void death(EntityDeathEvent e) {
    if (identify(e.getEntity()).isPresent()) {
      e.getDrops().clear();
      e.setDroppedExp(0);
    }
  }

  @EventHandler
  public void target(EntityTargetEvent e) {
    if (identify(e.getEntity()).isPresent()) e.setCancelled(true);
  }

  private boolean isTrackedEntity(Entity e) {
    UUID uid = e.getUniqueId();
    for (var l : live.values()) {
      if (l.entity.getUniqueId().equals(uid)) return true;
    }
    for (var p : placed.values()) {
      if (p.seat() != null && p.seat().getUniqueId().equals(uid)) return true;
    }
    return false;
  }

  private void sweepOrphans(Chunk chunk) {
    for (Entity e : chunk.getEntities()) {
      if (identify(e).isPresent() && !isTrackedEntity(e)) {
        Entity vehicle = e.getVehicle();
        e.remove();
        if (vehicle instanceof ArmorStand stand && stand.isMarker() && stand.getPassengers().isEmpty()) {
          stand.remove();
        }
      }
    }
  }

  @EventHandler
  public void chunkLoad(ChunkLoadEvent e) {
    sweepOrphans(e.getChunk());
  }

  @EventHandler
  public void unload(ChunkUnloadEvent e) {
    live.values()
        .removeIf(
            l -> {
              if (l.entity.getWorld().equals(e.getWorld())
                  && (l.entity.getLocation().getBlockX() >> 4) == e.getChunk().getX()
                  && (l.entity.getLocation().getBlockZ() >> 4) == e.getChunk().getZ()) {
                l.entity.remove();
                return true;
              }
              return false;
            });
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    clicked.remove(e.getPlayer().getUniqueId());
    live.values()
        .removeIf(
            l -> {
              if (e.getPlayer().getUniqueId().equals(l.viewer)) {
                l.entity.remove();
                return true;
              }
              return false;
            });
  }

  public String debug(String id) {
    return live.values().stream()
        .filter(l -> l.id.equals(id))
        .map(
            l ->
                "point="
                    + l.point
                    + ", pending="
                    + l.planning
                    + ", path="
                    + l.pathIndex
                    + "/"
                    + l.path.size()
                    + ", stopped="
                    + l.finished
                    + ", failures="
                    + l.failures)
        .findFirst()
        .orElse("UNLOADED");
  }

  private void remove(String id) {
    live.values()
        .removeIf(
            l -> {
              if (l.id.equals(id)) {
                l.entity.remove();
                return true;
              }
              return false;
            });
    if (dialogs != null) dialogs.invalidate(id);
  }

  @Override
  public void close() {
    MainThread.require();
    closed = true;
    if (task != null) task.cancel();
    HandlerList.unregisterAll(this);
    live.values().forEach(l -> l.entity.remove());
    live.clear();
    clicked.clear();
    eligiblePlayers = List.of();
    trackingFailures.clear();
    spawnFailures.clear();
    cancelCaptures();
    hooks.clear();
    paths.shutdownNow();
  }
}
