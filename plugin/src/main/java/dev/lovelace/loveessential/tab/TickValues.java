package dev.lovelace.loveessential.tab;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.IntSupplier;

/**
 * Player values built at most once per server tick. Building them copies several maps and translates
 * labels, and one TAB cycle asks for the same player hundreds of times. The whole cache is dropped on
 * the next tick, so nothing outlives the player.
 */
public final class TickValues implements Function<UUID, Map<String, String>> {
  private final IntSupplier tick;
  private final Function<UUID, Map<String, String>> source;
  private final Map<UUID, Map<String, String>> built = new HashMap<>();
  private int builtAt;

  public TickValues(IntSupplier tick, Function<UUID, Map<String, String>> source) {
    this.tick = tick;
    this.source = source;
  }

  /** Placeholder requests may come from other threads, hence the lock. */
  @Override
  public synchronized Map<String, String> apply(UUID id) {
    int now = tick.getAsInt();
    if (now != builtAt) {
      built.clear();
      builtAt = now;
    }
    return built.computeIfAbsent(id, source);
  }
}
