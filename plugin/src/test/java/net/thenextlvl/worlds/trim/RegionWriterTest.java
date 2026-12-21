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
        assertEquals(0L, Files.size(temp.resolve("region/r.0.0.mca")) % 4096L);
    }

    @Test
    void preservesLegacySpigot255SectorInlineOversizedChunkAndPadsTo4KiB() throws IOException {
        // Generate > 1 MB incompressible payload (> 256 sectors of 4096 bytes) stored inline with header sector count = 255
        final var rng = new java.util.Random(42L);
        final var hugeRaw = new byte[1_100_000];
        rng.nextBytes(hugeRaw);
        final var hugeNbt = ByteBuffer.allocate(hugeRaw.length + 64);
        final var prefix = NbtBuilder.root().intTag("DataVersion", 5000).build();
        // Build valid NBT containing a >1MB byte array so both RegionReader and NbtCursor can parse it
        final var baos = new ByteArrayOutputStream();
        try (final var dos = new java.io.DataOutputStream(baos)) {
            dos.writeByte(10);
            dos.writeUTF("");
            dos.writeByte(3);
            dos.writeUTF("DataVersion");
            dos.writeInt(5000);
            dos.writeByte(7); // TAG_Byte_Array
            dos.writeUTF("huge");
            dos.writeInt(hugeRaw.length);
            dos.write(hugeRaw);
            dos.writeByte(0);
        }
        final var hugeChunkBytes = baos.toByteArray();
        final var compressedHuge = deflate(hugeChunkBytes);
        final var hugeSectors = (5 + compressedHuge.length + 4095) / 4096;
        assertTrue(hugeSectors > 255);

        final var smallCompressed = deflate(prefix);
        final var offsets = ByteBuffer.allocate(4096);
        final var timestamps = ByteBuffer.allocate(4096);
        final var body = new ByteArrayOutputStream();

        // Slot 0: legacy Spigot inline >255-sector kept chunk (header count = 255)
        offsets.putInt(0, (2 << 8) | 255);
        timestamps.putInt(0, 7777);
        final var b0 = ByteBuffer.allocate(5 + compressedHuge.length);
        b0.putInt(compressedHuge.length + 1).put((byte) 2).put(compressedHuge);
        body.write(b0.array());
        body.write(new byte[hugeSectors * 4096 - b0.capacity()]);

        // Slot 1: trimmed chunk right after all hugeSectors
        final var slot1Sector = 2 + hugeSectors;
        offsets.putInt(4, (slot1Sector << 8) | 1);
        timestamps.putInt(4, 8888);
        final var b1 = ByteBuffer.allocate(5 + smallCompressed.length);
        b1.putInt(smallCompressed.length + 1).put((byte) 2).put(smallCompressed);
        body.write(b1.array());
        body.write(new byte[4096 - b1.capacity()]);

        // Slot 2: small kept chunk after slot 1
        final var slot2Sector = slot1Sector + 1;
        offsets.putInt(8, (slot2Sector << 8) | 1);
        timestamps.putInt(8, 9999);
        body.write(b1.array());
        body.write(new byte[4096 - b1.capacity()]);

        final var region = temp.resolve("r.0.0.mca");
        Files.write(region, ByteBuffer.allocate(8192 + body.size())
                .put(offsets.array()).put(timestamps.array()).put(body.toByteArray()).array());

        final var result = RegionWriter.trimRegion(region, key -> key == ChunkFacts.key(1, 0));
        assertEquals(1, result.chunksRemoved());
        assertEquals(0L, Files.size(region) % 4096L);

        try (final var reader = new RegionReader(region, 0, 0);
             final var scratch = new RegionReader.Scratch()) {
            assertTrue(reader.readDecompressed(0, scratch));
            assertEquals(hugeChunkBytes.length, scratch.length());
            assertFalse(reader.has(1));
            assertTrue(reader.readDecompressed(2, scratch));
            assertEquals(prefix.length, scratch.length());
            assertEquals(9999, reader.timestamp(2));
        }
    }

    @Test
    void isolatesCorruptRegionTriadWithoutDesyncingEntitiesOrAbortingHealthyRegions() throws IOException {
        final var payload = NbtBuilder.root().intTag("DataVersion", 1).build();

        // Triad (0,0): corrupt kept chunk header at index 1 in region/r.0.0.mca + trimmable index 0 across all 3 folders
        final var badRegion = writeRegion(temp.resolve("region"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload),
                new Entry(RegionReader.index(1, 0), 2, false, 2, payload));
        // Corrupt index 1's sector offset in region/r.0.0.mca so readRaw throws CorruptRegionException
        final var rawBytes = Files.readAllBytes(badRegion);
        ByteBuffer.wrap(rawBytes).putInt(RegionReader.index(1, 0) * 4, (9999 << 8) | 1);
        Files.write(badRegion, rawBytes);
        final var ent0 = writeRegion(temp.resolve("entities"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));
        final var poi0 = writeRegion(temp.resolve("poi"), "r.0.0.mca", 0, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));

        // Triad (1,0): healthy across all 3 folders
        writeRegion(temp.resolve("region"), "r.1.0.mca", 1, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload),
                new Entry(RegionReader.index(1, 0), 2, false, 2, payload));
        writeRegion(temp.resolve("entities"), "r.1.0.mca", 1, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));
        writeRegion(temp.resolve("poi"), "r.1.0.mca", 1, 0,
                new Entry(RegionReader.index(0, 0), 2, false, 1, payload));

        final var trimTargets = Set.of(ChunkFacts.key(0, 0), ChunkFacts.key(32, 0));
        final var result = RegionWriter.trimDimension(temp, trimTargets::contains, 2, RegionWriter.Progress.NONE);

        // Corrupt triad (0,0) skipped atomically: entities/r.0.0.mca and poi/r.0.0.mca NOT desynced!
        assertEquals(1, result.regionsSkippedCorrupt());
        assertTrue(Files.exists(badRegion));
        assertTrue(Files.exists(ent0));
        assertTrue(Files.exists(poi0));

        // Healthy triad (1,0) trimmed cleanly across all 3 folders
        assertEquals(3, result.regionsTouched());
        assertEquals(2, result.regionsDeleted());
        assertTrue(Files.exists(temp.resolve("region/r.1.0.mca")));
        assertFalse(Files.exists(temp.resolve("entities/r.1.0.mca")));
        assertFalse(Files.exists(temp.resolve("poi/r.1.0.mca")));
    }
}
