package dev.lovelace.loveessential.carriage;

import dev.lovelace.loveessential.api.Position;

/**
 * One carriage route created by the owner: a name, a price in copper units (stored raw, the price index is not applied to
 * stored amounts) and the point where the player is set down.
 */
public record CarriageRoute(String id, String name, long price, Position to, String description, int seconds) {
  /** Routes saved before the description and the travel time existed read both back as null / 0. */
  public CarriageRoute(String id, String name, long price, Position to) {
    this(id, name, price, to, "", 0);
  }

  public CarriageRoute {
    if (!CarriageRules.validId(id)) throw new IllegalArgumentException("carriage.bad-id");
    if (name == null || name.isBlank() || name.length() > CarriageRules.MAX_NAME)
      throw new IllegalArgumentException("carriage.bad-name");
    if (price < 0 || price > CarriageRules.MAX_PRICE) throw new IllegalArgumentException("carriage.bad-price");
    if (to == null) throw new IllegalArgumentException("carriage.bad-id");
    if (description == null) description = "";
    if (description.length() > CarriageRules.MAX_DESCRIPTION || description.contains("<") || description.contains(">"))
      throw new IllegalArgumentException("carriage.bad-description");
    if (seconds < 0 || seconds > CarriageRules.MAX_SECONDS) throw new IllegalArgumentException("carriage.bad-seconds");
  }

  public CarriageRoute withName(String value) {
    return new CarriageRoute(id, value, price, to, description, seconds);
  }

  public CarriageRoute withPrice(long value) {
    return new CarriageRoute(id, name, value, to, description, seconds);
  }

  public CarriageRoute withDescription(String value) {
    return new CarriageRoute(id, name, price, to, value, seconds);
  }

  public CarriageRoute withSeconds(int value) {
    return new CarriageRoute(id, name, price, to, description, value);
  }
}
