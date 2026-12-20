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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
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
     * Primitive long buffer for low-memory sparse chunk tracking per unknown direct NBT key.
     */
    private static final class SparseChunkList {
        private long[] data = new long[16];
        private int size;

        synchronized boolean add(final long key, final int cap) {
            if (size >= cap) return false;
            if (size == data.length) {
                final var next = new long[Math.min(cap, Math.max(size + 1, size << 1))];
                System.arraycopy(data, 0, next, 0, size);
                data = next;
            }
            data[size++] = key;
            return true;
        }

        synchronized long[] snapshot() {
            final var copy = new long[size];
            System.arraycopy(data, 0, copy, 0, size);
            return copy;
        }

        synchronized int size() {
            return size;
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
        final var maxSparse = TrimResources.maxSparseKeyEntries();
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
        final var allowShutdownCheckpoint = new java.util.concurrent.atomic.AtomicBoolean(true);

        // Optional graceful shutdown flush for long CLI scans (disabled before finalization/margin expansion)
        final Thread shutdownHook = (config.standalone() && config.checkpointPath() != null)
                ? new Thread(() -> {
            if (!allowShutdownCheckpoint.get()) return;
            try {
                synchronized (checkpointLock) {
                    if (!allowShutdownCheckpoint.get()) return;
                    TrimPlanFile.writeCheckpoint(config.checkpointPath(), worldKey, currentDataVersion,
                            options, table, totalBytesRef.get(), totalSectors.get());
                }
            } catch (final IOException ignored) {
            }
        }, "worlds-trim-checkpoint")
                : null;
        if (shutdownHook != null) Runtime.getRuntime().addShutdownHook(shutdownHook);

        try {
            // Load forced tickets and player positions first so we skip expensive parsing on those chunks
            final var preStart = System.nanoTime();
            final var forced = readForced(dimension.resolve("data/minecraft/chunk_tickets.dat"));
            final var players = readPlayers(playerData, worldKey);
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
            }

            final var regionFiles = filterByRadius(listRegions(dimension.resolve("region")), config.regionRadius());
            final var entityFiles = filterByRadius(listRegions(dimension.resolve("entities")), config.regionRadius());
            final var poiFiles = filterByRadius(listRegions(dimension.resolve("poi")), config.regionRadius());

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

            // Dynamic per-key sparse tracking with auto-suppression
            final var ignoredKeys = ConcurrentHashMap.<String>newKeySet();
            final var customKeyCounts = new ConcurrentHashMap<String, LongAdder>();
            final var customKeyChunks = new ConcurrentHashMap<String, SparseChunkList>();
            final var dataVersions = new ConcurrentHashMap<Integer, LongAdder>();
            final var explicitPluginCount = new AtomicLong();
            final var readableCount = new AtomicLong();
            final var nonZeroInhabited = new AtomicLong();
            final var reachedInhabited = new AtomicLong();
            final var firstInhabitedSet = new java.util.concurrent.atomic.AtomicBoolean();
            final var firstInhabited = new AtomicLong();
            final var allSameInhabited = new java.util.concurrent.atomic.AtomicBoolean(true);
            final var unreadableCount = new AtomicLong();
            final var unreadableSamples = Collections.synchronizedList(new ArrayList<String>());

            // Stage 1: scan chunk region files into compact RegionTable
            final var stage1Start = System.nanoTime();
            final var regionTasks = new ArrayList<Callable<Void>>(regionFiles.size());
            for (final var region : regionFiles) {
                regionTasks.add(() -> {
                    if (config.resume() && table.containsRegion(region.x(), region.z())) {
                        advance.accept(region.size());
                        return null;
                    }
                    final var data = new RegionTable.RegionData(region.lastModified());
                    scanRegion(region, data, preKept, forced, players, spawnChunk,
                            options, currentDataVersion, maxSparse,
                            localScratch.get(), localCursor.get(),
                            ignoredKeys, customKeyCounts, customKeyChunks,
                            dataVersions, explicitPluginCount, readableCount,
                            nonZeroInhabited, reachedInhabited, firstInhabitedSet, firstInhabited, allSameInhabited,
                            unreadableCount, unreadableSamples, totalSectors, debug, advance);
                    table.put(region.x(), region.z(), data);

                    if (config.checkpointPath() != null) {
                        final var now = System.nanoTime();
                        final var prev = lastCheckpointNanos.get();
                        if (now - prev >= CHECKPOINT_INTERVAL_NANOS && lastCheckpointNanos.compareAndSet(prev, now)) {
                            synchronized (checkpointLock) {
                                try {
                                    TrimPlanFile.writeCheckpoint(config.checkpointPath(), worldKey, currentDataVersion,
                                            options, table, totalBytesRef.get(), totalSectors.get());
                                } catch (final IOException ignored) {
                                }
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
                    scanEntities(region, data, maxSparse, localScratch.get(), localCursor.get(),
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
                    final var sparse = customKeyChunks.get(key);
                    if (sparse != null) {
                        for (final var chunkKey : sparse.snapshot()) {
                            final var cx = ChunkFacts.keyX(chunkKey);
                            final var cz = ChunkFacts.keyZ(chunkKey);
                            final var data = table.get(cx >> 5, cz >> 5);
                            if (data == null) continue;
                            final var idx = RegionReader.index(cx & 31, cz & 31);
                            if (data.category(idx) == TrimPlan.Category.TRIM) {
                                data.setCategory(idx, TrimPlan.Category.PLUGIN);
                            }
                        }
                    }
                }
            }
            customKeyChunks.clear();

            activeKeyList.sort(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                    .thenComparing(Map.Entry.comparingByKey()));
            final var activeCustomKeys = new LinkedHashMap<String, Integer>(activeKeyList.size());
            for (final var e : activeKeyList) activeCustomKeys.put(e.getKey(), e.getValue());

            // Now expand margin cleanly around final kept chunks
            table.expandMargin(options.margin());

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

    private static void recordCustomKey(final String customKey, final long chunkKey, final int maxSparse,
                                        final Set<String> ignoredKeys,
                                        final ConcurrentHashMap<String, LongAdder> keyCounts,
                                        final ConcurrentHashMap<String, SparseChunkList> keyChunks) {
        keyCounts.computeIfAbsent(customKey, ignored -> new LongAdder()).increment();
        if (ignoredKeys.contains(customKey)) return;
        final var list = keyChunks.computeIfAbsent(customKey, ignored -> new SparseChunkList());
        if (!list.add(chunkKey, maxSparse)) {
            // safety cap reached: promote to blanket key and release memory immediately
            ignoredKeys.add(customKey);
            keyChunks.remove(customKey);
        }
    }

    private static void scanRegion(final Region region, final RegionTable.RegionData data,
                                   final Set<Long> preKept, final Set<Long> forced, final Set<Long> players,
                                   final @Nullable Long spawnChunk,
                                   final TrimOptions options, final int currentDataVersion, final int maxSparse,
                                   final RegionReader.Scratch scratch, final NbtCursor cursor,
                                   final Set<String> ignoredKeys,
                                   final ConcurrentHashMap<String, LongAdder> customKeyCounts,
                                   final ConcurrentHashMap<String, SparseChunkList> customKeyChunks,
                                   final ConcurrentHashMap<Integer, LongAdder> dataVersions,
                                   final AtomicLong explicitPluginCount,
                                   final AtomicLong readableCount,
                                   final AtomicLong nonZeroInhabited,
                                   final AtomicLong reachedInhabited,
                                   final java.util.concurrent.atomic.AtomicBoolean firstInhabitedSet,
                                   final AtomicLong firstInhabited,
                                   final java.util.concurrent.atomic.AtomicBoolean allSameInhabited,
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

                if (facts.dataVersion() > currentDataVersion) {
                    data.setCategory(index, TrimPlan.Category.UNREADABLE);
                } else if (!options.all() && !facts.isOld(currentDataVersion)) {
                    data.setCategory(index, TrimPlan.Category.CURRENT);
                } else if (inh >= options.inhabitedTicks()) {
                    data.setCategory(index, TrimPlan.Category.INHABITED);
                } else if (forced.contains(key)) {
                    data.setCategory(index, TrimPlan.Category.FORCED);
                } else if (spawnChunk != null && spawnChunk == key) {
                    data.setCategory(index, TrimPlan.Category.SPAWN);
                } else if (players.contains(key)) {
                    data.setCategory(index, TrimPlan.Category.PLAYER);
                } else if (facts.built()) {
                    data.setCategory(index, TrimPlan.Category.BUILT);
                } else {
                    data.setCategory(index, TrimPlan.Category.TRIM);
                    if (facts.plugin()) {
                        data.markExplicitPlugin(index);
                        explicitPluginCount.incrementAndGet();
                    }
                    for (final var customKey : facts.customKeys()) {
                        recordCustomKey(customKey, key, maxSparse, ignoredKeys, customKeyCounts, customKeyChunks);
                    }
                }
            }
        } catch (final IOException e) {
            throw new IOException("Failed to read " + region.path().getFileName(), e);
        } finally {
            advance.accept(region.size());
        }
    }

    private static void scanEntities(final Region region, final RegionTable.RegionData data, final int maxSparse,
                                     final RegionReader.Scratch scratch, final NbtCursor cursor,
                                     final Set<String> ignoredKeys,
                                     final ConcurrentHashMap<String, LongAdder> customKeyCounts,
                                     final ConcurrentHashMap<String, SparseChunkList> customKeyChunks,
                                     final AtomicLong explicitPluginCount,
                                     final @Nullable TrimDebugCollector debug,
                                     final AtomicInteger readCounter,
                                     final LongConsumer advance) {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                if (data.category(index) != TrimPlan.Category.TRIM) continue;
                final var cx = region.x() * 32 + (index & 31);
                final var cz = region.z() * 32 + (index >> 5);
                final var key = ChunkFacts.key(cx, cz);
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    readCounter.incrementAndGet();
                    final var result = ChunkFacts.readEntitiesStreaming(cursor, scratch.buffer(), scratch.length(), cx, cz, debug);
                    if (result.pluginEntity() && !data.hasExplicitPluginFlag(index)) {
                        data.markExplicitPlugin(index);
                        explicitPluginCount.incrementAndGet();
                    }
                    for (final var customKey : result.customKeys()) {
                        recordCustomKey(customKey, key, maxSparse, ignoredKeys, customKeyCounts, customKeyChunks);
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

    static Set<Long> readPlayers(final Path folder, final String worldKey) throws IOException {
        final var players = new HashSet<Long>();
        if (!Files.isDirectory(folder)) return players;
        try (final Stream<Path> files = Files.list(folder)) {
            for (final var file : files.filter(path -> path.getFileName().toString().endsWith(".dat")).toList()) {
                final var root = readGzip(file);
                if (root == null) continue;

                final var dimension = Nbt.string(root.get("Dimension"));
                final var position = Nbt.list(root.get("Pos"));
                if (worldKey.equals(dimension) && position.size() >= 3
                        && position.get(0) instanceof final Number x && position.get(2) instanceof final Number z)
                    players.add(ChunkFacts.key(floorChunk(x.doubleValue()), floorChunk(z.doubleValue())));

                final var respawn = Nbt.compound(root.get("respawn"));
                if (respawn != null && respawn.get("pos") instanceof final int[] pos && pos.length >= 3
                        && worldKey.equals(Nbt.string(respawn.get("dimension"))))
                    players.add(ChunkFacts.key(pos[0] >> 4, pos[2] >> 4));

                if (root.get("SpawnX") instanceof final Number spawnX && root.get("SpawnZ") instanceof final Number spawnZ) {
                    final var spawnDimension = Nbt.string(root.get("SpawnDimension"));
                    if (worldKey.equals(spawnDimension != null ? spawnDimension : NO_NAMESPACE_OVERWORLD))
                        players.add(ChunkFacts.key(spawnX.intValue() >> 4, spawnZ.intValue() >> 4));
                }
            }
        }
        return players;
    }

    public static Path resolvePlayerData(final Path levelDirectory) {
        final var modern = levelDirectory.resolve("players/data");
        if (Files.isDirectory(modern)) return modern;
        final var legacy = levelDirectory.resolve("playerdata");
        return Files.isDirectory(legacy) ? legacy : modern;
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
