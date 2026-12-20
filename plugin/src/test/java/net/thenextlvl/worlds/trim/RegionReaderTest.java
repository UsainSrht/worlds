package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionReaderTest {
    @TempDir
    Path folder;

    private record Entry(int index, int compression, boolean external, byte[] payload) {
    }

    private static byte[] compress(final int type, final byte[] data) throws IOException {
        final var out = new ByteArrayOutputStream();
        switch (type) {
            case 1 -> {
                try (final var gzip = new GZIPOutputStream(out)) {
                    gzip.write(data);
                }
            }
            case 2 -> {
                try (final var deflate = new DeflaterOutputStream(out)) {
                    deflate.write(data);
                }
            }
            default -> out.write(data);
        }
        return out.toByteArray();
    }

    private Path write(final String name, final int regionX, final int regionZ, final Entry... entries) throws IOException {
        final var header = ByteBuffer.allocate(8192);
        final var body = new ByteArrayOutputStream();
        var sector = 2;
        for (final var entry : entries) {
            final var compressed = compress(entry.compression(), entry.payload());
            final var stored = entry.external() ? new byte[0] : compressed;
            final var buffer = ByteBuffer.allocate(4 + 1 + stored.length);
            buffer.putInt(stored.length + 1);
            buffer.put((byte) (entry.compression() | (entry.external() ? 128 : 0)));
            buffer.put(stored);
            final var sectors = (buffer.capacity() + 4095) / 4096;
            header.putInt(entry.index() * 4, sector << 8 | sectors);
            body.write(buffer.array());
            body.write(new byte[sectors * 4096 - buffer.capacity()]);
            sector += sectors;
            if (entry.external()) {
                final var x = regionX * 32 + (entry.index() & 31);
                final var z = regionZ * 32 + (entry.index() >> 5);
                Files.write(folder.resolve("c." + x + "." + z + ".mcc"), compressed);
            }
        }
        final var path = folder.resolve(name);
        Files.write(path, ByteBuffer.allocate(8192 + body.size()).put(header.array()).put(body.toByteArray()).array());
        return path;
    }

    private static byte[] chunk(final int dataVersion) throws IOException {
        return NbtBuilder.root().intTag("DataVersion", dataVersion).build();
    }

    private static int dataVersion(final RegionReader reader, final int index) throws IOException {
        try (final var in = reader.open(index)) {
            return (int) Nbt.readRoot(in, Set.of()).get("DataVersion");
        }
    }

    @Test
    void readsGzipDeflateAndUncompressed() throws IOException {
        final var path = write("r.0.0.mca", 0, 0,
                new Entry(0, 1, false, chunk(1)),
                new Entry(5, 2, false, chunk(2)),
                new Entry(1023, 3, false, chunk(3)));
        try (final var reader = new RegionReader(path, 0, 0)) {
            assertEquals(1, dataVersion(reader, 0));
            assertEquals(2, dataVersion(reader, 5));
            assertEquals(3, dataVersion(reader, 1023));
            assertTrue(reader.has(5));
            assertFalse(reader.has(6));
            assertNull(reader.open(6));
            assertEquals(1, reader.sectors(5));
        }
    }

    @Test
    void readsExternalChunksWithNegativeRegionCoordinates() throws IOException {
        final var path = write("r.-1.-2.mca", -1, -2, new Entry(33, 2, true, chunk(42)));
        try (final var reader = new RegionReader(path, -1, -2)) {
            assertEquals(42, dataVersion(reader, 33));
        }
    }

    @Test
    void rejectsUnsupportedCompressionAndBadOffsets() throws IOException {
        final var path = write("r.0.0.mca", 0, 0, new Entry(0, 9, false, chunk(1)));
        try (final var reader = new RegionReader(path, 0, 0)) {
            assertThrows(IOException.class, () -> reader.open(0));
        }

        final var broken = folder.resolve("r.1.0.mca");
        final var bytes = new byte[8192];
        ByteBuffer.wrap(bytes).putInt(0, 99 << 8 | 1);
        Files.write(broken, bytes);
        try (final var reader = new RegionReader(broken, 1, 0)) {
            assertThrows(IOException.class, () -> reader.open(0));
        }
    }

    @Test
    void toleratesEmptyRegionFiles() throws IOException {
        final var path = folder.resolve("r.0.0.mca");
        Files.write(path, new byte[0]);
        try (final var reader = new RegionReader(path, 0, 0)) {
            assertFalse(reader.has(0));
        }
    }

    @Test
    void parsesRegionNames() {
        assertArrayEquals(new int[]{-3, 7}, RegionReader.parseName(Path.of("r.-3.7.mca")));
        assertNull(RegionReader.parseName(Path.of("r.1.mca")));
        assertNull(RegionReader.parseName(Path.of("r.a.b.mca")));
        assertNull(RegionReader.parseName(Path.of("c.1.2.mcc")));
    }

    @Test
    void readsDecompressedChunkLargerThanInitialScratchBuffer() throws IOException {
        final var bigPayload = NbtBuilder.root()
                .intTag("DataVersion", 5136)
                .longArray("big", 12_000) // ~96 KB > 64 KB initial scratch buffer
                .build();
        assertTrue(bigPayload.length > 64 * 1024);
        final var path = write("r.0.0.mca", 0, 0, new Entry(0, 2, false, bigPayload));
        try (final var reader = new RegionReader(path, 0, 0);
             final var scratch = new RegionReader.Scratch()) {
            assertTrue(reader.readDecompressed(0, scratch));
            assertEquals(bigPayload.length, scratch.length());
            final var cursor = new NbtCursor();
            cursor.reset(scratch.buffer(), 0, scratch.length());
            cursor.beginRoot();
            assertEquals(3, cursor.readByte());
            assertEquals("DataVersion", cursor.readString());
            assertEquals(5136, cursor.readInt());
        }
    }
}
