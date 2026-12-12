package dev.lovelace.loveessential.carriage;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.lovecore.api.economy.MoneyParser;
import java.util.List;
import org.junit.jupiter.api.Test;

class CarriageRulesTest {
  @Test
  void idsAreShortLowercaseKeys() {
    assertTrue(CarriageRules.validId("spawn"));
    assertTrue(CarriageRules.validId("a-b_c9"));
    assertFalse(CarriageRules.validId(""));
    assertFalse(CarriageRules.validId("Spawn"));
    assertFalse(CarriageRules.validId("-x"));
    assertFalse(CarriageRules.validId("x".repeat(33)));
    assertFalse(CarriageRules.validId(null));
  }

  @Test
  void namesAreCleanedAndBracketsRefused() {
    assertEquals("Старый порт", CarriageRules.cleanName(new String[] {"Старый", "", "порт"}));
    assertThrows(IllegalArgumentException.class, () -> CarriageRules.cleanName(new String[] {"<red>x"}));
    assertThrows(IllegalArgumentException.class, () -> CarriageRules.cleanName(new String[] {""}));
    assertThrows(IllegalArgumentException.class, () -> CarriageRules.cleanName(new String[] {"x".repeat(41)}));
  }

  @Test
  void pricesAreParsedLikeOtherLoveConfigsAndBadOnesAreOneKey() {
    var coins = MoneyParser.STANDARD;
    assertEquals(MoneyParser.parse("15i", coins), CarriageRules.parsePrice("15i", coins));
    assertEquals(250, CarriageRules.parsePrice("250", coins));
    assertEquals(0, CarriageRules.parsePrice("0", coins));
    for (String bad : List.of("abc", "-5", "99999999999999999999", "", "1.5.5")) {
      var e = assertThrows(IllegalArgumentException.class, () -> CarriageRules.parsePrice(bad, coins), bad);
      assertEquals("carriage.bad-price", e.getMessage());
    }
  }

  @Test
  void bypassMakesTheFareZeroAndLiftsTheCooldownOnly() {
    assertEquals(0, CarriageRules.fare(true, 500));
    assertEquals(500, CarriageRules.fare(false, 500));
    assertEquals(0, CarriageRules.fare(false, -3));
    assertTrue(CarriageRules.cooling(false, 100, 200));
    assertFalse(CarriageRules.cooling(true, 100, 200));
    assertFalse(CarriageRules.cooling(false, 200, 200));
  }

  @Test
  void anAmountSplitsIntoCoinsLargestFirstAndAddsUp() {
    var coins = MoneyParser.STANDARD;
    long amount = MoneyParser.parse("1g 50c", coins) + MoneyParser.parse("3i", coins);
    var parts = CarriageRules.split(amount, coins);
    assertFalse(parts.isEmpty());
    long total = 0;
    long previous = Long.MAX_VALUE;
    for (var part : parts) {
      long value =
          coins.stream().filter(c -> c.itemId().endsWith(part.coin())).findFirst().orElseThrow().value();
      assertTrue(value < previous);
      previous = value;
      total += value * part.count();
    }
    assertEquals(amount, total);
    assertTrue(CarriageRules.split(0, coins).isEmpty());
  }

  @org.junit.jupiter.api.Test
  void playstyleDiscountLowersTheFareButNeverBelowTen() {
    var pct = java.util.List.of(30, 20, 10, 0, 0, 0, 0);
    org.junit.jupiter.api.Assertions.assertEquals(70, CarriageRules.discounted(100, 0, pct));
    org.junit.jupiter.api.Assertions.assertEquals(80, CarriageRules.discounted(100, 1, pct));
    org.junit.jupiter.api.Assertions.assertEquals(100, CarriageRules.discounted(100, 3, pct));
    org.junit.jupiter.api.Assertions.assertEquals(100, CarriageRules.discounted(100, 6, pct));
    org.junit.jupiter.api.Assertions.assertEquals(100, CarriageRules.discounted(100, 9, pct), "unknown step: no discount");
    org.junit.jupiter.api.Assertions.assertEquals(100, CarriageRules.discounted(100, 0, java.util.List.of()), "empty list: no discount");
    org.junit.jupiter.api.Assertions.assertEquals(10, CarriageRules.discounted(100, 0, java.util.List.of(500)), "a typo cannot make a ride free");
    org.junit.jupiter.api.Assertions.assertEquals(100, CarriageRules.discounted(100, 0, java.util.List.of(-40)));
    org.junit.jupiter.api.Assertions.assertEquals(0, CarriageRules.discounted(0, 0, pct));
  }
}
