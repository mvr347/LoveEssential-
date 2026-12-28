package dev.lovelace.loveessential.world;

import dev.lovelace.loveessential.api.Position;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;

/**
 * A server core may give a world another UUID than the one in its {@code uid.dat} (Soulshale keeps
 * the one it derived from the name). Points saved with the file's UUID would then answer "world not
 * loaded" forever, so they are pointed to the UUID the server gives now.
 */
public final class WorldIds implements Listener {
  private final Logger log;

  public WorldIds(Logger log) {
    this.log = log;
  }

  /** Learns every loaded world; run before stored points are read. */
  public void learnAll() {
    Bukkit.getWorlds().forEach(this::learn);
  }

  @EventHandler(priority = EventPriority.LOWEST)
  public void loaded(WorldLoadEvent e) {
    learn(e.getWorld());
  }

  private void learn(World world) {
    try {
      UUID stored = read(world.getWorldFolder().toPath().resolve("uid.dat"));
      // A file id that another loaded world answers to belongs to that world.
      if (stored == null || stored.equals(world.getUID()) || Bukkit.getWorld(stored) != null) return;
      Position.moved(stored, world.getUID());
      log.info("World " + world.getName() + ": points saved with " + stored + " now use " + world.getUID());
    } catch (IOException | RuntimeException e) {
      log.log(Level.WARNING, "Could not read the world id of " + world.getName(), e);
    }
  }

  /** Two big-endian longs, or {@code null} without the file. */
  static UUID read(Path file) throws IOException {
    if (!Files.isRegularFile(file)) return null;
    try (var in = new DataInputStream(Files.newInputStream(file))) {
      return new UUID(in.readLong(), in.readLong());
    }
  }
}
