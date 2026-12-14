package dev.lovelace.loveessential.calamity.sky;

import java.util.Random;

/**
 * The telescope game: three stages (left/right, down/up, lens in/out), several rounds each, every round with a narrower
 * zone, slipperier friction and a longer hold. The pointer slides on ice ({@link InertiaDial}); a round is won by keeping
 * it inside the zone for {@code hold} ticks in a row. Pure logic, ticked once per game tick.
 */
public final class TelescopeCourse {
  public enum Outcome { RUNNING, ROUND_WON, WON, LOST }

  /** Tunables; the defaults are the shipped config values. */
  public record Rules(int roundsPerStage, double baseHalfWidth, double shrink, double minHalfWidth, double baseFriction,
                      double frictionStep, int baseHold, int holdStep, int limitTicks, double impulse) {
    public static final Rules DEFAULT = new Rules(2, 0.14, 0.012, 0.07, 0.88, 0.01, 14, 3, 400, 0.012);
  }

  public static final int STAGES = 3;

  private final Rules rules;
  private final Random random;
  private int round;
  private InertiaDial dial;
  private double centre;
  private int holdTicks;
  private int ticksLeft;

  public TelescopeCourse(Rules rules, Random random) {
    this.rules = rules;
    this.random = random;
    begin();
  }

  private void begin() {
    dial = new InertiaDial(0.5);
    // The zone is never around the start, otherwise a round could be won without a single click.
    double offset = 0.2 + random.nextDouble() * 0.25;
    centre = 0.5 + (random.nextBoolean() ? offset : -offset);
    holdTicks = 0;
    ticksLeft = rules.limitTicks();
  }

  public int total() {
    return STAGES * Math.max(1, rules.roundsPerStage());
  }

  public int round() {
    return round;
  }

  /** 0 = left/right, 1 = down/up, 2 = lens in/out. */
  public int stage() {
    return Math.min(STAGES - 1, round / Math.max(1, rules.roundsPerStage()));
  }

  public double halfWidth() {
    return Math.max(rules.minHalfWidth(), rules.baseHalfWidth() - round * rules.shrink());
  }

  public double friction() {
    return Math.min(0.97, rules.baseFriction() + round * rules.frictionStep());
  }

  public int hold() {
    return rules.baseHold() + round * rules.holdStep();
  }

  public double centre() {
    return centre;
  }

  public double position() {
    return dial.position();
  }

  public int holdTicks() {
    return holdTicks;
  }

  public int ticksLeft() {
    return ticksLeft;
  }

  /** A click: {@code direction} is +1 (right click) or -1 (left click). */
  public void push(int direction) {
    dial.push(Math.signum(direction) * rules.impulse());
  }

  public Outcome tick() {
    dial.tick(friction());
    if (TimingBar.inside(dial.position(), centre, halfWidth())) holdTicks++;
    else holdTicks = 0;
    if (holdTicks >= hold()) {
      round++;
      if (round >= total()) return Outcome.WON;
      begin();
      return Outcome.ROUND_WON;
    }
    if (--ticksLeft <= 0) return Outcome.LOST;
    return Outcome.RUNNING;
  }
}
