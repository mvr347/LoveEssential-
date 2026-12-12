package dev.lovelace.loveessential.command;

import dev.lovelace.loveessential.MainThread;
import dev.lovelace.loveessential.lang.Lang;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.ObjectName;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

/**
 * {@code /raminfo}: how much memory the server uses and which plugin's objects take it (2026-12-12).
 *
 * <p>The JVM has no per-plugin memory accounting, so the per-plugin part is an estimate from the class histogram of the heap
 * (the JVM's own {@code GC.class_histogram} diagnostic command): every object is counted for the plugin whose package its class
 * lives in. Data kept inside JDK classes ({@code String}, {@code HashMap}, {@code byte[]}) cannot be traced to an owner and is
 * reported under "JDK and server", so the numbers say what a plugin's <em>own</em> classes weigh, not everything it keeps alive.
 */
public final class RamInfo {
  private static final int TOP_CLASSES = 4;
  private static final int TOP_PLUGINS = 12;
  private static final double MB = 1024.0 * 1024.0;

  private final Plugin plugin;
  private final Lang lang;
  private final MainThread main;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile long lastRun;

  public RamInfo(Plugin plugin, Lang lang, MainThread main) {
    this.plugin = plugin;
    this.lang = lang;
    this.main = main;
  }

  public void command(CommandSender sender, String[] args) {
    if (!sender.hasPermission("loveessential.raminfo")) throw new IllegalArgumentException("errors.permission");
    String mode = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
    switch (mode) {
      case "" -> summary(sender);
      case "plugins", "плагины" -> plugins(sender, args.length > 1 && args[1].equalsIgnoreCase("gc"));
      default -> lang.send(sender, "raminfo.usage");
    }
  }

  public List<String> suggestions(String[] args) {
    if (args.length <= 1) return List.of("plugins");
    if (args.length == 2 && args[0].equalsIgnoreCase("plugins")) return List.of("gc");
    return List.of();
  }

  // ------------------------------------------------------------------------------------------------------------------ summary

  private void summary(CommandSender sender) {
    var memory = ManagementFactory.getMemoryMXBean();
    var heap = memory.getHeapMemoryUsage();
    var other = memory.getNonHeapMemoryUsage();
    long max = heap.getMax() > 0 ? heap.getMax() : heap.getCommitted();
    lang.send(
        sender,
        "raminfo.heap",
        Map.of(
            "used", mb(heap.getUsed()),
            "committed", mb(heap.getCommitted()),
            "max", mb(max),
            "percent", Long.toString(Math.round(100.0 * heap.getUsed() / Math.max(1, max))),
            "bar", bar((double) heap.getUsed() / Math.max(1, max))));
    lang.send(sender, "raminfo.nonheap", Map.of("used", mb(other.getUsed()), "committed", mb(other.getCommitted())));
    long collections = 0;
    long millis = 0;
    for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      collections += Math.max(0, gc.getCollectionCount());
      millis += Math.max(0, gc.getCollectionTime());
    }
    lang.send(sender, "raminfo.gc", Map.of("count", Long.toString(collections), "seconds", String.format(Locale.ROOT, "%.1f", millis / 1000.0)));
    lang.send(
        sender,
        "raminfo.threads",
        Map.of(
            "threads", Integer.toString(ManagementFactory.getThreadMXBean().getThreadCount()),
            "classes", Integer.toString(ManagementFactory.getClassLoadingMXBean().getLoadedClassCount()),
            "plugins", Integer.toString(Bukkit.getPluginManager().getPlugins().length)));
    lang.send(sender, "raminfo.hint");
  }

  // ------------------------------------------------------------------------------------------------------------------ plugins

  private void plugins(CommandSender sender, boolean collectFirst) {
    long cooldown = Math.max(0, plugin.getConfig().getLong("raminfo.histogram-cooldown-seconds", 30)) * 1000L;
    long wait = lastRun + cooldown - System.currentTimeMillis();
    if (wait > 0) {
      lang.send(sender, "raminfo.cooldown", Map.of("seconds", Long.toString((wait + 999) / 1000)));
      return;
    }
    if (!running.compareAndSet(false, true)) {
      lang.send(sender, "raminfo.busy");
      return;
    }
    lastRun = System.currentTimeMillis();
    lang.send(sender, collectFirst ? "raminfo.wait-gc" : "raminfo.wait");
    // The histogram walks the heap with the world stopped for a moment, so it never runs on the server thread's time slice.
    Bukkit.getAsyncScheduler()
        .runNow(
            plugin,
            task -> {
              String text = null;
              Throwable failure = null;
              try {
                text = histogram(collectFirst);
              } catch (Throwable error) {
                failure = error;
              } finally {
                running.set(false);
              }
              String done = text;
              Throwable error = failure;
              main.execute(() -> report(sender, done, error));
            });
  }

  /** The raw histogram. Without {@code -all} the JVM collects garbage first and lists live objects only. */
  private static String histogram(boolean collectFirst) throws Exception {
    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName("com.sun.management:type=DiagnosticCommand");
    String[] arguments = collectFirst ? new String[0] : new String[] {"-all"};
    return (String)
        server.invoke(name, "gcClassHistogram", new Object[] {arguments}, new String[] {String[].class.getName()});
  }

  private void report(CommandSender sender, String text, Throwable error) {
    if (text == null) {
      plugin.getLogger().warning("/raminfo: heap histogram unavailable: " + error);
      lang.send(sender, "raminfo.failed");
      return;
    }
    var owners = new ArrayList<Owner>();
    for (Plugin p : Bukkit.getPluginManager().getPlugins())
      owners.add(new Owner(p.getName(), p.getClass().getPackageName() + "."));
    var jdk = new Owner("jdk", "");
    var server = new Owner("server", "");
    var unknown = new Owner("other", "");
    var totals = new HashMap<Owner, Map<String, long[]>>();
    long all = 0;
    for (String line : text.split("\n")) {
      var entry = parse(line);
      if (entry == null) continue;
      all += entry.bytes();
      Owner owner = ownerOf(entry.name(), owners, jdk, server, unknown);
      var classes = totals.computeIfAbsent(owner, key -> new HashMap<>());
      var counts = classes.computeIfAbsent(entry.name(), key -> new long[2]);
      counts[0] += entry.count();
      counts[1] += entry.bytes();
    }
    lang.send(sender, "raminfo.header", Map.of("total", mb(all)));
    var ranked = new ArrayList<>(owners);
    ranked.sort(Comparator.comparingLong((Owner o) -> sum(totals.get(o))).reversed());
    int shown = 0;
    for (Owner owner : ranked) {
      long bytes = sum(totals.get(owner));
      if (bytes <= 0 || shown >= TOP_PLUGINS) break;
      shown++;
      lang.send(
          sender,
          "raminfo.plugin",
          Map.of("plugin", owner.name(), "size", mb(bytes), "percent", percent(bytes, all)));
      var classes = new ArrayList<>(totals.get(owner).entrySet());
      classes.sort((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));
      for (int i = 0; i < TOP_CLASSES && i < classes.size(); i++) {
        var c = classes.get(i);
        lang.send(
            sender,
            "raminfo.class",
            Map.of("name", simple(c.getKey()), "count", Long.toString(c.getValue()[0]), "size", mb(c.getValue()[1])));
      }
    }
    for (Owner group : List.of(server, jdk, unknown)) {
      long bytes = sum(totals.get(group));
      if (bytes > 0)
        lang.send(sender, "raminfo.group-" + group.name(), Map.of("size", mb(bytes), "percent", percent(bytes, all)));
    }
    lang.send(sender, "raminfo.note");
  }

  /** The plugin with the longest matching package prefix, else the server, the JDK or "other". */
  private static Owner ownerOf(String className, List<Owner> owners, Owner jdk, Owner server, Owner unknown) {
    String name = className;
    while (name.startsWith("[")) name = name.substring(1);
    if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
    Owner best = null;
    for (Owner o : owners) if (name.startsWith(o.prefix()) && (best == null || o.prefix().length() > best.prefix().length())) best = o;
    if (best != null) return best;
    if (name.startsWith("java.") || name.startsWith("jdk.") || name.startsWith("sun.") || name.length() == 1 && !name.contains(".")) return jdk;
    if (name.startsWith("org.bukkit.")
        || name.startsWith("net.minecraft.")
        || name.startsWith("io.papermc.")
        || name.startsWith("com.mojang.")
        || name.startsWith("org.spigotmc.")
        || name.startsWith("it.unimi.")
        || name.startsWith("com.google.")
        || name.startsWith("net.kyori.")) return server;
    return unknown;
  }

  private static long sum(Map<String, long[]> classes) {
    if (classes == null) return 0;
    long total = 0;
    for (var counts : classes.values()) total += counts[1];
    return total;
  }

  /** {@code "   1:    12345    987654  [B (java.base@21)"} gives the class, its instances and its bytes; anything else is null. */
  static Entry parse(String line) {
    var parts = line.trim().split("\\s+");
    if (parts.length < 4 || !parts[0].endsWith(":")) return null;
    try {
      return new Entry(parts[3], Long.parseLong(parts[1]), Long.parseLong(parts[2]));
    } catch (NumberFormatException notARow) {
      return null;
    }
  }

  record Entry(String name, long count, long bytes) {}

  private record Owner(String name, String prefix) {}

  private static String simple(String className) {
    String name = className;
    int array = 0;
    while (name.startsWith("[")) {
      name = name.substring(1);
      array++;
    }
    if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
    name = switch (name) {
      case "B" -> "byte";
      case "C" -> "char";
      case "I" -> "int";
      case "J" -> "long";
      case "D" -> "double";
      case "F" -> "float";
      case "S" -> "short";
      case "Z" -> "boolean";
      default -> name.substring(name.lastIndexOf('.') + 1);
    };
    return name + "[]".repeat(array);
  }

  private static String mb(long bytes) {
    return String.format(Locale.ROOT, "%.1f", bytes / MB);
  }

  private static String percent(long part, long total) {
    return String.format(Locale.ROOT, "%.1f", total <= 0 ? 0 : 100.0 * part / total);
  }

  /** A 16-cell bar like the other Love* menus: green below 70 %, yellow below 90 %, red above. */
  private static String bar(double fraction) {
    int filled = (int) Math.round(Math.clamp(fraction, 0, 1) * 16);
    String color = fraction >= 0.9 ? "<red>" : fraction >= 0.7 ? "<yellow>" : "<green>";
    return "<dark_gray>[" + color + "█".repeat(filled) + "<dark_gray>" + "█".repeat(16 - filled) + "<dark_gray>]";
  }
}
