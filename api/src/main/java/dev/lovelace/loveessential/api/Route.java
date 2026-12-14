package dev.lovelace.loveessential.api;

import java.util.List;

/**
 * A route: the main trajectory ({@code mode} + {@code points}) and, since 2026-12-14, any number of further named trajectories
 * ({@code more}); {@code pick} says how the NPC chooses the next one when it finishes one ({@code sequential} or {@code random}).
 * Documents written before that have neither field: Gson hands them in as {@code null}, which the constructor turns into "none".
 */
public record Route(Mode mode, List<Point> points, List<Trajectory> more, String pick) {
  public enum Mode {
    ONCE,
    LOOP,
    PING_PONG,
    RANDOM,
    /** The NPC does not walk: it teleports between the points in random order and waits at each. */
    HOP
  }

  /** A named extra trajectory; its name is unique inside the route and never {@code main} (that is the route itself). */
  public record Trajectory(String name, Mode mode, List<Point> points) {
    public Trajectory {
      points = points == null ? List.of() : List.copyOf(points);
      if (mode == null) mode = Mode.LOOP;
    }
  }

  public record Point(
      Position position,
      int waitTicks,
      double speed,
      double radius,
      Condition condition,
      List<Action> actions,
      String pose) {
    /** A point without a pose of its own (the NPC keeps whatever stance it has). */
    public Point(Position position, int waitTicks, double speed, double radius, Condition condition, List<Action> actions) {
      this(position, waitTicks, speed, radius, condition, actions, "");
    }

    public Point {
      actions = List.copyOf(actions);
      pose = pose == null ? "" : pose;
      if (waitTicks < 0
          || waitTicks > 72000
          || speed < .1
          || speed > 5
          || !Double.isFinite(speed)
          || radius < .1
          || radius > 8
          || !Double.isFinite(radius)) throw new IllegalArgumentException("invalid-point");
    }
  }

  public Route {
    points = List.copyOf(points);
    more = more == null ? List.of() : List.copyOf(more);
    pick = "random".equals(pick) ? "random" : "sequential";
  }

  public Route(Mode mode, List<Point> points) {
    this(mode, points, List.of(), "sequential");
  }

  public static Route empty() {
    return new Route(Mode.LOOP, List.of());
  }

  /** The same route with another main trajectory; the extra ones and the pick rule are kept. */
  public Route withMain(Mode newMode, List<Point> newPoints) {
    return new Route(newMode, newPoints, more, pick);
  }

  public Route withMore(List<Trajectory> trajectories) {
    return new Route(mode, points, trajectories, pick);
  }

  public Route withPick(String rule) {
    return new Route(mode, points, more, rule);
  }

  /** Number of trajectories, the main one included. */
  public int trajectories() {
    return 1 + more.size();
  }

  /** Mode of trajectory {@code index} (0 = main). */
  public Mode modeOf(int index) {
    return index <= 0 || index > more.size() ? mode : more.get(index - 1).mode();
  }

  /** Points of trajectory {@code index} (0 = main); an index out of range reads as the main one. */
  public List<Point> pointsOf(int index) {
    return index <= 0 || index > more.size() ? points : more.get(index - 1).points();
  }

  /** Index of the trajectory called {@code name} ({@code main} = 0), or -1. */
  public int indexOf(String name) {
    if (name.equalsIgnoreCase("main")) return 0;
    for (int i = 0; i < more.size(); i++) if (more.get(i).name().equalsIgnoreCase(name)) return i + 1;
    return -1;
  }

  /** The route with trajectory {@code index} replaced (0 = main). */
  public Route replace(int index, Mode newMode, List<Point> newPoints) {
    if (index <= 0) return withMain(newMode, newPoints);
    var next = new java.util.ArrayList<>(more);
    next.set(index - 1, new Trajectory(more.get(index - 1).name(), newMode, newPoints));
    return withMore(next);
  }

  /**
   * Which trajectory follows {@code current} when it is finished: the next one in order, or a random other one. With a single
   * trajectory it is always 0.
   */
  public int next(int current, java.util.random.RandomGenerator random) {
    int n = trajectories();
    if (n <= 1) return 0;
    if (pick.equals("random")) {
      int other = random.nextInt(n - 1);
      return other >= current ? other + 1 : other;
    }
    return (current + 1) % n;
  }
}
