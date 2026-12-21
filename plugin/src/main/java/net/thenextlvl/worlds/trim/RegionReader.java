package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.stream.Stream;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Read-only access to an Anvil region file ({@code r.x.z.mca}).
 * <p>
 * Supports both legacy {@link #open(int)} stream reads and zero-allocation
 * {@link #readDecompressed(int, Scratch)} reads using a reusable thread-local
 * {@link Scratch} buffer and {@link Inflater}.
 */
@NullMarked
public final class RegionReader implements Closeable {
    static final int SECTOR_BYTES = 4096;
    static final int EXTERNAL_FLAG = 128;
    private static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;

    /**
     * Indicates structural or stream corruption inside a source region file (as opposed to a target disk write error).
     */
    public static final class CorruptRegionException extends IOException {
        public CorruptRegionException(final String message) {
            super(message);
        }

        public CorruptRegionException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    private final Path path;
    private final int regionX;
    private final int regionZ;
    private final FileChannel channel;
    private final long fileSize;
    private final int[] offsets = new int[1024];
    private final int[] timestamps = new int[1024];

    /**
     * Reusable per-thread decompression buffers and {@link Inflater}.
     * Avoids allocating a new native inflater and byte arrays for every chunk.
     */
    public static final class Scratch implements Closeable {
        final Inflater inflater = new Inflater();
        byte[] compressed = new byte[16 * 1024];
        byte[] decompressed = new byte[64 * 1024];
        byte[] header = new byte[5];
        int decompressedLength;

        public byte[] buffer() {
            return decompressed;
        }

        public int length() {
            return decompressedLength;
        }

        void ensureCompressed(final int needed) {
            if (compressed.length < needed) compressed = new byte[grow(compressed.length, needed)];
        }

        void ensureDecompressed(final int needed) {
            if (decompressed.length < needed) decompressed = Arrays.copyOf(decompressed, grow(decompressed.length, needed));
        }

        private static int grow(final int current, final int needed) {
            final var doubled = (long) current << 1;
            return (int) Math.min(MAX_CHUNK_BYTES, Math.max(needed, doubled));
        }

        @Override
        public void close() {
            inflater.end();
        }
    }

    public RegionReader(final Path path, final int regionX, final int regionZ) throws IOException {
        this.path = path;
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            this.fileSize = channel.size();
            if (fileSize >= SECTOR_BYTES) {
                final var header = ByteBuffer.allocate(SECTOR_BYTES);
                readFully(channel, header, 0);
                header.flip();
                header.asIntBuffer().get(offsets);
            }
            if (fileSize >= SECTOR_BYTES * 2L) {
                final var tsHeader = ByteBuffer.allocate(SECTOR_BYTES);
                readFully(channel, tsHeader, SECTOR_BYTES);
                tsHeader.flip();
                tsHeader.asIntBuffer().get(timestamps);
            }
        } catch (final IOException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Parses {@code r.<x>.<z>.mca}
     *
     * @return the region coordinates, or {@code null} if the name doesn't match
     */
    public static int @Nullable [] parseName(final Path file) {
        final var name = file.getFileName().toString();
        if (!name.startsWith("r.") || !name.endsWith(".mca")) return null;
        final var parts = name.substring(2, name.length() - 4).split("\\.");
        if (parts.length != 2) return null;
        try {
            return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    public static int index(final int localX, final int localZ) {
        return localZ * 32 + localX;
    }

    public boolean has(final int index) {
        return offsets[index] != 0;
    }

    /**
     * @return the number of sectors occupied by the chunk, 0 if it doesn't exist
     */
    public int sectors(final int index) {
        return offsets[index] & 0xFF;
    }

    /**
     * @return the stored last-modified timestamp (epoch seconds) of the chunk
     */
    public int timestamp(final int index) {
        return timestamps[index];
    }

    public int offset(final int index) {
        return offsets[index];
    }

    /**
     * Returns present chunk indices sorted by sector offset so disk reads happen sequentially.
     */
    public int[] sortedIndices() {
        var count = 0;
        for (var i = 0; i < 1024; i++) if (offsets[i] != 0) count++;
        final var packed = new long[count];
        var cursor = 0;
        for (var i = 0; i < 1024; i++) {
            if (offsets[i] != 0) packed[cursor++] = ((long) (offsets[i] >>> 8) << 16) | i;
        }
        Arrays.sort(packed);
        final var indices = new int[count];
        for (var i = 0; i < count; i++) indices[i] = (int) (packed[i] & 0x3FF);
        return indices;
    }

    /**
     * Reads the raw (still compressed) payload for a chunk, for lossless region rewriting.
     */
    public record RawChunk(int compressionByte, byte[] data, int timestamp) {
        public boolean external() {
            return (compressionByte & EXTERNAL_FLAG) != 0;
        }
    }

    public @Nullable RawChunk readRaw(final int index) throws IOException {
        final var offset = offsets[index];
        if (offset == 0) return null;
        final var sector = offset >>> 8;
        final var count = offset & 0xFF;
        final var start = (long) sector * SECTOR_BYTES;
        if (sector < 2 || count == 0 || start + 5 > fileSize)
            throw new CorruptRegionException("Chunk offset out of bounds");

        final var headerBuf = ByteBuffer.allocate(5);
        readFully(channel, headerBuf, start);
        headerBuf.flip();
        final var length = headerBuf.getInt();
        final var compressionByte = headerBuf.get() & 0xFF;
        final var effectiveCount = effectiveSectorCount(count, length);
        if (length < 1 || length > MAX_CHUNK_BYTES || length > (long) effectiveCount * SECTOR_BYTES
                || start + 4L + length > fileSize
                || (long) (sector + effectiveCount) * SECTOR_BYTES > fileSize + SECTOR_BYTES)
            throw new CorruptRegionException("Invalid chunk length " + length);
        final var external = (compressionByte & EXTERNAL_FLAG) != 0;
        if (!external && length == 1) throw new CorruptRegionException("Chunk is empty");

        final var data = new byte[length - 1];
        if (data.length > 0) readFully(channel, ByteBuffer.wrap(data), start + 5);
        return new RawChunk(compressionByte, data, timestamps[index]);
    }

    /**
     * Reads and decompresses a chunk directly into {@code scratch}.
     *
     * @return {@code false} if the chunk does not exist
     */
    public boolean readDecompressed(final int index, final Scratch scratch) throws IOException {
        final var offset = offsets[index];
        if (offset == 0) return false;
        final var sector = offset >>> 8;
        final var count = offset & 0xFF;
        final var start = (long) sector * SECTOR_BYTES;
        if (sector < 2 || count == 0 || start + 5 > fileSize)
            throw new CorruptRegionException("Chunk offset out of bounds");

        final var headerBuf = ByteBuffer.wrap(scratch.header);
        headerBuf.clear();
        readFully(channel, headerBuf, start);
        headerBuf.flip();
        final var length = headerBuf.getInt();
        var compression = headerBuf.get() & 0xFF;
        final var effectiveCount = effectiveSectorCount(count, length);
        if (length < 1 || length > MAX_CHUNK_BYTES || length > (long) effectiveCount * SECTOR_BYTES
                || start + 4L + length > fileSize
                || (long) (sector + effectiveCount) * SECTOR_BYTES > fileSize + SECTOR_BYTES)
            throw new CorruptRegionException("Invalid chunk length " + length);
        final var external = (compression & EXTERNAL_FLAG) != 0;
        compression &= ~EXTERNAL_FLAG;
        if (!external && length == 1) throw new CorruptRegionException("Chunk is empty");

        final byte[] raw;
        final int rawLength;
        if (external) {
            final var externalFile = externalFile(index);
            if (!Files.isRegularFile(externalFile))
                throw new CorruptRegionException("Missing external chunk file " + externalFile.getFileName());
            final var size = Files.size(externalFile);
            if (size > MAX_CHUNK_BYTES) throw new CorruptRegionException("External chunk is too large");
            raw = Files.readAllBytes(externalFile);
            rawLength = raw.length;
        } else {
            rawLength = length - 1;
            scratch.ensureCompressed(rawLength);
            raw = scratch.compressed;
            final var buf = ByteBuffer.wrap(raw, 0, rawLength);
            readFully(channel, buf, start + 5);
        }

        switch (compression) {
            case 2 -> inflate(raw, rawLength, scratch);
            case 3 -> {
                if (rawLength > MAX_CHUNK_BYTES) throw new CorruptRegionException("Chunk is too large");
                scratch.ensureDecompressed(rawLength);
                System.arraycopy(raw, 0, scratch.decompressed, 0, rawLength);
                scratch.decompressedLength = rawLength;
            }
            case 1 -> readAll(new GZIPInputStream(new ByteArrayInputStream(raw, 0, rawLength)), scratch);
            case 4 -> readAll(lz4(new ByteArrayInputStream(raw, 0, rawLength), path), scratch);
            default -> throw new CorruptRegionException("Unsupported compression type " + compression);
        }
        return true;
    }

    /**
     * Spigot legacy oversized chunk compatibility: when the 1-byte header sector count is maxed at 255,
     * the real inline sector count is derived from the 4-byte chunk length prefix (matching Paper's RegionFile).
     */
    private static int effectiveSectorCount(final int headerCount, final int length) {
        if (headerCount == 255 && length > 255 * SECTOR_BYTES - 4 && length <= MAX_CHUNK_BYTES) {
            return (int) (((long) length + 4 + SECTOR_BYTES - 1) / SECTOR_BYTES);
        }
        return headerCount;
    }

    /**
     * @return a stream of the decompressed chunk NBT, or {@code null} if the chunk doesn't exist
     * @throws IOException if the data is malformed or uses an unsupported compression
     */
    public @Nullable DataInputStream open(final int index) throws IOException {
        final var rawChunk = readRaw(index);
        if (rawChunk == null) return null;
        final var external = rawChunk.external();
        final var compression = rawChunk.compressionByte() & ~EXTERNAL_FLAG;

        final InputStream raw;
        if (external) {
            final var externalFile = externalFile(index);
            if (!Files.isRegularFile(externalFile))
                throw new CorruptRegionException("Missing external chunk file " + externalFile.getFileName());
            if (Files.size(externalFile) > MAX_CHUNK_BYTES) throw new CorruptRegionException("External chunk is too large");
            raw = new ByteArrayInputStream(Files.readAllBytes(externalFile));
        } else {
            raw = new ByteArrayInputStream(rawChunk.data());
        }
        return new DataInputStream(new BufferedInputStream(decompress(compression, raw, path), 8192));
    }

    public Path externalFile(final int index) {
        final var chunkX = regionX * 32 + (index & 31);
        final var chunkZ = regionZ * 32 + (index >> 5);
        return path.resolveSibling("c." + chunkX + "." + chunkZ + ".mcc");
    }

    private static void inflate(final byte[] input, final int inputLength, final Scratch scratch) throws IOException {
        final var inflater = scratch.inflater;
        inflater.reset();
        inflater.setInput(input, 0, inputLength);
        var total = 0;
        try {
            while (!inflater.finished()) {
                if (total >= MAX_CHUNK_BYTES) throw new CorruptRegionException("Chunk is too large");
                if (total == scratch.decompressed.length) scratch.ensureDecompressed(total + 1);
                final var produced = inflater.inflate(scratch.decompressed, total, scratch.decompressed.length - total);
                total += produced;
                if (produced == 0 && !inflater.finished()) {
                    if (inflater.needsInput() || inflater.needsDictionary())
                        throw new CorruptRegionException("Truncated or invalid zlib stream");
                    scratch.ensureDecompressed(total + 1);
                }
            }
        } catch (final DataFormatException e) {
            throw new CorruptRegionException("Invalid zlib chunk data", e);
        }
        scratch.decompressedLength = total;
    }

    private static void readAll(final InputStream stream, final Scratch scratch) throws IOException {
        try (stream) {
            var total = 0;
            while (true) {
                if (total >= MAX_CHUNK_BYTES) throw new CorruptRegionException("Chunk is too large");
                if (total == scratch.decompressed.length) scratch.ensureDecompressed(total + 1);
                final var read = stream.read(scratch.decompressed, total, scratch.decompressed.length - total);
                if (read == -1) break;
                total += read;
            }
            scratch.decompressedLength = total;
        }
    }

    private static void readFully(final FileChannel channel, final ByteBuffer target, long position) throws IOException {
        while (target.hasRemaining()) {
            final var read = channel.read(target, position);
            if (read == -1) throw new CorruptRegionException("Unexpected end of region file");
            position += read;
        }
    }

    private static InputStream decompress(final int compression, final InputStream raw, final Path contextPath) throws IOException {
        return switch (compression) {
            case 1 -> new GZIPInputStream(raw);
            case 2 -> new InflaterInputStream(raw);
            case 3 -> raw;
            case 4 -> lz4(raw, contextPath);
            default -> throw new CorruptRegionException("Unsupported compression type " + compression);
        };
    }

    private static volatile @Nullable MethodHandle lz4Constructor;
    private static volatile boolean lz4Searched;
    private static final Object LZ4_LOCK = new Object();

    // lz4-java ships with Paper (libraries/at/yawk/lz4/lz4-java/...), cached once and auto-discovered in standalone CLI mode
    private static InputStream lz4(final InputStream raw, final @Nullable Path contextPath) throws IOException {
        var ctor = lz4Constructor;
        if (ctor == null) {
            ctor = resolveLz4Constructor(contextPath);
            if (ctor == null) {
                throw new IOException("LZ4 is not available (add Paper's libraries/at/yawk/lz4/lz4-java jar to -cp)");
            }
        }
        try {
            return (InputStream) ctor.invoke(raw);
        } catch (final IOException | RuntimeException | Error e) {
            throw e;
        } catch (final Throwable t) {
            throw new IOException("Failed to initialize LZ4 stream", t);
        }
    }

    private static @Nullable MethodHandle resolveLz4Constructor(final @Nullable Path contextPath) {
        synchronized (LZ4_LOCK) {
            if (lz4Constructor != null) return lz4Constructor;
            try {
                final var type = Class.forName("net.jpountz.lz4.LZ4BlockInputStream");
                final var handle = MethodHandles.publicLookup()
                        .findConstructor(type, MethodType.methodType(void.class, InputStream.class));
                lz4Constructor = handle;
                return handle;
            } catch (final ReflectiveOperationException | LinkageError ignored) {
            }
            if (lz4Searched) return null;
            lz4Searched = true;
            final var jar = findPaperLz4Jar(contextPath);
            if (jar == null) return null;
            try {
                final var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, RegionReader.class.getClassLoader());
                final var type = Class.forName("net.jpountz.lz4.LZ4BlockInputStream", true, loader);
                final var handle = MethodHandles.publicLookup()
                        .findConstructor(type, MethodType.methodType(void.class, InputStream.class));
                lz4Constructor = handle;
                return handle;
            } catch (final IOException | ReflectiveOperationException | LinkageError ignored) {
                return null;
            }
        }
    }

    private static @Nullable Path findPaperLz4Jar(final @Nullable Path contextPath) {
        final var roots = new java.util.LinkedHashSet<Path>();
        roots.add(Path.of("").toAbsolutePath().normalize());
        if (contextPath != null) {
            var p = contextPath.toAbsolutePath().normalize().getParent();
            for (var depth = 0; depth < 6 && p != null; depth++, p = p.getParent()) {
                roots.add(p);
            }
        }
        for (final var root : roots) {
            for (final var rel : new String[]{"libraries/at/yawk/lz4/lz4-java", "libraries/org/lz4/lz4-java"}) {
                final var dir = root.resolve(rel);
                if (!Files.isDirectory(dir)) continue;
                try (final Stream<Path> walk = Files.walk(dir, 3)) {
                    final var found = walk.filter(Files::isRegularFile)
                            .filter(f -> {
                                final var n = f.getFileName().toString();
                                return n.startsWith("lz4-java-") && n.endsWith(".jar")
                                        && !n.endsWith("-sources.jar") && !n.endsWith("-javadoc.jar");
                            })
                            .findFirst();
                    if (found.isPresent()) return found.get();
                } catch (final IOException ignored) {
                }
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
