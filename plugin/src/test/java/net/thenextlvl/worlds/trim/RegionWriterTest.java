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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionWriterTest {
    @TempDir
    Path temp;

    private record Entry(int index, int compression, boolean external, int timestamp, byte[] payload) {
    }

    private static byte[] deflate(final byte[] data) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (final var deflater = new DeflaterOutputStream(out)) {
            deflater.write(data);
        }
        return out.toByteArray();
    }

    private static Path writeRegion(final Path folder, final String name, final int rx, final int rz, final Entry... entries) throws IOException {
        Files.createDirectories(folder);
        final var offsets = ByteBuffer.allocate(4096);
        final var timestamps = ByteBuffer.allocate(4096);
        final var body = new ByteArrayOutputStream();
        var sector = 2;
        for (final var entry : entries) {
            final var compressed = entry.compression() == 2 ? deflate(entry.payload()) : entry.payload();
            final var stored = entry.external() ? new byte[0] : compressed;
            final var buffer = ByteBuffer.allocate(4 + 1 + stored.length);
            buffer.putInt(stored.length + 1);
            buffer.put((byte) (entry.compression() | (entry.external() ? 128 : 0)));
            buffer.put(stored);
            final var sectors = (buffer.capacity() + 4095) / 4096;
            offsets.putInt(entry.index() * 4, (sector << 8) | sectors);
            timestamps.putInt(entry.index() * 4, entry.timestamp());
            body.write(buffer.array());
            body.write(new byte[sectors * 4096 - buffer.capacity()]);
            sector += sectors;
            if (entry.external()) {
                final var cx = rx * 32 + (entry.index() & 31);
                final var cz = rz * 32 + (entry.index() >> 5);
                Files.write(folder.resolve("c." + cx + "." + cz + ".mcc"), compressed);
            }
        }
        final var path = folder.resolve(name);
        Files.write(path, ByteBuffer.allocate(8192 + body.size())
                .put(offsets.array())
                .put(timestamps.array())
                .put(body.toByteArray())
                .array());
        return path;
    }

    @Test
    void compactsRegionPreservesKeptChunksAndTimestamps() throws IOException {
        final var keepPayload = NbtBuilder.root().intTag("DataVersion", 100).build();
        final var dropPayload = NbtBuilder.root().intTag("DataVersion", 200).build();
        final var region = writeRegion(temp, "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1111, keepPayload),
                new Entry(RegionReader.index(1, 0), 2, false, 2222, dropPayload),
                new Entry(RegionReader.index(2, 0), 2, true, 3333, dropPayload),
                new Entry(RegionReader.index(3, 0), 2, true, 4444, keepPayload));

        final var beforeSize = Files.size(region);
        final var trimSet = Set.of(ChunkFacts.key(1, 0), ChunkFacts.key(2, 0));

        final var result = RegionWriter.trimRegion(region, trimSet::contains);
        assertEquals(1, result.regionsTouched());
        assertEquals(0, result.regionsDeleted());
        assertEquals(2, result.chunksRemoved());
        assertEquals(1, result.externalDeleted());
        assertTrue(Files.size(region) < beforeSize);
        assertTrue(result.bytesFreed() > 0);
        assertFalse(Files.exists(temp.resolve("c.2.0.mcc")));
        assertTrue(Files.exists(temp.resolve("c.3.0.mcc")));

        try (final var reader = new RegionReader(region, 0, 0)) {
            assertTrue(reader.has(RegionReader.index(0, 0)));
            assertEquals(1111, reader.timestamp(RegionReader.index(0, 0)));
            assertFalse(reader.has(RegionReader.index(1, 0)));
            assertFalse(reader.has(RegionReader.index(2, 0)));
            assertTrue(reader.has(RegionReader.index(3, 0)));
            assertEquals(4444, reader.timestamp(RegionReader.index(3, 0)));

            try (final var in = reader.open(RegionReader.index(0, 0))) {
                assertEquals(100, Nbt.readRoot(in, Set.of()).get("DataVersion"));
            }
            try (final var in = reader.open(RegionReader.index(3, 0))) {
                assertEquals(100, Nbt.readRoot(in, Set.of()).get("DataVersion"));
            }
        }
    }

    @Test
    void deletesEmptiedRegionAndLeavesUntouchedRegionAlone() throws IOException {
        final var payload = NbtBuilder.root().intTag("DataVersion", 1).build();
        final var dropped = writeRegion(temp, "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));
        final var untouched = writeRegion(temp, "r.1.0.mca", 1, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 2, payload));

        final var result = RegionWriter.trimRegion(dropped, key -> key == ChunkFacts.key(0, 0));
        assertEquals(1, result.regionsDeleted());
        assertFalse(Files.exists(dropped));

        final var untouchedResult = RegionWriter.trimRegion(untouched, key -> false);
        assertEquals(RegionWriter.Result.EMPTY, untouchedResult);
        assertTrue(Files.exists(untouched));
    }

    @Test
    void trimsAcrossRegionEntitiesAndPoiFolders() throws IOException {
        final var payload = NbtBuilder.root().intTag("DataVersion", 1).build();
        writeRegion(temp.resolve("region"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload),
                new Entry(RegionReader.index(1, 0), 2, false, 2, payload));
        writeRegion(temp.resolve("entities"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));
        writeRegion(temp.resolve("poi"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));

        final var result = RegionWriter.trimDimension(temp, key -> key == ChunkFacts.key(0, 0));
        assertEquals(3, result.regionsTouched());
        assertEquals(2, result.regionsDeleted()); // entities and poi became empty
        assertEquals(3, result.chunksRemoved());
        assertTrue(Files.exists(temp.resolve("region/r.0.0.mca")));
        assertFalse(Files.exists(temp.resolve("entities/r.0.0.mca")));
        assertFalse(Files.exists(temp.resolve("poi/r.0.0.mca")));
    }
}
