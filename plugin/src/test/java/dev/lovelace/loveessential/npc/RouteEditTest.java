package dev.lovelace.loveessential.npc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class RouteEditTest {
  private final List<Integer> six = List.of(1, 2, 3, 4, 5, 6);

  @Test
  void removesOneRangeHeadTailAndAll() {
    assertEquals(List.of(1, 3, 4, 5, 6), RouteEdit.remove(six, "2"));
    assertEquals(List.of(1, 6), RouteEdit.remove(six, "2-5"));
    assertEquals(List.of(1, 2), RouteEdit.remove(six, "3-"));
    assertEquals(List.of(4, 5, 6), RouteEdit.remove(six, "-3"));
    assertEquals(List.of(), RouteEdit.remove(six, "all"));
    assertEquals(List.of(), RouteEdit.remove(six, "все"));
  }

  @Test
  void refusesBadSpecsInsteadOfDeletingTheWrongPoints() {
    for (String bad : List.of("0", "7", "5-2", "2-9", "abc", "", "1-x"))
      assertThrows(IllegalArgumentException.class, () -> RouteEdit.remove(six, bad), bad);
  }

  @Test
  void keepsTheFirstPoints() {
    assertEquals(List.of(1, 2), RouteEdit.keep(six, 2));
    assertEquals(List.of(), RouteEdit.keep(six, 0));
    assertThrows(IllegalArgumentException.class, () -> RouteEdit.keep(six, 7));
  }
}
