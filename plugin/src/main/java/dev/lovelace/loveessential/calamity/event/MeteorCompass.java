package dev.lovelace.loveessential.calamity.event;

/**
 * The arithmetic of the meteor compass, free of Bukkit so it is testable: the charge bar, the side of the world and the
 * rounded distance the compass tells. The item, the clicks and the effects live in {@link WorldEvents}.
 */
public final class MeteorCompass {
  private MeteorCompass() {}

  /** Eight sides of the world, north first; Minecraft's z grows to the south and x to the east. */
  private static final String[] SIDES = {"север", "северо-восток", "восток", "юго-восток", "юг", "юго-запад", "запад", "северо-запад"};

  /** The side of the world of the vector (dx, dz) from the player to the target. */
  public static String side(double dx, double dz) {
    double degrees = Math.toDegrees(Math.atan2(dx, -dz)); // 0 = north (-z), 90 = east (+x)
    int index = (int) Math.floorMod(Math.round(degrees / 45.0), 8L);
    return SIDES[index];
  }

  /** Distance rounded to {@code step} (at least {@code step}); the compass never tells it exactly. */
  public static int roundedDistance(double distance, int step) {
    int s = Math.max(10, step);
    return (int) Math.max(s, Math.round(distance / s) * (long) s);
  }

  /** A bar of {@code max} cells with {@code charge} of them filled. */
  public static String bar(int charge, int max) {
    int total = Math.max(1, max), filled = Math.clamp(charge, 0, total);
    return "▰".repeat(filled) + "▱".repeat(total - filled);
  }

  /** How many charges a stack of scrap adds, without passing {@code max}. */
  public static int added(int charge, int scrap, int perScrap, int max) {
    int room = Math.max(0, max - Math.max(0, charge));
    int per = Math.max(1, perScrap);
    int scrapNeeded = (room + per - 1) / per;
    int used = Math.min(Math.max(0, scrap), scrapNeeded);
    return Math.min(room, used * per);
  }

  /** How many scrap items that addition costs. */
  public static int scrapFor(int added, int perScrap) {
    int per = Math.max(1, perScrap);
    return (Math.max(0, added) + per - 1) / per;
  }
}
