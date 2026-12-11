package dev.lovelace.loveessential.api;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.entity.Player;

/**
 * Obtain through Bukkit ServicesManager. All registration and gameplay callbacks run on the server
 * thread.
 */
public interface LoveEssentialService {
  enum Verdict {
    ALLOW,
    DENY,
    UNAVAILABLE
  }

  @FunctionalInterface
  interface ConditionProvider {
    Verdict test(Player player, Map<String, String> arguments);
  }

  @FunctionalInterface
  interface ActionProvider {
    boolean execute(Player player, Map<String, String> arguments);
  }

  @FunctionalInterface
  interface InteractionProvider {
    boolean interact(Player player, NpcDefinition npc);
  }

  interface Registration extends AutoCloseable {
    @Override
    void close();
  }

  Optional<NpcDefinition> npc(String id);

  Collection<NpcDefinition> npcs();

  /** Number shown to players (and accepted by commands) for this NPC; 0 when unknown. */
  int number(String id);

  /** Id of the NPC with this number, if there is one. */
  Optional<String> byNumber(int number);

  /** Id of the NPC whose body this entity is. */
  Optional<String> identify(org.bukkit.entity.Entity entity);

  /** Live body of the NPC visible to everybody; empty while it is not spawned. */
  Optional<org.bukkit.entity.Entity> entity(String id);

  CompletableFuture<NpcDefinition> save(NpcDefinition npc, long expectedRevision);

  CompletableFuture<Void> delete(String id, long expectedRevision);

  Registration registerCondition(String namespacedId, ConditionProvider provider);

  Registration registerAction(String namespacedId, ActionProvider provider);

  Registration registerInteraction(String namespacedId, int priority, InteractionProvider provider);

  /**
   * A new traveler's ticket (waystone trips without price, warm-up or cooldown while it is in the inventory), or empty while the
   * waystone module is not running. Main thread only: it reads the live ItemsAdder registry. A default method, so older
   * implementations keep compiling.
   */
  default Optional<org.bukkit.inventory.ItemStack> travelerTicket() {
    return Optional.empty();
  }

  CompletableFuture<Optional<String>> profile(UUID player, String namespacedKey);

  CompletableFuture<Void> profile(UUID player, String namespacedKey, String value);
}
