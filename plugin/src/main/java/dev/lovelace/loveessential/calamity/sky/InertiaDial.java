package dev.lovelace.loveessential.calamity.sky;

/**
 * A pointer on a 0..1 scale that slides like on ice: a click adds speed, friction takes it away slowly, so the
 * player has to push early and let it drift into the zone. Pure logic, no Bukkit.
 */
public final class InertiaDial {
  /** Speed limit per tick (fraction of the scale), so spamming clicks cannot make the pointer teleport. */
  public static final double MAX_SPEED = 0.05;

  private double position;
  private double velocity;

  public InertiaDial(double start) {
    this.position = Math.clamp(start, 0.0, 1.0);
  }

  public void push(double impulse) {
    velocity = Math.clamp(velocity + impulse, -MAX_SPEED, MAX_SPEED);
  }

  /** One tick: move, then slow down by {@code friction} (0..1, closer to 1 means more ice). */
  public void tick(double friction) {
    position += velocity;
    velocity *= Math.clamp(friction, 0.0, 0.999);
    if (position <= 0.0) {
      position = 0.0;
      velocity = 0.0;
    } else if (position >= 1.0) {
      position = 1.0;
      velocity = 0.0;
    }
    if (Math.abs(velocity) < 1e-4) velocity = 0.0;
  }

  public double position() {
    return position;
  }

  public double velocity() {
    return velocity;
  }
}
