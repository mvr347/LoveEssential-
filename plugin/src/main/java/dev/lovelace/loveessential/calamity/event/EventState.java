package dev.lovelace.loveessential.calamity.event;

import java.util.*;

/** Persisted part of the events: only what is needed to put the world back after a crash. Plain fields for Gson. */
public final class EventState {
  private EventState() {}

  /** One block an event touched: its original data and every state the event put there. */
  public static final class Snap {
    public String world = "";
    public int x, y, z;
    public String original = "minecraft:air";
    public List<String> owned = new ArrayList<>();
    /** An ItemsAdder block was placed here: it is removed through the API on restore. */
    public boolean custom;

    public String key() {
      return world + ":" + x + ":" + y + ":" + z;
    }
  }

  /** One live event with the blocks it changed. */
  public static final class Rec {
    public String id = "";
    public String kind = "";
    public String world = "";
    public List<Snap> blocks = new ArrayList<>();
    public String hologram = "";
  }

  public static final class Saved {
    public List<Rec> events = new ArrayList<>();
    /** Blocks whose chunk was not loaded when the event ended; restored when the chunk loads. */
    public List<Snap> orphans = new ArrayList<>();

    public void repair() {
      if (events == null) events = new ArrayList<>();
      if (orphans == null) orphans = new ArrayList<>();
      for (Rec r : events) if (r.blocks == null) r.blocks = new ArrayList<>();
    }
  }
}
