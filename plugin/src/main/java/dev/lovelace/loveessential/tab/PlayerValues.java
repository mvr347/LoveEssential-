package dev.lovelace.loveessential.tab;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One player's placeholder values as a view that reads only what is asked for. Merging every source
 * into a new map for each player each tick was a large part of the TAB's main-thread time.
 */
public final class PlayerValues extends AbstractMap<String, String> {

  /**
   * One source of values. {@code prefixes} limits the keys it is asked for (empty: any key), so a
   * source that computes its map is not run for an unrelated tag.
   */
  public record Source(List<String> prefixes, Function<String, String> value, Supplier<Map<String, String>> all) {
    public static Source of(Supplier<Map<String, String>> map, String... prefixes) {
      return new Source(List.of(prefixes), key -> map.get().get(key), map);
    }

    private boolean owns(String key) {
      if (prefixes.isEmpty()) return true;
      for (String prefix : prefixes) if (key.startsWith(prefix)) return true;
      return false;
    }
  }

  private final List<Source> sources;

  /** Sources in order of precedence: the first one that knows a key answers it. */
  public PlayerValues(List<Source> sources) {
    this.sources = sources;
  }

  @Override
  public String get(Object key) {
    if (!(key instanceof String name)) return null;
    for (Source source : sources) {
      if (!source.owns(name)) continue;
      String value = source.value().apply(name);
      if (value != null) return value;
    }
    return null;
  }

  @Override
  public boolean containsKey(Object key) {
    return get(key) != null;
  }

  /** Everything at once: the costly path, for listings only. */
  @Override
  public Set<Map.Entry<String, String>> entrySet() {
    var merged = new HashMap<String, String>();
    for (int i = sources.size() - 1; i >= 0; i--) merged.putAll(sources.get(i).all().get());
    return java.util.Collections.unmodifiableMap(merged).entrySet();
  }
}
