package dev.lovelace.loveessential.calamity.event;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MeteorCompassTest {
  @Test
  void sidesFollowMinecraftAxes() {
    assertEquals("север", MeteorCompass.side(0, -100));
    assertEquals("восток", MeteorCompass.side(100, 0));
    assertEquals("юг", MeteorCompass.side(0, 100));
    assertEquals("запад", MeteorCompass.side(-100, 0));
    assertEquals("северо-восток", MeteorCompass.side(100, -100));
    assertEquals("юго-запад", MeteorCompass.side(-100, 100));
    assertEquals("северо-запад", MeteorCompass.side(-100, -100));
  }

  @Test
  void distanceIsRoundedAndNeverZero() {
    assertEquals(250, MeteorCompass.roundedDistance(247, 50));
    assertEquals(50, MeteorCompass.roundedDistance(3, 50));
    assertEquals(10, MeteorCompass.roundedDistance(0, 0));
  }

  @Test
  void barShowsTheCharge() {
    assertEquals("▰▰▰▱▱", MeteorCompass.bar(3, 5));
    assertEquals("▱▱▱", MeteorCompass.bar(-2, 3));
    assertEquals("▰▰", MeteorCompass.bar(9, 2));
  }

  @Test
  void scrapChargesUpToTheMaximum() {
    assertEquals(3, MeteorCompass.added(2, 10, 1, 5));
    assertEquals(0, MeteorCompass.added(5, 10, 1, 5));
    assertEquals(2, MeteorCompass.added(0, 1, 2, 5));
    // Two charges per scrap and one room left: the scrap is spent for one charge.
    assertEquals(1, MeteorCompass.added(4, 3, 2, 5));
    assertEquals(1, MeteorCompass.scrapFor(1, 2));
    assertEquals(2, MeteorCompass.scrapFor(3, 2));
    assertEquals(0, MeteorCompass.scrapFor(0, 2));
  }
}
