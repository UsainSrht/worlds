package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.stream.Stream;

/**
 * Safely compacts and rewrites Anvil region files ({@code r.x.z.mca}), dropping trimmed chunks
 * without recompressing kept ones and cleaning up emptied regions and external {@code .mcc} files.
 */
@NullMarked
public final class RegionWriter {
    private static final int SECTOR_BYTES = RegionReader.SECTOR_BYTES;
    private static final byte[] ZERO_SECTOR = new byte[SECTOR_BYTES];

    private RegionWriter() {
    }

    public record Result(int regionsTouched, int regionsDeleted, int chunksRemoved, int externalDeleted,
                         long bytesFreed, int regionsSkippedModified) {
        public static final Result EMPTY = new Result(0, 0, 0, 0, 0, 0);

        public Result(final int regionsTouched, final int regionsDeleted, final int chunksRemoved,
                      final int externalDeleted, final long bytesFreed) {
            this(regionsTouched, regionsDeleted, chunksRemoved, externalDeleted, bytesFreed, 0);
        }

        public Result add(final Result other) {
            return new Result(
                    regionsTouched + other.regionsTouched,
                    regionsDeleted + other.regionsDeleted,
                    chunksRemoved + other.chunksRemoved,
                    externalDeleted + other.externalDeleted,
                    bytesFreed + other.bytesFreed,
                    regionsSkippedModified + other.regionsSkippedModified
            );
        }
    }

    /**
     * Receives region-by-region progress while trimming.
     */
    @FunctionalInterface
    public interface Progress {
        Progress NONE = (done, total, chunksRemoved, bytesFreed) -> {
        };

        void update(int done, int total, int chunksRemoved, long bytesFreed);
    }

    /**
     * Applies {@code shouldTrim} across {@code region}, {@code entities}, and {@code poi} folders.
     */
    public static Result trimDimension(final Path dimension, final LongPredicate shouldTrim) throws IOException {
        return trimDimension(dimension, shouldTrim, 1, Progress.NONE);
    }

    /**
     * Applies {@code shouldTrim} across {@code region}, {@code entities}, and {@code poi} folders,
     * reporting progress after each region file.
     */
    public static Result trimDimension(final Path dimension, final LongPredicate shouldTrim,
                                       final Progress progress) throws IOException {
        return trimDimension(dimension, shouldTrim, TrimResources.autoWriteThreads(false), progress);
    }

    /**
     * Applies {@code shouldTrim} in parallel across {@code threads} workers.
     * Cleans up any stale {@code .trim.tmp} files left over from interrupted runs.
     */
    public static Result trimDimension(final Path dimension, final LongPredicate shouldTrim,
                                       final int threads, final Progress progress) throws IOException {
        return trimDimensionInternal(dimension, shouldTrim, null, threads, progress);
    }

    /**
     * Applies a saved {@link TrimPlanFile.SavedPlan}, skipping any region file whose
     * {@code lastModified} timestamp changed after the plan was created (safety guarantee).
     */
    public static Result trimWithPlan(final Path dimension, final TrimPlanFile.SavedPlan plan,
                                      final int threads, final Progress progress) throws IOException {
        return trimDimensionInternal(dimension, plan::shouldTrim, plan, threads, progress);
    }

    private static Result trimDimensionInternal(final Path dimension,
                                                final LongPredicate shouldTrim,
                                                final TrimPlanFile.@Nullable SavedPlan plan,
                                                final int requestedThreads,
                                                final Progress progress) throws IOException {
        final var allFiles = new ArrayList<Path>();
        final var skipModified = new java.util.concurrent.atomic.AtomicInteger();
        final var modifiedRegions = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();

        // First collect region/ files and check timestamps if applying a saved plan
        for (final var folderName : List.of("region", "entities", "poi")) {
            final var folder = dimension.resolve(folderName);
            if (!Files.isDirectory(folder)) continue;
            try (final Stream<Path> stream = Files.list(folder)) {
                stream.forEach(path -> {
                    final var name = path.getFileName().toString();
                    if (name.endsWith(".trim.tmp")) {
                        try {
                            Files.deleteIfExists(path);
                        } catch (final IOException ignored) {
                        }
                        return;
                    }
                    final var coords = RegionReader.parseName(path);
                    if (coords == null) return;
                    if (plan != null) {
                        final var rkey = ChunkFacts.key(coords[0], coords[1]);
                        if (!plan.regions().containsKey(rkey)) return;
                        if (folderName.equals("region")) {
                            try {
                                final var currentMod = Files.getLastModifiedTime(path).toMillis();
                                if (!plan.isRegionUnmodified(coords[0], coords[1], currentMod)) {
                                    modifiedRegions.add(rkey);
                                    skipModified.incrementAndGet();
                                    return;
                                }
                            } catch (final IOException e) {
                                modifiedRegions.add(rkey);
                                skipModified.incrementAndGet();
                                return;
                            }
                        } else if (modifiedRegions.contains(rkey)) {
                            return;
                        }
                    }
                    allFiles.add(path);
                });
            }
        }

        final var totalFiles = allFiles.size();
        progress.update(0, totalFiles, 0, 0);
        if (totalFiles == 0) {
            return new Result(0, 0, 0, 0, 0, skipModified.get());
        }

        final var workers = Math.max(1, Math.min(requestedThreads, totalFiles));
        final var touched = new java.util.concurrent.atomic.AtomicInteger();
        final var deleted = new java.util.concurrent.atomic.AtomicInteger();
        final var removed = new java.util.concurrent.atomic.AtomicInteger();
        final var extDeleted = new java.util.concurrent.atomic.AtomicInteger();
        final var freed = new java.util.concurrent.atomic.AtomicLong();
        final var done = new java.util.concurrent.atomic.AtomicInteger();

        if (workers == 1) {
            for (final var file : allFiles) {
                final var r = trimRegion(file, shouldTrim);
                touched.addAndGet(r.regionsTouched());
                deleted.addAndGet(r.regionsDeleted());
                removed.addAndGet(r.chunksRemoved());
                extDeleted.addAndGet(r.externalDeleted());
                freed.addAndGet(r.bytesFreed());
                progress.update(done.incrementAndGet(), totalFiles, removed.get(), freed.get());
            }
        } else {
            final var executor = java.util.concurrent.Executors.newFixedThreadPool(workers);
            try {
                final var tasks = new ArrayList<java.util.concurrent.Callable<Void>>(totalFiles);
                for (final var file : allFiles) {
                    tasks.add(() -> {
                        final var r = trimRegion(file, shouldTrim);
                        touched.addAndGet(r.regionsTouched());
                        deleted.addAndGet(r.regionsDeleted());
                        removed.addAndGet(r.chunksRemoved());
                        extDeleted.addAndGet(r.externalDeleted());
                        freed.addAndGet(r.bytesFreed());
                        progress.update(done.incrementAndGet(), totalFiles, removed.get(), freed.get());
                        return null;
                    });
                }
                for (final var future : executor.invokeAll(tasks)) future.get();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while trimming", e);
            } catch (final java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof final IOException io) throw io;
                throw new IOException("Failed to trim region", e.getCause());
            } finally {
                executor.shutdownNow();
            }
        }

        return new Result(touched.get(), deleted.get(), removed.get(), extDeleted.get(), freed.get(), skipModified.get());
    }

    public static String formatBytes(final long bytes) {
        if (bytes < 1024) return bytes + " B";
        final var units = new String[]{"KB", "MB", "GB", "TB", "PB"};
        var value = bytes / 1024d;
        var unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024d;
            unit++;
        }
        return String.format(java.util.Locale.ROOT, "%.2f %s", value, units[unit]);
    }

    /**
     * Rewrites a single region file atomically, removing every chunk matching {@code shouldTrim}.
     * Files with no trimmed chunks are left untouched.
     */
    public static Result trimRegion(final Path path, final LongPredicate shouldTrim) throws IOException {
        final var coordinates = RegionReader.parseName(path);
        if (coordinates == null) return Result.EMPTY;
        final var regionX = coordinates[0];
        final var regionZ = coordinates[1];
        final var originalSize = Files.size(path);

        final var toDeleteExternal = new ArrayList<Path>();
        var removed = 0;
        var kept = 0;
        final int[] sorted;
        try (final var reader = new RegionReader(path, regionX, regionZ)) {
            sorted = reader.sortedIndices();
            for (final var index : sorted) {
                final var chunkX = regionX * 32 + (index & 31);
                final var chunkZ = regionZ * 32 + (index >> 5);
                if (shouldTrim.test(ChunkFacts.key(chunkX, chunkZ))) {
                    removed++;
                    final var external = reader.externalFile(index);
                    if (Files.isRegularFile(external)) toDeleteExternal.add(external);
                } else {
                    kept++;
                }
            }
            if (removed == 0) return Result.EMPTY;

            // if nothing remains, remove the entire region file
            if (kept == 0) {
                reader.close();
                Files.deleteIfExists(path);
                final var externalBytes = deleteExternal(toDeleteExternal);
                return new Result(1, 1, removed, toDeleteExternal.size(), originalSize + externalBytes);
            }

            final var temp = path.resolveSibling(path.getFileName() + ".trim.tmp");
            final var newOffsets = new int[1024];
            final var newTimestamps = new int[1024];
            final long newSize;
            try (final var out = FileChannel.open(temp,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                // reserve two 4 KB header sectors
                writeFully(out, ByteBuffer.wrap(ZERO_SECTOR), 0);
                writeFully(out, ByteBuffer.wrap(ZERO_SECTOR), SECTOR_BYTES);

                var currentSector = 2;
                for (final var index : sorted) {
                    final var chunkX = regionX * 32 + (index & 31);
                    final var chunkZ = regionZ * 32 + (index >> 5);
                    if (shouldTrim.test(ChunkFacts.key(chunkX, chunkZ))) continue;

                    final var raw = reader.readRaw(index);
                    if (raw == null) continue;
                    final var payloadLength = raw.data().length;
                    final var totalBytes = 4 + 1 + payloadLength;
                    final var sectors = (totalBytes + SECTOR_BYTES - 1) / SECTOR_BYTES;
                    if (sectors > 255) throw new IOException("Chunk exceeds 255 sectors: " + chunkX + "," + chunkZ);

                    final var chunkBuf = ByteBuffer.allocate(sectors * SECTOR_BYTES);
                    chunkBuf.putInt(payloadLength + 1);
                    chunkBuf.put((byte) raw.compressionByte());
                    chunkBuf.put(raw.data());
                    chunkBuf.flip();
                    writeFully(out, chunkBuf, (long) currentSector * SECTOR_BYTES);

                    newOffsets[index] = (currentSector << 8) | sectors;
                    newTimestamps[index] = raw.timestamp();
                    currentSector += sectors;
                }

                final var offsetHeader = ByteBuffer.allocate(SECTOR_BYTES);
                offsetHeader.asIntBuffer().put(newOffsets);
                writeFully(out, offsetHeader, 0);

                final var timestampHeader = ByteBuffer.allocate(SECTOR_BYTES);
                timestampHeader.asIntBuffer().put(newTimestamps);
                writeFully(out, timestampHeader, SECTOR_BYTES);

                out.force(true);
                newSize = out.size();
            } catch (final IOException | RuntimeException e) {
                try {
                    Files.deleteIfExists(temp);
                } catch (final IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
                throw e;
            }

            reader.close();
            replaceAtomically(temp, path);
            final var externalBytes = deleteExternal(toDeleteExternal);
            return new Result(1, 0, removed, toDeleteExternal.size(), Math.max(0, originalSize - newSize) + externalBytes);
        }
    }

    private static void replaceAtomically(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static long deleteExternal(final List<Path> files) {
        var freed = 0L;
        for (final var file : files) {
            try {
                if (Files.isRegularFile(file)) {
                    freed += Files.size(file);
                    Files.deleteIfExists(file);
                }
            } catch (final IOException ignored) {
                // external chunk is orphaned after the region header no longer references it
            }
        }
        return freed;
    }

    private static void writeFully(final FileChannel channel, final ByteBuffer source, long position) throws IOException {
        while (source.hasRemaining()) {
            position += channel.write(source, position);
        }
    }
}
