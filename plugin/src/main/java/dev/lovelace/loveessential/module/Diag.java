package dev.lovelace.loveessential.module;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.potion.PotionEffectType;

/**
 * {@code /lea diag <игрок> [reset]} (owner, 2026-12-22: sprint kept switching off after a server crash). Shows everything on
 * a player that can stop them sprinting, and puts it back to vanilla on request. The cause may be another plugin's, so the
 * report names every speed modifier with its namespace.
 */
public final class Diag {
  private Diag() {}

  public static Map<String, String> report(Player p, boolean downed, boolean lying) {
    var out = new LinkedHashMap<String, String>();
    out.put("еда / насыщение", p.getFoodLevel() + " / " + String.format(Locale.ROOT, "%.1f", p.getSaturation()));
    out.put("скорость ходьбы / полёта", p.getWalkSpeed() + " / " + p.getFlySpeed());
    var speed = p.getAttribute(Attribute.MOVEMENT_SPEED);
    if (speed != null) {
      var modifiers = new ArrayList<String>();
      for (var m : speed.getModifiers()) modifiers.add(m.getKey() + " " + m.getAmount() + " " + m.getOperation());
      out.put("атрибут скорости", speed.getBaseValue() + " -> " + speed.getValue());
      out.put("модификаторы скорости", modifiers.isEmpty() ? "нет" : String.join("; ", modifiers));
    }
    var effects = new ArrayList<String>();
    for (var e : p.getActivePotionEffects()) effects.add(e.getType().getKey().getKey() + " " + (e.getAmplifier() + 1));
    out.put("эффекты", effects.isEmpty() ? "нет" : String.join(", ", effects));
    out.put("поза", p.getPose() + (p.hasFixedPose() ? " (закреплена)" : "") + (p.isSwimming() ? ", плывёт" : ""));
    out.put("режим", p.getGameMode().name());
    out.put("ранен (revive) / лежит", (downed ? "да" : "нет") + " / " + (lying ? "да" : "нет"));
    return out;
  }

  /** Puts movement back to vanilla. Returns the speed modifiers that were removed. */
  public static String reset(Player p) {
    p.setWalkSpeed(0.2f);
    p.setFlySpeed(0.1f);
    var removed = new ArrayList<String>();
    var speed = p.getAttribute(Attribute.MOVEMENT_SPEED);
    if (speed != null)
      for (var m : java.util.List.copyOf(speed.getModifiers())) {
        NamespacedKey key = m.getKey();
        if (key.getNamespace().equals(NamespacedKey.MINECRAFT)) continue;
        speed.removeModifier(key);
        removed.add(key.toString());
      }
    p.removePotionEffect(PotionEffectType.BLINDNESS);
    p.removePotionEffect(PotionEffectType.SLOWNESS);
    p.setSwimming(false);
    p.setPose(Pose.STANDING, false);
    if (p.getFoodLevel() <= 6) p.setFoodLevel(20);
    return removed.isEmpty() ? "нет" : String.join(", ", removed);
  }
}
