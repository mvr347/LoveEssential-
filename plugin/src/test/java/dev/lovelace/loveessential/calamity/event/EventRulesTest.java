package dev.lovelace.loveessential.calamity.event;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.loveessential.calamity.event.EventRules.*;
import java.util.Random;
import org.junit.jupiter.api.Test;

class EventRulesTest {
  @Test
  void hardLimitsClampBadConfig() {
    assertEquals(20, EventRules.checkTicks(1));
    assertEquals(40, EventRules.checkTicks(500));
    assertEquals(50, EventRules.fxRadius(500));
    assertEquals(35, EventRules.fxRadius(1));
    assertEquals(2, EventRules.maxActive(9));
    assertEquals(1, EventRules.maxActive(0));
    assertEquals(10, EventRules.craterRadius(50));
    assertEquals(3, EventRules.craterRadius(0));
    assertEquals(4, EventRules.degradeRadius(9));
    assertEquals(32, EventRules.mobCap(100));
    assertEquals(6, EventRules.mobCap(1));
  }

  @Test
  void loudNeedsCrowd() {
    assertFalse(EventRules.loudAllowed(4, 5));
    assertTrue(EventRules.loudAllowed(5, 5));
    assertEquals(0, EventRules.loudRateScale(4, 5));
    assertEquals(1, EventRules.loudRateScale(5, 5));
    assertEquals(2, EventRules.loudRateScale(100, 5), 1e-9);
  }

  @Test
  void chanceIsPerHourRateIndependentOfCheckLength() {
    double minute = EventRules.chancePerCheck(0.3, 60_000);
    // 60 checks of a minute equal one hour: survival probability is the same for any split.
    double hour = EventRules.chancePerCheck(0.3, 3_600_000);
    assertEquals(1 - hour, Math.pow(1 - minute, 60), 1e-9);
    assertEquals(0, EventRules.chancePerCheck(0, 60_000));
    assertEquals(0, EventRules.chancePerCheck(1, 0));
  }

  @Test
  void activeLimitsHoldAndChainsRespectThem() {
    assertTrue(EventRules.canStart(1, 2));
    assertFalse(EventRules.canStart(2, 2));
    assertFalse(EventRules.canStart(2, 99));
    assertTrue(EventRules.canStart(0, 0));
    assertFalse(EventRules.canStart(1, 0));
    assertFalse(EventRules.chain(1.0, 2, 2, new Random(1)));
    assertTrue(EventRules.chain(1.0, 1, 2, new Random(1)));
    assertFalse(EventRules.chain(0.0, 0, 2, new Random(1)));
  }

  @Test
  void scrapChanceGrowsWithParticipantsAndIsCapped() {
    double one = EventRules.scrapChance(0.15, 0.06, 0.5, 1, 1);
    double four = EventRules.scrapChance(0.15, 0.06, 0.5, 4, 1);
    assertEquals(0.15, one, 1e-9);
    assertEquals(0.33, four, 1e-9);
    assertEquals(0.5, EventRules.scrapChance(0.15, 0.06, 0.5, 50, 1), 1e-9);
    assertEquals(0.5 * 1.6, EventRules.scrapChance(0.15, 0.06, 0.5, 50, 1.6), 1e-9);
    assertEquals(1, EventRules.scrapChance(0.9, 0.5, 1, 9, 5));
    assertEquals(0.15, EventRules.scrapChance(0.15, 0.06, 0.5, 0, 1), 1e-9);
  }

  @Test
  void quietPaysMoreAndLateRiftPaysMore() {
    assertEquals(1.6, EventRules.flavourLoot(Flavour.QUIET, 1.6));
    assertEquals(1, EventRules.flavourLoot(Flavour.LOUD, 1.6));
    assertEquals(1, EventRules.flavourLoot(Flavour.QUIET, 0.2));
    assertEquals(1, EventRules.riftLateLoot(100, 900, 1.0));
    assertEquals(2, EventRules.riftLateLoot(700, 900, 1.0));
  }

  @Test
  void wavesStayInRange() {
    assertEquals(3, EventRules.waveSize(3, 6, 0, false));
    assertEquals(6, EventRules.waveSize(3, 6, 1, false));
    assertEquals(6, EventRules.waveSize(3, 6, 0, true));
    assertEquals(20, EventRules.waveSize(1, 99, 1, false));
    assertEquals(3, EventRules.waveSize(0, 99, -5, false));
  }

  @Test
  void raidersAre8To12AndTopUpHonoursAtOnceCap() {
    assertEquals(8, EventRules.raiders(8, 12, 0, 8, 8));
    assertEquals(12, EventRules.raiders(8, 12, 40, 8, 8));
    assertEquals(24, EventRules.raiders(1, 99, 40, 8, 8));
    assertTrue(EventRules.raiders(8, 12, 0, 1, 8) >= 4);
    assertTrue(EventRules.raiders(8, 12, 0, 1, 8) < 8);
    assertEquals(3, EventRules.topUp(5, 8, 10));
    assertEquals(0, EventRules.topUp(8, 8, 10));
    assertEquals(2, EventRules.topUp(0, 8, 2));
    assertEquals(0, EventRules.topUp(0, 8, -3));
    assertEquals(32, EventRules.topUp(0, 100, 99));
  }

  @Test
  void meteorLifecycle() {
    long warn = 1000, fall = 400, life = 100_000;
    assertEquals(MeteorStage.INCOMING, EventRules.meteorStage(0, warn, fall, life, -1, -1));
    assertEquals(MeteorStage.FALLING, EventRules.meteorStage(1100, warn, fall, life, -1, -1));
    assertEquals(MeteorStage.HOT, EventRules.meteorStage(2000, warn, fall, life, -1, -1));
    assertEquals(MeteorStage.HOT, EventRules.meteorStage(5000, warn, fall, life, 6000, -1));
    assertEquals(MeteorStage.COOLED, EventRules.meteorStage(6000, warn, fall, life, 6000, -1));
    assertEquals(MeteorStage.ENDING, EventRules.meteorStage(9000, warn, fall, life, 6000, 9000));
    assertEquals(MeteorStage.ENDING, EventRules.meteorStage(life, warn, fall, life, -1, -1));
    // Quiet: no warning, no fall.
    assertEquals(MeteorStage.HOT, EventRules.meteorStage(0, 0, 0, life, -1, -1));
  }

  @Test
  void riftLifecycle() {
    long warn = 1000, life = 10_000, closing = 500, linger = 2000;
    assertEquals(RiftStage.INCOMING, EventRules.riftStage(500, warn, life, closing, -1, linger));
    assertEquals(RiftStage.OPEN, EventRules.riftStage(1000, warn, life, closing, -1, linger));
    assertEquals(RiftStage.CLOSING, EventRules.riftStage(warn + life, warn, life, closing, -1, linger));
    assertEquals(RiftStage.ENDING, EventRules.riftStage(warn + life + closing, warn, life, closing, -1, linger));
    assertEquals(RiftStage.SEALED, EventRules.riftStage(5000, warn, life, closing, 4000, linger));
    assertEquals(RiftStage.ENDING, EventRules.riftStage(6000, warn, life, closing, 4000, linger));
    // Sealing during the closing wave still ends the rift on the seal timer.
    assertEquals(RiftStage.SEALED, EventRules.riftStage(warn + life + 100, warn, life, closing, warn + life, linger));
  }

  @Test
  void progressMeterFillsMeltsAndNeedsTime() {
    var meter = new ProgressMeter(EventRules.coolMillis(12));
    meter.advance(11_000, true);
    assertFalse(meter.done());
    meter.advance(4000, false);
    assertEquals(9000, meter.progress());
    meter.advance(3000, true);
    assertTrue(meter.done());
    assertEquals(1.0, meter.fraction(), 1e-9);
    assertEquals(8_000, EventRules.coolMillis(1));
    assertEquals(30_000, EventRules.coolMillis(99));
  }

  @Test
  void oneSplashNeverCoolsAMeteorite() {
    // A body of about 500 blocks: a single block of water touches a handful, which is not enough at any sane fraction.
    assertFalse(EventRules.wetEnough(1, 500, 0.15));
    assertFalse(EventRules.wetEnough(30, 500, 0.15));
    assertTrue(EventRules.wetEnough(75, 500, 0.15));
    assertFalse(EventRules.wetEnough(10, 0, 0.15), "no body, nothing to cool");
    assertTrue(EventRules.wetEnough(3, 20, 0.0), "the fraction is clamped from below, never zero");
    assertFalse(EventRules.wetEnough(2, 20, 0.0), "and at least three blocks must be wet");
  }

  @Test
  void coreStrikesNeedTheCooldown() {
    int hits = EventRules.coreHit(0, 1000, -100_000, 500);
    assertEquals(1, hits);
    assertEquals(1, EventRules.coreHit(hits, 1200, 1000, 500), "an instant-break tool cannot empty the core");
    assertEquals(2, EventRules.coreHit(hits, 1500, 1000, 500));
    assertEquals(3, EventRules.coreHits(1));
    assertEquals(16, EventRules.coreHits(99));
    assertEquals(1, EventRules.guards(0));
    assertEquals(4, EventRules.guards(9));
  }

  @Test
  void riftDepthIsUnevenAndBounded() {
    var seen = new java.util.HashSet<Integer>();
    for (int seed = 0; seed < 20; seed++)
      for (int i = -12; i <= 12; i++)
        for (int k = -2; k <= 2; k++) {
          int d = EventRules.riftDepth(seed, 1 - Math.abs(i) / 13.0, i, k);
          assertTrue(d >= EventRules.RIFT_DEPTH_MIN && d <= EventRules.RIFT_DEPTH_MAX, "depth " + d);
          seen.add(d);
        }
    assertTrue(seen.size() >= 6, "a rift floor has many different depths, not one slope: " + seen);
    assertEquals(EventRules.riftDepth(5, 0.5, 3, 1), EventRules.riftDepth(5, 0.5, 3, 1), "same seed, same column");
    var same = new java.util.HashSet<Integer>();
    for (int i = -12; i <= 12; i++) same.add(EventRules.riftDepth(9, 1.0, i, 0));
    assertTrue(same.size() > 2, "even along one level line the depth changes");
  }

  @Test
  void scorchFadesWithDistanceAndOnlyTouchesNaturalGround() {
    assertEquals(1.0, EventRules.scorchChance(1, 6), 1e-9);
    assertTrue(EventRules.scorchChance(5, 6) < EventRules.scorchChance(2, 6));
    assertEquals(0, EventRules.scorchChance(7, 6));
    assertEquals(0, EventRules.scorchChance(1, 0));
    assertTrue(EventRules.scorchable("GRASS_BLOCK"));
    assertTrue(EventRules.scorchable("STONE"));
    assertFalse(EventRules.scorchable("DIAMOND_ORE"));
    assertFalse(EventRules.scorchable("OAK_PLANKS"));
    assertFalse(EventRules.scorchable("WATER"));
  }

  @Test
  void raiderMixFollowsWeights() {
    var weights = new java.util.LinkedHashMap<String, Integer>();
    weights.put("pillager", 50);
    weights.put("ravager", 50);
    weights.put("illusioner", 0);
    var counts = new java.util.HashMap<String, Integer>();
    var random = new Random(3);
    for (int i = 0; i < 1000; i++) counts.merge(EventRules.pickWeighted(weights, random), 1, Integer::sum);
    assertNull(counts.get("illusioner"), "a zero weight never wins");
    assertTrue(counts.get("pillager") > 400 && counts.get("ravager") > 400);
    assertNull(EventRules.pickWeighted(java.util.Map.of("pillager", 0), random));
  }

  @Test
  void announceDelayIsOneToTwoMinutes() {
    var r = new Random(7);
    for (int i = 0; i < 200; i++) {
      long d = EventRules.announceDelayMillis(0, 9999, r);
      assertTrue(d >= 60_000 && d <= 120_000);
    }
  }

  @Test
  void observationExpires() {
    long now = 10_000_000_000L;
    assertTrue(EventRules.observationValid(now - 3_600_000, now, 6));
    assertFalse(EventRules.observationValid(now - 7 * 3_600_000L, now, 6));
    assertFalse(EventRules.observationValid(0, now, 6));
    assertFalse(EventRules.observationValid(now + 1, now, 6));
  }

  @Test
  void hintsAreCoarseNotExact() {
    for (int c = -1000; c < 1000; c += 37) {
      int a = EventRules.approximate(c, 100, 49);
      assertTrue(Math.abs(a - c) <= 100, "hint must stay near the truth");
      assertEquals(0, a % 100);
    }
    assertEquals(0, EventRules.approximate(10, 100, 0));
  }


  @Test
  void waveDelayInBounds() {
    var r = new Random(3);
    for (int i = 0; i < 100; i++) {
      long d = EventRules.waveDelayMillis(20, 30, r);
      assertTrue(d >= 20_000 && d <= 30_000);
    }
  }

  @Test
  void ritualRefusalsComeInOrderAndCostNothing() {
    long cd = 180 * 60_000L;
    long noon = 6000, night = 18000;
    assertEquals("ritual-no-altar", EventRules.ritualProblem(false, 1_000_000, 0, cd, 5, 2, true, night, true));
    assertEquals("ritual-cooldown", EventRules.ritualProblem(true, 1_000_000, 900_000, cd, 5, 2, true, night, true));
    assertEquals("ritual-limit", EventRules.ritualProblem(true, 1_000_000, 0, cd, 5, 2, true, night, false));
    assertEquals("ritual-helpers", EventRules.ritualProblem(true, 1_000_000, 0, cd, 1, 2, true, night, true));
    assertEquals("ritual-night", EventRules.ritualProblem(true, 1_000_000, 0, cd, 5, 2, true, noon, true));
    assertEquals("ritual-day", EventRules.ritualProblem(true, 1_000_000, 0, cd, 5, 2, false, night, true));
    assertNull(EventRules.ritualProblem(true, 1_000_000, 0, cd, 2, 2, true, night, true));
    assertNull(EventRules.ritualProblem(true, 1_000_000_000L, 1, cd, 2, 2, false, noon, true));
  }

  @Test
  void nightWindow() {
    assertFalse(EventRules.isNight(0));
    assertFalse(EventRules.isNight(12_999));
    assertTrue(EventRules.isNight(13_000));
    assertTrue(EventRules.isNight(22_999));
    assertFalse(EventRules.isNight(23_000));
    assertTrue(EventRules.isNight(24_000L * 5 + 15_000)); // later days, too
  }

  @Test
  void megaMeteorBreaksInGrowingWedges() {
    // The caller passes the CURRENT body size every phase, so the body shrinks and never empties.
    int body = 2000, phases = 5;
    for (int phase = 1; phase <= phases; phase++) body -= EventRules.phaseBlocks(body, phase, phases);
    assertTrue(body > 0, "something of the meteorite always remains: the core stays");
    assertTrue(EventRules.phaseBlocks(2000, phases, phases) > EventRules.phaseBlocks(2000, 1, phases), "the last phase splits it");
    assertEquals(0, EventRules.phaseBlocks(0, 1, phases));
    assertEquals(1, EventRules.phaseBlocks(3, 1, 5));
  }

  @Test
  void megaLimitsAreClamped() {
    assertEquals(EventRules.WARDENS_MIN, EventRules.wardens(-3));
    assertEquals(EventRules.WARDENS_MAX, EventRules.wardens(99));
    assertEquals(EventRules.MEGA_BODY_MIN, EventRules.megaBody(1));
    assertEquals(EventRules.MEGA_BODY_MAX, EventRules.megaBody(99));
  }

  @Test void growthStripTapersFromTheRootToTheTip() {
    var random = new java.util.Random(7);
    for (int trial = 0; trial < 200; trial++) {
      for (int step = 1; step <= 12; step++) {
        int half = EventRules.growthHalfWidth(step, 12, 3, random);
        assertTrue(half >= 1 && half <= 3, "half width stays within 1.." + 3);
      }
      assertTrue(EventRules.growthHalfWidth(12, 12, 3, random) <= 2, "the tip is narrow");
    }
    assertEquals(1, EventRules.growthHalfWidth(5, 5, 1, random), "a base of one never widens");
  }

  @Test void riftsMayBeLongerThanBefore() {
    assertTrue(EventRules.RIFT_LENGTH_MAX >= 34);
    assertTrue(EventRules.MEGA_LENGTH_MAX >= 72);
  }

  @Test void onlyTheExposedShellCountsForCooling() {
    for (int radius : new int[] {5, 10}) {
      // A ball whose centre is 45% of its radius below the ground: the buried half has nothing open beside it.
      int centreY = -(int) Math.round(radius * 0.45);
      var body = new java.util.ArrayList<int[]>();
      var inside = new java.util.HashSet<Long>();
      for (int x = -radius; x <= radius; x++)
        for (int y = -radius; y <= radius; y++)
          for (int z = -radius; z <= radius; z++)
            if (Math.sqrt(x * x + y * y + z * z) <= radius + 0.2) {
              body.add(new int[] {x, centreY + y, z});
              inside.add(EventRules.blockKey(x, centreY + y, z));
            }
      var shell = EventRules.shell(body, inside, at -> at[1] >= 0);
      assertTrue(shell.size() > 0 && shell.size() < body.size() / 3, "the shell is a small part of the ball");
      assertTrue(shell.stream().allMatch(b -> b[1] >= -1), "nothing deep in the ground is in the shell");
      // The old rule (15% of the whole body) could not be met by the big ball even with its whole shell wet.
      if (radius == 10) assertFalse(EventRules.wetEnough(shell.size(), body.size() + 1, 0.15));
      assertTrue(EventRules.wetEnough((int) Math.ceil(shell.size() * 0.31), shell.size() + 1, 0.3), "30% of the shell cools it");
    }
  }

  @org.junit.jupiter.api.Test
  void theMeteoriteCoreGlowsInPulses() {
    assertTrue(EventRules.corePulse(0));
    assertTrue(EventRules.corePulse(1999));
    assertFalse(EventRules.corePulse(2000));
    assertFalse(EventRules.corePulse(4999));
    assertTrue(EventRules.corePulse(5000), "the next pulse starts");
    assertEquals(2000, java.util.stream.LongStream.range(0, 5000).filter(EventRules::corePulse).count());
  }
}
