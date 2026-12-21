package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Low-memory, streaming binary scanner designed to handle worlds from a few MB up to ~900 GB
 * (&lt; 1 GB heap via {@link RegionTable}, zero per-chunk {@link ChunkFacts} retention,
 * dynamic blanket-key suppression, and optional checkpoint/resume).
 */
@NullMarked
public final class TrimScanner {
    private static final String NO_NAMESPACE_OVERWORLD = "minecraft:overworld";
    private static final long CHECKPOINT_INTERVAL_NANOS = 60_000_000_000L;

    private TrimScanner() {
    }

    /**
     * Tunable scan options (all default safely via {@link TrimResources} auto-detection).
     */
    public record ScanConfig(int threads, int regionRadius,
                             @Nullable Path checkpointPath, boolean resume,
                             @Nullable Path planOutputPath, boolean standalone) {
        public static final ScanConfig DEFAULT = new ScanConfig(0, 0, null, false, null, false);
    }

    public record Scan(TrimPlan plan, Collection<ChunkFacts> chunks, int regions, int unreadable,
                       long millis, long bytes, List<String> unreadableSamples,
                       long totalChunks, Map<Integer, Long> dataVersions, Map<Long, Long> regionSizes) {
        public Scan(final TrimPlan plan, final Collection<ChunkFacts> chunks, final int regions,
                    final int unreadable, final long millis) {
            this(plan, chunks, regions, unreadable, millis, 0, List.of(),
                    plan.totalChunks(), Map.of(), Map.of());
        }

        public Scan(final TrimPlan plan, final Collection<ChunkFacts> chunks, final int regions,
                    final int unreadable, final long millis, final long bytes) {
            this(plan, chunks, regions, unreadable, millis, bytes, List.of(),
                    plan.totalChunks(), Map.of(), Map.of());
        }

        public Scan(final TrimPlan plan, final Collection<ChunkFacts> chunks, final int regions,
                    final int unreadable, final long millis, final long bytes,
                    final List<String> unreadableSamples) {
            this(plan, chunks, regions, unreadable, millis, bytes, unreadableSamples,
                    plan.totalChunks(), Map.of(), Map.of());
        }
    }

    @FunctionalInterface
    public interface Progress {
        Progress NONE = (done, total) -> {
        };

        void update(long done, long total);
    }

    /**
     * Lock-free per-region 1024-bit mask (128 bytes/region, &le; 50 MB across an entire 900 GB world)
     * tracking every chunk carrying a specific unknown direct NBT key without premature cap eviction.
     */
    private static final class RegionBitSet {
        private final ConcurrentHashMap<Long, AtomicLongArray> regions = new ConcurrentHashMap<>();

        void set(final int chunkX, final int chunkZ) {
            final var rkey = ChunkFacts.key(chunkX >> 5, chunkZ >> 5);
            final var idx = RegionReader.index(chunkX & 31, chunkZ & 31);
            final var words = regions.computeIfAbsent(rkey, ignored -> new AtomicLongArray(16));
            final var wordIdx = idx >>> 6;
            final var bit = 1L << (idx & 63);
            while (true) {
                final var current = words.get(wordIdx);
                if ((current & bit) != 0) return;
                if (words.compareAndSet(wordIdx, current, current | bit)) return;
            }
        }

        void restore(final Map<Long, long[]> saved) {
            saved.forEach((rkey, rawWords) -> {
                final var arr = regions.computeIfAbsent(rkey, ignored -> new AtomicLongArray(16));
                for (var w = 0; w < 16 && w < rawWords.length; w++) {
                    final var mask = rawWords[w];
                    if (mask == 0) continue;
                    while (true) {
                        final var cur = arr.get(w);
                        if ((cur | mask) == cur || arr.compareAndSet(w, cur, cur | mask)) break;
                    }
                }
            });
        }

        Map<Long, long[]> snapshot() {
            final var out = new HashMap<Long, long[]>(regions.size() * 2 + 1);
            regions.forEach((rkey, arr) -> {
                final var copy = new long[16];
                for (var w = 0; w < 16; w++) copy[w] = arr.get(w);
                out.put(rkey, copy);
            });
            return out;
        }

        void forEachRegion(final BiConsumer<Long, AtomicLongArray> consumer) {
            regions.forEach(consumer);
        }
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final TrimOptions options, final int currentDataVersion) throws IOException {
        return scan(dimension, playerData, worldKey, null, options, currentDataVersion, Progress.NONE, null, ScanConfig.DEFAULT);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final TrimOptions options, final int currentDataVersion,
                            final Progress progress) throws IOException {
        return scan(dimension, playerData, worldKey, null, options, currentDataVersion, progress, null, ScanConfig.DEFAULT);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final @Nullable Long spawnChunk, final TrimOptions options,
                            final int currentDataVersion, final Progress progress) throws IOException {
        return scan(dimension, playerData, worldKey, spawnChunk, options, currentDataVersion, progress, null, ScanConfig.DEFAULT);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final @Nullable Long spawnChunk, final TrimOptions options,
                            final int currentDataVersion, final Progress progress,
                            final @Nullable TrimDebugCollector debug) throws IOException {
        return scan(dimension, playerData, worldKey, spawnChunk, options, currentDataVersion, progress, debug, ScanConfig.DEFAULT);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final @Nullable Long spawnChunk, final TrimOptions options,
                            final int currentDataVersion, final Progress progress,
                            final @Nullable TrimDebugCollector debug,
                            final ScanConfig config) throws IOException {
        final var start = System.nanoTime();
        final var threads = config.threads() > 0 ? config.threads() : TrimResources.autoScanThreads(config.standalone());
        final var executor = Executors.newFixedThreadPool(threads);
        final var scratches = new ArrayList<RegionReader.Scratch>();
        final var localScratch = ThreadLocal.withInitial(() -> {
            final var scratch = new RegionReader.Scratch();
            synchronized (scratches) {
                scratches.add(scratch);
            }
            return scratch;
        });
        final var localCursor = ThreadLocal.withInitial(NbtCursor::new);

        final var table = new RegionTable();
        final var totalSectors = new AtomicLong();
        final var totalBytesRef = new AtomicLong();
        final var checkpointLock = new Object();
        final var lastCheckpointNanos = new AtomicLong(System.nanoTime());
        final var allowShutdownCheckpoint = new AtomicBoolean(true);

        // Dynamic per-key region-bitset tracking with mathematically exact >30% blanket auto-suppression
        final var ignoredKeys = ConcurrentHashMap.<String>newKeySet();
        final var customKeyCounts = new ConcurrentHashMap<String, LongAdder>();
        final var customKeyChunks = new ConcurrentHashMap<String, RegionBitSet>();
        final var protectedStructureStarts = ConcurrentHashMap.<Long>newKeySet();
        final var pendingStructureRefs = new ConcurrentHashMap<Long, long[]>();
        final var dataVersions = new ConcurrentHashMap<Integer, LongAdder>();
        final var explicitPluginCount = new AtomicLong();
        final var readableCount = new AtomicLong();
        final var nonZeroInhabited = new AtomicLong();
        final var reachedInhabited = new AtomicLong();
        final var firstInhabitedSet = new AtomicBoolean();
        final var firstInhabited = new AtomicLong();
        final var allSameInhabited = new AtomicBoolean(true);
        final var unreadableCount = new AtomicLong();
        final var unreadableSamples = Collections.synchronizedList(new ArrayList<String>());

        final Runnable flushCheckpoint = () -> {
            if (config.checkpointPath() == null) return;
            try {
                final var state = snapshotCheckpointState(customKeyCounts, ignoredKeys, customKeyChunks,
                        protectedStructureStarts, dataVersions, readableCount, nonZeroInhabited,
                        reachedInhabited, firstInhabitedSet, firstInhabited, allSameInhabited, unreadableCount);
                TrimPlanFile.writeCheckpoint(config.checkpointPath(), worldKey, currentDataVersion,
                        options, table, totalBytesRef.get(), totalSectors.get(), state);
            } catch (final IOException ignored) {
            }
        };

        // Optional graceful shutdown flush for long CLI scans (disabled before finalization/margin expansion)
        final Thread shutdownHook = (config.standalone() && config.checkpointPath() != null)
                ? new Thread(() -> {
            if (!allowShutdownCheckpoint.get()) return;
            synchronized (checkpointLock) {
                if (!allowShutdownCheckpoint.get()) return;
                flushCheckpoint.run();
            }
        }, "worlds-trim-checkpoint")
                : null;
        if (shutdownHook != null) Runtime.getRuntime().addShutdownHook(shutdownHook);

        try {
            // Load forced tickets (26.1+, 1.21.5+, and legacy chunks.dat) and player positions in parallel
            final var preStart = System.nanoTime();
            final var forced = readAllForced(dimension);
            final var players = readPlayersParallel(playerData, worldKey, executor, localScratch, localCursor);
            final var preKept = new HashSet<Long>(forced.size() + players.size() + 1);
            preKept.addAll(forced);
            preKept.addAll(players);
            if (spawnChunk != null) preKept.add(spawnChunk);
            if (debug != null) {
                debug.setScanContext(spawnChunk, forced.size(), players.size());
                debug.recordStageMillis("pre_load_tickets_and_players", (System.nanoTime() - preStart) / 1_000_000);
            }

            if (config.resume() && config.checkpointPath() != null && Files.isRegularFile(config.checkpointPath())) {
                final var loaded = TrimPlanFile.loadCheckpoint(config.checkpointPath(), table);
                if (!loaded.worldKey().equals(worldKey)
                        || loaded.dataVersion() != currentDataVersion
                        || !loaded.options().equals(options)) {
                    throw new IOException("Checkpoint parameters do not match current scan (checkpoint: key="
                            + loaded.worldKey() + ", dv=" + loaded.dataVersion() + ", options=" + loaded.options()
                            + "; current: key=" + worldKey + ", dv=" + currentDataVersion + ", options=" + options
                            + "). Remove the .plan.part file or re-run without --resume.");
                }
                totalBytesRef.set(loaded.totalBytes());
                totalSectors.set(loaded.totalSectors());
                restoreCheckpointState(loaded.state(), customKeyCounts, ignoredKeys, customKeyChunks,
                        protectedStructureStarts, dataVersions, readableCount, nonZeroInhabited,
                        reachedInhabited, firstInhabitedSet, firstInhabited, allSameInhabited, unreadableCount);
            }

            final var regionFiles = filterByRadius(listRegions(dimension.resolve("region")), config.regionRadius());
            final var entityFiles = filterByRadius(listRegions(dimension.resolve("entities")), config.regionRadius());
            final var poiFiles = filterByRadius(listRegions(dimension.resolve("poi")), config.regionRadius());
            // Exact upper bound on total chunks in the scanned area (1024 chunks/region max)
            final var maxPossibleChunks = Math.max(20L, (long) regionFiles.size() * RegionTable.CHUNKS_PER_REGION);

            final var regionSizes = new ConcurrentHashMap<Long, Long>(regionFiles.size() * 2 + 1);
            var totalBytes = 0L;
            for (final var region : regionFiles) {
                totalBytes += region.size();
                regionSizes.put(regionKey(region.x(), region.z()), region.size());
            }
            for (final var region : entityFiles) totalBytes += region.size();
            for (final var region : poiFiles) totalBytes += region.size();
            totalBytesRef.set(totalBytes);
            final var total = Math.max(1L, totalBytes);
            final var done = new AtomicLong();
            final LongConsumer advance = bytes -> progress.update(Math.min(total, done.addAndGet(bytes)), total);
            progress.update(0, total);

            // Stage 1: scan chunk region files into compact RegionTable
            final var stage1Start = System.nanoTime();
            final var regionTasks = new ArrayList<Callable<Void>>(regionFiles.size());
            for (final var region : regionFiles) {
                regionTasks.add(() -> {
                    if (config.resume()) {
                        final var prevData = table.get(region.x(), region.z());
                        if (prevData != null && (prevData.lastModified() <= 1_000_000_000L
                                || region.lastModified() <= 1_000_000_000L
                                || prevData.lastModified() == region.lastModified())) {
                            advance.accept(region.size());
                            return null;
                        }
                    }
                    final var data = new RegionTable.RegionData(region.lastModified());
                    scanRegion(region, data, preKept, forced, players, spawnChunk,
                            options, currentDataVersion, maxPossibleChunks,
                            localScratch.get(), localCursor.get(),
                            ignoredKeys, customKeyCounts, customKeyChunks,
                            protectedStructureStarts, pendingStructureRefs,
                            dataVersions, explicitPluginCount, readableCount,
                            nonZeroInhabited, reachedInhabited, firstInhabitedSet, firstInhabited, allSameInhabited,
                            unreadableCount, unreadableSamples, totalSectors, debug, advance);
                    table.put(region.x(), region.z(), data);

                    if (config.checkpointPath() != null) {
                        final var now = System.nanoTime();
                        final var prev = lastCheckpointNanos.get();
                        if (now - prev >= CHECKPOINT_INTERVAL_NANOS && lastCheckpointNanos.compareAndSet(prev, now)) {
                            synchronized (checkpointLock) {
                                flushCheckpoint.run();
                            }
                        }
                    }
                    return null;
                });
            }
            for (final var future : executor.invokeAll(regionTasks)) future.get();
            if (debug != null) debug.recordStageMillis("stage1_regions", (System.nanoTime() - stage1Start) / 1_000_000);

            // Stage 2: scan entities and POI ONLY for regions that still have trim candidates
            final var stage2Start = System.nanoTime();
            final var entitiesRead = new AtomicInteger();
            final var poisRead = new AtomicInteger();
            final var secondaryTasks = new ArrayList<Callable<Void>>(entityFiles.size() + poiFiles.size());

            for (final var region : entityFiles) {
                secondaryTasks.add(() -> {
                    final var data = table.get(region.x(), region.z());
                    if (data == null || !data.hasAnyCandidateForSecondary()) {
                        advance.accept(region.size());
                        return null;
                    }
                    scanEntities(region, data, maxPossibleChunks, localScratch.get(), localCursor.get(),
                            ignoredKeys, customKeyCounts, customKeyChunks,
                            explicitPluginCount, debug, entitiesRead, advance);
                    return null;
                });
            }
            for (final var region : poiFiles) {
                secondaryTasks.add(() -> {
                    final var data = table.get(region.x(), region.z());
                    if (data == null || !data.hasAnyCandidateForSecondary()) {
                        advance.accept(region.size());
                        return null;
                    }
                    scanPoi(region, data, localScratch.get(), localCursor.get(), debug, poisRead, advance);
                    return null;
                });
            }
            for (final var future : executor.invokeAll(secondaryTasks)) future.get();
            if (debug != null) {
                debug.recordStageMillis("stage2_entities_and_poi", (System.nanoTime() - stage2Start) / 1_000_000);
                debug.setSecondaryStats(0, entitiesRead.get(), poisRead.get());
            }

            // Disable shutdown checkpointing before mutating table with final plugin/margin passes
            allowShutdownCheckpoint.set(false);

            // Finalize blanket-key suppression BEFORE expanding margin!
            final var planStart = System.nanoTime();
            final var totalChunkCount = table.totalChunks();
            final var finalIgnored = new TreeSet<String>(ignoredKeys);

            // Recompute exact explicit plugin count across table (handles --resume accurately)
            final var exactExplicitCount = new long[1];
            table.forEachRegion((rkey, data) -> {
                final var cats = data.rawCategories();
                for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                    if ((cats[i] & RegionTable.FLAG_EXPLICIT_PLUGIN) != 0) exactExplicitCount[0]++;
                }
            });
            final var useExplicitPlugin = !isBlanket(exactExplicitCount[0], totalChunkCount);
            if (!useExplicitPlugin) finalIgnored.add(TrimPlan.EXPLICIT_PLUGIN_MARKER);
            table.finalizeExplicitPlugin(useExplicitPlugin);

            final var activeKeyList = new ArrayList<Map.Entry<String, Integer>>();
            for (final var entry : customKeyCounts.entrySet()) {
                final var key = entry.getKey();
                final var count = entry.getValue().sum();
                if (finalIgnored.contains(key) || isBlanket(count, totalChunkCount)) {
                    finalIgnored.add(key);
                    customKeyChunks.remove(key);
                } else {
                    activeKeyList.add(Map.entry(key, (int) Math.min(Integer.MAX_VALUE, count)));
                    final var bitSet = customKeyChunks.get(key);
                    if (bitSet != null) {
                        bitSet.forEachRegion((rkey, words) -> {
                            final var data = table.getByKey(rkey);
                            if (data == null) return;
                            for (var w = 0; w < 16; w++) {
                                var mask = words.get(w);
                                while (mask != 0) {
                                    final var bit = Long.numberOfTrailingZeros(mask);
                                    final var idx = (w << 6) + bit;
                                    if (data.category(idx) == TrimPlan.Category.TRIM) {
                                        data.setCategory(idx, TrimPlan.Category.PLUGIN);
                                    }
                                    mask &= mask - 1;
                                }
                            }
                        });
                    }
                }
            }
            customKeyChunks.clear();

            // Promote structure references for chunks that became kept via PLUGIN, ENTITY, or POI
            pendingStructureRefs.forEach((chunkKey, refs) -> {
                final var cat = table.categoryAt(ChunkFacts.keyX(chunkKey), ChunkFacts.keyZ(chunkKey));
                if (cat != null && cat.kept() && cat != TrimPlan.Category.CURRENT
                        && cat != TrimPlan.Category.MARGIN && cat != TrimPlan.Category.UNREADABLE) {
                    for (final var ref : refs) protectedStructureStarts.add(ref);
                }
            });
            pendingStructureRefs.clear();

            activeKeyList.sort(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                    .thenComparing(Map.Entry.comparingByKey()));
            final var activeCustomKeys = new LinkedHashMap<String, Integer>(activeKeyList.size());
            for (final var e : activeKeyList) activeCustomKeys.put(e.getKey(), e.getValue());

            // Now expand margin cleanly around final kept chunks
            table.expandMargin(options.margin());

            // Protect spawn-override structure start chunks referenced by kept farms/bases
            for (final var startKey : protectedStructureStarts) {
                final var sx = ChunkFacts.keyX(startKey);
                final var sz = ChunkFacts.keyZ(startKey);
                if (table.categoryAt(sx, sz) == TrimPlan.Category.TRIM) {
                    table.setCategoryIfPresent(sx, sz, TrimPlan.Category.MARGIN);
                }
            }
            protectedStructureStarts.clear();

            // Compute final counts and accurate byte estimate
            final var counts = table.countByCategory();
            final var estimatedBytes = new long[1];
            table.forEachRegion((rkey, data) -> {
                final var cats = data.rawCategories();
                var present = 0;
                var trim = 0;
                final var trimCode = TrimPlan.Category.TRIM.ordinal() + 1;
                for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                    final var code = cats[i] & 0x3F;
                    if (code != 0) {
                        present++;
                        if (code == trimCode) trim++;
                    }
                }
                if (trim > 0 && present > 0) {
                    final var fsize = regionSizes.getOrDefault(rkey, present * 4096L);
                    estimatedBytes[0] += trim == present ? fsize : (fsize * trim) / present;
                }
            });

            final var warnings = new ArrayList<TrimPlan.Warning>();
            if (!finalIgnored.isEmpty()) warnings.add(TrimPlan.Warning.PLUGIN_DATA_EVERYWHERE);
            if (readableCount.get() >= 2) {
                if (allSameInhabited.get() && firstInhabited.get() != 0) warnings.add(TrimPlan.Warning.FIXED_INHABITED_TIME);
                if (reachedInhabited.get() == 0) warnings.add(TrimPlan.Warning.NO_INHABITED_CHUNKS);
            }

            final var plan = new TrimPlan(Map.of(), counts, estimatedBytes[0] / 4096L, warnings,
                    activeCustomKeys, finalIgnored, table, estimatedBytes[0], totalChunkCount);

            if (config.planOutputPath() != null) {
                TrimPlanFile.write(config.planOutputPath(), worldKey, currentDataVersion, options, finalIgnored, table);
            }
            if (config.checkpointPath() != null) {
                try {
                    Files.deleteIfExists(config.checkpointPath());
                } catch (final IOException ignored) {
                }
            }
            if (debug != null) debug.recordStageMillis("plan_and_margin", (System.nanoTime() - planStart) / 1_000_000);

            progress.update(total, total);

            final var versionMap = new HashMap<Integer, Long>(dataVersions.size() * 2 + 1);
            dataVersions.forEach((dv, adder) -> versionMap.put(dv, adder.sum()));

            return new Scan(plan, List.of(), regionFiles.size(), (int) unreadableCount.get(),
                    (System.nanoTime() - start) / 1_000_000, totalBytes, List.copyOf(unreadableSamples),
                    totalChunkCount, versionMap, regionSizes);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while scanning", e);
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof final IOException io) throw io;
            throw new IOException("Failed to scan", e.getCause());
        } finally {
            if (shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (final IllegalStateException ignored) {
                }
            }
            executor.shutdownNow();
            synchronized (scratches) {
                for (final var scratch : scratches) scratch.close();
            }
        }
    }

    private static boolean isBlanket(final long taggedCount, final long totalChunks) {
        return totalChunks >= 20 && taggedCount * 100L > totalChunks * TrimPlan.PLUGIN_DATA_LIMIT_PERCENT;
    }

    private record Region(Path path, int x, int z, long size, long lastModified) {
    }

    private static long regionKey(final int x, final int z) {
        return ChunkFacts.key(x, z);
    }

    private static List<Region> filterByRadius(final List<Region> list, final int radius) {
        if (radius <= 0) return list;
        return list.stream().filter(r -> Math.abs(r.x()) <= radius && Math.abs(r.z()) <= radius).toList();
    }

    private static List<Region> listRegions(final Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return List.of();
        try (final Stream<Path> files = Files.list(folder)) {
            return files.map(path -> {
                final var coordinates = RegionReader.parseName(path);
                if (coordinates == null) return null;
                var size = 0L;
                var lastMod = 0L;
                try {
                    size = Files.size(path);
                    lastMod = Files.getLastModifiedTime(path).toMillis();
                } catch (final IOException ignored) {
                }
                return new Region(path, coordinates[0], coordinates[1], size, lastMod);
            }).filter(Objects::nonNull).toList();
        }
    }

    private static TrimPlanFile.CheckpointState snapshotCheckpointState(
            final ConcurrentHashMap<String, LongAdder> customKeyCounts,
            final Set<String> ignoredKeys,
            final ConcurrentHashMap<String, RegionBitSet> customKeyChunks,
            final Set<Long> protectedStructureStarts,
            final ConcurrentHashMap<Integer, LongAdder> dataVersions,
            final AtomicLong readableCount,
            final AtomicLong nonZeroInhabited,
            final AtomicLong reachedInhabited,
            final AtomicBoolean firstInhabitedSet,
            final AtomicLong firstInhabited,
            final AtomicBoolean allSameInhabited,
            final AtomicLong unreadableCount) {
        final var countsCopy = new HashMap<String, Long>(customKeyCounts.size() * 2 + 1);
        customKeyCounts.forEach((k, v) -> countsCopy.put(k, v.sum()));
        final var ignoredCopy = new TreeSet<>(ignoredKeys);
        final var bitsCopy = new HashMap<String, Map<Long, long[]>>(customKeyChunks.size() * 2 + 1);
        customKeyChunks.forEach((k, v) -> {
            if (!ignoredCopy.contains(k)) bitsCopy.put(k, v.snapshot());
        });
        final var startsCopy = new HashSet<>(protectedStructureStarts);
        final var dvCopy = new HashMap<Integer, Long>(dataVersions.size() * 2 + 1);
        dataVersions.forEach((k, v) -> dvCopy.put(k, v.sum()));
        return new TrimPlanFile.CheckpointState(
                countsCopy, ignoredCopy, bitsCopy, startsCopy, dvCopy,
                readableCount.get(), nonZeroInhabited.get(), reachedInhabited.get(),
                firstInhabitedSet.get(), firstInhabited.get(), allSameInhabited.get(), unreadableCount.get()
        );
    }

    private static void restoreCheckpointState(
            final TrimPlanFile.CheckpointState state,
            final ConcurrentHashMap<String, LongAdder> customKeyCounts,
            final Set<String> ignoredKeys,
            final ConcurrentHashMap<String, RegionBitSet> customKeyChunks,
            final Set<Long> protectedStructureStarts,
            final ConcurrentHashMap<Integer, LongAdder> dataVersions,
            final AtomicLong readableCount,
            final AtomicLong nonZeroInhabited,
            final AtomicLong reachedInhabited,
            final AtomicBoolean firstInhabitedSet,
            final AtomicLong firstInhabited,
            final AtomicBoolean allSameInhabited,
            final AtomicLong unreadableCount) {
        state.customKeyCounts().forEach((k, v) -> customKeyCounts.computeIfAbsent(k, ignored -> new LongAdder()).add(v));
        ignoredKeys.addAll(state.ignoredKeys());
        state.customKeyRegionBits().forEach((k, regMap) -> {
            if (!ignoredKeys.contains(k)) {
                customKeyChunks.computeIfAbsent(k, ignored -> new RegionBitSet()).restore(regMap);
            }
        });
        protectedStructureStarts.addAll(state.protectedStructureStarts());
        state.dataVersions().forEach((k, v) -> dataVersions.computeIfAbsent(k, ignored -> new LongAdder()).add(v));
        readableCount.set(state.readableCount());
        nonZeroInhabited.set(state.nonZeroInhabited());
        reachedInhabited.set(state.reachedInhabited());
        firstInhabitedSet.set(state.firstInhabitedSet());
        firstInhabited.set(state.firstInhabited());
        allSameInhabited.set(state.allSameInhabited());
        unreadableCount.set(state.unreadableCount());
    }

    private static void recordCustomKey(final String customKey, final int chunkX, final int chunkZ,
                                        final long maxPossibleChunks,
                                        final Set<String> ignoredKeys,
                                        final ConcurrentHashMap<String, LongAdder> keyCounts,
                                        final ConcurrentHashMap<String, RegionBitSet> keyChunks) {
        final var adder = keyCounts.computeIfAbsent(customKey, ignored -> new LongAdder());
        adder.increment();
        if (ignoredKeys.contains(customKey)) return;
        // Mathematically exact early eviction: if count exceeds 30% of maxPossibleChunks (regions * 1024),
        // it is guaranteed to exceed 30% of totalChunks at finalization.
        if (adder.sum() * 100L > maxPossibleChunks * TrimPlan.PLUGIN_DATA_LIMIT_PERCENT) {
            ignoredKeys.add(customKey);
            keyChunks.remove(customKey);
            return;
        }
        keyChunks.computeIfAbsent(customKey, ignored -> new RegionBitSet()).set(chunkX, chunkZ);
    }

    private static void scanRegion(final Region region, final RegionTable.RegionData data,
                                   final Set<Long> preKept, final Set<Long> forced, final Set<Long> players,
                                   final @Nullable Long spawnChunk,
                                   final TrimOptions options, final int currentDataVersion, final long maxPossibleChunks,
                                   final RegionReader.Scratch scratch, final NbtCursor cursor,
                                   final Set<String> ignoredKeys,
                                   final ConcurrentHashMap<String, LongAdder> customKeyCounts,
                                   final ConcurrentHashMap<String, RegionBitSet> customKeyChunks,
                                   final Set<Long> protectedStructureStarts,
                                   final ConcurrentHashMap<Long, long[]> pendingStructureRefs,
                                   final ConcurrentHashMap<Integer, LongAdder> dataVersions,
                                   final AtomicLong explicitPluginCount,
                                   final AtomicLong readableCount,
                                   final AtomicLong nonZeroInhabited,
                                   final AtomicLong reachedInhabited,
                                   final AtomicBoolean firstInhabitedSet,
                                   final AtomicLong firstInhabited,
                                   final AtomicBoolean allSameInhabited,
                                   final AtomicLong unreadableCount,
                                   final List<String> unreadableSamples,
                                   final AtomicLong totalSectors,
                                   final @Nullable TrimDebugCollector debug,
                                   final LongConsumer advance) throws IOException {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                final var x = region.x() * 32 + (index & 31);
                final var z = region.z() * 32 + (index >> 5);
                final var key = ChunkFacts.key(x, z);
                final var sectors = reader.sectors(index);
                totalSectors.addAndGet(sectors);

                ChunkFacts facts;
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    facts = ChunkFacts.readStreaming(x, z, sectors, cursor, scratch.buffer(), scratch.length(),
                            preKept.contains(key), debug);
                } catch (final Exception e) {
                    data.setCategory(index, TrimPlan.Category.UNREADABLE);
                    unreadableCount.incrementAndGet();
                    if (unreadableSamples.size() < 10) {
                        unreadableSamples.add("(" + x + "," + z + ") in " + region.path().getFileName()
                                + ": " + e.getClass().getSimpleName() + (e.getMessage() != null ? " (" + e.getMessage() + ")" : ""));
                    }
                    if (debug != null) debug.recordUnreadable(x, z, region.path().getFileName().toString(), e);
                    continue;
                }

                readableCount.incrementAndGet();
                dataVersions.computeIfAbsent(facts.dataVersion(), ignored -> new LongAdder()).increment();
                final var inh = facts.inhabitedTime();
                if (inh != 0) nonZeroInhabited.incrementAndGet();
                if (inh >= options.inhabitedTicks()) reachedInhabited.incrementAndGet();
                if (firstInhabitedSet.compareAndSet(false, true)) {
                    firstInhabited.set(inh);
                } else if (firstInhabited.get() != inh) {
                    allSameInhabited.set(false);
                }

                var playerKept = false;
                if (facts.dataVersion() > currentDataVersion) {
                    data.setCategory(index, TrimPlan.Category.UNREADABLE);
                } else if (!options.all() && !facts.isOld(currentDataVersion)) {
                    data.setCategory(index, TrimPlan.Category.CURRENT);
                } else if (inh >= options.inhabitedTicks()) {
                    data.setCategory(index, TrimPlan.Category.INHABITED);
                    playerKept = true;
                } else if (forced.contains(key)) {
                    data.setCategory(index, TrimPlan.Category.FORCED);
                    playerKept = true;
                } else if (spawnChunk != null && spawnChunk == key) {
                    data.setCategory(index, TrimPlan.Category.SPAWN);
                    playerKept = true;
                } else if (players.contains(key)) {
                    data.setCategory(index, TrimPlan.Category.PLAYER);
                    playerKept = true;
                } else if (facts.built()) {
                    data.setCategory(index, TrimPlan.Category.BUILT);
                    playerKept = true;
                } else if (facts.entityProtected()) {
                    data.setCategory(index, TrimPlan.Category.ENTITY);
                    if (facts.plugin()) explicitPluginCount.incrementAndGet();
                    playerKept = true;
                } else {
                    data.setCategory(index, TrimPlan.Category.TRIM);
                    if (facts.plugin()) {
                        data.markExplicitPlugin(index);
                        explicitPluginCount.incrementAndGet();
                    }
                    for (final var customKey : facts.customKeys()) {
                        recordCustomKey(customKey, x, z, maxPossibleChunks, ignoredKeys, customKeyCounts, customKeyChunks);
                    }
                    if (facts.structureRefs().length > 0) {
                        pendingStructureRefs.put(key, facts.structureRefs());
                    }
                }

                if (playerKept && facts.structureRefs().length > 0) {
                    for (final var ref : facts.structureRefs()) protectedStructureStarts.add(ref);
                }
            }
        } catch (final IOException e) {
            throw new IOException("Failed to read " + region.path().getFileName(), e);
        } finally {
            advance.accept(region.size());
        }
    }

    private static void scanEntities(final Region region, final RegionTable.RegionData data, final long maxPossibleChunks,
                                     final RegionReader.Scratch scratch, final NbtCursor cursor,
                                     final Set<String> ignoredKeys,
                                     final ConcurrentHashMap<String, LongAdder> customKeyCounts,
                                     final ConcurrentHashMap<String, RegionBitSet> customKeyChunks,
                                     final AtomicLong explicitPluginCount,
                                     final @Nullable TrimDebugCollector debug,
                                     final AtomicInteger readCounter,
                                     final LongConsumer advance) {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                if (data.category(index) != TrimPlan.Category.TRIM) continue;
                final var cx = region.x() * 32 + (index & 31);
                final var cz = region.z() * 32 + (index >> 5);
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    readCounter.incrementAndGet();
                    final var result = ChunkFacts.readEntitiesStreaming(cursor, scratch.buffer(), scratch.length(), cx, cz, debug);
                    if (result.pluginEntity() && !data.hasExplicitPluginFlag(index)) {
                        data.markExplicitPlugin(index);
                        explicitPluginCount.incrementAndGet();
                    }
                    for (final var customKey : result.customKeys()) {
                        recordCustomKey(customKey, cx, cz, maxPossibleChunks, ignoredKeys, customKeyCounts, customKeyChunks);
                    }
                    if (result.entityProtected()) {
                        data.setCategory(index, TrimPlan.Category.ENTITY);
                    }
                } catch (final Exception e) {
                    data.setCategory(index, TrimPlan.Category.ENTITY);
                    if (debug != null) debug.recordUnreadable(cx, cz, "entities/" + region.path().getFileName(), e);
                }
            }
        } catch (final IOException e) {
            // fail safe: if the entity region cannot be opened, protect all remaining trim candidates in this region
            for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                if (data.category(i) == TrimPlan.Category.TRIM) data.setCategory(i, TrimPlan.Category.ENTITY);
            }
        } finally {
            advance.accept(region.size());
        }
    }

    private static void scanPoi(final Region region, final RegionTable.RegionData data,
                                final RegionReader.Scratch scratch, final NbtCursor cursor,
                                final @Nullable TrimDebugCollector debug,
                                final AtomicInteger readCounter,
                                final LongConsumer advance) {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                if (data.category(index) != TrimPlan.Category.TRIM) continue;
                final var cx = region.x() * 32 + (index & 31);
                final var cz = region.z() * 32 + (index >> 5);
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    readCounter.incrementAndGet();
                    if (ChunkFacts.hasProtectedPoiStreaming(cursor, scratch.buffer(), scratch.length(), cx, cz, debug)) {
                        data.setCategory(index, TrimPlan.Category.POI);
                    }
                } catch (final Exception e) {
                    data.setCategory(index, TrimPlan.Category.POI);
                    if (debug != null) debug.recordUnreadable(cx, cz, "poi/" + region.path().getFileName(), e);
                }
            }
        } catch (final IOException e) {
            for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                if (data.category(i) == TrimPlan.Category.TRIM) data.setCategory(i, TrimPlan.Category.POI);
            }
        } finally {
            advance.accept(region.size());
        }
    }

    private static @Nullable Map<String, Object> readGzip(final Path path) {
        if (!Files.isRegularFile(path)) return null;
        try (final var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(path))))) {
            return Nbt.readRoot(in, Set.of());
        } catch (final IOException e) {
            return null;
        }
    }

    static Set<Long> readAllForced(final Path dimension) {
        final var forced = new HashSet<Long>();
        forced.addAll(readForced(dimension.resolve("data/minecraft/chunk_tickets.dat")));
        forced.addAll(readForced(dimension.resolve("data/chunk_tickets.dat")));
        forced.addAll(readLegacyForcedChunks(dimension.resolve("data/chunks.dat")));
        return forced;
    }

    static Set<Long> readForced(final Path file) {
        final var root = readGzip(file);
        final var forced = new HashSet<Long>();
        if (root == null) return forced;
        final var data = Nbt.compound(root.get("data"));
        for (final var entry : Nbt.list((data != null ? data : root).get("tickets"))) {
            final var ticket = Nbt.compound(entry);
            if (ticket == null || !(ticket.get("chunk_pos") instanceof final int[] position) || position.length < 2)
                continue;
            final var nested = Nbt.compound(ticket.get("ticket"));
            final var type = Nbt.string(nested != null ? nested.get("type") : ticket.get("type"));
            if (type == null || type.contains("forced")) forced.add(ChunkFacts.key(position[0], position[1]));
        }
        return forced;
    }

    static Set<Long> readLegacyForcedChunks(final Path file) {
        final var forced = new HashSet<Long>();
        if (!Files.isRegularFile(file)) return forced;
        try (final var in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            final var bytes = in.readAllBytes();
            final var cursor = new NbtCursor();
            cursor.reset(bytes, 0, bytes.length);
            cursor.beginRoot();
            readLegacyForcedCompound(cursor, forced, false);
        } catch (final IOException ignored) {
        }
        return forced;
    }

    private static void readLegacyForcedCompound(final NbtCursor cursor, final Set<Long> forced,
                                                 final boolean insideData) throws IOException {
        while (true) {
            final var type = cursor.readByte();
            if (type == 0) return;
            final var key = cursor.readString();
            if (!insideData && key.equals("data") && type == 10) {
                readLegacyForcedCompound(cursor, forced, true);
            } else if ((key.equals("Forced") || key.equals("forced")) && type == 12) {
                final var len = cursor.readInt();
                if (len < 0) throw new IOException("Invalid Forced array length");
                for (var i = 0; i < len; i++) forced.add(cursor.readLong());
            } else {
                cursor.skipPayload(type, insideData ? 2 : 1);
            }
        }
    }

    static Set<Long> readPlayers(final Path folder, final String worldKey) throws IOException {
        final var players = new HashSet<Long>();
        if (!Files.isDirectory(folder)) return players;
        try (final var scratch = new RegionReader.Scratch()) {
            final var cursor = new NbtCursor();
            try (final Stream<Path> files = Files.list(folder)) {
                for (final var file : files.filter(path -> path.getFileName().toString().endsWith(".dat")).toList()) {
                    parsePlayerDatStreaming(file, worldKey, scratch, cursor, players);
                }
            }
        }
        return players;
    }

    private static Set<Long> readPlayersParallel(final Path folder, final String worldKey,
                                                 final ExecutorService executor,
                                                 final ThreadLocal<RegionReader.Scratch> localScratch,
                                                 final ThreadLocal<NbtCursor> localCursor) throws IOException, InterruptedException, ExecutionException {
        if (!Files.isDirectory(folder)) return Set.of();
        final List<Path> datFiles;
        try (final Stream<Path> files = Files.list(folder)) {
            datFiles = files.filter(path -> path.getFileName().toString().endsWith(".dat")).toList();
        }
        if (datFiles.isEmpty()) return Set.of();
        final var players = ConcurrentHashMap.<Long>newKeySet();
        final var batchSize = Math.max(64, (datFiles.size() + 63) / 64);
        final var tasks = new ArrayList<Callable<Void>>();
        for (var start = 0; start < datFiles.size(); start += batchSize) {
            final var slice = datFiles.subList(start, Math.min(datFiles.size(), start + batchSize));
            tasks.add(() -> {
                final var scratch = localScratch.get();
                final var cursor = localCursor.get();
                for (final var file : slice) {
                    parsePlayerDatStreaming(file, worldKey, scratch, cursor, players);
                }
                return null;
            });
        }
        for (final var future : executor.invokeAll(tasks)) future.get();
        return players;
    }

    private static void parsePlayerDatStreaming(final Path file, final String worldKey,
                                                final RegionReader.Scratch scratch, final NbtCursor cursor,
                                                final Set<Long> out) {
        try (final var in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file), 4096))) {
            var total = 0;
            while (true) {
                if (total >= 32 * 1024 * 1024) return;
                if (total == scratch.decompressed.length) scratch.ensureDecompressed(total + 1);
                final var read = in.read(scratch.decompressed, total, scratch.decompressed.length - total);
                if (read == -1) break;
                total += read;
            }
            cursor.reset(scratch.decompressed, 0, total);
            cursor.beginRoot();

            final var listType = new byte[1];
            String dimension = null;
            var hasPos = false;
            var posX = 0d;
            var posZ = 0d;
            String spawnDimension = null;
            var hasSpawnX = false;
            var hasSpawnZ = false;
            var spawnX = 0;
            var spawnZ = 0;

            while (true) {
                final var type = cursor.readByte();
                if (type == 0) break;
                final var key = cursor.readString();
                switch (key) {
                    case "Dimension" -> {
                        if (type == 8) dimension = cursor.readString();
                        else cursor.skipPayload(type, 1);
                    }
                    case "Pos" -> {
                        if (type == 9) {
                            final var count = cursor.readListHeader(listType);
                            final var et = listType[0];
                            if (et == 6 && count >= 3) {
                                posX = Double.longBitsToDouble(cursor.readLong());
                                cursor.readLong();
                                posZ = Double.longBitsToDouble(cursor.readLong());
                                for (var i = 3; i < count; i++) cursor.readLong();
                                hasPos = true;
                            } else if (et == 5 && count >= 3) {
                                posX = Float.intBitsToFloat(cursor.readInt());
                                cursor.readInt();
                                posZ = Float.intBitsToFloat(cursor.readInt());
                                for (var i = 3; i < count; i++) cursor.readInt();
                                hasPos = true;
                            } else {
                                for (var i = 0; i < count; i++) cursor.skipPayload(et, 2);
                            }
                        } else cursor.skipPayload(type, 1);
                    }
                    case "respawn" -> {
                        if (type == 10) {
                            String rDim = null;
                            var hasRPos = false;
                            var rx = 0;
                            var rz = 0;
                            while (true) {
                                final var ft = cursor.readByte();
                                if (ft == 0) break;
                                final var fk = cursor.readString();
                                if (fk.equals("dimension") && ft == 8) {
                                    rDim = cursor.readString();
                                } else if (fk.equals("pos") && ft == 11) {
                                    final var len = cursor.readInt();
                                    if (len < 0) throw new IOException("Invalid respawn pos");
                                    if (len >= 3) {
                                        rx = cursor.readInt();
                                        cursor.readInt();
                                        rz = cursor.readInt();
                                        for (var i = 3; i < len; i++) cursor.readInt();
                                        hasRPos = true;
                                    } else {
                                        for (var i = 0; i < len; i++) cursor.readInt();
                                    }
                                } else {
                                    cursor.skipPayload(ft, 2);
                                }
                            }
                            if (hasRPos && worldKey.equals(rDim)) {
                                out.add(ChunkFacts.key(rx >> 4, rz >> 4));
                            }
                        } else cursor.skipPayload(type, 1);
                    }
                    case "SpawnX" -> {
                        if (type >= 1 && type <= 6) {
                            spawnX = (int) cursor.readNumber(type);
                            hasSpawnX = true;
                        } else cursor.skipPayload(type, 1);
                    }
                    case "SpawnZ" -> {
                        if (type >= 1 && type <= 6) {
                            spawnZ = (int) cursor.readNumber(type);
                            hasSpawnZ = true;
                        } else cursor.skipPayload(type, 1);
                    }
                    case "SpawnDimension" -> {
                        if (type == 8) spawnDimension = cursor.readString();
                        else cursor.skipPayload(type, 1);
                    }
                    case "ender_pearls" -> {
                        if (type == 9) {
                            final var count = cursor.readListHeader(listType);
                            final var et = listType[0];
                            if (et != 10) {
                                for (var i = 0; i < count; i++) cursor.skipPayload(et, 2);
                            } else {
                                for (var i = 0; i < count; i++) {
                                    String pDim = null;
                                    var hasPPos = false;
                                    var px = 0d;
                                    var pz = 0d;
                                    while (true) {
                                        final var pt = cursor.readByte();
                                        if (pt == 0) break;
                                        final var pk = cursor.readString();
                                        if (pk.equals("ender_pearl_dimension") && pt == 8) {
                                            pDim = cursor.readString();
                                        } else if (pk.equals("Pos") && pt == 9) {
                                            final var pc = cursor.readListHeader(listType);
                                            final var pet = listType[0];
                                            if (pet == 6 && pc >= 3) {
                                                px = Double.longBitsToDouble(cursor.readLong());
                                                cursor.readLong();
                                                pz = Double.longBitsToDouble(cursor.readLong());
                                                for (var j = 3; j < pc; j++) cursor.readLong();
                                                hasPPos = true;
                                            } else {
                                                for (var j = 0; j < pc; j++) cursor.skipPayload(pet, 4);
                                            }
                                        } else {
                                            cursor.skipPayload(pt, 3);
                                        }
                                    }
                                    if (hasPPos && worldKey.equals(pDim)) {
                                        out.add(ChunkFacts.key(floorChunk(px), floorChunk(pz)));
                                    }
                                }
                            }
                        } else cursor.skipPayload(type, 1);
                    }
                    default -> cursor.skipPayload(type, 1);
                }
            }

            if (hasPos && worldKey.equals(dimension)) {
                out.add(ChunkFacts.key(floorChunk(posX), floorChunk(posZ)));
            }
            if (hasSpawnX && hasSpawnZ && worldKey.equals(spawnDimension != null ? spawnDimension : NO_NAMESPACE_OVERWORLD)) {
                out.add(ChunkFacts.key(spawnX >> 4, spawnZ >> 4));
            }
        } catch (final Exception ignored) {
        }
    }

    public static Path resolvePlayerData(final Path levelDirectory) {
        final var modern = levelDirectory.resolve("players/data");
        if (Files.isDirectory(modern)) return modern;
        final var legacy = levelDirectory.resolve("playerdata");
        return Files.isDirectory(legacy) ? legacy : modern;
    }

    /**
     * Resolves a dimension's spawn chunk, checking Paper 26.x per-dimension {@code data/paper/level_overrides.dat}
     * first so non-overworld dimensions and servers with a lobby respawn dimension still protect their own spawn.
     */
    public static @Nullable Long readWorldSpawn(final Path levelDat, final Path dimension, final String worldKey) {
        final var overridesRoot = readGzip(dimension.resolve("data/paper/level_overrides.dat"));
        if (overridesRoot != null) {
            final var data = Nbt.compound(overridesRoot.get("data"));
            final var spawn = Nbt.compound((data != null ? data : overridesRoot).get("spawn"));
            if (spawn != null && spawn.get("pos") instanceof final int[] pos && pos.length >= 3) {
                return ChunkFacts.key(pos[0] >> 4, pos[2] >> 4);
            }
        }
        return readWorldSpawn(levelDat, worldKey);
    }

    public static @Nullable Long readWorldSpawn(final Path levelDat, final String worldKey) {
        final var root = readGzip(levelDat);
        if (root == null) return null;
        final var data = Nbt.compound(root.get("Data"));
        if (data == null) return null;

        final var spawn = Nbt.compound(data.get("spawn"));
        if (spawn != null && spawn.get("pos") instanceof final int[] pos && pos.length >= 3) {
            final var dim = Nbt.string(spawn.get("dimension"));
            if (dim == null || worldKey.equals(dim)) {
                return ChunkFacts.key(pos[0] >> 4, pos[2] >> 4);
            }
        }
        if (data.get("SpawnX") instanceof final Number sx && data.get("SpawnZ") instanceof final Number sz
                && NO_NAMESPACE_OVERWORLD.equals(worldKey)) {
            return ChunkFacts.key(sx.intValue() >> 4, sz.intValue() >> 4);
        }
        return null;
    }

    private static int floorChunk(final double coordinate) {
        return (int) Math.floor(coordinate) >> 4;
    }
}
