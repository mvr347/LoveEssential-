package dev.lovelace.loveessential.carriage;

import dev.lovelace.loveessential.api.Position;

/**
 * One carriage route created by the owner: a name, a price in copper units (stored raw, the price index is not applied to
 * stored amounts) and the point where the player is set down.
 */
public record CarriageRoute(String id, String name, long price, Position to) {
  public CarriageRoute {
    if (!CarriageRules.validId(id)) throw new IllegalArgumentException("carriage.bad-id");
    if (name == null || name.isBlank() || name.length() > CarriageRules.MAX_NAME)
      throw new IllegalArgumentException("carriage.bad-name");
    if (price < 0 || price > CarriageRules.MAX_PRICE) throw new IllegalArgumentException("carriage.bad-price");
    if (to == null) throw new IllegalArgumentException("carriage.bad-id");
  }

  public CarriageRoute withName(String value) {
    return new CarriageRoute(id, value, price, to);
  }

  public CarriageRoute withPrice(long value) {
    return new CarriageRoute(id, name, value, to);
  }
}
