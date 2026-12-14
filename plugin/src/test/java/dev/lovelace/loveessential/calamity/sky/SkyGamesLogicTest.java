package dev.lovelace.loveessential.calamity.sky;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SkyGamesLogicTest {
  // ---------------------------------------------------------------- InertiaDial

  @Test
  void dialKeepsSlidingAfterAClickAndStopsAtTheEdge() {
    var dial = new InertiaDial(0.5);
    dial.push(0.012);
    double first = dial.position();
    dial.tick(0.9);
    assertTrue(dial.position() > first, "a click moves the pointer");
    double afterOne = dial.position();
    dial.tick(0.9);
    assertTrue(dial.position() > afterOne, "it keeps sliding without another click (ice)");
    for (int i = 0; i < 400; i++) dial.tick(0.9);
    assertTrue(dial.velocity() == 0.0, "friction stops it in the end");
    assertTrue(dial.position() < 1.0, "a single click is not enough to run to the edge");
  }

  @Test
  void dialSpeedIsCappedSoSpammingCannotTeleport() {
    var dial = new InertiaDial(0.5);
    for (int i = 0; i < 100; i++) dial.push(0.05);
    assertEquals(InertiaDial.MAX_SPEED, dial.velocity(), 1e-9);
  }

  @Test
  void dialStopsDeadAtTheEdges() {
    var dial = new InertiaDial(0.99);
    for (int i = 0; i < 20; i++) dial.push(0.05);
    dial.tick(0.9);
    dial.tick(0.9);
    assertEquals(1.0, dial.position(), 1e-9);
    assertEquals(0.0, dial.velocity(), 1e-9);
  }

  // ---------------------------------------------------------------- TimingBar

  @Test
  void markerSweepsToAndFroWithinTheScale() {
    for (long t = 0; t < 200; t++) {
      double m = TimingBar.marker(t, 20);
      assertTrue(m >= 0.0 && m <= 1.0, "marker at tick " + t);
    }
    assertEquals(0.0, TimingBar.marker(0, 20), 1e-9);
    assertEquals(1.0, TimingBar.marker(20, 20), 1e-9);
    assertEquals(0.0, TimingBar.marker(40, 20), 1e-9);
    assertEquals(0.5, TimingBar.marker(10, 20), 1e-9);
    assertEquals(0.5, TimingBar.marker(30, 20), 1e-9);
  }

  @Test
  void roundsGetFasterAndNarrowerButNotImpossible() {
    assertEquals(40, TimingBar.periodFor(0, 40, 4, 16));
    assertEquals(16, TimingBar.periodFor(100, 40, 4, 16));
    assertEquals(0.12, TimingBar.halfWidthFor(0, 0.12, 0.012, 0.06), 1e-9);
    assertEquals(0.06, TimingBar.halfWidthFor(100, 0.12, 0.012, 0.06), 1e-9);
    assertTrue(TimingBar.inside(0.5, 0.55, 0.06));
    assertFalse(TimingBar.inside(0.5, 0.6, 0.06));
  }

  // ---------------------------------------------------------------- SignalMeter

  @Test
  void signalGrowsTowardThePoint() {
    assertEquals(0, SignalMeter.strength(40, 40, 3));
    assertEquals(0, SignalMeter.strength(100, 40, 3));
    assertEquals(100, SignalMeter.strength(3, 40, 3));
    assertEquals(100, SignalMeter.strength(0, 40, 3));
    int previous = -1;
    for (double d = 40; d >= 3; d -= 1) {
      int s = SignalMeter.strength(d, 40, 3);
      assertTrue(s >= previous, "the signal never drops while approaching");
      previous = s;
    }
    assertTrue(SignalMeter.strength(30, 40, 3) < 20, "far away the signal is faint");
  }

  @Test
  void nearestPicksTheClosestCandidate() {
    var list = List.of(new double[] {100, 0}, new double[] {10, 10}, new double[] {-50, 0});
    assertEquals(1, SignalMeter.nearest(0, 0, list));
    assertEquals(-1, SignalMeter.nearest(0, 0, List.of()));
  }

  // ---------------------------------------------------------------- TelescopeCourse

  @Test
  void telescopeNeedsClicksAndCannotBeWonByStandingStill() {
    var course = new TelescopeCourse(TelescopeCourse.Rules.DEFAULT, new Random(1));
    TelescopeCourse.Outcome last = TelescopeCourse.Outcome.RUNNING;
    for (int i = 0; i < 1000 && last == TelescopeCourse.Outcome.RUNNING; i++) last = course.tick();
    assertEquals(TelescopeCourse.Outcome.LOST, last, "without a click the time runs out");
    assertEquals(0, course.round());
  }

  @Test
  void telescopeCanBeWonByASteadyPlayer() {
    var course = new TelescopeCourse(TelescopeCourse.Rules.DEFAULT, new Random(7));
    var seen = new java.util.HashSet<Integer>();
    TelescopeCourse.Outcome outcome = TelescopeCourse.Outcome.RUNNING;
    for (int tick = 0; tick < 100_000 && outcome != TelescopeCourse.Outcome.WON; tick++) {
      seen.add(course.stage());
      // A competent player pushes toward the zone when the pointer is slow or heading the wrong way, and lets it slide otherwise.
      double toward = course.centre() - course.position();
      double distance = Math.abs(toward);
      boolean slow = Math.abs(toward) > 0.02;
      if (slow && distance > 0.12 && tick % 3 == 0) course.push(toward > 0 ? 1 : -1);
      outcome = course.tick();
      if (outcome == TelescopeCourse.Outcome.LOST) fail("a steady player lost on stage " + course.stage() + " round " + course.round());
    }
    assertEquals(TelescopeCourse.Outcome.WON, outcome);
    assertEquals(java.util.Set.of(0, 1, 2), seen, "all three stages were played");
  }

  @Test
  void telescopeRoundsGetHarder() {
    var rules = TelescopeCourse.Rules.DEFAULT;
    var course = new TelescopeCourse(rules, new Random(3));
    double firstWidth = course.halfWidth(), firstFriction = course.friction();
    int firstHold = course.hold();
    // Skip rounds by winning them: park the pointer in the zone and wait.
    for (int r = 0; r < 4; r++) {
      TelescopeCourse.Outcome o = TelescopeCourse.Outcome.RUNNING;
      for (int i = 0; i < 100_000 && o == TelescopeCourse.Outcome.RUNNING; i++) {
        double toward = course.centre() - course.position();
        if (Math.abs(toward) > 0.12 && i % 3 == 0) course.push(toward > 0 ? 1 : -1);
        o = course.tick();
      }
      assertNotEquals(TelescopeCourse.Outcome.LOST, o);
    }
    assertTrue(course.halfWidth() < firstWidth);
    assertTrue(course.friction() > firstFriction);
    assertTrue(course.hold() > firstHold);
    assertTrue(course.halfWidth() >= rules.minHalfWidth());
  }

  @Test
  void telescopeZoneIsNeverAroundTheStart() {
    for (int seed = 0; seed < 200; seed++) {
      var course = new TelescopeCourse(TelescopeCourse.Rules.DEFAULT, new Random(seed));
      assertTrue(Math.abs(course.centre() - 0.5) >= 0.2 - 1e-9, "seed " + seed);
      assertTrue(Math.abs(course.centre() - 0.5) > course.halfWidth(), "the start is outside the zone, seed " + seed);
    }
  }

  // ---------------------------------------------------------------- StarCourse

  @Test
  void starWindowShrinksAndAMissLoses() {
    var course = new StarCourse(StarCourse.Rules.DEFAULT, 7, new Random(5));
    assertEquals(30, course.window());
    int star = waitForStar(course);
    assertEquals(StarCourse.Outcome.HIT, course.click(star));
    assertEquals(24, course.window());
    star = waitForStar(course);
    assertEquals(StarCourse.Outcome.HIT, course.click(star));
    assertEquals(18, course.window());
    star = waitForStar(course);
    assertEquals(StarCourse.Outcome.WON, course.click(star));
  }

  @Test
  void wrongSlotOrLateClickLoses() {
    var course = new StarCourse(StarCourse.Rules.DEFAULT, 7, new Random(5));
    int star = waitForStar(course);
    assertEquals(StarCourse.Outcome.LOST, course.click((star + 1) % 7));
    var late = new StarCourse(StarCourse.Rules.DEFAULT, 7, new Random(5));
    waitForStar(late);
    StarCourse.Outcome o = StarCourse.Outcome.WAITING;
    for (int i = 0; i < 200 && o != StarCourse.Outcome.LOST; i++) o = late.tick();
    assertEquals(StarCourse.Outcome.LOST, o);
    assertEquals(StarCourse.Outcome.LOST, new StarCourse(StarCourse.Rules.DEFAULT, 7, new Random(1)).click(3), "a click before any star");
  }

  @Test
  void starNeverShinesTwiceInTheSameSlot() {
    var course = new StarCourse(new StarCourse.Rules(50, 30, 0, 30, 1, 1), 7, new Random(9));
    int previous = -1;
    for (int i = 0; i < 49; i++) {
      int star = waitForStar(course);
      assertNotEquals(previous, star);
      previous = star;
      course.click(star);
    }
  }

  private static int waitForStar(StarCourse course) {
    for (int i = 0; i < 1000; i++) if (course.tick() == StarCourse.Outcome.STAR) return course.star();
    return fail("no star appeared");
  }

  // ---------------------------------------------------------------- DeviceCourse

  @Test
  void deviceNeedsTheRightKeyInsideTheZone() {
    var course = new DeviceCourse(DeviceCourse.Rules.DEFAULT, new Random(2));
    assertEquals(DeviceCourse.Key.JUMP, course.key());
    // Wrong key at the right moment is still a miss.
    seek(course);
    assertEquals(DeviceCourse.Outcome.MISS, course.press(DeviceCourse.Key.SNEAK));
    assertEquals(1, course.missed());
    // Right key in the zone is a hit and the next round asks for the other key.
    seek(course);
    assertEquals(DeviceCourse.Outcome.HIT, course.press(DeviceCourse.Key.JUMP));
    assertEquals(DeviceCourse.Key.SNEAK, course.key());
  }

  @Test
  void deviceLosesOnTheSecondMissAndWinsAfterAllRounds() {
    var course = new DeviceCourse(DeviceCourse.Rules.DEFAULT, new Random(4));
    seek(course);
    // Press far from the zone: wait until the marker is outside.
    while (Math.abs(course.marker() - course.centre()) <= course.halfWidth()) course.tick();
    assertEquals(DeviceCourse.Outcome.MISS, course.press(course.key()));
    while (Math.abs(course.marker() - course.centre()) <= course.halfWidth()) course.tick();
    assertEquals(DeviceCourse.Outcome.LOST, course.press(course.key()));

    var good = new DeviceCourse(DeviceCourse.Rules.DEFAULT, new Random(4));
    DeviceCourse.Outcome o = DeviceCourse.Outcome.RUNNING;
    for (int round = 0; round < good.rounds(); round++) {
      seek(good);
      o = good.press(good.key());
    }
    assertEquals(DeviceCourse.Outcome.WON, o);
  }

  /** Ticks until the marker is inside the zone (it always gets there: the sweep covers the whole scale). */
  private static void seek(DeviceCourse course) {
    for (int i = 0; i < 1000; i++) {
      if (Math.abs(course.marker() - course.centre()) <= course.halfWidth()) return;
      course.tick();
    }
    fail("the marker never reached the zone");
  }

  // ---------------------------------------------------------------- PointHunt

  @Test
  void pointNeedsSignalAndSneakingForTheWholeHold() {
    var hunt = new PointHunt(PointHunt.Rules.DEFAULT);
    for (int i = 0; i < 200; i++) assertEquals(PointHunt.Outcome.SEARCHING, hunt.tick(50, true), "weak signal never counts");
    for (int i = 0; i < 200; i++) assertEquals(PointHunt.Outcome.SEARCHING, hunt.tick(100, false), "standing does not count");
    assertEquals(0, hunt.reached());
    PointHunt.Outcome o = PointHunt.Outcome.SEARCHING;
    for (int i = 0; i < 40; i++) o = hunt.tick(100, true);
    assertEquals(PointHunt.Outcome.POINT, o);
    assertEquals(1, hunt.reached());
  }

  @Test
  void aWobbleIsForgivenButLongInterruptionsAreNot() {
    var hunt = new PointHunt(PointHunt.Rules.DEFAULT);
    for (int i = 0; i < 30; i++) hunt.tick(100, true);
    hunt.tick(100, false);
    assertEquals(28, hunt.held(), "one tick of standing up only drains a little");
    for (int i = 0; i < 20; i++) hunt.tick(100, false);
    assertEquals(0, hunt.held());
  }

  @Test
  void threePointsWinTheHunt() {
    var hunt = new PointHunt(PointHunt.Rules.DEFAULT);
    PointHunt.Outcome o = PointHunt.Outcome.SEARCHING;
    for (int i = 0; i < 3 * 40; i++) o = hunt.tick(100, true);
    assertEquals(PointHunt.Outcome.WON, o);
    assertEquals(3, hunt.reached());
  }
}
