package dev.lovelace.loveessential.command;

/** Game-clock hours to world ticks: tick 0 is 06:00, one hour is 1000 ticks. */
final class NpcHours {
  private NpcHours() {}

  static int toTick(int hour) {
    return Math.floorMod(hour - 6, 24) * 1000;
  }
}
