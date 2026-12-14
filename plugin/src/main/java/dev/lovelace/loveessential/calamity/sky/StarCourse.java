package dev.lovelace.loveessential.calamity.sky;

import java.util.Random;

/**
 * The star search: a star shows up in one of {@code slots} work-zone slots, the player must click it within a window that
 * is shorter every time. A click on another slot, a late click or no click at all loses the game. Pure logic.
 */
public final class StarCourse {
  public enum Outcome { WAITING, STAR, HIT, WON, LOST }

  public record Rules(int stars, int baseWindow, int shrink, int minWindow, int minGap, int maxGap) {
    public static final Rules DEFAULT = new Rules(3, 30, 6, 10, 15, 35);
  }

  private final Rules rules;
  private final Random random;
  private final int slots;
  private int found;
  private int star = -1;
  private int previous = -1;
  private int windowLeft;
  private int gapLeft;

  public StarCourse(Rules rules, int slots, Random random) {
    this.rules = rules;
    this.slots = Math.max(2, slots);
    this.random = random;
    gapLeft = nextGap();
  }

  private int nextGap() {
    return rules.minGap() + random.nextInt(Math.max(1, rules.maxGap() - rules.minGap() + 1));
  }

  public int window() {
    return Math.max(rules.minWindow(), rules.baseWindow() - found * rules.shrink());
  }

  /** The slot index (0..slots-1) where the star shines now, or -1. */
  public int star() {
    return star;
  }

  public int found() {
    return found;
  }

  public int stars() {
    return rules.stars();
  }

  /** Advances one tick; STAR means a new star has just appeared (see {@link #star()}). */
  public Outcome tick() {
    if (star < 0) {
      if (--gapLeft > 0) return Outcome.WAITING;
      int slot;
      do slot = random.nextInt(slots);
      while (slot == previous);
      star = slot;
      previous = slot;
      windowLeft = window();
      return Outcome.STAR;
    }
    if (--windowLeft <= 0) return Outcome.LOST;
    return Outcome.WAITING;
  }

  /** A click on slot index {@code slot}. */
  public Outcome click(int slot) {
    if (star < 0 || slot != star) return Outcome.LOST;
    star = -1;
    found++;
    if (found >= rules.stars()) return Outcome.WON;
    gapLeft = nextGap();
    return Outcome.HIT;
  }
}
