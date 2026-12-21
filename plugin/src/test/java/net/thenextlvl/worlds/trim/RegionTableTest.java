package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;

import static net.thenextlvl.worlds.trim.TrimPlan.Category.BUILT;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.MARGIN;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.PLUGIN;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.TRIM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionTableTest {
    @TempDir
    Path temp;

    private static byte[] deflate(final byte[] data) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (final var d = new DeflaterOutputStream(out)) {
            d.write(data);
        }
        return out.toByteArray();
    }

    private static Path writeRegion(final Path folder, final String name, final Map<Integer, byte[]> chunks) throws IOException {
        Files.createDirectories(folder);
        final var offsets = ByteBuffer.allocate(4096);
        final var timestamps = ByteBuffer.allocate(4096);
        final var body = new ByteArrayOutputStream();
        var sector = 2;
        for (final var entry : chunks.entrySet()) {
            final var compressed = deflate(entry.getValue());
            final var buffer = ByteBuffer.allocate(5 + compressed.length);
            buffer.putInt(compressed.length + 1);
            buffer.put((byte) 2);
            buffer.put(compressed);
            final var sectors = (buffer.capacity() + 4095) / 4096;
            offsets.putInt(entry.getKey() * 4, (sector << 8) | sectors);
            body.write(buffer.array());
            body.write(new byte[sectors * 4096 - buffer.capacity()]);
            sector += sectors;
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
    void expandsMarginAcrossRegionBoundariesAndNegativeCoords() {
        final var table = new RegionTable();
        // kept chunk at (-1, -1) -> region (-1, -1), local (31, 31)
        table.getOrCreate(-1, -1, 0).setCategory(RegionReader.index(31, 31), BUILT);
        // trim neighbor at (0, 0) -> region (0, 0), local (0, 0)
        table.getOrCreate(0, 0, 0).setCategory(RegionReader.index(0, 0), TRIM);
        // distant trim chunk at (2, 2) -> stays TRIM
        table.getOrCreate(0, 0, 0).setCategory(RegionReader.index(2, 2), TRIM);

        table.expandMargin(1);

        assertEquals(BUILT, table.categoryAt(-1, -1));
        assertEquals(MARGIN, table.categoryAt(0, 0));
        assertEquals(TRIM, table.categoryAt(2, 2));
    }

    @Test
    void finalizesExplicitPluginFlagAndPlanFileRoundTrips() throws IOException {
        final var table = new RegionTable();
        final var r = table.getOrCreate(-2, 3, 123456L);
        r.setCategory(RegionReader.index(0, 0), TRIM);
        r.markExplicitPlugin(RegionReader.index(0, 0));
        r.setCategory(RegionReader.index(1, 0), TRIM);
        r.setCategory(RegionReader.index(2, 0), BUILT);

        table.finalizeExplicitPlugin(true);
        assertEquals(PLUGIN, table.categoryAt(-64, 96));
        assertEquals(TRIM, table.categoryAt(-63, 96));
        assertEquals(BUILT, table.categoryAt(-62, 96));

        final var planPath = temp.resolve("world.plan");
        TrimPlanFile.write(planPath, "minecraft:overworld", 5141, new TrimOptions(6000, 2, false), Set.of("chunk:foo"), table);

        final var loaded = TrimPlanFile.read(planPath);
        assertEquals("minecraft:overworld", loaded.worldKey());
        assertEquals(5141, loaded.dataVersion());
        assertEquals(2, loaded.options().margin());
        assertEquals(Set.of("chunk:foo"), loaded.ignoredKeys());
        assertEquals(1L, loaded.totalTrimChunks());
        assertFalse(loaded.shouldTrim(ChunkFacts.key(-64, 96)));
        assertTrue(loaded.shouldTrim(ChunkFacts.key(-63, 96)));
        assertFalse(loaded.shouldTrim(ChunkFacts.key(-62, 96)));
        assertTrue(loaded.isRegionUnmodified(-2, 3, 123456L));
        assertFalse(loaded.isRegionUnmodified(-2, 3, 999999L));
    }

    @Test
    void trimWithPlanSkipsModifiedRegionsAndRunsInParallel() throws IOException {
        final var dim = temp.resolve("world");
        final var payload = NbtBuilder.root().intTag("DataVersion", 5000).build();
        final var r0 = writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), payload,
                RegionReader.index(1, 0), payload
        ));
        final var r1 = writeRegion(dim.resolve("region"), "r.1.0.mca", Map.of(
                RegionReader.index(0, 0), payload
        ));
        final var mod0 = Files.getLastModifiedTime(r0).toMillis();
        final var mod1 = Files.getLastModifiedTime(r1).toMillis();

        final var table = new RegionTable();
        final var d0 = table.getOrCreate(0, 0, mod0);
        d0.setCategory(RegionReader.index(0, 0), TRIM);
        d0.setCategory(RegionReader.index(1, 0), BUILT);
        final var d1 = table.getOrCreate(1, 0, mod1);
        d1.setCategory(RegionReader.index(0, 0), TRIM);

        final var planPath = temp.resolve("test.plan");
        TrimPlanFile.write(planPath, "minecraft:overworld", 5141, TrimOptions.defaults(), Set.of(), table);
        final var saved = TrimPlanFile.read(planPath);

        // simulate region (1,0) being modified after the scan
        Files.setLastModifiedTime(r1, FileTime.fromMillis(mod1 + 5000));

        final var result = RegionWriter.trimWithPlan(dim, saved, 4, RegionWriter.Progress.NONE);
        assertEquals(1, result.regionsTouched());
        assertEquals(1, result.chunksRemoved());
        assertEquals(1, result.regionsSkippedModified());
        assertTrue(Files.exists(r0));
        assertTrue(Files.exists(r1)); // untouched because modified after scan!
    }

    @Test
    void checkpointRoundTripAndResumeProduceIdenticalResult() throws IOException {
        final var dim = temp.resolve("resumable");
        final var payload = NbtBuilder.root().intTag("DataVersion", 5000).build();
        writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(RegionReader.index(0, 0), payload));
        writeRegion(dim.resolve("region"), "r.1.0.mca", Map.of(RegionReader.index(0, 0), payload));

        final var checkpoint = temp.resolve("scan.plan.part");
        final var partial = new RegionTable();
        partial.getOrCreate(0, 0, 1L).setCategory(RegionReader.index(0, 0), BUILT);
        TrimPlanFile.writeCheckpoint(checkpoint, "minecraft:overworld", 5141, new TrimOptions(6000, 0, false), partial, 0, 0);

        final var config = new TrimScanner.ScanConfig(2, 0, checkpoint, true, temp.resolve("final.plan"), false);
        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, new TrimOptions(6000, 0, false), 5141, TrimScanner.Progress.NONE, null, config);

        // (0,0) kept from checkpoint as BUILT, (32,0) freshly scanned as TRIM
        assertEquals(BUILT, scan.plan().categoryAt(ChunkFacts.key(0, 0)));
        assertEquals(TRIM, scan.plan().categoryAt(ChunkFacts.key(32, 0)));
        assertFalse(Files.exists(checkpoint)); // cleaned up on completion
        assertTrue(Files.exists(temp.resolve("final.plan")));
    }

    @Test
    void checkpointV2PreservesCustomNbtKeysAndStructureRefsAcrossResume() throws IOException {
        final var dim = temp.resolve("resumableV2");
        final var plainPayload = NbtBuilder.root().intTag("DataVersion", 5000).build();
        writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), plainPayload,
                RegionReader.index(31, 0), plainPayload
        ));
        writeRegion(dim.resolve("region"), "r.1.0.mca", Map.of(
                RegionReader.index(0, 0), plainPayload,
                RegionReader.index(2, 0), plainPayload
        ));

        final var mod0 = Files.getLastModifiedTime(dim.resolve("region/r.0.0.mca")).toMillis();
        final var checkpoint = temp.resolve("v2.plan.part");
        final var partial = new RegionTable();
        final var r0 = partial.getOrCreate(0, 0, mod0);
        // (0,0) in checkpoint was initially marked TRIM in Stage 1 because its protection is a custom direct NBT key
        r0.setCategory(RegionReader.index(0, 0), TRIM);
        // (31,0) is a built monument farm referencing monument start at (32,0) in region (1,0)
        r0.setCategory(RegionReader.index(31, 0), BUILT);

        final var bitsWord = new long[16];
        bitsWord[0] = 1L; // index 0 in region (0,0)
        final var state = new TrimPlanFile.CheckpointState(
                Map.of("chunk:MyClaimKey", 1L),
                Set.of(),
                Map.of("chunk:MyClaimKey", Map.of(ChunkFacts.key(0, 0), bitsWord)),
                Set.of(ChunkFacts.key(32, 0)),
                Map.of(5000, 2L),
                2L, 0L, 0L, true, 0L, true, 0L
        );
        TrimPlanFile.writeCheckpoint(checkpoint, "minecraft:overworld", 5141,
                new TrimOptions(6000, 0, false), partial, 0, 0, state);

        final var config = new TrimScanner.ScanConfig(2, 0, checkpoint, true, temp.resolve("v2.plan"), false);
        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, new TrimOptions(6000, 0, false), 5141, TrimScanner.Progress.NONE, null, config);

        // (0,0) promoted from TRIM -> PLUGIN via restored v2 checkpoint custom key!
        assertEquals(PLUGIN, scan.plan().categoryAt(ChunkFacts.key(0, 0)));
        assertEquals(1, scan.plan().customPluginKeys().get("chunk:MyClaimKey"));
        // (32,0) promoted from TRIM -> MARGIN via restored structure start reference!
        assertEquals(MARGIN, scan.plan().categoryAt(ChunkFacts.key(32, 0)));
        // (34,0) trimmed normally
        assertEquals(TRIM, scan.plan().categoryAt(ChunkFacts.key(34, 0)));
    }

    @Test
    void interruptedTrimWithPlanBeforeRegionCommitStillTrimsEntitiesAndPoiOnResume() throws IOException {
        final var dim = temp.resolve("crashResumeApply");
        final var payload = NbtBuilder.root().intTag("DataVersion", 5000).build();
        final var reg0 = writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), payload,
                RegionReader.index(1, 0), payload
        ));
        final var ent0 = writeRegion(dim.resolve("entities"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), payload
        ));
        final var poi0 = writeRegion(dim.resolve("poi"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), payload
        ));
        final var mod0 = Files.getLastModifiedTime(reg0).toMillis();

        final var table = new RegionTable();
        final var d0 = table.getOrCreate(0, 0, mod0);
        d0.setCategory(RegionReader.index(0, 0), TRIM);
        d0.setCategory(RegionReader.index(1, 0), BUILT);

        final var planPath = temp.resolve("resume.plan");
        TrimPlanFile.write(planPath, "minecraft:overworld", 5141, TrimOptions.defaults(), Set.of(), table);
        final var saved = TrimPlanFile.read(planPath);

        // Simulate crash mid-triad: entities/r.0.0.mca already deleted and stale .trim.tmp left in region/,
        // while region/r.0.0.mca has NOT yet been replaced (still has mod0!)
        Files.delete(ent0);
        Files.write(dim.resolve("region/r.0.0.mca.trim.tmp"), new byte[]{1, 2, 3});

        final var result = RegionWriter.trimWithPlan(dim, saved, 2, RegionWriter.Progress.NONE);
        assertEquals(0, result.regionsSkippedModified());
        assertFalse(Files.exists(dim.resolve("region/r.0.0.mca.trim.tmp")));
        assertFalse(Files.exists(ent0));
        assertFalse(Files.exists(poi0)); // poi WAS trimmed on resume, not orphaned!
        assertTrue(Files.exists(reg0));
        try (final var reader = new RegionReader(reg0, 0, 0)) {
            assertFalse(reader.has(RegionReader.index(0, 0)));
            assertTrue(reader.has(RegionReader.index(1, 0)));
        }
    }
}
