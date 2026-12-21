package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cross-platform headless CLI runner packaged inside the plugin jar ({@code java -jar worlds.jar ...}).
 * <p>
 * Runs completely outside Paper/Folia with zero Bukkit runtime dependency, ideal for scanning
 * and trimming very large (~900 GB) worlds without watchdog timeouts or live server impact.
 */
@NullMarked
public final class TrimCli {
    private TrimCli() {
    }

    public static void main(final String[] args) {
        System.setProperty("java.awt.headless", "true");
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
            printUsage();
            return;
        }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "scan" -> runScan(parseArgs(args, 1));
                case "apply" -> runApply(parseArgs(args, 1));
                default -> {
                    System.err.println("Unknown subcommand: " + args[0]);
                    printUsage();
                    System.exit(1);
                }
            }
        } catch (final Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void runScan(final Map<String, String> opts) throws IOException {
        final var worldDir = Path.of(require(opts, "--world"));
        if (!Files.isDirectory(worldDir.resolve("region"))) {
            throw new IOException("No 'region' directory found in " + worldDir.toAbsolutePath()
                    + " (pass the dimension folder, e.g. world/dimensions/minecraft/overworld)");
        }
        final var key = opts.getOrDefault("--key", "minecraft:overworld");
        final var dataVersion = Integer.parseInt(require(opts, "--data-version"));
        final var playersDir = opts.containsKey("--players")
                ? Path.of(opts.get("--players"))
                : TrimScanner.resolvePlayerData(inferLevelDirectory(worldDir));
        final var inhabited = parseDurationSeconds(opts.getOrDefault("--inhabited", "5m")) * 20L;
        final var margin = Integer.parseInt(opts.getOrDefault("--margin", "2"));
        final var all = opts.containsKey("--all");
        final var fullMap = opts.containsKey("--full-map");
        final var debug = opts.containsKey("--debug");
        final var resume = opts.containsKey("--resume");
        final var threads = Integer.parseInt(opts.getOrDefault("--threads", "0"));
        final var regionRadius = Integer.parseInt(opts.getOrDefault("--region-radius", "0"));
        final var outBase = Path.of(opts.getOrDefault("--out", key.replaceAll("[^a-zA-Z0-9._-]", "_")));
        final var planFile = outBase.toString().endsWith(".plan") ? outBase : Path.of(outBase + ".plan");
        final var checkpointFile = Path.of(planFile + ".part");
        final var mapFile = Path.of(outBase + ".png");
        final var debugFile = Path.of(outBase + "-debug.txt");

        final var levelDat = inferLevelDirectory(worldDir).resolve("level.dat");
        final var spawnChunk = TrimScanner.readWorldSpawn(levelDat, worldDir, key);
        final var effectiveThreads = threads > 0 ? threads : TrimResources.autoScanThreads(true);

        System.out.println("Worlds Trim CLI - SCAN");
        System.out.println("  World:        " + worldDir.toAbsolutePath());
        System.out.println("  Players:      " + playersDir.toAbsolutePath());
        System.out.println("  Key:          " + key);
        System.out.println("  DataVersion:  " + dataVersion);
        System.out.println("  Options:      inhabited=" + (inhabited / 20) + "s, margin=" + margin + ", all=" + all);
        System.out.println("  Resources:    threads=" + effectiveThreads + ", maxHeap=" + RegionWriter.formatBytes(Runtime.getRuntime().maxMemory()));
        System.out.println("  Plan output:  " + planFile.toAbsolutePath());
        if (resume) System.out.println("  Resume from:  " + checkpointFile.toAbsolutePath());
        if (regionRadius > 0) System.out.println("  Region limit: +-" + regionRadius);

        final var collector = debug ? new TrimDebugCollector() : null;
        final var startNanos = System.nanoTime();
        final var lastPercent = new AtomicInteger(-1);
        final var options = new TrimOptions(inhabited, margin, all);
        final var config = new TrimScanner.ScanConfig(threads, regionRadius, checkpointFile, resume, planFile, true);

        final var scan = TrimScanner.scan(worldDir, playersDir, key, spawnChunk, options, dataVersion, (done, total) -> {
            if (total <= 0) return;
            final var pct = (int) (done * 100L / total);
            final var prev = lastPercent.get();
            if (pct <= prev || lastPercent.accumulateAndGet(pct, Math::max) != pct) return;
            if (pct % 5 == 0 || pct == 100) {
                System.out.printf(Locale.ROOT, "  Scanning: %3d%%  (ETA %s, heap %d%%)%n",
                        pct, formatEta(done, total, System.nanoTime() - startNanos), TrimResources.heapUsagePercent());
            }
        }, collector, config);

        final var plan = scan.plan();
        final var speed = scan.millis() > 0
                ? (scan.bytes() / (1024d * 1024d)) / (scan.millis() / 1000d)
                : 0d;

        System.out.println();
        System.out.printf(Locale.ROOT, "Scanned: %d chunks across %d regions in %d ms (%.1f MB/s)%n",
                scan.totalChunks(), scan.regions(), scan.millis(), speed);
        System.out.println("Keep:    " + plan.kept() + " chunks");
        for (final var cat : TrimPlan.Category.values()) {
            if (!cat.kept()) continue;
            final var c = plan.count(cat);
            if (c > 0) System.out.println("  - " + cat.name() + ": " + c);
        }
        System.out.printf(Locale.ROOT, "Trim:    %d chunks (est. %s freed)%n",
                plan.count(TrimPlan.Category.TRIM), RegionWriter.formatBytes(plan.trimBytes()));
        System.out.println("Plan saved to: " + planFile.toAbsolutePath());

        if (!plan.warnings().isEmpty()) {
            System.out.println("Warnings: " + plan.warnings());
            if (!plan.ignoredPluginKeys().isEmpty()) {
                System.out.println("Ignored blanket keys: " + plan.ignoredPluginKeys());
            }
        }
        if (!scan.unreadableSamples().isEmpty()) {
            System.out.println("Sample unreadable chunks (" + scan.unreadable() + " total): " + scan.unreadableSamples());
        }

        if (collector != null) {
            collector.writeReport(debugFile, key, scan, options, dataVersion);
            System.out.println("Debug report saved to: " + debugFile.toAbsolutePath());
        }
        if (plan.table() != null) {
            try {
                final var rendered = TrimMapRenderer.render(plan.table(), mapFile, fullMap);
                if (rendered.written()) {
                    System.out.println("Map saved to: " + mapFile.toAbsolutePath()
                            + (rendered.croppedOutliers() > 0 ? " (" + rendered.croppedOutliers() + " outlier chunks cropped)" : ""));
                }
            } catch (final IOException | RuntimeException | LinkageError e) {
                System.err.println("Warning: Failed to render PNG map (plan file is unaffected): " + e.getMessage());
            }
        }
    }

    private static void runApply(final Map<String, String> opts) throws IOException {
        final var worldDir = Path.of(require(opts, "--world"));
        final var planPath = Path.of(require(opts, "--plan"));
        final var dryRun = opts.containsKey("--dry-run");
        final var threads = Integer.parseInt(opts.getOrDefault("--threads", "0"));
        final var effectiveThreads = threads > 0 ? threads : TrimResources.autoWriteThreads(true);

        if (!Files.isDirectory(worldDir)) throw new IOException("World directory not found: " + worldDir);
        if (!Files.isRegularFile(planPath)) throw new IOException("Plan file not found: " + planPath);

        if (!dryRun && TrimResources.isSessionLocked(worldDir)) {
            throw new IOException("session.lock is held by a running server! Stop the server before applying a trim.");
        }

        final var plan = TrimPlanFile.read(planPath);
        System.out.println("Worlds Trim CLI - APPLY" + (dryRun ? " (DRY RUN)" : ""));
        System.out.println("  World:          " + worldDir.toAbsolutePath());
        System.out.println("  Plan:           " + planPath.toAbsolutePath() + " (" + plan.worldKey() + ")");
        System.out.println("  Regions queued: " + plan.regions().size());
        System.out.println("  Chunks queued:  " + plan.totalTrimChunks());
        System.out.println("  Threads:        " + effectiveThreads);

        if (dryRun) {
            var unmodified = 0;
            var modified = 0;
            for (final var entry : plan.regions().entrySet()) {
                final var rx = ChunkFacts.keyX(entry.getKey());
                final var rz = ChunkFacts.keyZ(entry.getKey());
                final var regionPath = worldDir.resolve("region").resolve("r." + rx + "." + rz + ".mca");
                if (!Files.isRegularFile(regionPath)) continue;
                final var mod = Files.getLastModifiedTime(regionPath).toMillis();
                if (mod == entry.getValue().lastModified()) unmodified++;
                else modified++;
            }
            System.out.println("Dry run complete: " + unmodified + " regions ready, " + modified + " skipped (modified since scan).");
            return;
        }

        final var largest = TrimResources.largestRegionFileSize(worldDir);
        final var usable = TrimResources.usableSpace(worldDir);
        final var needed = largest * effectiveThreads * 2L;
        if (usable > 0 && needed > 0 && usable < needed) {
            throw new IOException("Insufficient free space for temp region files: "
                    + RegionWriter.formatBytes(usable) + " free, need at least " + RegionWriter.formatBytes(needed));
        }

        final var startNanos = System.nanoTime();
        final var lastPercent = new AtomicInteger(-1);
        final var result = RegionWriter.trimWithPlan(worldDir, plan, effectiveThreads, (done, total, removed, freed) -> {
            if (total <= 0) return;
            final var pct = (int) (done * 100L / total);
            final var prev = lastPercent.get();
            if (pct <= prev || lastPercent.accumulateAndGet(pct, Math::max) != pct) return;
            if (pct % 5 == 0 || pct == 100) {
                System.out.printf(Locale.ROOT, "  Trimming: %3d%% (%d/%d files, removed %d chunks, freed %s, ETA %s)%n",
                        pct, done, total, removed, RegionWriter.formatBytes(freed),
                        formatEta(done, total, System.nanoTime() - startNanos));
            }
        });

        System.out.printf(Locale.ROOT, "%nDone! Removed %d chunks across %d regions (%d deleted, %d skipped modified, %d skipped corrupt), freed %s.%n",
                result.chunksRemoved(), result.regionsTouched(), result.regionsDeleted(),
                result.regionsSkippedModified(), result.regionsSkippedCorrupt(), RegionWriter.formatBytes(result.bytesFreed()));
    }

    private static Path inferLevelDirectory(final Path worldDir) {
        final var abs = worldDir.toAbsolutePath().normalize();
        // world/dimensions/<ns>/<name> -> world
        if (abs.getParent() != null && abs.getParent().getParent() != null
                && abs.getParent().getParent().getFileName() != null
                && abs.getParent().getParent().getFileName().toString().equals("dimensions")) {
            final var root = abs.getParent().getParent().getParent();
            if (root != null) return root;
        }
        return abs;
    }

    private static Map<String, String> parseArgs(final String[] args, final int start) {
        final var map = new HashMap<String, String>();
        for (var i = start; i < args.length; i++) {
            final var token = args[i];
            if (!token.startsWith("--")) continue;
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                map.put(token, args[++i]);
            } else {
                map.put(token, "true");
            }
        }
        return map;
    }

    private static String require(final Map<String, String> opts, final String key) {
        final var value = opts.get(key);
        if (value == null || value.isBlank() || value.equals("true")) {
            throw new IllegalArgumentException("Missing required argument: " + key);
        }
        return value;
    }

    private static long parseDurationSeconds(final String raw) {
        if (raw.endsWith("h")) return Duration.ofHours(Long.parseLong(raw.substring(0, raw.length() - 1))).toSeconds();
        if (raw.endsWith("m")) return Duration.ofMinutes(Long.parseLong(raw.substring(0, raw.length() - 1))).toSeconds();
        if (raw.endsWith("s")) return Long.parseLong(raw.substring(0, raw.length() - 1));
        return Long.parseLong(raw);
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

    private static void printUsage() {
        System.out.println("Worlds Trim CLI (cross-platform standalone mode)");
        System.out.println("Usage:");
        System.out.println("  java -jar worlds.jar scan  --world <dir> --data-version <n> [options]");
        System.out.println("      --key <minecraft:overworld>   world key (default: minecraft:overworld)");
        System.out.println("      --players <dir>               player data folder (auto-detected if omitted)");
        System.out.println("      --inhabited <5m>              inhabited threshold (default: 5m)");
        System.out.println("      --margin <2>                  chunk margin around kept chunks (default: 2)");
        System.out.println("      --all                         also trim current-version chunks");
        System.out.println("      --threads <n>                 worker threads (0 = auto)");
        System.out.println("      --region-radius <r>           scan only regions within +-r (0 = all)");
        System.out.println("      --resume                      resume from <out>.plan.part checkpoint");
        System.out.println("      --debug                       write detailed -debug.txt report");
        System.out.println("      --full-map                    disable outlier auto-zoom on PNG");
        System.out.println("      --out <prefix>                output prefix for .plan, .png, -debug.txt");
        System.out.println("  java -jar worlds.jar apply --world <dir> --plan <file.plan> [options]");
        System.out.println("      --threads <n>                 writer threads (0 = auto)");
        System.out.println("      --dry-run                     verify plan timestamps without modifying files");
    }
}
