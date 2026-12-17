package dev.lovelace.loveessential.module;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SleepRuleTest {

  @Test
  void ownedRuleIsBackedUpAsIs() {
    assertEquals(50, Gameplay.backupValue(50));
    assertEquals(100, Gameplay.backupValue(100));
    assertEquals(0, Gameplay.backupValue(0));
  }

  @Test
  void ruleLeftAtOffByACrashGoesBackToVanillaDefault() {
    assertEquals(Gameplay.VANILLA_SLEEP_PERCENT, Gameplay.backupValue(Gameplay.VANILLA_SKIP_OFF));
  }

  @Test
  void offValueCannotBeReachedByPlayers() {
    // 100 percent of the sleepers is the most a world can ever have.
    assertEquals(101, Gameplay.VANILLA_SKIP_OFF);
  }
}
