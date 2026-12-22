package dev.lovelace.loveessential.module;

import dev.lovelace.loveessential.*;
import dev.lovelace.loveessential.api.mechanics.PlayerMechanics;
import dev.lovelace.loveessential.integration.LoveBridge;
import dev.lovelace.loveessential.lang.Lang;
import dev.lovelace.loveessential.storage.SqliteStore;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.persistence.PersistentDataType;

/** Temporary vehicles are owned, bounded and removed on every exit path. */
public final class Comfort implements Listener, AutoCloseable {
  /** Commands that act on the sender or, given a name, on another player; the console must give a name. */
  public static final Set<String> TARGETED =
      Set.of("heal", "feed", "fly", "god", "speed", "gamemode", "repair");

  public static final Set<String> COMMANDS =
      Set.of(
          "sit",
          "lay",
          "ride",
          "eject",
          "hat",
          "traces",
          "heal",
          "feed",
          "fly",
          "god",
          "speed",
          "gamemode",
          "repair");

  private record Seat(ArmorStand entity, Location stand, Block block) {}

  private static final class Lying {
    private final Location anchor;
    private final Block support;
    private final Pose previous;
    private final boolean fixed;
    private Block ceiling;
    private int refresh;
    private int correctionTick = Integer.MIN_VALUE;

    private Lying(Location anchor, Block support, Pose previous, boolean fixed) {
      this.anchor = anchor;
      this.support = support;
      this.previous = previous;
      this.fixed = fixed;
    }

    Location anchor() {
      return anchor;
    }

    Block support() {
      return support;
    }
  }

  private record Step(Location at, long time, boolean left) {}

  private final LoveEssentialPlugin plugin;
  private final Lang lang;
  private final LoveBridge love;
  private final MainThread main;
  private final SqliteStore store;
  private final Gameplay gameplay;
  private final Map<UUID, Seat> seats = new HashMap<>();
  private final Map<UUID, Lying> lying = new HashMap<>();
  private final Map<UUID, Entity> rides = new HashMap<>();
  private final NamespacedKey npcKey, godKey;
  private final Map<UUID, Step> steps = new HashMap<>();
  private final Map<UUID, Boolean> traces = new HashMap<>();

  /** Session-only god state. A PDC ownership marker repairs its vanilla flag after a crash. */
  private final Set<UUID> god = new HashSet<>();

  private org.bukkit.scheduler.BukkitTask task;

  public Comfort(
      LoveEssentialPlugin plugin,
      MainThread main,
      SqliteStore store,
      Lang lang,
      LoveBridge love,
      Gameplay gameplay) {
    this.plugin = plugin;
    this.main = main;
    this.store = store;
    this.lang = lang;
    this.love = love;
    this.gameplay = gameplay;
    this.npcKey = new NamespacedKey(plugin, "npc");
    this.godKey = new NamespacedKey(plugin, "temporary_god");
  }

  public Set<PlayerMechanics.State> mechanics(UUID id) {
    MainThread.require();
    var result =
        EnumSet.noneOf(PlayerMechanics.State.class);
    if (seats.containsKey(id))
      result.add(PlayerMechanics.State.SITTING);
    if (lying.containsKey(id))
      result.add(PlayerMechanics.State.LYING);
    if (rides.containsKey(id))
      result.add(PlayerMechanics.State.RIDING);
    if (god.contains(id))
      result.add(PlayerMechanics.State.GOD);
    if (rides.values().stream().anyMatch(e -> e.getUniqueId().equals(id)))
      result.add(PlayerMechanics.State.CARRYING);
    return Set.copyOf(result);
  }

  public void start() {
    Bukkit.getPluginManager().registerEvents(this, plugin);
    Bukkit.getOnlinePlayers().forEach(this::load);
    task = Bukkit.getScheduler().runTaskTimer(plugin, this::maintain, 1, 1);
  }

  private void load(Player p) {
    if (!god.contains(p.getUniqueId())
        && p.getPersistentDataContainer().has(godKey, PersistentDataType.BYTE)) releaseGod(p);
    store
        .profile(p.getUniqueId(), "loveessential.traces")
        .whenComplete(
            (v, e) ->
                main.execute(
                    () -> {
                      if (p.isOnline() && e == null)
                        traces.put(
                            p.getUniqueId(),
                            Boolean.parseBoolean(
                                v.orElse(
                                    Boolean.toString(
                                        plugin
                                            .getConfig()
                                            .getBoolean("traces.default-enabled", true)))));
                    }));
  }

  public void command(Player p, String command, String[] args) {
    MainThread.require();
    if (TARGETED.contains(command)) {
      targeted(p, command, args);
      return;
    }
    String module =
        Set.of("sit", "lay", "ride", "eject", "hat").contains(command)
            ? "sitride"
            : command.equals("traces") ? "traces" : "utilities";
    plugin.requireAccess(module, p);
    boolean ejecting =
        command.equals("eject")
            || command.equals("ride")
                && args.length == 1
                && Set.of("eject", "сбросить").contains(args[0].toLowerCase(Locale.ROOT));
    if (!love.authenticated(p)
        || !Set.of("sit", "lay", "ride", "eject", "hat", "traces").contains(command)
            && !p.hasPermission("loveessential." + command))
      throw new IllegalArgumentException("errors.permission");
    switch (command) {
      case "eject" -> {
        if (args.length != 0) throw new IllegalArgumentException("comfort.usage");
        eject(p);
      }
      case "lay" -> {
        if (args.length != 0) throw new IllegalArgumentException("comfort.usage");
        if (lying.containsKey(p.getUniqueId())) unlay(p);
        else lay(p);
      }
      case "sit" -> {
        unlay(p);
        if (seats.containsKey(p.getUniqueId())) {
          release(p, true);
          return;
        }
        if (args.length != 0) throw new IllegalArgumentException("comfort.usage");
        var at = p.getLocation();
        Block block = at.clone().subtract(0, .05, 0).getBlock();
        if (!block.getType().isSolid()
            && block.getType() != Material.SNOW
            && !block.getType().name().endsWith("CARPET"))
          block = at.clone().subtract(0, 1, 0).getBlock();
        sit(p, block, false);
      }
      case "ride" -> {
        if (ejecting) eject(p);
        else {
          unlay(p);
          ride(p, args);
        }
      }
      case "hat" -> hat(p);
      case "traces" -> {
        if (args.length > 1 || args.length == 1 && !Set.of("on", "off").contains(args[0]))
          throw new IllegalArgumentException("comfort.usage");
        boolean value =
            args.length == 0 ? !traces.getOrDefault(p.getUniqueId(), true) : args[0].equals("on");
        store
            .profile(p.getUniqueId(), "loveessential.traces", Boolean.toString(value))
            .whenComplete(
                (v, e) ->
                    main.execute(
                        () -> {
                          if (e != null) lang.send(p, "errors.storage");
                          else {
                            traces.put(p.getUniqueId(), value);
                            lang.send(p, value ? "comfort.traces-on" : "comfort.traces-off");
                          }
                        }));
      }
      default -> throw new IllegalArgumentException("errors.input");
    }
  }

  /**
   * heal, feed, fly, god, speed, gamemode and repair. Without a name they act on the sender; with one they act on that
   * player (the sender then needs {@code loveessential.<command>.others}). The console has no self, so it must name a
   * player. A leading on/off of {@code /god} belongs to the command, not to the target.
   */
  public void targeted(CommandSender sender, String command, String[] args) {
    MainThread.require();
    Player actor = sender instanceof Player p ? p : null;
    if (actor != null) {
      plugin.requireAccess("utilities", actor);
      if (!love.authenticated(actor)) throw new IllegalArgumentException("errors.access");
    } else if (!plugin.module("utilities")) {
      // The console has no world or game mode to check, but a switched-off module stays off for it too.
      throw new IllegalArgumentException("errors.module-disabled");
    }
    if (!sender.hasPermission("loveessential." + command))
      throw new IllegalArgumentException("errors.permission");
    int fixed =
        switch (command) {
          case "speed", "gamemode" -> 1;
          case "god" -> args.length > 0 && isSwitchWord(args[0]) ? 1 : 0;
          default -> 0;
        };
    if (args.length < fixed || args.length > fixed + 1)
      throw new IllegalArgumentException("comfort.usage");
    Player target;
    if (args.length == fixed) {
      if (actor == null) throw new IllegalArgumentException("comfort.console-target");
      target = actor;
    } else {
      target = Bukkit.getPlayerExact(args[fixed]);
      if (target == null
          || !target.isOnline()
          || !love.authenticated(target)
          || actor != null && !actor.canSee(target))
        throw new IllegalArgumentException("players.unavailable");
      if (target != actor && !sender.hasPermission("loveessential." + command + ".others"))
        throw new IllegalArgumentException("errors.permission");
    }
    apply(target, command, args);
    if (target != sender)
      lang.send(sender, "comfort.applied", Map.of("player", target.getName()));
  }

  private void apply(Player p, String command, String[] args) {
    switch (command) {
      case "heal" -> {
        p.setHealth(
            Objects.requireNonNull(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH))
                .getValue());
        p.setFireTicks(0);
        lang.send(p, "comfort.healed");
      }
      case "feed" -> {
        p.setFoodLevel(20);
        p.setSaturation(20);
        p.setExhaustion(0);
        lang.send(p, "comfort.fed");
      }
      case "fly" -> {
        boolean on = !p.getAllowFlight();
        p.setAllowFlight(on);
        if (!on) p.setFlying(false);
        plugin.mechanicsPulse(p);
        lang.send(p, on ? "comfort.fly-on" : "comfort.fly-off");
      }
      case "god" -> {
        boolean on = args.length > 0 && isSwitchWord(args[0]) ? switchWord(args[0]) : !god.contains(p.getUniqueId());
        if (on) {
          god.add(p.getUniqueId());
          p.setFireTicks(0);
        } else god.remove(p.getUniqueId());
        if (on) p.getPersistentDataContainer().set(godKey, PersistentDataType.BYTE, (byte) 1);
        else p.getPersistentDataContainer().remove(godKey);
        p.setInvulnerable(on);
        plugin.mechanicsChanged(p);
        lang.send(p, on ? "comfort.god-on" : "comfort.god-off");
      }
      case "speed" -> {
        int value = Integer.parseInt(args[0]);
        if (value < 0 || value > 10) throw new IllegalArgumentException("comfort.usage");
        if (p.isFlying()) p.setFlySpeed(value / 10f);
        else p.setWalkSpeed(value / 10f);
        plugin.mechanicsPulse(p);
        lang.send(p, "common.done");
      }
      case "gamemode" -> {
        var mode =
            switch (args[0].toLowerCase(Locale.ROOT)) {
              case "0", "survival", "s" -> GameMode.SURVIVAL;
              case "1", "creative", "c" -> GameMode.CREATIVE;
              case "2", "adventure", "a" -> GameMode.ADVENTURE;
              case "3", "spectator", "sp" -> GameMode.SPECTATOR;
              default -> throw new IllegalArgumentException("comfort.usage");
            };
        p.setGameMode(mode);
        if (p.getGameMode() == GameMode.SURVIVAL && !god.contains(p.getUniqueId()))
          p.setInvulnerable(false);
        lang.send(p, "common.done");
      }
      case "repair" -> {
        var item = p.getInventory().getItemInMainHand();
        if (!(item.getItemMeta() instanceof Damageable d) || !d.hasDamage())
          throw new IllegalArgumentException("comfort.repair-item");
        d.setDamage(0);
        item.setItemMeta(d);
        lang.send(p, "common.done");
      }
      default -> throw new IllegalArgumentException("errors.input");
    }
  }

  static boolean isSwitchWord(String word) {
    try {
      switchWord(word);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** {@code on|off} in English or Russian; anything else is a usage error. */
  static boolean switchWord(String word) {
    return switch (word.toLowerCase(Locale.ROOT)) {
      case "on", "true", "1", "вкл", "да" -> true;
      case "off", "false", "0", "выкл", "нет" -> false;
      default -> throw new IllegalArgumentException("comfort.usage");
    };
  }

  /** Damage causes that god mode does not stop, so a player can always be removed or sent home. */
  static boolean godIgnores(EntityDamageEvent.DamageCause cause) {
    return switch (cause) {
      case VOID, KILL, SUICIDE, WORLD_BORDER -> true;
      default -> false;
    };
  }

  public boolean god(UUID id) {
    return god.contains(id);
  }

  // Lowest: later handlers that skip cancelled events (the downed state of revive) never see the
  // blow.
  @EventHandler(priority = EventPriority.LOWEST)
  public void godDamage(EntityDamageEvent e) {
    if (e.getEntity() instanceof Player p
        && god.contains(p.getUniqueId())
        && !godIgnores(e.getCause())) {
      e.setCancelled(true);
      p.setFireTicks(0);
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void gameMode(PlayerGameModeChangeEvent e) {
    unlay(e.getPlayer());
    if (e.getNewGameMode() == GameMode.SURVIVAL && !god.contains(e.getPlayer().getUniqueId()))
      e.getPlayer().setInvulnerable(false);
  }

  @EventHandler(priority = EventPriority.LOWEST)
  public void godHunger(org.bukkit.event.entity.FoodLevelChangeEvent e) {
    if (e.getEntity() instanceof Player p
        && god.contains(p.getUniqueId())
        && e.getFoodLevel() < p.getFoodLevel()) e.setCancelled(true);
  }

  private void hat(Player p) {
    var inv = p.getInventory();
    var hand = inv.getItemInMainHand();
    var helmet = inv.getHelmet();
    if (hand.getType().isAir() || hand.getAmount() != 1)
      throw new IllegalArgumentException("comfort.hat-single");
    if (helmet != null
        && helmet.containsEnchantment(org.bukkit.enchantments.Enchantment.BINDING_CURSE)
        && p.getGameMode() != GameMode.CREATIVE)
      throw new IllegalArgumentException("comfort.hat-binding");
    inv.setHelmet(hand.clone());
    inv.setItemInMainHand(helmet == null ? new ItemStack(Material.AIR) : helmet.clone());
    lang.send(p, "comfort.hat-done");
  }

  public static double surface(Block block, double x, double z) {
    return surface(block.getCollisionShape().getBoundingBoxes(), block.getY(), x, z);
  }

  public static double surface(
      Collection<org.bukkit.util.BoundingBox> boxes, int blockY, double x, double z) {
    double best = Double.NEGATIVE_INFINITY;
    for (var box : boxes)
      if (x >= box.getMinX() - 1e-6
          && x <= box.getMaxX() + 1e-6
          && z >= box.getMinZ() - 1e-6
          && z <= box.getMaxZ() + 1e-6) best = Math.max(best, box.getMaxY());
    if (!Double.isFinite(best)) throw new IllegalArgumentException("comfort.seat-surface");
    return blockY + best;
  }

  public void sit(Player p, Block block, boolean clicked) {
    plugin.requireAccess("sitride", p);
    unlay(p);
    if (p.isInsideVehicle() || p.isFlying() || p.isSwimming() || p.isGliding() || love.combat(p))
      throw new IllegalArgumentException("comfort.seat-state");
    if (!love.territorialAccess(p, block.getLocation()))
      throw new IllegalArgumentException("errors.territory");
    double x = clicked ? .5 : p.getLocation().getX() - block.getX(),
        z = clicked ? .5 : p.getLocation().getZ() - block.getZ();
    if (clicked
        && block.getBlockData() instanceof Stairs stairs
        && stairs.getHalf() == Bisected.Half.BOTTOM) {
      switch (stairs.getFacing()) {
        case NORTH -> z = .8;
        case SOUTH -> z = .2;
        case EAST -> x = .2;
        case WEST -> x = .8;
        default -> {}
      }
    }
    double y = surface(block, x, z);
    var at = new Location(block.getWorld(), block.getX() + x, y, block.getZ() + z, p.getYaw(), 0);
    if (!clear(at, 1.65)) throw new IllegalArgumentException("comfort.seat-space");
    if (seats.values().stream()
        .anyMatch(
            s ->
                s.entity().getWorld().equals(at.getWorld())
                    && s.entity().getLocation().distanceSquared(at) < .25))
      throw new IllegalArgumentException("comfort.seat-occupied");
    // Marker armor stands have zero height. Their passenger attachment is at their origin.
    var seat =
        at.getWorld()
            .spawn(
                at,
                ArmorStand.class,
                s -> {
                  s.setPersistent(false);
                  s.setVisible(false);
                  s.setGravity(false);
                  s.setMarker(true);
                  s.setInvulnerable(true);
                  s.setSilent(true);
                });
    if (!seat.addPassenger(p)) {
      seat.remove();
      throw new IllegalArgumentException("comfort.seat-state");
    }
    seats.put(p.getUniqueId(), new Seat(seat, at.clone(), block));
    plugin.mechanicsChanged(p);
  }

  private void lay(Player p) {
    if (p.isInsideVehicle()
        || p.isFlying()
        || p.isSwimming()
        || p.isGliding()
        || p.isSleeping()
        || p.hasFixedPose()
        || love.combat(p)
        || !p.getPassengers().isEmpty()) throw new IllegalArgumentException("comfort.seat-state");
    release(p, true);
    var at = p.getLocation();
    Block block = at.clone().subtract(0, .05, 0).getBlock();
    if (block.isPassable()) block = at.clone().subtract(0, 1, 0).getBlock();
    if (!love.territorialAccess(p, block.getLocation()))
      throw new IllegalArgumentException("errors.territory");
    double y = surface(block, at.getX() - block.getX(), at.getZ() - block.getZ());
    at.setY(y);
    if (!clear(at, 1.8)) throw new IllegalArgumentException("comfort.seat-space");
    var state = new Lying(at.clone(), block, p.getPose(), p.hasFixedPose());
    lying.put(p.getUniqueId(), state);
    updateLyingPose(p, state);
    plugin.mechanicsChanged(p);
  }

  /** Whether the player is lying down through {@code /lay}. */
  public boolean lying(java.util.UUID id) {
    return lying.containsKey(id);
  }

  private void unlay(Player p) {
    var state = lying.remove(p.getUniqueId());
    if (state != null) {
      restoreLyingCeiling(p, state);
      p.setSwimming(false);
      p.setPose(state.previous, state.fixed);
      plugin.mechanicsChanged(p);
    }
  }

  /**
   * Metadata alone does not control the owning client's pose. Like revive, /lay needs a client-only
   * low ceiling to keep vanilla crawling active on dry land. No world block changes.
   */
  private void updateLyingPose(Player p, Lying state) {
    if (p.getPose() != Pose.SWIMMING || !p.hasFixedPose()) p.setPose(Pose.SWIMMING, true);
    if (!p.isSwimming()) p.setSwimming(true);
    Block next = state.anchor.getBlock().getRelative(0, 1, 0);
    if (!next.getType().isAir()) next = null;
    if (!Objects.equals(next, state.ceiling)) {
      restoreLyingCeiling(p, state);
      state.ceiling = next;
      state.refresh = 0;
    }
    if (next != null && state.refresh++ % 10 == 0)
      p.sendBlockChange(next.getLocation(), Material.BARRIER.createBlockData());
  }

  private void restoreLyingCeiling(Player p, Lying state) {
    Block old = state.ceiling;
    state.ceiling = null;
    if (old != null
        && p.getWorld().equals(old.getWorld())
        && old.getWorld().isChunkLoaded(old.getX() >> 4, old.getZ() >> 4))
      p.sendBlockChange(old.getLocation(), old.getBlockData());
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void lyingSwim(org.bukkit.event.entity.EntityToggleSwimEvent e) {
    if (!e.isSwimming() && lying.containsKey(e.getEntity().getUniqueId())) e.setCancelled(true);
  }

  private void eject(Player carrier) {
    boolean found = false;
    for (var passenger : List.copyOf(carrier.getPassengers())) {
      if (passenger instanceof Player rider && rides.get(rider.getUniqueId()) == carrier) {
        if (rider.leaveVehicle()) {
          rides.remove(rider.getUniqueId());
          plugin.mechanicsChanged(rider);
          plugin.mechanicsChanged(carrier);
          found = true;
        }
      }
    }
    if (!found) throw new IllegalArgumentException("comfort.no-passenger");
    lang.send(carrier, "comfort.passenger-ejected");
  }

  /**
   * The client never lets a player aim at the one sitting on their head, so a hit never reaches
   * the server. A swing of the empty hand while looking up is the shake-off instead.
   */
  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void shakeOffPassenger(PlayerAnimationEvent e) {
    var carrier = e.getPlayer();
    if (e.getAnimationType() != PlayerAnimationType.ARM_SWING
        || carrier.getPassengers().isEmpty()
        || !carrier.getInventory().getItemInMainHand().getType().isAir()
        || carrier.getLocation().getPitch() > -SHAKE_OFF_PITCH) return;
    try {
      eject(carrier);
    } catch (IllegalArgumentException noRideRider) {
      // The passenger is not a /ride rider (a mount, a vanilla passenger): leave it alone.
    }
  }

  /** Looking up at least this many degrees above the horizon counts as shaking the rider off. */
  private static final float SHAKE_OFF_PITCH = 45f;

  @EventHandler(priority = EventPriority.HIGHEST)
  public void hitPassenger(org.bukkit.event.entity.EntityDamageByEntityEvent e) {
    if (e.getDamager() instanceof Player carrier
        && e.getEntity() instanceof Player rider
        && rides.get(rider.getUniqueId()) == carrier
        && rider.getVehicle() == carrier) {
      e.setCancelled(true);
      if (rider.leaveVehicle()) {
        rides.remove(rider.getUniqueId());
        plugin.mechanicsChanged(rider);
        plugin.mechanicsChanged(carrier);
      }
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void lyingMove(PlayerMoveEvent e) {
    if (e.getTo() == null
        || e instanceof PlayerTeleportEvent
        || !lying.containsKey(e.getPlayer().getUniqueId())) return;
    if (!e.hasChangedPosition()) return;
    var state = lying.get(e.getPlayer().getUniqueId());
    var anchor = state.anchor().clone();
    state.correctionTick = Bukkit.getCurrentTick();
    anchor.setYaw(e.getTo().getYaw());
    anchor.setPitch(e.getTo().getPitch());
    e.setTo(anchor);
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void standUp(PlayerToggleSneakEvent e) {
    if (e.isSneaking()) unlay(e.getPlayer());
  }

  private void ride(Player p, String[] args) {
    if (rides.containsKey(p.getUniqueId())) {
      var carrier = rides.get(p.getUniqueId());
      if (p.leaveVehicle()) {
        rides.remove(p.getUniqueId());
        plugin.mechanicsChanged(p);
        if (carrier instanceof Player other) plugin.mechanicsChanged(other);
      }
      return;
    }
    if (p.isInsideVehicle() || p.isFlying() || love.combat(p))
      throw new IllegalArgumentException("comfort.seat-state");
    double range = Math.clamp(plugin.getConfig().getDouble("sitride.ride-range", 4), 1, 8);
    Entity target;
    if (args.length == 1) {
      target = Bukkit.getPlayerExact(args[0]);
      if (target == null) throw new IllegalArgumentException("errors.not-found");
    } else if (args.length == 0) {
      var ray =
          p.getWorld()
              .rayTraceEntities(
                  p.getEyeLocation(),
                  p.getEyeLocation().getDirection(),
                  range,
                  .35,
                  e -> e instanceof LivingEntity && !e.equals(p) && !(e instanceof ArmorStand));
      target = ray == null ? null : ray.getHitEntity();
    } else throw new IllegalArgumentException("comfort.usage");
    if (target == null
        || !target.getWorld().equals(p.getWorld())
        || target.getLocation().distanceSquared(p.getLocation()) > range * range
        || !p.hasLineOfSight(target)
        || target instanceof ArmorStand
        || !target.isValid()
        || !target.getPassengers().isEmpty()
        || !rideable(target)) throw new IllegalArgumentException("comfort.ride-target");
    // A tower is allowed: the target may itself be a /ride rider, as long as the whole chain below it is /ride riders.
    int below = rideDepth(target);
    if (below < 0) throw new IllegalArgumentException("comfort.ride-target");
    // The rider may carry a tower of their own: count everybody who ends up in the stack, not only the rider.
    if (!Bypass.active(p) && below + 1 + 1 + riderChain(p) > plugin.getConfig().getInt("sitride.ride-max-stack", 4))
      throw new IllegalArgumentException("comfort.ride-stack");
    if (target instanceof Player other
        && (!p.canSee(other)
            || !love.authenticated(other)
            || gameplay.vanished(other)
            || !plugin.getConfig().getBoolean("sitride.player-riding-enabled", true)
            || love.combat(other)
            || airborne(other))) throw new IllegalArgumentException("comfort.ride-consent");
    if (!love.territorialAccess(p, target.getLocation()))
      throw new IllegalArgumentException("errors.territory");
    if (!target.addPassenger(p)) throw new IllegalArgumentException("comfort.ride-target");
    rides.put(p.getUniqueId(), target);
    plugin.mechanicsChanged(p);
    if (target instanceof Player carrier) plugin.mechanicsChanged(carrier);
  }

  /** How many players sit on top of this one, following the chain of passengers upwards. */
  private static int riderChain(Entity base) {
    int count = 0;
    Entity current = base;
    while (!current.getPassengers().isEmpty() && count < 16) {
      current = current.getPassengers().get(0);
      count++;
    }
    return count;
  }

  /**
   * How many /ride carriers the target stands on: 0 for a free entity, -1 when it sits in anything that is not
   * a /ride carrier (a boat, a mount, a seat), which must never become the base of a tower.
   */
  private int rideDepth(Entity target) {
    int depth = 0;
    Entity current = target;
    while (current.getVehicle() != null) {
      var vehicle = current.getVehicle();
      if (!(current instanceof Player rider) || rides.get(rider.getUniqueId()) != vehicle) return -1;
      current = vehicle;
      if (++depth > 16) return -1;
    }
    return depth;
  }

  /**
   * Players and ground mobs only. Flying mobs would turn /ride into free flight that ignores claim
   * borders, and NPCs are scripted entities that must not be dragged around by a passenger.
   */
  private boolean rideable(Entity target) {
    return !target.getPersistentDataContainer().has(npcKey, PersistentDataType.STRING)
        && rideableType(
            target.getType(), plugin.getConfig().getStringList("sitride.ride-denied-types"));
  }

  static boolean rideableType(EntityType type, Collection<String> denied) {
    return type == EntityType.PLAYER
        || denied.stream().noneMatch(n -> n.equalsIgnoreCase(type.name()));
  }

  /** A flying or gliding carrier would take the rider over claim borders and out of reach. */
  private static boolean airborne(Player carrier) {
    return carrier.isFlying() || carrier.isGliding();
  }

  private static boolean clear(Location at, double height) {
    var body =
        new org.bukkit.util.BoundingBox(
            at.getX() - .29,
            at.getY() + .01,
            at.getZ() - .29,
            at.getX() + .29,
            at.getY() + height,
            at.getZ() + .29);
    for (int x = (int) Math.floor(body.getMinX()); x <= Math.floor(body.getMaxX()); x++)
      for (int y = (int) Math.floor(body.getMinY()); y <= Math.floor(body.getMaxY()); y++)
        for (int z = (int) Math.floor(body.getMinZ()); z <= Math.floor(body.getMaxZ()); z++) {
          var block = at.getWorld().getBlockAt(x, y, z);
          for (var shape : block.getCollisionShape().getBoundingBoxes())
            if (body.overlaps(shape.clone().shift(x, y, z))) return false;
        }
    return true;
  }

  private void release(Player p, boolean restore) {
    var seat = seats.remove(p.getUniqueId());
    if (seat != null) plugin.mechanicsChanged(p);
    if (seat == null) return;
    seat.entity().remove();
    if (restore && p.isOnline()) {
      var at = seat.stand().clone();
      if (clear(at, 1.8)) p.teleport(at);
    }
  }

  private void maintain() {
    if (!god.isEmpty() && !plugin.module("utilities")) clearGod();
    for (var entry : List.copyOf(lying.entrySet())) {
      var p = Bukkit.getPlayer(entry.getKey());
      var state = entry.getValue();
      if (p == null) lying.remove(entry.getKey());
      else if (!plugin.environmentAllows("sitride", p)
          || !love.authenticated(p)
          || love.combat(p)
          || state.support().isPassable()
          || !p.getWorld().equals(state.anchor().getWorld())
          || p.isInsideVehicle()
          || p.isFlying()
          || p.isGliding()
          || p.isDead()) unlay(p);
      else updateLyingPose(p, state);
    }
    for (UUID id : new ArrayList<>(seats.keySet())) {
      var p = Bukkit.getPlayer(id);
      var seat = seats.get(id);
      if (p == null
          || !plugin.environmentAllows("sitride", p)
          || !love.authenticated(p)
          || !seat.entity().isValid()
          || !seat.entity().getPassengers().contains(p)
          || seat.block().isPassable()
          || love.combat(p)) {
        if (p != null) release(p, true);
        else {
          seats.remove(id);
          seat.entity().remove();
        }
      }
    }
    rides
        .entrySet()
        .removeIf(
            e -> {
              var p = Bukkit.getPlayer(e.getKey());
              var target = e.getValue();
              boolean stop =
                  p == null
                      || !plugin.environmentAllows("sitride", p)
                      || !target.isValid()
                      || !target.getPassengers().contains(p)
                      || !love.authenticated(p)
                      || love.combat(p)
                      || !love.territorialAccess(p, target.getLocation())
                      || target instanceof Player other
                          && (!love.authenticated(other)
                              || !plugin
                                  .getConfig()
                                  .getBoolean("sitride.player-riding-enabled", true)
                              || gameplay.vanished(other)
                              || love.combat(other)
                              || airborne(other));
              if (stop && p != null && target.getPassengers().contains(p)) p.leaveVehicle();
              return stop;
            });
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void click(PlayerInteractEvent e) {
    var p = e.getPlayer();
    var b = e.getClickedBlock();
    if (!plugin.ready()
        || !plugin.allows("sitride", p)
        || !plugin.getConfig().getBoolean("sitride.click-to-sit", true)
        || e.getAction() != Action.RIGHT_CLICK_BLOCK
        || e.getHand() != EquipmentSlot.HAND
        || b == null
        || p.isSneaking()
        || !p.getInventory().getItemInMainHand().getType().isAir()
        || !love.authenticated(p)) return;
    String type = b.getType().name();
    if (!(type.endsWith("_STAIRS") || type.endsWith("_SLAB") || type.endsWith("CARPET"))) return;
    try {
      sit(p, b, true);
      e.setCancelled(true);
    } catch (IllegalArgumentException ex) {
      lang.send(p, ex.getMessage());
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void move(PlayerMoveEvent e) {
    var p = e.getPlayer();
    var to = e.getTo();
    if (to == null
        || e instanceof PlayerTeleportEvent
        || !e.getFrom().getWorld().equals(to.getWorld())
        || e.getFrom().distanceSquared(to) < .0001) return;
    if (!plugin.allows("traces", p)
        || !traces.getOrDefault(p.getUniqueId(), false)
        || !love.authenticated(p)
        || gameplay.vanished(p)
        || p.isInsideVehicle()
        || p.isFlying()
        || p.isSwimming()
        || p.isGliding()
        || !p.isOnGround()) return;
    long now = System.currentTimeMillis();
    var old = steps.get(p.getUniqueId());
    double stride = Math.clamp(plugin.getConfig().getDouble("traces.stride", .65), .2, 3);
    if (old != null
        && old.at().getWorld().equals(to.getWorld())
        && (now - old.time()
                < Math.clamp(plugin.getConfig().getLong("traces.interval-ms", 180), 50, 5000)
            || old.at().distanceSquared(to) < stride * stride)) return;
    boolean left = old == null || !old.left();
    steps.put(p.getUniqueId(), new Step(to.clone(), now, left));
    var ground = to.clone().subtract(0, .01, 0).getBlock();
    if (ground.isLiquid()) return;
    double y;
    try {
      y = surface(ground, to.getX() - ground.getX(), to.getZ() - ground.getZ());
    } catch (IllegalArgumentException ex) {
      return;
    }
    double angle = Math.toRadians(to.getYaw());
    double offset = left ? .13 : -.13;
    var at = to.clone();
    at.setY(y + .025);
    at.add(Math.cos(angle) * offset, 0, Math.sin(angle) * offset);
    int rgb;
    try {
      rgb = Integer.parseInt(plugin.getConfig().getString("traces.color", "78644B"), 16);
    } catch (NumberFormatException ex) {
      rgb = 0x78644B;
    }
    var dust = new Particle.DustOptions(Color.fromRGB(rgb & 0xffffff), .45f);
    double radius = Math.clamp(plugin.getConfig().getDouble("traces.view-distance", 24), 4, 64);
    for (var viewer : p.getWorld().getPlayers())
      if (viewer.canSee(p)
          && love.authenticated(viewer)
          && viewer.getLocation().distanceSquared(at) < radius * radius)
        viewer.spawnParticle(Particle.DUST, at, 2, .025, 0, .025, 0, dust);
  }

  @EventHandler
  public void join(PlayerJoinEvent e) {
    load(e.getPlayer());
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void dismount(EntityDismountEvent e) {
    if (e.getEntity() instanceof Player p && seats.containsKey(p.getUniqueId())) {
      var expected = seats.get(p.getUniqueId());
      Bukkit.getScheduler()
          .runTask(
              plugin,
              () -> {
                if (seats.get(p.getUniqueId()) == expected) release(p, true);
              });
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void damage(EntityDamageEvent e) {
    if (e.getEntity() instanceof Player p) {
      release(p, true);
      unlay(p);
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void teleport(PlayerTeleportEvent e) {
    var state = lying.get(e.getPlayer().getUniqueId());
    // Paper implements a changed MoveEvent destination through a PLUGIN teleport.
    // Accept only our exact anchor correction during the same tick, never a real relocation.
    if (state != null
        && state.correctionTick == Bukkit.getCurrentTick()
        && e.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN
        && e.getTo() != null
        && state.anchor.getWorld().equals(e.getTo().getWorld())
        && state.anchor.distanceSquared(e.getTo()) < 1e-12) return;
    unlay(e.getPlayer());
    release(e.getPlayer(), false);
    steps.remove(e.getPlayer().getUniqueId());
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    unlay(e.getPlayer());
    release(e.getPlayer(), false);
    for (var rider : List.copyOf(e.getPlayer().getPassengers())) {
      if (rider instanceof Player && rides.get(rider.getUniqueId()) == e.getPlayer()) {
        rider.leaveVehicle();
        rides.remove(rider.getUniqueId());
      }
    }
    rides.remove(e.getPlayer().getUniqueId());
    steps.remove(e.getPlayer().getUniqueId());
    traces.remove(e.getPlayer().getUniqueId());
    if (god.remove(e.getPlayer().getUniqueId())) releaseGod(e.getPlayer());
  }

  private void releaseGod(Player p) {
    p.setInvulnerable(false);
    p.getPersistentDataContainer().remove(godKey);
    plugin.mechanicsChanged(p);
  }

  private void clearGod() {
    for (UUID id : god) {
      Player p = Bukkit.getPlayer(id);
      if (p != null) releaseGod(p);
    }
    god.clear();
  }

  public void close() {
    if (task != null) task.cancel();
    HandlerList.unregisterAll(this);
    clearGod();
    for (UUID id : List.copyOf(lying.keySet())) {
      var p = Bukkit.getPlayer(id);
      if (p != null) unlay(p);
    }
    lying.clear();
    seats.values().forEach(s -> s.entity().remove());
    seats.clear();
    rides.forEach(
        (id, target) -> {
          var p = Bukkit.getPlayer(id);
          if (p != null && target.getPassengers().contains(p)) p.leaveVehicle();
        });
    rides.clear();
    steps.clear();
    traces.clear();
  }
}
