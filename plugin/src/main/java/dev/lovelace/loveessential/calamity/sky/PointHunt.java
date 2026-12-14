package dev.lovelace.loveessential.calamity.sky;

/**
 * The three-point hunt by day: walk to a hidden point (the signal grows near it), then hold Shift there. The state only counts
 * points and hold ticks; the points themselves and the time limit are the caller's. Pure logic.
 */
public final class PointHunt {
  public enum Outcome { SEARCHING, HOLDING, POINT, WON }

  public record Rules(int points, int holdTicks, int signalToHold) {
    public static final Rules DEFAULT = new Rules(3, 40, 95);
  }

  private final Rules rules;
  private int reached;
  private int held;

  public PointHunt(Rules rules) {
    this.rules = rules;
  }

  public int reached() {
    return reached;
  }

  public int points() {
    return rules.points();
  }

  public int held() {
    return held;
  }

  public int holdTicks() {
    return rules.holdTicks();
  }

  /** One tick with the current signal (0..100) and whether the player is sneaking. */
  public Outcome tick(int signal, boolean sneaking) {
    if (signal >= rules.signalToHold() && sneaking) {
      if (++held >= rules.holdTicks()) {
        held = 0;
        reached++;
        return reached >= rules.points() ? Outcome.WON : Outcome.POINT;
      }
      return Outcome.HOLDING;
    }
    // Losing the signal or standing up slowly drains the hold instead of dropping it, a single wobble is forgiven.
    held = Math.max(0, held - 2);
    return Outcome.SEARCHING;
  }
}
