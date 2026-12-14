package dev.lovelace.loveessential.calamity.sky;

/** The "signal" of the three-point hunt: grows as the player gets closer to the hidden point. Pure logic. */
public final class SignalMeter {
  private SignalMeter() {}

  /**
   * 0 at {@code range} blocks and farther, 100 within {@code near} blocks, in between a curve that is slow far away and
   * quick close by, so the last steps are felt.
   */
  public static int strength(double distance, double range, double near) {
    if (distance <= near) return 100;
    if (distance >= range) return 0;
    double linear = (range - distance) / (range - near);
    return (int) Math.round(linear * linear * 100.0);
  }

  /** Index of the closest candidate to (x, z), or -1 when there is none. {@code candidates} are {x, z} pairs. */
  public static int nearest(double x, double z, java.util.List<double[]> candidates) {
    int best = -1;
    double bestSq = Double.MAX_VALUE;
    for (int i = 0; i < candidates.size(); i++) {
      double dx = candidates.get(i)[0] - x, dz = candidates.get(i)[1] - z;
      double sq = dx * dx + dz * dz;
      if (sq < bestSq) {
        bestSq = sq;
        best = i;
      }
    }
    return best;
  }
}
