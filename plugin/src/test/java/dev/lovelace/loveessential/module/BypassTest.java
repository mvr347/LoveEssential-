package dev.lovelace.loveessential.module;

import static org.junit.jupiter.api.Assertions.*;

import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.*;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

class BypassTest {
  ServerMock server;

  @BeforeEach
  void start() {
    server = MockBukkit.mock();
    Bypass.clear();
  }

  @AfterEach
  void end() {
    Bypass.clear();
    MockBukkit.unmock();
  }

  @Test
  void switchNeedsThePermissionAndIsOffByDefault() {
    var p = server.addPlayer();
    p.addAttachment(MockBukkit.createMockPlugin("Holder"), Bypass.PERMISSION, false);
    assertFalse(Bypass.active(p));
    assertThrows(IllegalArgumentException.class, () -> Bypass.toggle(p));
    assertFalse(Bypass.active(p));
  }

  @Test
  void toggleFlipsAndThePermissionIsCheckedOnEveryQuestion() {
    var holder = MockBukkit.createMockPlugin("Holder");
    var p = server.addPlayer();
    var grant = p.addAttachment(holder, Bypass.PERMISSION, true);
    assertTrue(Bypass.toggle(p));
    assertTrue(Bypass.active(p));
    // Losing the permission switches the bypass off at once, without waiting for another toggle.
    grant.setPermission(Bypass.PERMISSION, false);
    assertFalse(Bypass.active(p));
    grant.setPermission(Bypass.PERMISSION, true);
    assertFalse(Bypass.toggle(p));
    assertFalse(Bypass.active(p));
  }

  @Test
  void leavingTheServerEndsTheBypass() {
    var holder = MockBukkit.createMockPlugin("Holder");
    var p = server.addPlayer();
    p.addAttachment(holder, Bypass.PERMISSION, true);
    Bypass.toggle(p);
    new Bypass().quit(new PlayerQuitEvent(p, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
    assertFalse(Bypass.active(p));
  }

  @Test
  void aSavedRecordsActorBypassesOnlyWhenItIsAnOnlineSwitchedOnPlayer() {
    var holder = MockBukkit.createMockPlugin("Holder");
    var p = server.addPlayer();
    p.addAttachment(holder, Bypass.PERMISSION, true);
    String actor = p.getUniqueId().toString();
    assertFalse(Bypass.activeActor(actor));
    Bypass.toggle(p);
    assertTrue(Bypass.activeActor(actor));
    // Labels of non-players, nothing at all and unknown UUIDs never bypass.
    assertFalse(Bypass.activeActor("provider"));
    assertFalse(Bypass.activeActor(null));
    assertFalse(Bypass.activeActor(java.util.UUID.randomUUID().toString()));
  }
}
