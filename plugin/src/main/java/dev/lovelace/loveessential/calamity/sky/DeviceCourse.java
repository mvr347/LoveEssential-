package dev.lovelace.loveessential.calamity.sky;

import java.util.Random;

/**
 * Tuning of the rift device by day: a marker sweeps the scale and the player presses Space or Shift (the one the round asks
 * for) while it is inside the zone. Rounds get faster and the zone narrower. Two misses lose. Pure logic.
 */
public final class DeviceCourse {
  public enum Key { JUMP, SNEAK }

  public enum Outcome { RUNNING, HIT, MISS, WON, LOST }

  public record Rules(int rounds, int basePeriod, int periodStep, int minPeriod, double baseHalfWidth, double shrink, double minHalfWidth,
                      int misses) {
    public static final Rules DEFAULT = new Rules(5, 40, 4, 16, 0.12, 0.012, 0.06, 2);
  }

  private final Rules rules;
  private final Random random;
  private int round;
  private int missed;
  private long tick;
  private double centre;
  private Key key;

  public DeviceCourse(Rules rules, Random random) {
    this.rules = rules;
    this.random = random;
    begin();
  }

  private void begin() {
    centre = 0.2 + random.nextDouble() * 0.6;
    key = round % 2 == 0 ? Key.JUMP : Key.SNEAK;
    tick = 0;
  }

  public int round() {
    return round;
  }

  public int rounds() {
    return rules.rounds();
  }

  public Key key() {
    return key;
  }

  public double centre() {
    return centre;
  }

  public double halfWidth() {
    return TimingBar.halfWidthFor(round, rules.baseHalfWidth(), rules.shrink(), rules.minHalfWidth());
  }

  public double marker() {
    return TimingBar.marker(tick, TimingBar.periodFor(round, rules.basePeriod(), rules.periodStep(), rules.minPeriod()));
  }

  public int missed() {
    return missed;
  }

  public void tick() {
    tick++;
  }

  /** The player pressed {@code pressed}: the wrong key or a press outside the zone is a miss. */
  public Outcome press(Key pressed) {
    boolean ok = pressed == key && TimingBar.inside(marker(), centre, halfWidth());
    if (!ok) {
      missed++;
      begin();
      return missed >= rules.misses() ? Outcome.LOST : Outcome.MISS;
    }
    round++;
    if (round >= rules.rounds()) return Outcome.WON;
    begin();
    return Outcome.HIT;
  }
}
