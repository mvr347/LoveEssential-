package dev.lovelace.loveessential.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.lovelace.loveessential.api.Position;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldIdsTest {
  @Test
  void readsTheUidFile(@TempDir Path dir) throws IOException {
    UUID id = UUID.randomUUID();
    Path file = dir.resolve("uid.dat");
    assertNull(WorldIds.read(file));
    try (var out = new DataOutputStream(Files.newOutputStream(file))) {
      out.writeLong(id.getMostSignificantBits());
      out.writeLong(id.getLeastSignificantBits());
    }
    assertEquals(id, WorldIds.read(file));
  }

  @Test
  void aStoredPointFollowsTheWorldToItsNewId() {
    UUID stored = UUID.randomUUID();
    UUID current = UUID.randomUUID();
    Position.moved(stored, current);
    var read = new com.google.gson.Gson()
        .fromJson("{\"world\":\"" + stored + "\",\"x\":1,\"y\":2,\"z\":3,\"yaw\":0,\"pitch\":0}", Position.class);
    assertEquals(current, read.world());
  }
}
