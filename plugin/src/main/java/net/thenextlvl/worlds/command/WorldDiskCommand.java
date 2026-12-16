package net.thenextlvl.worlds.command;

import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.thenextlvl.worlds.WorldsPlugin;
import net.thenextlvl.worlds.command.brigadier.SimpleCommand;
import org.bukkit.command.CommandSender;
import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

@NullMarked
final class WorldDiskCommand extends SimpleCommand {
    /**
     * Files and folders outside of worlds are only listed if they are at least this big
     */
    private static final long SIGNIFICANT_SIZE = 1024L * 1024L * 1024L;

    private WorldDiskCommand(final WorldsPlugin plugin) {
        super(plugin, "disk", "worlds.command.disk");
    }

    public static ArgumentBuilder<CommandSourceStack, ?> create(final WorldsPlugin plugin) {
        final var command = new WorldDiskCommand(plugin);
        return command.create().executes(command);
    }

    @Override
    public int run(final CommandContext<CommandSourceStack> context) {
        final var sender = context.getSource().getSender();
        // resolving paths touches the server, walking folders can be slow
        final var worlds = collectWorlds();
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> report(sender, worlds));
        return SINGLE_SUCCESS;
    }

    private void report(final CommandSender sender, final Map<Path, WorldEntry> worlds) {
        final var root = plugin.getServer().getWorldContainer().toPath().toAbsolutePath().normalize();
        final var pluginsPath = plugin.getDataPath().toAbsolutePath().normalize().getParent();

        plugin.bundle().sendMessage(sender, "world.disk.header");
        try {
            final var store = Files.getFileStore(root);
            final var total = store.getTotalSpace();
            final var free = store.getUsableSpace();
            plugin.bundle().sendMessage(sender, "world.disk.total", Placeholder.parsed("size", format(total)));
            plugin.bundle().sendMessage(sender, "world.disk.free", Placeholder.parsed("size", format(free)));
            plugin.bundle().sendMessage(sender, "world.disk.used", Placeholder.parsed("size", format(total - free)));
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to read disk space of {}", root, e);
        }
        if (pluginsPath != null) plugin.bundle().sendMessage(sender, "world.disk.plugins",
                Placeholder.parsed("size", format(sizeOf(pluginsPath))));

        final var sizes = new ArrayList<Sized>();
        var sum = 0L;
        for (final var entry : worlds.entrySet()) {
            final var size = sizeOf(entry.getKey());
            sum += size;
            sizes.add(new Sized(entry.getValue().name(), entry.getValue().state().key, size));
        }
        sizes.sort(Comparator.comparingLong(Sized::size).reversed());
        plugin.bundle().sendMessage(sender, "world.disk.worlds",
                Placeholder.parsed("amount", String.valueOf(sizes.size())),
                Placeholder.parsed("size", format(sum)));
        send(sender, sizes);

        final var others = new ArrayList<Sized>();
        collectOthers(root, worlds.keySet(), pluginsPath, others);
        if (others.isEmpty()) return;
        others.sort(Comparator.comparingLong(Sized::size).reversed());
        plugin.bundle().sendMessage(sender, "world.disk.other",
                Placeholder.parsed("threshold", format(SIGNIFICANT_SIZE)));
        send(sender, others);
    }

    private void send(final CommandSender sender, final List<Sized> entries) {
        for (var index = 0; index < entries.size(); index++) {
            final var entry = entries.get(index);
            plugin.bundle().sendMessage(sender, entry.key(),
                    Placeholder.parsed("tree", index == entries.size() - 1 ? "└" : "├"),
                    Placeholder.parsed("name", entry.name()),
                    Placeholder.parsed("size", format(entry.size())));
        }
    }

    /**
     * Collects significant entries that are neither worlds nor the plugins folder.
     * Folders that contain worlds are descended into instead of being counted.
     */
    private void collectOthers(final Path directory, final Set<Path> worlds, final Path pluginsPath, final List<Sized> others) {
        try (final Stream<Path> children = Files.list(directory)) {
            for (final var child : children.toList()) {
                final var path = child.toAbsolutePath().normalize();
                if (worlds.contains(path) || path.equals(pluginsPath)) continue;
                if (worlds.stream().anyMatch(world -> world.startsWith(path))) {
                    collectOthers(path, worlds, pluginsPath, others);
                    continue;
                }
                final var size = sizeOf(path);
                if (size < SIGNIFICANT_SIZE) continue;
                final var name = Files.isDirectory(path) ? path.getFileName() + "/" : path.getFileName().toString();
                others.add(new Sized(name, "world.disk.entry", size));
            }
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to list {}", directory, e);
        }
    }

    private Map<Path, WorldEntry> collectWorlds() {
        final var worlds = new LinkedHashMap<Path, WorldEntry>();
        final var root = plugin.getServer().getWorldContainer().toPath();

        plugin.getServer().getWorlds().forEach(world -> worlds.putIfAbsent(
                world.getWorldPath().toAbsolutePath().normalize(),
                new WorldEntry(world.key().asString(), State.LOADED)));
        plugin.getWorldRegistry().worlds().forEach(key -> worlds.putIfAbsent(
                plugin.resolveLevelDirectory(key).toAbsolutePath().normalize(),
                new WorldEntry(key.asString(), State.UNLOADED)));
        try (final var legacy = plugin.legacyWorldRegistry().listEntries(root);
             final var modern = plugin.modernWorldRegistry().listEntries(root)) {
            Stream.concat(
                    legacy.map(entry -> Map.entry(entry.getKey(), entry.getValue().key())),
                    modern.map(entry -> Map.entry(entry.getKey(), entry.getValue().key()))
            ).forEach(entry -> worlds.putIfAbsent(
                    entry.getKey().toAbsolutePath().normalize(),
                    new WorldEntry(entry.getValue().asString(), State.UNIMPORTED)));
        } catch (final IOException ignored) {
        }

        // drop paths that don't exist (registered but never created) and nested duplicates
        worlds.keySet().removeIf(path -> !Files.exists(path));
        return worlds;
    }

    private long sizeOf(final Path path) {
        try {
            return WorldInfoCommand.getSize(path);
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to get size of {}", path, e);
            return 0;
        }
    }

    private static String format(final long bytes) {
        if (bytes < 1024) return bytes + " B";
        final var units = new String[]{"KB", "MB", "GB", "TB", "PB"};
        var value = bytes / 1024d;
        var unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024d;
            unit++;
        }
        return String.format(Locale.ROOT, "%.2f %s", value, units[unit]);
    }

    private enum State {
        LOADED("world.disk.world"),
        UNLOADED("world.disk.world.unloaded"),
        UNIMPORTED("world.disk.world.unimported");

        private final String key;

        State(final String key) {
            this.key = key;
        }
    }

    private record WorldEntry(String name, State state) {
    }

    private record Sized(String name, String key, long size) {
    }
}
