package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Automatic CPU, thread, memory, free-space, and {@code session.lock} calculations
 * so scanning and trimming scale safely from small test worlds up to ~900 GB production worlds
 * without exhausting RAM or starving the host.
 */
@NullMarked
public final class TrimResources {
    private static final long MIN_SPARSE_CAP = 100_000L;
    private static final long MAX_SPARSE_CAP = 5_000_000L;

    private TrimResources() {
    }

    /**
     * Picks a safe scan thread count based on available CPU cores (container/cgroup aware on Java 25).
     */
    public static int autoScanThreads(final boolean standalone) {
        final var cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        return standalone
                ? Math.max(1, Math.min(cores - 1, 16))
                : Math.max(1, Math.min(Math.max(1, cores / 2), 8));
    }

    /**
     * Picks a safe region-rewrite thread count to avoid saturating disk I/O queues.
     */
    public static int autoWriteThreads(final boolean standalone) {
        final var cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        return standalone
                ? Math.max(1, Math.min(Math.max(1, cores / 2), 8))
                : Math.max(1, Math.min(Math.max(1, cores / 2), 4));
    }

    /**
     * Maximum number of sparse chunk coordinates to track per unknown direct NBT key
     * before promoting that key to an ignored blanket marker (scaled to JVM max heap).
     */
    public static int maxSparseKeyEntries() {
        final var maxMem = Runtime.getRuntime().maxMemory();
        // allocate at most ~8% of max heap assuming ~16 bytes per packed coordinate entry
        final var budgetEntries = (long) ((maxMem * 0.08) / 16.0);
        return (int) Math.max(MIN_SPARSE_CAP, Math.min(MAX_SPARSE_CAP, budgetEntries));
    }

    public static int heapUsagePercent() {
        final var rt = Runtime.getRuntime();
        final var max = Math.max(1L, rt.maxMemory());
        final var used = rt.totalMemory() - rt.freeMemory();
        return (int) Math.min(100L, (used * 100L) / max);
    }

    /**
     * Checks whether a running Minecraft server holds {@code session.lock}
     * in {@code dimensionDir} or up to 3 parent directories (e.g. {@code world/session.lock}).
     */
    public static boolean isSessionLocked(final Path dimensionDir) {
        var current = dimensionDir.toAbsolutePath().normalize();
        for (var depth = 0; depth <= 3 && current != null; depth++) {
            final var lockFile = current.resolve("session.lock");
            if (Files.isRegularFile(lockFile) && isFileLocked(lockFile)) return true;
            current = current.getParent();
        }
        return false;
    }

    private static boolean isFileLocked(final Path lockFile) {
        try (final var channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            final var lock = channel.tryLock();
            if (lock == null) return true;
            lock.release();
            return false;
        } catch (final OverlappingFileLockException e) {
            return true;
        } catch (final IOException e) {
            // on Windows a locked file often throws IOException rather than returning null
            return true;
        }
    }

    /**
     * Returns usable bytes on the filesystem containing {@code path}, or {@code -1} if unavailable.
     */
    public static long usableSpace(final Path path) {
        try {
            return Files.getFileStore(path).getUsableSpace();
        } catch (final IOException e) {
            return -1L;
        }
    }

    /**
     * Finds the largest {@code .mca} file size under {@code region}, {@code entities}, or {@code poi}.
     */
    public static long largestRegionFileSize(final Path dimension) {
        var max = 0L;
        for (final var folderName : new String[]{"region", "entities", "poi"}) {
            final var folder = dimension.resolve(folderName);
            if (!Files.isDirectory(folder)) continue;
            try (final var stream = Files.list(folder)) {
                final var iter = stream.iterator();
                while (iter.hasNext()) {
                    final var file = iter.next();
                    if (RegionReader.parseName(file) == null) continue;
                    try {
                        final var size = Files.size(file);
                        if (size > max) max = size;
                    } catch (final IOException ignored) {
                    }
                }
            } catch (final IOException ignored) {
            }
        }
        return max;
    }
}
