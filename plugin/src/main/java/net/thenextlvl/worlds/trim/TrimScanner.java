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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Reads everything the {@link TrimPlan} needs from the files of one dimension using
 * streaming binary NBT parsing and reusable per-thread decompression buffers.
 * Nothing is ever written.
 */
@NullMarked
public final class TrimScanner {
    private static final String NO_NAMESPACE_OVERWORLD = "minecraft:overworld";

    private TrimScanner() {
    }

    /**
     * @param plan       the decisions
     * @param chunks     the stored chunks that were found
     * @param regions    the region files that were found
     * @param unreadable the chunks that couldn't be parsed
     * @param millis     total wall-clock scan time in milliseconds
     * @param bytes      total size of scanned region/entity/poi files
     */
    public record Scan(TrimPlan plan, Collection<ChunkFacts> chunks, int regions, int unreadable, long millis, long bytes,
                       List<String> unreadableSamples) {
        public Scan(final TrimPlan plan, final Collection<ChunkFacts> chunks, final int regions, final int unreadable, final long millis) {
            this(plan, chunks, regions, unreadable, millis, 0, List.of());
        }

        public Scan(final TrimPlan plan, final Collection<ChunkFacts> chunks, final int regions, final int unreadable, final long millis, final long bytes) {
            this(plan, chunks, regions, unreadable, millis, bytes, List.of());
        }
    }

    /**
     * Receives how many bytes of the region, entity, and poi files have been processed so far.
     * Called from several threads, implementations should be cheap and thread-safe.
     */
    @FunctionalInterface
    public interface Progress {
        Progress NONE = (done, total) -> {
        };

        void update(long done, long total);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final TrimOptions options, final int currentDataVersion) throws IOException {
        return scan(dimension, playerData, worldKey, null, options, currentDataVersion, Progress.NONE);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final TrimOptions options, final int currentDataVersion,
                            final Progress progress) throws IOException {
        return scan(dimension, playerData, worldKey, null, options, currentDataVersion, progress);
    }

    /**
     * @param dimension  the folder containing {@code region}, {@code entities}, {@code poi} and {@code data}
     * @param playerData the folder containing the player {@code .dat} files
     * @param worldKey   the key of the world, as players store it in their data
     * @param spawnChunk optional world spawn chunk key to always protect
     */
    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final @Nullable Long spawnChunk, final TrimOptions options,
                            final int currentDataVersion, final Progress progress) throws IOException {
        return scan(dimension, playerData, worldKey, spawnChunk, options, currentDataVersion, progress, null);
    }

    public static Scan scan(final Path dimension, final Path playerData, final String worldKey,
                            final @Nullable Long spawnChunk, final TrimOptions options,
                            final int currentDataVersion, final Progress progress,
                            final @Nullable TrimDebugCollector debug) throws IOException {
        final var start = System.nanoTime();
        final var threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors() - 1, 8));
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

        try {
            // load forced tickets and player positions first so we can skip expensive parsing on those chunks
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

            final var regionFiles = listRegions(dimension.resolve("region"));
            final var entityFiles = listRegions(dimension.resolve("entities"));
            final var poiFiles = listRegions(dimension.resolve("poi"));

            var totalBytes = 0L;
            for (final var region : regionFiles) totalBytes += region.size();
            for (final var region : entityFiles) totalBytes += region.size();
            for (final var region : poiFiles) totalBytes += region.size();
            final var total = Math.max(1, totalBytes);
            final var done = new AtomicLong();
            final LongConsumer advance = bytes -> progress.update(Math.min(total, done.addAndGet(bytes)), total);
            progress.update(0, total);

            // Stage 1: scan chunk region files
            final var stage1Start = System.nanoTime();
            final var facts = new ConcurrentHashMap<Long, ChunkFacts>();
            final var regionChunks = new ConcurrentHashMap<Long, long[]>();
            final var unreadableSamples = java.util.Collections.synchronizedList(new ArrayList<String>());
            final var regionTasks = new ArrayList<Callable<Void>>(regionFiles.size());
            for (final var region : regionFiles) {
                regionTasks.add(() -> {
                    final var present = scanRegion(region, preKept, localScratch.get(), localCursor.get(), facts, unreadableSamples, debug, advance);
                    regionChunks.put(regionKey(region.x(), region.z()), present);
                    return null;
                });
            }
            for (final var future : executor.invokeAll(regionTasks)) future.get();
            if (debug != null) debug.recordStageMillis("stage1_regions", (System.nanoTime() - stage1Start) / 1_000_000);

            // Determine which chunks are already guaranteed kept without reading entities or POIs.
            final var skipSecondary = ConcurrentHashMap.<Long>newKeySet();
            for (final var chunk : facts.values()) {
                final var key = chunk.key();
                if (!chunk.readable()
                        || chunk.dataVersion() > currentDataVersion
                        || (!options.all() && !chunk.isOld(currentDataVersion))
                        || chunk.inhabitedTime() >= options.inhabitedTicks()
                        || preKept.contains(key)
                        || chunk.built()) {
                    skipSecondary.add(key);
                }
            }

            // Stage 2: scan entities and POI region files, skipping already-kept chunks
            final var stage2Start = System.nanoTime();
            final var entitiesRead = new java.util.concurrent.atomic.AtomicInteger();
            final var poisRead = new java.util.concurrent.atomic.AtomicInteger();
            final var entityProtected = ConcurrentHashMap.<Long>newKeySet();
            final var pluginEntities = ConcurrentHashMap.<Long>newKeySet();
            final var customEntityKeys = new ConcurrentHashMap<Long, Set<String>>();
            final var poiProtected = ConcurrentHashMap.<Long>newKeySet();

            final var secondaryTasks = new ArrayList<Callable<Void>>(entityFiles.size() + poiFiles.size());
            for (final var region : entityFiles) {
                secondaryTasks.add(() -> {
                    scanEntities(region, regionChunks.get(regionKey(region.x(), region.z())),
                            skipSecondary, localScratch.get(), localCursor.get(),
                            entityProtected, pluginEntities, customEntityKeys, debug, entitiesRead, advance);
                    return null;
                });
            }
            for (final var region : poiFiles) {
                secondaryTasks.add(() -> {
                    scanPoi(region, regionChunks.get(regionKey(region.x(), region.z())),
                            skipSecondary, localScratch.get(), localCursor.get(),
                            poiProtected, debug, poisRead, advance);
                    return null;
                });
            }
            for (final var future : executor.invokeAll(secondaryTasks)) future.get();
            if (debug != null) {
                debug.recordStageMillis("stage2_entities_and_poi", (System.nanoTime() - stage2Start) / 1_000_000);
                debug.setSecondaryStats(skipSecondary.size(), entitiesRead.get(), poisRead.get());
            }

            progress.update(total, total);

            final var planStart = System.nanoTime();
            final var plan = TrimPlan.create(facts.values(), entityProtected, pluginEntities,
                    customEntityKeys, poiProtected, forced, players, spawnChunk, options, currentDataVersion);
            if (debug != null) debug.recordStageMillis("plan_and_margin", (System.nanoTime() - planStart) / 1_000_000);
            final var unreadable = (int) facts.values().stream().filter(chunk -> !chunk.readable()).count();
            return new Scan(plan, List.copyOf(facts.values()), regionFiles.size(), unreadable,
                    (System.nanoTime() - start) / 1_000_000, totalBytes, List.copyOf(unreadableSamples));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while scanning", e);
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof final IOException io) throw io;
            throw new IOException("Failed to scan", e.getCause());
        } finally {
            executor.shutdownNow();
            synchronized (scratches) {
                for (final var scratch : scratches) scratch.close();
            }
        }
    }

    private record Region(Path path, int x, int z, long size) {
    }

    private static long regionKey(final int x, final int z) {
        return ChunkFacts.key(x, z);
    }

    private static List<Region> listRegions(final Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return List.of();
        try (final Stream<Path> files = Files.list(folder)) {
            return files.map(path -> {
                final var coordinates = RegionReader.parseName(path);
                if (coordinates == null) return null;
                long size = 0;
                try {
                    size = Files.size(path);
                } catch (final IOException ignored) {
                }
                return new Region(path, coordinates[0], coordinates[1], size);
            }).filter(Objects::nonNull).toList();
        }
    }

    private static long[] scanRegion(final Region region, final Set<Long> preKept,
                                     final RegionReader.Scratch scratch, final NbtCursor cursor,
                                     final Map<Long, ChunkFacts> output,
                                     final List<String> unreadableSamples,
                                     final @Nullable TrimDebugCollector debug,
                                     final LongConsumer advance) throws IOException {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            final var sorted = reader.sortedIndices();
            final var present = new long[sorted.length];
            for (var i = 0; i < sorted.length; i++) {
                final var index = sorted[i];
                final var x = region.x() * 32 + (index & 31);
                final var z = region.z() * 32 + (index >> 5);
                final var key = ChunkFacts.key(x, z);
                present[i] = key;

                ChunkFacts facts;
                try {
                    if (reader.readDecompressed(index, scratch)) {
                        facts = ChunkFacts.readStreaming(x, z, reader.sectors(index),
                                cursor, scratch.buffer(), scratch.length(), preKept.contains(key), debug);
                    } else {
                        facts = null;
                    }
                } catch (final Exception e) {
                    facts = ChunkFacts.unreadable(x, z, reader.sectors(index));
                    if (unreadableSamples.size() < 10) {
                        unreadableSamples.add("(" + x + "," + z + ") in " + region.path().getFileName()
                                + ": " + e.getClass().getSimpleName() + (e.getMessage() != null ? " (" + e.getMessage() + ")" : ""));
                    }
                    if (debug != null) debug.recordUnreadable(x, z, region.path().getFileName().toString(), e);
                }
                if (facts != null) output.put(key, facts);
            }
            return present;
        } catch (final IOException e) {
            throw new IOException("Failed to read " + region.path().getFileName(), e);
        } finally {
            advance.accept(region.size());
        }
    }

    private static void scanEntities(final Region region, final long @Nullable [] fallbackChunks,
                                     final Set<Long> skipSecondary,
                                     final RegionReader.Scratch scratch, final NbtCursor cursor,
                                     final Set<Long> protectedOutput, final Set<Long> pluginOutput,
                                     final Map<Long, Set<String>> customKeysOutput,
                                     final @Nullable TrimDebugCollector debug,
                                     final java.util.concurrent.atomic.AtomicInteger readCounter,
                                     final LongConsumer advance) {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                final var cx = region.x() * 32 + (index & 31);
                final var cz = region.z() * 32 + (index >> 5);
                final var chunk = ChunkFacts.key(cx, cz);
                if (skipSecondary.contains(chunk)) continue;
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    readCounter.incrementAndGet();
                    final var result = ChunkFacts.readEntitiesStreaming(cursor, scratch.buffer(), scratch.length(), cx, cz, debug);
                    if (result.entityProtected()) protectedOutput.add(chunk);
                    if (result.pluginEntity()) pluginOutput.add(chunk);
                    if (!result.customKeys().isEmpty()) {
                        customKeysOutput.compute(chunk, (k, existing) -> {
                            if (existing == null) return result.customKeys();
                            final var merged = new HashSet<>(existing);
                            merged.addAll(result.customKeys());
                            return merged;
                        });
                    }
                } catch (final Exception e) {
                    // if we can't tell, protect the chunk
                    protectedOutput.add(chunk);
                    if (debug != null) debug.recordUnreadable(cx, cz, "entities/" + region.path().getFileName(), e);
                }
            }
        } catch (final IOException e) {
            // fail safe: if the whole entity region can't be opened, protect every chunk in that region
            if (fallbackChunks != null) {
                for (final var key : fallbackChunks) protectedOutput.add(key);
            }
        } finally {
            advance.accept(region.size());
        }
    }

    private static void scanPoi(final Region region, final long @Nullable [] fallbackChunks,
                                final Set<Long> skipSecondary,
                                final RegionReader.Scratch scratch, final NbtCursor cursor,
                                final Set<Long> poiOutput,
                                final @Nullable TrimDebugCollector debug,
                                final java.util.concurrent.atomic.AtomicInteger readCounter,
                                final LongConsumer advance) {
        try (final var reader = new RegionReader(region.path(), region.x(), region.z())) {
            for (final var index : reader.sortedIndices()) {
                final var cx = region.x() * 32 + (index & 31);
                final var cz = region.z() * 32 + (index >> 5);
                final var chunk = ChunkFacts.key(cx, cz);
                if (skipSecondary.contains(chunk)) continue;
                try {
                    if (!reader.readDecompressed(index, scratch)) continue;
                    readCounter.incrementAndGet();
                    if (ChunkFacts.hasProtectedPoiStreaming(cursor, scratch.buffer(), scratch.length(), cx, cz, debug)) {
                        poiOutput.add(chunk);
                    }
                } catch (final Exception e) {
                    // if we can't read the POI entry, protect the chunk
                    poiOutput.add(chunk);
                    if (debug != null) debug.recordUnreadable(cx, cz, "poi/" + region.path().getFileName(), e);
                }
            }
        } catch (final IOException e) {
            if (fallbackChunks != null) {
                for (final var key : fallbackChunks) poiOutput.add(key);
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

    /**
     * Resolves the active player data folder ({@code players/data} in 26.x, falling back to legacy {@code playerdata}).
     */
    public static Path resolvePlayerData(final Path levelDirectory) {
        final var modern = levelDirectory.resolve("players/data");
        if (Files.isDirectory(modern)) return modern;
        final var legacy = levelDirectory.resolve("playerdata");
        return Files.isDirectory(legacy) ? legacy : modern;
    }

    /**
     * Reads the world spawn chunk key from {@code level.dat} (supports both modern {@code spawn.pos}
     * and legacy {@code SpawnX}/{@code SpawnZ}), or {@code null} if unavailable.
     */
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
