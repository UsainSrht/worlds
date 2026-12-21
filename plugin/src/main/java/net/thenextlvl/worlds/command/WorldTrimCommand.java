package net.thenextlvl.worlds.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.thenextlvl.worlds.OperationScheduler;
import net.thenextlvl.worlds.WorldOperationException;
import net.thenextlvl.worlds.WorldsPlugin;
import net.thenextlvl.worlds.command.argument.CommandOptionsArgument;
import net.thenextlvl.worlds.command.argument.DurationArgumentType;
import net.thenextlvl.worlds.command.brigadier.SimpleCommand;
import net.thenextlvl.worlds.event.WorldTrimEvent;
import net.thenextlvl.worlds.trim.ChunkFacts;
import net.thenextlvl.worlds.trim.RegionWriter;
import net.thenextlvl.worlds.trim.TrimDebugCollector;
import net.thenextlvl.worlds.trim.TrimMapRenderer;
import net.thenextlvl.worlds.trim.TrimOptions;
import net.thenextlvl.worlds.trim.TrimPlan;
import net.thenextlvl.worlds.trim.TrimPlanFile;
import net.thenextlvl.worlds.trim.TrimResources;
import net.thenextlvl.worlds.trim.TrimScanner;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static net.thenextlvl.worlds.command.WorldCommand.worldArgument;
import static net.thenextlvl.worlds.event.WorldActionScheduledEvent.ActionType.TRIM;

/**
 * Previews or trims unused chunks of a world so they regenerate with the current version.
 * <p>
 * By default this is strictly read-only. Modifying files requires {@code --apply --confirm}
 * (or {@code --schedule} for the overworld) and the {@code worlds.command.trim.apply} permission.
 */
@NullMarked
final class WorldTrimCommand extends SimpleCommand {
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final String APPLY_PERMISSION = "worlds.command.trim.apply";
    private static final int MAX_LISTED_KEYS = 10;
    private static final Set<Key> ACTIVE = ConcurrentHashMap.newKeySet();

    private WorldTrimCommand(final WorldsPlugin plugin) {
        super(plugin, "trim", "worlds.command.trim");
    }

    public static ArgumentBuilder<CommandSourceStack, ?> create(final WorldsPlugin plugin) {
        final var command = new WorldTrimCommand(plugin);
        return command.create().then(command.trim());
    }

    private RequiredArgumentBuilder<CommandSourceStack, World> trim() {
        final var options = new LinkedHashMap<String, @Nullable ArgumentType<?>>();
        options.put("--inhabited", DurationArgumentType.duration(Duration.ofSeconds(1)));
        options.put("--margin", IntegerArgumentType.integer(0, 16));
        options.put("--threads", IntegerArgumentType.integer(1, 64));
        options.put("--region-radius", IntegerArgumentType.integer(1, 10000));
        options.put("--plan", StringArgumentType.word());
        options.put("--all", null);
        options.put("--full-map", null);
        options.put("--debug", null);
        options.put("--resume", null);
        options.put("--apply", null);
        options.put("--confirm", null);
        options.put("--schedule", null);
        options.put("--no-backup", null);
        return worldArgument(plugin)
                .then(Commands.argument("options", new CommandOptionsArgument(options)).executes(this))
                .executes(this);
    }

    @Override
    public int run(final CommandContext<CommandSourceStack> context) {
        final var sender = context.getSource().getSender();
        final var world = context.getArgument("world", World.class);
        final var parsed = tryGetArgument(context, "options", CommandOptionsArgument.Options.class)
                .orElseGet(CommandOptionsArgument.Options::new);

        final var options = new TrimOptions(
                parsed.getArgument("--inhabited", Duration.class)
                        .map(duration -> duration.toSeconds() * 20).orElse(TrimOptions.DEFAULT_INHABITED_TICKS),
                parsed.getArgument("--margin", Integer.class).orElse(TrimOptions.DEFAULT_MARGIN),
                parsed.contains("--all")
        );
        final var fullMap = parsed.contains("--full-map");
        final var debug = parsed.contains("--debug");
        final var resume = parsed.contains("--resume");
        final var threads = parsed.getArgument("--threads", Integer.class).orElse(0);
        final var regionRadius = parsed.getArgument("--region-radius", Integer.class).orElse(0);
        final var planName = parsed.getArgument("--plan", String.class).orElse(null);
        final var apply = parsed.contains("--apply");
        final var confirm = parsed.contains("--confirm");
        final var schedule = parsed.contains("--schedule");
        final var backup = !parsed.contains("--no-backup");
        final var placeholder = Placeholder.parsed("world", world.key().asString());

        if ((apply || schedule) && !sender.hasPermission(APPLY_PERMISSION)) {
            plugin.bundle().sendMessage(sender, "world.trim.no-permission");
            return 0;
        }

        if (schedule) {
            if (plugin.getScheduler().cancel(world.key(), TRIM)) {
                plugin.bundle().sendMessage(sender, "world.trim.schedule-cancelled", placeholder);
                return SINGLE_SUCCESS;
            }
            if (planName != null) {
                final var trimRoot = plugin.getDataPath().resolve("trim").toAbsolutePath().normalize();
                final var resolvedPlan = trimRoot.resolve(planName).normalize();
                if (!resolvedPlan.startsWith(trimRoot) || !java.nio.file.Files.isRegularFile(resolvedPlan)) {
                    plugin.bundle().sendMessage(sender, "world.trim.plan-missing",
                            Placeholder.parsed("name", planName));
                    return 0;
                }
            }
            final var scheduled = plugin.getScheduler().schedule(new OperationScheduler.TrimOperation(
                    world.key(), options.inhabitedTicks(), options.margin(), options.all(), backup, planName
            ));
            if (scheduled) plugin.bundle().sendMessage(sender, "world.trim.scheduled", placeholder);
            else CommandFailureHandler.handle(plugin, sender, new WorldOperationException(
                    WorldOperationException.Reason.EVENT_CANCELLED
            ));
            return SINGLE_SUCCESS;
        }

        if (apply && !confirm) {
            plugin.bundle().sendMessage(sender, "command.confirmation",
                    Placeholder.parsed("action", "/" + context.getInput()),
                    Placeholder.parsed("confirmation", "/" + context.getInput() + " --confirm"));
            return 0;
        }

        if (apply && plugin.levelView().isOverworld(world)) {
            CommandFailureHandler.handle(plugin, sender, new WorldOperationException(
                    WorldOperationException.Reason.TRIM_REQUIRES_SCHEDULING
            ), placeholder);
            return 0;
        }

        if (!ACTIVE.add(world.key())) {
            plugin.bundle().sendMessage(sender, "world.trim.busy", placeholder);
            return 0;
        }

        final var spawn = world.getSpawnLocation();
        final var spawnChunk = ChunkFacts.key(spawn.getBlockX() >> 4, spawn.getBlockZ() >> 4);
        final var dataVersion = plugin.handler().getDataVersion();
        final var playerData = TrimScanner.resolvePlayerData(plugin.getServer().getLevelDirectory());
        final var worldPath = world.getWorldPath();

        plugin.bundle().sendMessage(sender, "world.trim.scanning", placeholder);

        // flush chunks to disk so the scan sees the latest saved state
        plugin.save(world, true).whenComplete((ignored, throwable) -> {
            if (throwable != null) {
                plugin.getComponentLogger().warn("Failed to save {} before scanning", world.key(), throwable);
            }
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                if (apply) {
                    applyTrim(sender, world, worldPath, playerData, spawnChunk, options, dataVersion, backup, fullMap, debug, threads, regionRadius, resume);
                } else {
                    try {
                        scan(sender, world.key().asString(), worldPath, playerData, spawnChunk, options, dataVersion, fullMap, debug, threads, regionRadius, resume);
                    } finally {
                        ACTIVE.remove(world.key());
                    }
                }
            });
        });
        return SINGLE_SUCCESS;
    }

    private TrimScanner.@Nullable Scan scan(final CommandSender sender, final String key, final Path worldPath,
                                            final Path playerData, final long spawnChunk,
                                            final TrimOptions options, final int dataVersion,
                                            final boolean fullMap, final boolean debugEnabled,
                                            final int threads, final int regionRadius, final boolean resume) {
        final var placeholder = Placeholder.parsed("world", key);
        final var isPlayer = sender instanceof Player;
        final var bar = isPlayer ? BossBar.bossBar(Component.empty(), 0, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS) : null;
        final var progress = progress(sender, placeholder, bar);
        if (bar != null) sender.showBossBar(bar);

        final var safeName = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        final var trimDir = plugin.getDataPath().resolve("trim");
        final var planPath = regionRadius == 0 ? trimDir.resolve(safeName + ".plan") : null;
        final var checkpointPath = regionRadius == 0 ? trimDir.resolve(safeName + ".plan.part") : null;
        final var config = new TrimScanner.ScanConfig(threads, regionRadius, checkpointPath, resume, planPath, false);

        final var collector = debugEnabled ? new TrimDebugCollector() : null;
        final TrimScanner.Scan scan;
        try {
            scan = TrimScanner.scan(worldPath, playerData, key, spawnChunk, options, dataVersion, progress, collector, config);
        } catch (final IOException | RuntimeException e) {
            if (bar != null) sender.hideBossBar(bar);
            plugin.getComponentLogger().warn("Failed to scan {} for trimming", key, e);
            plugin.bundle().sendMessage(sender, "world.trim.failed", placeholder);
            return null;
        }

        if (bar != null) sender.hideBossBar(bar);
        if (scan.totalChunks() == 0) {
            plugin.bundle().sendMessage(sender, "world.trim.empty", placeholder);
            return null;
        }

        reportScan(sender, key, placeholder, scan, options);
        if (planPath != null) {
            plugin.bundle().sendMessage(sender, "world.trim.plan-saved",
                    Placeholder.parsed("path", planPath.toString()),
                    Placeholder.parsed("name", planPath.getFileName().toString()));
        }
        if (collector != null) reportDebug(sender, key, scan, options, dataVersion, collector);
        writeMap(sender, key, scan.plan(), fullMap);
        return scan;
    }

    private void reportDebug(final CommandSender sender, final String key, final TrimScanner.Scan scan,
                             final TrimOptions options, final int dataVersion, final TrimDebugCollector debug) {
        final var impact = TrimDebugCollector.analyzeRegions(scan);
        final var versions = TrimDebugCollector.dataVersionHistogram(scan);
        final var versionSummary = versions.entrySet().stream()
                .limit(5)
                .map(e -> e.getKey() + " (" + e.getValue() + ")")
                .collect(Collectors.joining(", "));

        plugin.bundle().sendMessage(sender, "world.trim.debug.regions",
                Placeholder.parsed("compacted", String.valueOf(impact.compacted())),
                Placeholder.parsed("deleted", String.valueOf(impact.deleted())),
                Placeholder.parsed("untouched", String.valueOf(impact.untouched())));
        if (!versionSummary.isEmpty()) {
            plugin.bundle().sendMessage(sender, "world.trim.debug.versions",
                    Placeholder.parsed("versions", versionSummary));
        }
        sendTopBuckets(sender, "world.trim.debug.plugin-tags", debug.pluginTags());
        sendTopBuckets(sender, "world.trim.debug.built-triggers", debug.builtTriggers());
        sendTopBuckets(sender, "world.trim.debug.entity-triggers", debug.entityTriggers());
        sendTopBuckets(sender, "world.trim.debug.poi-triggers", debug.poiTriggers());

        final var name = key.replaceAll("[^a-zA-Z0-9._-]", "_") + "-" + FORMATTER.format(LocalDateTime.now()) + "-debug.txt";
        final var file = plugin.getDataPath().resolve("trim").resolve(name);
        try {
            debug.writeReport(file, key, scan, options, dataVersion);
            plugin.bundle().sendMessage(sender, "world.trim.debug.saved", Placeholder.parsed("path", file.toString()));
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to write the trim debug report for {}", key, e);
        }
    }

    private void sendTopBuckets(final CommandSender sender, final String messageKey,
                                final java.util.Map<String, TrimDebugCollector.Bucket> map) {
        if (map.isEmpty()) return;
        final var summary = map.entrySet().stream()
                .sorted(java.util.Comparator.<java.util.Map.Entry<String, TrimDebugCollector.Bucket>>comparingLong(e -> e.getValue().count()).reversed()
                        .thenComparing(java.util.Map.Entry::getKey))
                .limit(MAX_LISTED_KEYS)
                .map(e -> e.getKey() + " (" + e.getValue().count() + ")")
                .collect(Collectors.joining(", "));
        plugin.bundle().sendMessage(sender, messageKey, Placeholder.parsed("entries", summary));
    }

    private void reportScan(final CommandSender sender, final String key, final TagResolver placeholder,
                            final TrimScanner.Scan scan, final TrimOptions options) {
        final var plan = scan.plan();
        final var mbPerSec = scan.millis() > 0
                ? String.format(Locale.ROOT, "%.1f", (scan.bytes() / (1024d * 1024d)) / (scan.millis() / 1000d))
                : "∞";

        plugin.bundle().sendMessage(sender, "world.trim.header", placeholder);
        plugin.bundle().sendMessage(sender, "world.trim.scanned",
                Placeholder.parsed("chunks", String.valueOf(scan.totalChunks())),
                Placeholder.parsed("regions", String.valueOf(scan.regions())),
                Placeholder.parsed("time", String.valueOf(scan.millis())),
                Placeholder.parsed("speed", mbPerSec));
        plugin.bundle().sendMessage(sender, "world.trim.keep",
                Placeholder.parsed("chunks", String.valueOf(plan.kept())));

        final var reasons = Arrays.stream(TrimPlan.Category.values())
                .filter(TrimPlan.Category::kept)
                .filter(category -> plan.count(category) > 0)
                .toList();
        for (var index = 0; index < reasons.size(); index++) {
            final var category = reasons.get(index);
            plugin.bundle().sendMessage(sender, "world.trim.reason." + category.name().toLowerCase(Locale.ROOT),
                    Placeholder.parsed("tree", index == reasons.size() - 1 ? "└" : "├"),
                    Placeholder.parsed("chunks", String.valueOf(plan.count(category))),
                    Placeholder.parsed("threshold", duration(options.inhabitedTicks() / 20)),
                    Placeholder.parsed("margin", String.valueOf(options.margin())));
        }

        plugin.bundle().sendMessage(sender, "world.trim.trim",
                Placeholder.parsed("chunks", String.valueOf(plan.count(TrimPlan.Category.TRIM))),
                Placeholder.parsed("size", WorldDiskCommand.format(plan.trimBytes())));

        if (!scan.unreadableSamples().isEmpty()) {
            plugin.getComponentLogger().warn("Sample unreadable chunks in {} ({} total): {}",
                    key, scan.unreadable(), scan.unreadableSamples());
        }

        if (!plan.customPluginKeys().isEmpty()) {
            final var summary = plan.customPluginKeys().entrySet().stream()
                    .limit(MAX_LISTED_KEYS)
                    .map(e -> e.getKey() + " (" + e.getValue() + ")")
                    .collect(Collectors.joining(", "));
            plugin.bundle().sendMessage(sender, "world.trim.custom-keys",
                    Placeholder.parsed("keys", summary));
            if (plan.customPluginKeys().size() > MAX_LISTED_KEYS) {
                plugin.getComponentLogger().info("All detected custom NBT keys for {}: {}", key, plan.customPluginKeys());
            }
        }

        for (final var warning : plan.warnings()) {
            if (warning == TrimPlan.Warning.PLUGIN_DATA_EVERYWHERE && !plan.ignoredPluginKeys().isEmpty()) {
                plugin.bundle().sendMessage(sender, "world.trim.warning.plugin-data-everywhere",
                        Placeholder.parsed("keys", String.join(", ", plan.ignoredPluginKeys())));
            } else {
                plugin.bundle().sendMessage(sender, "world.trim.warning."
                        + warning.name().toLowerCase(Locale.ROOT).replace('_', '-'));
            }
        }
    }

    private void applyTrim(final CommandSender sender, final World world, final Path worldPath,
                           final Path playerData, final long spawnChunk, final TrimOptions options,
                           final int dataVersion, final boolean backup, final boolean fullMap, final boolean debug,
                           final int threads, final int regionRadius, final boolean resume) {
        final var key = world.key();
        final var placeholder = Placeholder.parsed("world", key.asString());

        final var scan = scan(sender, key.asString(), worldPath, playerData, spawnChunk, options, dataVersion, fullMap, debug, threads, regionRadius, resume);
        if (scan == null || scan.plan().count(TrimPlan.Category.TRIM) == 0) {
            if (scan != null) plugin.bundle().sendMessage(sender, "world.trim.nothing", placeholder);
            ACTIVE.remove(key);
            return;
        }
        final var plan = scan.plan();

        plugin.supplyGlobal(() -> {
            if (!new WorldTrimEvent(world).callEvent()) {
                return CompletableFuture.failedFuture(new WorldOperationException(
                        WorldOperationException.Reason.EVENT_CANCELLED
                ).key(key));
            }
            final var players = List.copyOf(world.getPlayers());
            final var fallback = plugin.levelView().getOverworld().getSpawnLocation();

            final CompletableFuture<?> backupFuture = backup
                    ? plugin.createBackup(world, null).thenAccept(created ->
                            plugin.bundle().sendMessage(sender, "world.trim.backup-created",
                                    Placeholder.parsed("backup", created.name())))
                    : CompletableFuture.completedFuture(null);

            return backupFuture
                    .thenCompose(ignored -> CompletableFuture.allOf(players.stream()
                            .map(player -> player.teleportAsync(fallback, PlayerTeleportEvent.TeleportCause.PLUGIN))
                            .toArray(CompletableFuture[]::new)))
                    .thenCompose(ignored -> plugin.unload(world, true))
                    .thenCompose(unloaded -> {
                        if (!unloaded) {
                            return CompletableFuture.failedFuture(new WorldOperationException(
                                    WorldOperationException.Reason.UNLOAD_FAILED
                            ).key(key));
                        }
                        plugin.bundle().sendMessage(sender, "world.trim.applying", placeholder);
                        final var trimBar = sender instanceof Player
                                ? BossBar.bossBar(Component.empty(), 0, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS)
                                : null;
                        if (trimBar != null) sender.showBossBar(trimBar);
                        final var trimProgress = trimProgress(sender, placeholder, trimBar);
                        final var writeThreads = threads > 0 ? threads : TrimResources.autoWriteThreads(false);
                        return CompletableFuture.supplyAsync(() -> {
                            try {
                                return RegionWriter.trimDimension(worldPath, plan::shouldTrim, writeThreads, trimProgress);
                            } catch (final IOException e) {
                                throw new WorldOperationException(WorldOperationException.Reason.INTERNAL_ERROR, e).key(key);
                            } finally {
                                if (trimBar != null) sender.hideBossBar(trimBar);
                            }
                        }).handle((result, error) -> plugin.load(key).handle((reloaded, loadError) -> {
                            if (loadError != null) {
                                plugin.getComponentLogger().error("Failed to reload {} after trimming", key, loadError);
                            } else if (reloaded != null) {
                                players.forEach(player -> player.teleportAsync(
                                        reloaded.getSpawnLocation(), PlayerTeleportEvent.TeleportCause.PLUGIN));
                            }
                            if (error != null) throw error instanceof final RuntimeException re ? re : new RuntimeException(error);
                            return result;
                        })).thenCompose(future -> future);
                    });
        }).whenComplete((result, throwable) -> {
            ACTIVE.remove(key);
            if (throwable != null) {
                CommandFailureHandler.handle(plugin, sender, throwable, placeholder);
            } else if (result instanceof final RegionWriter.Result r) {
                if (r.regionsSkippedCorrupt() > 0) {
                    plugin.getComponentLogger().warn("Skipped {} region triad(s) with corrupt chunk headers while trimming {} (left untouched)",
                            r.regionsSkippedCorrupt(), key);
                }
                plugin.bundle().sendMessage(sender, "world.trim.applied",
                        placeholder,
                        Placeholder.parsed("chunks", String.valueOf(r.chunksRemoved())),
                        Placeholder.parsed("regions", String.valueOf(r.regionsTouched())),
                        Placeholder.parsed("deleted", String.valueOf(r.regionsDeleted())),
                        Placeholder.parsed("size", WorldDiskCommand.format(r.bytesFreed())));
            }
        });
    }

    /**
     * Updates a boss bar for players and logs every tenth percent for everyone else, throttled so the scan threads never wait
     */
    private TrimScanner.Progress progress(final CommandSender sender, final TagResolver placeholder, final @Nullable BossBar bar) {
        final var startNanos = System.nanoTime();
        final var lastUpdate = new AtomicLong();
        final var lastStep = new AtomicInteger();
        return (done, total) -> {
            final var percent = (int) (done * 100 / total);
            if (bar != null) {
                final var now = System.nanoTime();
                final var last = lastUpdate.get();
                if (done < total && now - last < 250_000_000L || !lastUpdate.compareAndSet(last, now)) return;
                final var eta = formatEta(done, total, now - startNanos);
                bar.progress(Math.min(1f, (float) done / total));
                bar.name(plugin.bundle().component("world.trim.progress", sender, placeholder,
                        Placeholder.parsed("percent", String.valueOf(percent)),
                        Placeholder.parsed("eta", eta)));
            } else {
                final var step = percent / 10;
                if (step == 0) return;
                final var prev = lastStep.get();
                if (step <= prev || lastStep.accumulateAndGet(step, Math::max) != step || prev >= step) return;
                final var eta = formatEta(done, total, System.nanoTime() - startNanos);
                plugin.bundle().sendMessage(sender, "world.trim.progress", placeholder,
                        Placeholder.parsed("percent", String.valueOf(step * 10)),
                        Placeholder.parsed("eta", eta));
            }
        };
    }

    private RegionWriter.Progress trimProgress(final CommandSender sender, final TagResolver placeholder, final @Nullable BossBar bar) {
        final var startNanos = System.nanoTime();
        final var lastUpdate = new AtomicLong();
        final var lastStep = new AtomicInteger();
        return (done, total, removed, freed) -> {
            if (total <= 0) return;
            final var percent = (int) (done * 100L / total);
            if (bar != null) {
                final var now = System.nanoTime();
                final var last = lastUpdate.get();
                if (done < total && now - last < 250_000_000L || !lastUpdate.compareAndSet(last, now)) return;
                final var eta = formatEta(done, total, now - startNanos);
                bar.progress(Math.min(1f, (float) done / total));
                bar.name(plugin.bundle().component("world.trim.applying-progress", sender, placeholder,
                        Placeholder.parsed("percent", String.valueOf(percent)),
                        Placeholder.parsed("done", String.valueOf(done)),
                        Placeholder.parsed("total", String.valueOf(total)),
                        Placeholder.parsed("size", WorldDiskCommand.format(freed)),
                        Placeholder.parsed("eta", eta)));
            } else {
                final var step = percent / 10;
                if (step == 0) return;
                final var prev = lastStep.get();
                if (step <= prev || lastStep.accumulateAndGet(step, Math::max) != step || prev >= step) return;
                final var eta = formatEta(done, total, System.nanoTime() - startNanos);
                plugin.bundle().sendMessage(sender, "world.trim.applying-progress", placeholder,
                        Placeholder.parsed("percent", String.valueOf(step * 10)),
                        Placeholder.parsed("done", String.valueOf(done)),
                        Placeholder.parsed("total", String.valueOf(total)),
                        Placeholder.parsed("size", WorldDiskCommand.format(freed)),
                        Placeholder.parsed("eta", eta));
            }
        };
    }

    private static String formatEta(final long done, final long total, final long elapsedNanos) {
        if (done >= total) return "0s";
        final var elapsedSeconds = elapsedNanos / 1_000_000_000d;
        if (done <= 0 || elapsedSeconds < 0.5) return "...";
        final var rate = done / elapsedSeconds;
        final var seconds = Math.max(0L, Math.round((total - done) / rate));
        if (seconds >= 3600) return (seconds / 3600) + "h " + ((seconds % 3600) / 60) + "m";
        if (seconds >= 60) return (seconds / 60) + "m " + (seconds % 60) + "s";
        return seconds + "s";
    }

    private void writeMap(final CommandSender sender, final String key, final TrimPlan plan, final boolean fullMap) {
        final var name = key.replaceAll("[^a-zA-Z0-9._-]", "_") + "-" + FORMATTER.format(LocalDateTime.now()) + ".png";
        final Path file = plugin.getDataPath().resolve("trim").resolve(name);
        try {
            final var rendered = plan.table() != null
                    ? TrimMapRenderer.render(plan.table(), file, fullMap)
                    : TrimMapRenderer.render(plan.categories(), file, fullMap);
            if (!rendered.written()) return;
            plugin.bundle().sendMessage(sender, "world.trim.map", Placeholder.parsed("path", file.toString()));
            if (rendered.croppedOutliers() > 0) {
                plugin.bundle().sendMessage(sender, "world.trim.map-cropped",
                        Placeholder.parsed("chunks", String.valueOf(rendered.croppedOutliers())));
            }
        } catch (final IOException | RuntimeException | LinkageError e) {
            plugin.getComponentLogger().warn("Failed to write the trim map for {}", key, e);
        }
    }

    private static String duration(final long seconds) {
        if (seconds % 3600 == 0 && seconds >= 3600) return seconds / 3600 + "h";
        if (seconds % 60 == 0 && seconds >= 60) return seconds / 60 + "m";
        return seconds + "s";
    }
}
