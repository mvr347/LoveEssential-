package dev.lovelace.loveessential.calamity.sky;

/** A marker running to and fro on a 0..1 scale and the "was it pressed inside the zone" test. Pure logic. */
public final class TimingBar {
  private TimingBar() {}

  /** Marker position after {@code tick} ticks; one sweep from end to end takes {@code period} ticks. */
  public static double marker(long tick, int period) {
    int p = Math.max(1, period);
    double phase = (double) Math.floorMod(tick, 2L * p) / p;
    return phase <= 1.0 ? phase : 2.0 - phase;
  }

  public static boolean inside(double marker, double centre, double halfWidth) {
    return Math.abs(marker - centre) <= halfWidth;
  }

  /** Sweep period of a round: each round is faster by {@code step} ticks, never below {@code min}. */
  public static int periodFor(int round, int base, int step, int min) {
    return Math.max(Math.max(1, min), base - Math.max(0, round) * step);
  }

  /** Zone half-width of a round: each round is narrower by {@code shrink}, never below {@code min}. */
  public static double halfWidthFor(int round, double base, double shrink, double min) {
    return Math.max(min, base - Math.max(0, round) * shrink);
  }
}
