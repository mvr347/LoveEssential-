package dev.lovelace.loveessential.npc;

import dev.lovelace.loveessential.api.NpcDefinition;
import java.util.Map;
import java.util.Optional;

/** Skins pinned to an NPC by its plain name or by a mark, see {@code npc.pinned-skins}. */
final class NpcSkins {
  private static final String TAG = "tag:";

  private NpcSkins() {}

  /** A mark ({@code tag:key=value}) is checked first: names are easier to change than marks. */
  static Optional<String> pinned(Map<String, ?> pins, String name, Map<String, String> settings) {
    for (var pin : pins.entrySet()) {
      String key = pin.getKey();
      if (!key.startsWith(TAG)) continue;
      int split = key.indexOf('=');
      if (split < 0) continue;
      String mark = "tag." + key.substring(TAG.length(), split);
      if (key.substring(split + 1).equals(settings.get(mark))) return skin(pin.getValue());
    }
    String plain = name.strip();
    for (var pin : pins.entrySet())
      if (!pin.getKey().startsWith(TAG) && pin.getKey().equalsIgnoreCase(plain))
        return skin(pin.getValue());
    return Optional.empty();
  }

  static NpcDefinition apply(NpcDefinition npc, Optional<String> skin) {
    return skin.map(
            s ->
                npc.withSetting("skin", s)
                    .withSetting("skin-value", null)
                    .withSetting("skin-signature", null))
        .orElse(npc);
  }

  private static Optional<String> skin(Object value) {
    return value == null || value.toString().isBlank()
        ? Optional.empty()
        : Optional.of(value.toString().strip());
  }
}
