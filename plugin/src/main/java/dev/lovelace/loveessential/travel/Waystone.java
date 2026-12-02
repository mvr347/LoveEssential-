package dev.lovelace.loveessential.travel;

import dev.lovelace.loveessential.api.Position;
import java.util.*;

/** Immutable SQLite payload. Route prices belong to the origin and may be asymmetric. */
public record Waystone(
    String id,
    String name,
    Position anchor,
    Position arrival,
    String style,
    String model,
    List<Route> routes,
    double size,
    String activation,
    long activationCost,
    boolean hidden) {
  /** Largest per-stone multiplier; the render profile scale multiplies it again. */
  public static final double MAX_SIZE = 5;

  public static final double MIN_SIZE = .25;

  public record Route(String target, long cost, int warmup, int cooldown, String permission) {
    public Route {
      if (target == null
          || (!target.matches("[1-9][0-9]{0,9}") || Long.parseLong(target) > Integer.MAX_VALUE)
          || cost < 0
          || cost > 1_000_000_000L
          || warmup < 0
          || warmup > 300
          || cooldown < 0
          || cooldown > 86400
          || permission == null
          || permission.length() > 128) throw new IllegalArgumentException("waystones.invalid");
    }
  }

  /** Stones saved before sizes existed have no size and keep their old look. */
  public Waystone(
      String id,
      String name,
      Position anchor,
      Position arrival,
      String style,
      String model,
      List<Route> routes) {
    this(id, name, anchor, arrival, style, model, routes, 1);
  }

  /** Stones saved before discovery existed: no mode of their own (the module default applies), nothing hidden. */
  public Waystone(
      String id,
      String name,
      Position anchor,
      Position arrival,
      String style,
      String model,
      List<Route> routes,
      double size) {
    this(id, name, anchor, arrival, style, model, routes, size, "", 0, false);
  }

  /** How a player opens the stone: always open, by walking near, by a click, or for coins. */
  public static final Set<String> ACTIVATIONS = Set.of("open", "near", "click", "paid");

  /** Multiplier applied to the whole model; 1 for legacy records that stored none (0). */
  public double factor() {
    return size > 0 ? size : 1;
  }

  public Waystone withArrival(Position value) {
    return new Waystone(id, name, anchor, value, style, model, routes, size, activation, activationCost, hidden);
  }

  public Waystone withAnchor(Position value) {
    return new Waystone(id, name, value, arrival, style, model, routes, size, activation, activationCost, hidden);
  }

  public Waystone withRoutes(List<Route> value) {
    return new Waystone(id, name, anchor, arrival, style, model, value, size, activation, activationCost, hidden);
  }

  public Waystone withAppearance(
      String newName, String newStyle, String newModel, double newSize, Position newArrival) {
    return new Waystone(
        id, newName, anchor, newArrival, newStyle, newModel, routes, newSize, activation, activationCost, hidden);
  }

  /** Discovery settings: mode (empty = module default), price for the paid mode (0 = module default), hidden until opened. */
  public Waystone withDiscovery(String newActivation, long newCost, boolean newHidden) {
    return new Waystone(
        id, name, anchor, arrival, style, model, routes, size, newActivation, newCost, newHidden);
  }

  public Waystone {
    if (activation != null && !activation.isEmpty() && !ACTIVATIONS.contains(activation))
      throw new IllegalArgumentException("waystones.invalid");
    if (activationCost < 0 || activationCost > 1_000_000_000L)
      throw new IllegalArgumentException("waystones.invalid");
    if (size != 0 && !(size >= MIN_SIZE && size <= MAX_SIZE))
      throw new IllegalArgumentException("waystones.size-invalid");
    if (id == null
        || (!id.matches("[1-9][0-9]{0,9}") || Long.parseLong(id) > Integer.MAX_VALUE)
        || name == null
        || name.isBlank()
        || name.length() > 64
        || anchor == null
        || arrival == null
        || !Set.of("wood", "stone", "rune", "itemsadder").contains(style)
        || model == null
        || model.length() > 128
        || routes == null
        || routes.size() > 32) throw new IllegalArgumentException("waystones.invalid");
    routes = List.copyOf(routes);
    if (routes.stream().map(Route::target).distinct().count() != routes.size())
      throw new IllegalArgumentException("waystones.invalid");
  }
}
