package dev.lovelace.loveessential.carriage;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.lovecore.api.economy.LoveEconomy;
import dev.lovelace.lovecore.api.economy.MoneyParser;
import dev.lovelace.loveessential.LoveEssentialPlugin;
import dev.lovelace.loveessential.gui.GuiRules;
import dev.lovelace.loveessential.module.Bypass;
import dev.lovelace.loveessential.module.TeleportPlatform;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.*;
import org.mockbukkit.mockbukkit.*;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

class CarriageIntegrationTest {
  ServerMock server;
  LoveEssentialPlugin plugin;
  Carriage carriage;
  World world;
  PlayerMock admin;
  PlayerMock player;
  AtomicLong balance;
  AtomicInteger charges;
  boolean moveSucceeds = true;
  long ticketPrice;

  @BeforeEach
  void setup() throws Exception {
    server = MockBukkit.mock();
    world = server.addSimpleWorld("world");
    MockBukkit.createMockPlugin("LoveCore");
    plugin = MockBukkit.load(LoveEssentialPlugin.class);
    waitFor(plugin::ready);
    plugin.getConfig().set("waystones.render.enabled", false);
    plugin.getConfig().set("npc.max-active", 0);
    plugin.getConfig().set("carriage.rides.warmup-seconds", 0);
    plugin.getConfig().set("carriage.rides.cooldown-seconds", 0);
    plugin.getConfig().set("carriage.click-delay-ms", 0);
    for (String id : List.of("tab", "scoreboard", "starter", "rtp")) await(plugin.module(id, false));
    var f = LoveEssentialPlugin.class.getDeclaredField("carriage");
    f.setAccessible(true);
    carriage = (Carriage) f.get(plugin);
    ticketPrice = CarriageRules.parsePrice("20i", MoneyParser.STANDARD);
    balance = new AtomicLong(ticketPrice * 100);
    charges = new AtomicInteger();
    var money =
        (LoveEconomy)
            Proxy.newProxyInstance(
                LoveEconomy.class.getClassLoader(),
                new Class[] {LoveEconomy.class},
                (o, m, a) ->
                    switch (m.getName()) {
                      case "currencyName" -> "монет";
                      case "has" -> balance.get() >= (long) a[1];
                      case "charge" -> {
                        long amount = (long) a[1];
                        if (balance.get() < amount) yield false;
                        balance.addAndGet(-amount);
                        charges.incrementAndGet();
                        yield true;
                      }
                      case "give" -> {
                        balance.addAndGet((long) a[1]);
                        yield null;
                      }
                      case "balance" -> balance.get();
                      case "scaled" -> a[0];
                      case "priceIndex" -> 1.0;
                      case "denominations", "allDenominations" -> MoneyParser.STANDARD;
                      default -> throw new UnsupportedOperationException(m.getName());
                    });
    server.getServicesManager().register(LoveEconomy.class, money, plugin, ServicePriority.Highest);
    carriage.platform(
        new TeleportPlatform() {
          public CompletableFuture<Chunk> loadChunk(World w, int x, int z, boolean generate) {
            // Open Bukkit Layer answers a load without generation with no chunk for some saved, unloaded chunks.
            return CompletableFuture.completedFuture(generate ? w.getChunkAt(x, z) : null);
          }

          public boolean standable(Location at) {
            return true;
          }

          public CompletableFuture<Boolean> move(Player p, Location at) {
            if (moveSucceeds) p.teleport(at);
            return CompletableFuture.completedFuture(moveSucceeds);
          }
        });
    admin = server.addPlayer("Admin");
    admin.addAttachment(plugin, "loveessential.admin", true);
    player = server.addPlayer("Rider");
    player.teleport(new Location(world, .5, 64, .5));
    server.getScheduler().performTicks(5);
  }

  @AfterEach
  void close() {
    MockBukkit.unmock();
  }

  void waitFor(BooleanSupplier condition) throws Exception {
    long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < end) {
      server.getScheduler().performOneTick();
      Thread.sleep(5);
    }
    assertTrue(condition.getAsBoolean());
  }

  <T> T await(CompletableFuture<T> f) throws Exception {
    waitFor(f::isDone);
    return f.get();
  }

  /** Creates the route "port" at (100, 64, 0) through the admin command, as an owner would. */
  void addRoute(String price) throws Exception {
    admin.teleport(new Location(world, 100.5, 64, .5));
    carriage.command(admin, new String[] {"route", "add", "port", price, "Старый", "порт"});
    waitFor(() -> carriage.hasRoute("port"));
  }

  void ticks(int n) {
    server.getScheduler().performTicks(n);
  }

  @Test
  void routesAreManagedByTheAdminAndRefuseBadInput() throws Exception {
    addRoute("15i");
    assertEquals(CarriageRules.parsePrice("15i", MoneyParser.STANDARD), carriage.routePrice("port"));
    assertThrows(IllegalArgumentException.class, () -> carriage.command(admin, new String[] {"route", "add", "port", "5"}));
    assertThrows(IllegalArgumentException.class, () -> carriage.command(admin, new String[] {"route", "add", "Bad Id", "5"}));
    assertThrows(IllegalArgumentException.class, () -> carriage.command(admin, new String[] {"route", "add", "x", "abc"}));
    assertThrows(IllegalArgumentException.class, () -> carriage.command(player, new String[] {"route", "list"}));
    carriage.command(admin, new String[] {"route", "price", "port", "7"});
    waitFor(() -> carriage.routePrice("port") == 7);
    carriage.command(admin, new String[] {"route", "remove", "port"});
    waitFor(() -> !carriage.hasRoute("port"));
  }

  @Test
  void bothMenuTabsFollowTheGuiStandard() throws Exception {
    addRoute("15i");
    carriage.open(player);
    var routes = player.getOpenInventory().getTopInventory();
    assertEquals(List.of(), GuiRules.violations(routes, false));
    clickNamed("Лавка");
    ticks(2);
    var shop = player.getOpenInventory().getTopInventory();
    assertEquals(List.of(), GuiRules.violations(shop, false));
    var names = new ArrayList<String>();
    for (var item : shop.getContents()) if (item != null) names.add(GuiRules.name(item));
    assertNotNull(findNamed("Билет путника"), names.toString());
  }

  @Test
  void aRideChargesOnArrivalAndMovesThePlayer() throws Exception {
    addRoute("15i");
    long price = carriage.routePrice("port");
    long before = balance.get();
    carriage.ride(player, "port");
    assertEquals(before, balance.get(), "nothing is charged before the move");
    ticks(10);
    assertEquals(before - price, balance.get());
    assertEquals(100.5, player.getLocation().getX(), .01);
  }

  @Test
  void aFailedMoveGivesTheFareBack() throws Exception {
    addRoute("15i");
    moveSucceeds = false;
    long before = balance.get();
    carriage.ride(player, "port");
    ticks(10);
    assertEquals(before, balance.get());
    assertEquals(.5, player.getLocation().getX(), .01);
  }

  @Test
  void aRideNeedsFundsAndBypassMakesItFree() throws Exception {
    addRoute("15i");
    balance.set(1);
    assertThrows(IllegalArgumentException.class, () -> carriage.ride(player, "port"));
    player.addAttachment(plugin, Bypass.PERMISSION, true);
    assertTrue(Bypass.toggle(player));
    carriage.ride(player, "port");
    ticks(10);
    assertEquals(1, balance.get());
    assertEquals(100.5, player.getLocation().getX(), .01);
  }

  @Test
  void movingDuringTheWarmupCancelsTheRide() throws Exception {
    plugin.getConfig().set("carriage.rides.warmup-seconds", 3);
    addRoute("15i");
    long before = balance.get();
    carriage.ride(player, "port");
    player.teleport(new Location(world, 5.5, 64, .5));
    ticks(100);
    assertEquals(before, balance.get());
    assertEquals(5.5, player.getLocation().getX(), .01);
  }

  @Test
  void aTicketIsBoughtOnceChargedOnceAndNothingIsChargedWithoutRoom() throws Exception {
    long before = balance.get();
    carriage.buy(player, Carriage.Product.TICKET);
    assertEquals(before - ticketPrice, balance.get());
    assertTrue(carriage.holdsTicket(player));
    // A full inventory refuses before any charge.
    var filler = new ItemStack(Material.STONE, 64);
    for (int i = 0; i < 36; i++) player.getInventory().setItem(i, i < 35 ? filler.clone() : new ItemStack(Material.DIRT, 64));
    long mid = balance.get();
    var e = assertThrows(IllegalArgumentException.class, () -> carriage.buy(player, Carriage.Product.TICKET));
    assertEquals("carriage.no-room", e.getMessage());
    assertEquals(mid, balance.get());
  }

  @Test
  void aMissingTweaksItemRefusesBeforeCharging() {
    long before = balance.get();
    var e = assertThrows(IllegalArgumentException.class, () -> carriage.buy(player, Carriage.Product.TELEPORT_SCROLL));
    assertEquals("carriage.shop-unavailable", e.getMessage());
    assertEquals(before, balance.get());
  }

  @Test
  void bypassMakesPurchasesFreeAndNoFundsRefuses() {
    balance.set(0);
    var e = assertThrows(IllegalArgumentException.class, () -> carriage.buy(player, Carriage.Product.TICKET));
    assertEquals("carriage.no-funds", e.getMessage());
    player.addAttachment(plugin, Bypass.PERMISSION, true);
    assertTrue(Bypass.toggle(player));
    carriage.buy(player, Carriage.Product.TICKET);
    assertEquals(0, balance.get());
  }

  ItemStack findNamed(String name) {
    var top = player.getOpenInventory().getTopInventory();
    for (int i = 0; i < top.getSize(); i++) {
      var item = top.getItem(i);
      if (item != null && GuiRules.name(item).contains(name)) return item;
    }
    return null;
  }

  void clickNamed(String name) {
    var top = player.getOpenInventory().getTopInventory();
    int slot = -1;
    for (int i = 0; i < top.getSize(); i++) {
      var item = top.getItem(i);
      if (item != null && GuiRules.name(item).contains(name)) {
        slot = i;
        break;
      }
    }
    assertTrue(slot >= 0, name);
    server
        .getPluginManager()
        .callEvent(
            new org.bukkit.event.inventory.InventoryClickEvent(
                player.getOpenInventory(),
                org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
                slot,
                org.bukkit.event.inventory.ClickType.LEFT,
                org.bukkit.event.inventory.InventoryAction.PICKUP_ALL));
  }
}
