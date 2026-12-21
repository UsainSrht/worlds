package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Compact gzipped binary format for:
 * <ul>
 *     <li>Saved trim plans ({@code .plan}): ~144 bytes/region uncompressed (~10–30 B gzipped) so a
 *         900 GB world never has to be scanned twice.</li>
 *     <li>Incremental scan checkpoints ({@code .plan.part}): stores per-region {@code byte[1024]}
 *         state so interrupted scans can {@code --resume} right where they stopped.</li>
 * </ul>
 */
@NullMarked
public final class TrimPlanFile {
    private static final int PLAN_MAGIC = 0x5754524D; // "WTRM"
    private static final int CHECKPOINT_MAGIC = 0x57434B50; // "WCKP"
    private static final int FORMAT_VERSION = 1;
    private static final int CHECKPOINT_VERSION = 2;

    private TrimPlanFile() {
    }

    public record RegionTrimBits(long lastModified, long[] trimBits) {
        public boolean shouldTrim(final int localIndex) {
            return (trimBits[localIndex >>> 6] & (1L << (localIndex & 63))) != 0;
        }
    }

    public record SavedPlan(String worldKey, int dataVersion, TrimOptions options,
                            long createdAtEpochMs, Set<String> ignoredKeys,
                            Map<Long, RegionTrimBits> regions, long totalTrimChunks) {
        public boolean shouldTrim(final long chunkKey) {
            final var cx = ChunkFacts.keyX(chunkKey);
            final var cz = ChunkFacts.keyZ(chunkKey);
            final var bits = regions.get(ChunkFacts.key(cx >> 5, cz >> 5));
            return bits != null && bits.shouldTrim(RegionReader.index(cx & 31, cz & 31));
        }

        public boolean isRegionUnmodified(final int regionX, final int regionZ, final long currentLastModified) {
            final var bits = regions.get(ChunkFacts.key(regionX, regionZ));
            if (bits == null) return false;
            return bits.lastModified() == currentLastModified;
        }
    }

    public static void write(final Path output, final String worldKey, final int dataVersion,
                             final TrimOptions options, final Set<String> ignoredKeys,
                             final RegionTable table) throws IOException {
        if (output.getParent() != null) Files.createDirectories(output.getParent());
        final var temp = output.resolveSibling(output.getFileName() + ".tmp");
        try (final var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))) {
            out.writeInt(PLAN_MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeUTF(worldKey);
            out.writeInt(dataVersion);
            out.writeLong(options.inhabitedTicks());
            out.writeInt(options.margin());
            out.writeBoolean(options.all());
            out.writeLong(System.currentTimeMillis());

            out.writeInt(ignoredKeys.size());
            for (final var key : ignoredKeys) out.writeUTF(key);

            final var toWrite = new ArrayList<Map.Entry<Long, RegionTable.RegionData>>();
            table.forEachRegion((rkey, data) -> {
                if (data.countTrimChunks() > 0) toWrite.add(Map.entry(rkey, data));
            });

            out.writeInt(toWrite.size());
            for (final var entry : toWrite) {
                final var rkey = entry.getKey();
                final var data = entry.getValue();
                out.writeInt(ChunkFacts.keyX(rkey));
                out.writeInt(ChunkFacts.keyZ(rkey));
                out.writeLong(data.lastModified());
                final var bits = data.packTrimBits();
                for (final var word : bits) out.writeLong(word);
            }
        } catch (final IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (final IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        replaceAtomically(temp, output);
    }

    public static SavedPlan read(final Path file) throws IOException {
        try (final var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
            final var magic = in.readInt();
            if (magic != PLAN_MAGIC) throw new IOException("Invalid trim plan magic: " + Integer.toHexString(magic));
            final var version = in.readInt();
            if (version != FORMAT_VERSION) throw new IOException("Unsupported trim plan version: " + version);
            final var worldKey = in.readUTF();
            final var dataVersion = in.readInt();
            final var inhabitedTicks = in.readLong();
            final var margin = in.readInt();
            final var all = in.readBoolean();
            final var createdAt = in.readLong();

            final var ignoredCount = in.readInt();
            final var ignoredKeys = new TreeSet<String>();
            for (var i = 0; i < ignoredCount; i++) ignoredKeys.add(in.readUTF());

            final var regionCount = in.readInt();
            final var regions = new HashMap<Long, RegionTrimBits>(regionCount * 2 + 1);
            var totalTrimChunks = 0L;
            for (var i = 0; i < regionCount; i++) {
                final var rx = in.readInt();
                final var rz = in.readInt();
                final var lastMod = in.readLong();
                final var bits = new long[16];
                for (var w = 0; w < 16; w++) {
                    bits[w] = in.readLong();
                    totalTrimChunks += Long.bitCount(bits[w]);
                }
                regions.put(ChunkFacts.key(rx, rz), new RegionTrimBits(lastMod, bits));
            }
            return new SavedPlan(worldKey, dataVersion, new TrimOptions(inhabitedTicks, margin, all),
                    createdAt, ignoredKeys, regions, totalTrimChunks);
        }
    }

    /**
     * Auxiliary scan state persisted alongside {@link RegionTable} in v2 checkpoints so {@code --resume}
     * preserves custom direct NBT key protections, structure start references, histograms, and warnings.
     */
    public record CheckpointState(Map<String, Long> customKeyCounts,
                                  Set<String> ignoredKeys,
                                  Map<String, Map<Long, long[]>> customKeyRegionBits,
                                  Set<Long> protectedStructureStarts,
                                  Map<Integer, Long> dataVersions,
                                  long readableCount,
                                  long nonZeroInhabited,
                                  long reachedInhabited,
                                  boolean firstInhabitedSet,
                                  long firstInhabited,
                                  boolean allSameInhabited,
                                  long unreadableCount) {
        public static final CheckpointState EMPTY = new CheckpointState(
                Map.of(), Set.of(), Map.of(), Set.of(), Map.of(),
                0L, 0L, 0L, false, 0L, true, 0L
        );
    }

    public static void writeCheckpoint(final Path checkpoint, final String worldKey, final int dataVersion,
                                       final TrimOptions options, final RegionTable table,
                                       final long totalBytes, final long totalSectors) throws IOException {
        writeCheckpoint(checkpoint, worldKey, dataVersion, options, table, totalBytes, totalSectors, CheckpointState.EMPTY);
    }

    public static void writeCheckpoint(final Path checkpoint, final String worldKey, final int dataVersion,
                                       final TrimOptions options, final RegionTable table,
                                       final long totalBytes, final long totalSectors,
                                       final CheckpointState state) throws IOException {
        if (checkpoint.getParent() != null) Files.createDirectories(checkpoint.getParent());
        final var temp = checkpoint.resolveSibling(checkpoint.getFileName() + ".tmp");
        final var snapshot = new ArrayList<Map.Entry<Long, RegionTable.RegionData>>(table.regionCount());
        table.forEachRegion((rkey, data) -> snapshot.add(Map.entry(rkey, data)));

        try (final var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))) {
            out.writeInt(CHECKPOINT_MAGIC);
            out.writeInt(CHECKPOINT_VERSION);
            out.writeUTF(worldKey);
            out.writeInt(dataVersion);
            out.writeLong(options.inhabitedTicks());
            out.writeInt(options.margin());
            out.writeBoolean(options.all());
            out.writeLong(totalBytes);
            out.writeLong(totalSectors);
            out.writeInt(snapshot.size());
            for (final var entry : snapshot) {
                final var rkey = entry.getKey();
                final var data = entry.getValue();
                out.writeInt(ChunkFacts.keyX(rkey));
                out.writeInt(ChunkFacts.keyZ(rkey));
                out.writeLong(data.lastModified());
                out.write(data.rawCategories());
            }

            // v2 auxiliary scan state
            out.writeInt(state.customKeyCounts().size());
            for (final var e : state.customKeyCounts().entrySet()) {
                out.writeUTF(e.getKey());
                out.writeLong(e.getValue());
            }
            out.writeInt(state.ignoredKeys().size());
            for (final var k : state.ignoredKeys()) out.writeUTF(k);

            out.writeInt(state.customKeyRegionBits().size());
            for (final var e : state.customKeyRegionBits().entrySet()) {
                out.writeUTF(e.getKey());
                final var regionMap = e.getValue();
                out.writeInt(regionMap.size());
                for (final var re : regionMap.entrySet()) {
                    out.writeLong(re.getKey());
                    final var words = re.getValue();
                    for (var w = 0; w < 16; w++) out.writeLong(words[w]);
                }
            }

            out.writeInt(state.protectedStructureStarts().size());
            for (final var s : state.protectedStructureStarts()) out.writeLong(s);

            out.writeInt(state.dataVersions().size());
            for (final var e : state.dataVersions().entrySet()) {
                out.writeInt(e.getKey());
                out.writeLong(e.getValue());
            }

            out.writeLong(state.readableCount());
            out.writeLong(state.nonZeroInhabited());
            out.writeLong(state.reachedInhabited());
            out.writeBoolean(state.firstInhabitedSet());
            out.writeLong(state.firstInhabited());
            out.writeBoolean(state.allSameInhabited());
            out.writeLong(state.unreadableCount());
        } catch (final IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (final IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        replaceAtomically(temp, checkpoint);
    }

    public record LoadedCheckpoint(String worldKey, int dataVersion, TrimOptions options,
                                   int regionsLoaded, long totalBytes, long totalSectors,
                                   CheckpointState state) {
        public LoadedCheckpoint(final String worldKey, final int dataVersion, final TrimOptions options,
                                final int regionsLoaded, final long totalBytes, final long totalSectors) {
            this(worldKey, dataVersion, options, regionsLoaded, totalBytes, totalSectors, CheckpointState.EMPTY);
        }
    }

    public static LoadedCheckpoint loadCheckpoint(final Path checkpoint, final RegionTable target) throws IOException {
        try (final var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(checkpoint))))) {
            final var magic = in.readInt();
            if (magic != CHECKPOINT_MAGIC) throw new IOException("Invalid checkpoint magic: " + Integer.toHexString(magic));
            final var version = in.readInt();
            if (version != FORMAT_VERSION && version != CHECKPOINT_VERSION) {
                throw new IOException("Unsupported checkpoint version: " + version);
            }
            final var worldKey = in.readUTF();
            final var dataVersion = in.readInt();
            final var inhabitedTicks = in.readLong();
            final var margin = in.readInt();
            final var all = in.readBoolean();
            final var totalBytes = in.readLong();
            final var totalSectors = in.readLong();
            final var count = in.readInt();
            for (var i = 0; i < count; i++) {
                final var rx = in.readInt();
                final var rz = in.readInt();
                final var lastMod = in.readLong();
                final var cats = new byte[RegionTable.CHUNKS_PER_REGION];
                in.readFully(cats);
                target.put(rx, rz, new RegionTable.RegionData(cats, lastMod));
            }
            if (version == FORMAT_VERSION) {
                return new LoadedCheckpoint(worldKey, dataVersion, new TrimOptions(inhabitedTicks, margin, all),
                        count, totalBytes, totalSectors, CheckpointState.EMPTY);
            }

            final var keyCountSize = in.readInt();
            final var customKeyCounts = new HashMap<String, Long>(keyCountSize * 2 + 1);
            for (var i = 0; i < keyCountSize; i++) customKeyCounts.put(in.readUTF(), in.readLong());

            final var ignoredSize = in.readInt();
            final var ignoredKeys = new TreeSet<String>();
            for (var i = 0; i < ignoredSize; i++) ignoredKeys.add(in.readUTF());

            final var bitsKeySize = in.readInt();
            final var customKeyRegionBits = new HashMap<String, Map<Long, long[]>>(bitsKeySize * 2 + 1);
            for (var i = 0; i < bitsKeySize; i++) {
                final var key = in.readUTF();
                final var regSize = in.readInt();
                final var regMap = new HashMap<Long, long[]>(regSize * 2 + 1);
                for (var r = 0; r < regSize; r++) {
                    final var rkey = in.readLong();
                    final var words = new long[16];
                    for (var w = 0; w < 16; w++) words[w] = in.readLong();
                    regMap.put(rkey, words);
                }
                customKeyRegionBits.put(key, regMap);
            }

            final var startsSize = in.readInt();
            final var protectedStarts = new java.util.HashSet<Long>(startsSize * 2 + 1);
            for (var i = 0; i < startsSize; i++) protectedStarts.add(in.readLong());

            final var dvSize = in.readInt();
            final var dataVersions = new HashMap<Integer, Long>(dvSize * 2 + 1);
            for (var i = 0; i < dvSize; i++) dataVersions.put(in.readInt(), in.readLong());

            final var readableCount = in.readLong();
            final var nonZeroInhabited = in.readLong();
            final var reachedInhabited = in.readLong();
            final var firstInhabitedSet = in.readBoolean();
            final var firstInhabited = in.readLong();
            final var allSameInhabited = in.readBoolean();
            final var unreadableCount = in.readLong();

            final var state = new CheckpointState(
                    customKeyCounts, ignoredKeys, customKeyRegionBits, protectedStarts, dataVersions,
                    readableCount, nonZeroInhabited, reachedInhabited,
                    firstInhabitedSet, firstInhabited, allSameInhabited, unreadableCount
            );
            return new LoadedCheckpoint(worldKey, dataVersion, new TrimOptions(inhabitedTicks, margin, all),
                    count, totalBytes, totalSectors, state);
        }
    }

    private static void replaceAtomically(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
