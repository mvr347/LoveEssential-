package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import dev.lovelace.loveessential.api.*;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RouteTrajectoriesTest {
  private static Route.Point point(double x) {
    return new Route.Point(new Position(java.util.UUID.nameUUIDFromBytes(new byte[] {1}), x, 64, 0, 0, 0), 20, 1, .5, Condition.always(), List.of());
  }

  private static Route three() {
    return new Route(Route.Mode.LOOP, List.of(point(1)),
        List.of(new Route.Trajectory("market", Route.Mode.PING_PONG, List.of(point(2), point(3))),
            new Route.Trajectory("night", Route.Mode.HOP, List.of(point(4)))),
        "sequential");
  }

  @Test
  void sequentialVisitsEveryTrajectoryInOrder() {
    var r = three();
    var rnd = new Random(1);
    assertEquals(1, r.next(0, rnd));
    assertEquals(2, r.next(1, rnd));
    assertEquals(0, r.next(2, rnd));
  }

  @Test
  void randomNeverRepeatsTheSameOneAndReachesAll() {
    var r = three().withPick("random");
    var rnd = new Random(7);
    var seen = new java.util.HashSet<Integer>();
    for (int i = 0; i < 200; i++) {
      int next = r.next(1, rnd);
      assertNotEquals(1, next);
      seen.add(next);
    }
    assertEquals(java.util.Set.of(0, 2), seen);
  }

  @Test
  void singleTrajectoryAlwaysStays() {
    assertEquals(0, new Route(Route.Mode.LOOP, List.of(point(1))).next(0, new Random()));
  }

  @Test
  void lookupAndReplaceKeepTheRest() {
    var r = three();
    assertEquals(0, r.indexOf("MAIN"));
    assertEquals(2, r.indexOf("night"));
    assertEquals(-1, r.indexOf("ghost"));
    var changed = r.replace(1, Route.Mode.ONCE, List.of(point(9)));
    assertEquals(Route.Mode.ONCE, changed.modeOf(1));
    assertEquals(1, changed.pointsOf(1).size());
    assertEquals(r.points(), changed.points());
    assertEquals(r.more().get(1), changed.more().get(1));
    assertEquals("sequential", changed.pick());
    // The main trajectory edit must not lose the extra ones (the bug the withMain helper exists for).
    assertEquals(2, r.withMain(Route.Mode.ONCE, List.of()).more().size());
  }

  @Test
  void documentWrittenBeforeTrajectoriesStillReads() {
    // Write a document the way the old code did: without "more", "pick" and the point's "pose".
    var tree = new Gson().toJsonTree(new Route(Route.Mode.PING_PONG, List.of(point(1)))).getAsJsonObject();
    tree.remove("more");
    tree.remove("pick");
    tree.getAsJsonArray("points").forEach(e -> e.getAsJsonObject().remove("pose"));
    var json = tree.toString();
    var route = new Gson().fromJson(json, Route.class);
    assertEquals(Route.Mode.PING_PONG, route.mode());
    assertEquals(1, route.trajectories());
    assertEquals("sequential", route.pick());
    assertEquals("", route.points().getFirst().pose());
  }

  @Test
  void windowsAreReadWholeOrRejected() {
    assertTrue(NpcWindows.valid(""));
    assertTrue(NpcWindows.valid("6-12,18-22"));
    assertTrue(NpcWindows.valid("20-4")); // wraps midnight
    assertFalse(NpcWindows.valid("6-6"));
    assertFalse(NpcWindows.valid("6-12,x"));
    assertFalse(NpcWindows.valid("6-25"));
    assertFalse(NpcWindows.valid("1-2,3-4,5-6,7-8,9-10,11-12,13-14"));
  }

  @Test
  void windowsGateByGameClock() {
    var w = NpcWindows.parse("6-12,18-22"); // tick 0 is 06:00
    assertTrue(NpcWindows.active(w, 0));
    assertTrue(NpcWindows.active(w, 5_999));
    assertFalse(NpcWindows.active(w, 6_000)); // 12:00 is out
    assertFalse(NpcWindows.active(w, 11_999));
    assertTrue(NpcWindows.active(w, 12_000)); // 18:00
    assertFalse(NpcWindows.active(w, 16_000)); // 22:00
    assertTrue(NpcWindows.active(java.util.List.of(), 9_999), "no windows means no limit");
    var night = NpcWindows.parse("20-4");
    assertTrue(NpcWindows.active(night, 14_500)); // 20:30
    assertTrue(NpcWindows.active(night, 21_000)); // 03:00
    assertFalse(NpcWindows.active(night, 2_000));
  }

  @Test
  void poseNames() {
    assertTrue(NpcPoses.valid("sit"));
    assertTrue(NpcPoses.valid("LIE"));
    assertFalse(NpcPoses.valid("fly"));
    assertFalse(NpcPoses.valid(null));
  }
}
