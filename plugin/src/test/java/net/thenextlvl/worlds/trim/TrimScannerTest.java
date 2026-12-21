package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static net.thenextlvl.worlds.trim.TrimPlan.Category.BUILT;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.PLUGIN;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.POI;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.SPAWN;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.TRIM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrimScannerTest {
    private static final int CURRENT_VERSION = 5136;

    @TempDir
    Path temp;

    private static byte[] gzip(final byte[] data) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (final var gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private static byte[] deflate(final byte[] data) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (final var d = new DeflaterOutputStream(out)) {
            d.write(data);
        }
        return out.toByteArray();
    }

    private static void writeRegion(final Path folder, final String name, final Map<Integer, byte[]> chunks) throws IOException {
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
        Files.write(folder.resolve(name), ByteBuffer.allocate(8192 + body.size())
                .put(offsets.array())
                .put(timestamps.array())
                .put(body.toByteArray())
                .array());
    }

    @Test
    void detectsDirectCustomNbtKeysAndPerKeyBlanketSuppression() throws IOException {
        final var cursor = new NbtCursor();
        final var chunkWithCustom = NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .intTag("MyNbtApiKey", 1)
                .compounds("block_entities", be -> be.string("id", "minecraft:chest").intTag("CustomBeTag", 42))
                .build();
        final var facts = ChunkFacts.readStreaming(0, 0, 1, cursor, chunkWithCustom, chunkWithCustom.length, false);
        assertEquals(Set.of("chunk:MyNbtApiKey", "block_entity:CustomBeTag"), facts.customKeys());

        final var vanillaChunk = NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .longTag("InhabitedTime", 10)
                .intTag("xPos", 0)
                .intTag("zPos", 0)
                .string("Status", "minecraft:full")
                .compound("carving_mask", c -> {
                })
                .intTag("Paper.FailedSpawnAttempts", 3)
                .compound("Paper.PersistentDataContainer", c -> {
                })
                .compounds("block_entities",
                        be -> be.string("id", "minecraft:chest").intTag("x", 0).intTag("y", 64).intTag("z", 0),
                        be -> be.string("id", "minecraft:sculk_catalyst").compounds("cursors"),
                        be -> be.string("id", "minecraft:trial_spawner")
                                .compound("normal_config", c -> {
                                })
                                .compound("ominous_config", c -> {
                                }))
                .build();
        final var vanillaFacts = ChunkFacts.readStreaming(1, 0, 1, cursor, vanillaChunk, vanillaChunk.length, false);
        assertTrue(vanillaFacts.customKeys().isEmpty());

        final var entityBytes = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:zombie")
                        .intTag("Purpur.ShouldBurnInDay", 1)
                        .intTag("Purpur.ticksSinceLastInteraction", 50)
                        .intTag("DrownedConversionTime", -1)
                        .intTag("InWaterTime", 0)
                        .intTag("StrayConversionTime", -1)
                        .intTag("FreezingTime", 0)
                        .intTag("FrostbiteConversionTime", 0))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, entityBytes, entityBytes.length).customKeys().isEmpty());

        // Per-key suppression: blanket key on 50% is ignored, rare key on 1 chunk is still kept!
        final var chunks = new ArrayList<ChunkFacts>();
        for (var i = 0; i < 40; i++) {
            final Set<String> keys = i == 0
                    ? Set.of("chunk:blanket", "chunk:rare")
                    : (i % 2 == 0 ? Set.of("chunk:blanket") : Set.of());
            chunks.add(new ChunkFacts(i * 10, 0, 1, true, 5000, 0, false, false, false, keys));
        }
        final var plan = TrimPlan.create(chunks, Set.of(), Set.of(), Map.of(), Set.of(),
                Set.of(), Set.of(), null, new TrimOptions(6000, 0, false), CURRENT_VERSION);
        assertEquals(PLUGIN, plan.categories().get(ChunkFacts.key(0, 0)));
        assertEquals(39, plan.count(TRIM));
        assertTrue(plan.ignoredPluginKeys().contains("chunk:blanket"));
        assertFalse(plan.ignoredPluginKeys().contains("chunk:rare"));
        assertEquals(Map.of("chunk:rare", 1), plan.customPluginKeys());
        assertTrue(plan.warnings().contains(TrimPlan.Warning.PLUGIN_DATA_EVERYWHERE));
    }

    @Test
    void detectsDecoratedPotWithItemAsBuilt() throws IOException {
        final var cursor = new NbtCursor();
        final var filled = NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:decorated_pot")
                        .compound("item", item -> item.string("id", "minecraft:diamond")))
                .build();
        final var empty = NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:decorated_pot"))
                .build();
        assertTrue(ChunkFacts.readStreaming(0, 0, 1, cursor, filled, filled.length, false).built());
        assertFalse(ChunkFacts.readStreaming(1, 0, 1, cursor, empty, empty.length, false).built());
    }

    @Test
    void endToEndScanCoversForcedPlayersSpawnPoiAndCustomEntityKeys() throws IOException {
        final var dim = temp.resolve("dim");
        final var playersDir = temp.resolve("players/data");
        Files.createDirectories(dim.resolve("data/minecraft"));
        Files.createDirectories(playersDir);

        final var chunks = new HashMap<Integer, byte[]>();
        // (0,0) spawn chunk
        chunks.put(RegionReader.index(0, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (5,0) protected POI (lodestone)
        chunks.put(RegionReader.index(5, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (10,0) custom entity NBT-API key
        chunks.put(RegionReader.index(10, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (15,0) decorated pot -> BUILT
        chunks.put(RegionReader.index(15, 0), NbtBuilder.root().intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:decorated_pot")
                        .compound("item", i -> i.string("id", "minecraft:emerald")))
                .build());
        // (20,0) plain untouched -> TRIM
        chunks.put(RegionReader.index(20, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (25,0) forced chunk
        chunks.put(RegionReader.index(25, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        writeRegion(dim.resolve("region"), "r.0.0.mca", chunks);

        // POI region protecting (5,0)
        writeRegion(dim.resolve("poi"), "r.0.0.mca", Map.of(
                RegionReader.index(5, 0), NbtBuilder.root()
                        .compound("Sections", s -> s.compound("4", sec -> sec
                                .compounds("Records", r -> r.string("type", "minecraft:lodestone").intTag("free_tickets", 0))))
                        .build()
        ));

        // Entity region with custom NBT-API key on (10,0)
        writeRegion(dim.resolve("entities"), "r.0.0.mca", Map.of(
                RegionReader.index(10, 0), NbtBuilder.root()
                        .compounds("Entities", e -> e.string("id", "minecraft:pig").intTag("MyEntityPluginTag", 7))
                        .build()
        ));

        // Forced ticket on (25,0)
        Files.write(dim.resolve("data/minecraft/chunk_tickets.dat"), gzip(NbtBuilder.root()
                .compound("data", d -> d.compounds("tickets", t -> t
                        .intArray("chunk_pos", 25, 0)
                        .compound("ticket", tk -> tk.string("type", "minecraft:forced"))))
                .build()));

        final var scan = TrimScanner.scan(dim, playersDir, "minecraft:overworld",
                ChunkFacts.key(0, 0), new TrimOptions(6000, 0, false), CURRENT_VERSION, (d, t) -> {
                });
        final var plan = scan.plan();
        assertEquals(SPAWN, plan.categoryAt(ChunkFacts.key(0, 0)));
        assertEquals(POI, plan.categoryAt(ChunkFacts.key(5, 0)));
        assertEquals(PLUGIN, plan.categoryAt(ChunkFacts.key(10, 0)));
        assertEquals(BUILT, plan.categoryAt(ChunkFacts.key(15, 0)));
        assertEquals(TRIM, plan.categoryAt(ChunkFacts.key(20, 0)));
        assertEquals(TrimPlan.Category.FORCED, plan.categoryAt(ChunkFacts.key(25, 0)));
        assertEquals(1, plan.customPluginKeys().get("entity:MyEntityPluginTag"));
    }

    @Test
    void readPlayersSupportsModernRespawnAndLegacySpawn() throws IOException {
        final var dir = temp.resolve("playerdata");
        Files.createDirectories(dir);
        Files.write(dir.resolve("modern.dat"), gzip(NbtBuilder.root()
                .string("Dimension", "minecraft:overworld")
                .compound("respawn", r -> r.string("dimension", "minecraft:overworld").intArray("pos", 32, 64, -16))
                .build()));
        Files.write(dir.resolve("legacy.dat"), gzip(NbtBuilder.root()
                .intTag("SpawnX", 64)
                .intTag("SpawnZ", 64)
                .build()));

        final var players = TrimScanner.readPlayers(dir, "minecraft:overworld");
        assertTrue(players.contains(ChunkFacts.key(2, -1)));
        assertTrue(players.contains(ChunkFacts.key(4, 4)));
        assertEquals(dir, TrimScanner.resolvePlayerData(temp));
    }

    @Test
    void mapRendererCropsOutliersAndDrawsLegend() throws IOException {
        final var categories = new HashMap<Long, TrimPlan.Category>();
        for (var x = 0; x < 15; x++) {
            for (var z = 0; z < 15; z++) {
                categories.put(ChunkFacts.key(x, z), x == 7 && z == 7 ? BUILT : TRIM);
            }
        }
        // distant outlier
        categories.put(ChunkFacts.key(5000, 5000), TRIM);

        final var out = temp.resolve("map.png");
        final var result = TrimMapRenderer.render(categories, out, false);
        assertTrue(result.written());
        assertEquals(1, result.croppedOutliers());
        assertEquals(1, result.step());
        assertTrue(Files.size(out) > 0);
    }

    @Test
    void unreadableEntityRegionProtectsChunks() throws IOException {
        final var dim = temp.resolve("failsafe");
        writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(
                RegionReader.index(3, 3), NbtBuilder.root().intTag("DataVersion", 5000).build()
        ));
        // Create an unreadable path by making entities/r.0.0.mca a directory
        Files.createDirectories(dim.resolve("entities/r.0.0.mca"));

        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, new TrimOptions(6000, 0, false), CURRENT_VERSION, (d, t) -> {
                });
        assertEquals(TrimPlan.Category.ENTITY, scan.plan().categoryAt(ChunkFacts.key(3, 3)));
    }

    @Test
    void debugCollectorRecordsPdcKeysTriggersVersionsAndWritesReport() throws IOException {
        final var dim = temp.resolve("debug");
        writeRegion(dim.resolve("region"), "r.0.0.mca", Map.of(
                RegionReader.index(0, 0), NbtBuilder.root()
                        .intTag("DataVersion", 5000)
                        .compound("ChunkBukkitValues", c -> c.intTag("myplugin:claimed", 1))
                        .build(),
                RegionReader.index(1, 0), NbtBuilder.root()
                        .intTag("DataVersion", 5000)
                        .compounds("block_entities", be -> be.string("id", "minecraft:beacon"))
                        .build(),
                RegionReader.index(2, 0), NbtBuilder.root()
                        .intTag("DataVersion", 4900)
                        .build()
        ));
        writeRegion(dim.resolve("entities"), "r.0.0.mca", Map.of(
                RegionReader.index(2, 0), NbtBuilder.root()
                        .compounds("Entities", e -> e.string("id", "minecraft:armor_stand"))
                        .build()
        ));

        final var debug = new TrimDebugCollector();
        final var options = new TrimOptions(6000, 0, false);
        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, options, CURRENT_VERSION, (d, t) -> {
                }, debug);

        assertTrue(debug.pluginTags().containsKey("pdc:chunk:myplugin:claimed"));
        assertTrue(debug.builtTriggers().containsKey("be:minecraft:beacon"));
        assertTrue(debug.entityTriggers().containsKey("entity:minecraft:armor_stand"));

        final var versions = TrimDebugCollector.dataVersionHistogram(scan);
        assertEquals(2L, versions.get(5000));
        assertEquals(1L, versions.get(4900));

        final var reportFile = temp.resolve("debug-report.txt");
        debug.writeReport(reportFile, "minecraft:overworld", scan, options, CURRENT_VERSION);
        final var text = Files.readString(reportFile);
        assertTrue(text.contains("pdc:chunk:myplugin:claimed"));
        assertTrue(text.contains("be:minecraft:beacon"));
        assertTrue(text.contains("entity:minecraft:armor_stand"));
        assertTrue(text.contains("Region Impact"));
        assertTrue(text.contains("DataVersion Histogram"));
    }

    @Test
    void ignoresTransientItemArrowAndTraderLlamaTriggers() throws IOException {
        final var cursor = new NbtCursor();
        final var transientEntities = NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:item").string("Paper.SpawnReason", "CUSTOM"),
                e -> e.string("id", "minecraft:arrow").intArray("Owner", 1, 2, 3, 4),
                e -> e.string("id", "minecraft:trader_llama").compound("leash", l -> l.intArray("pos", 0, 0, 0))
        ).build();
        assertFalse(ChunkFacts.readEntitiesStreaming(cursor, transientEntities, transientEntities.length).entityProtected());

        final var realPet = NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:trader_llama").string("CustomName", "Llamy")
        ).build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, realPet, realPet.length).entityProtected());
    }

    @Test
    void protectsPre117EmbeddedEntitiesAndProtoChunkEntities() throws IOException {
        final var dim = temp.resolve("pre117");
        final var chunks = new HashMap<Integer, byte[]>();
        // Pre-1.17 chunk: Level -> Entities with map-art item_frame, no entities/r.0.0.mca file
        chunks.put(RegionReader.index(0, 0), NbtBuilder.root()
                .intTag("DataVersion", 2586)
                .compound("Level", level -> level
                        .longTag("InhabitedTime", 10)
                        .compounds("Entities", e -> e.string("id", "minecraft:item_frame")
                                .compound("Item", i -> i.string("id", "minecraft:filled_map"))))
                .build());
        // Modern proto-chunk: root 'entities' with armor_stand
        chunks.put(RegionReader.index(2, 0), NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .string("status", "minecraft:features")
                .compounds("entities", e -> e.string("id", "minecraft:armor_stand"))
                .build());
        // Untouched pre-1.17 chunk with only a wild cow -> TRIM
        chunks.put(RegionReader.index(4, 0), NbtBuilder.root()
                .intTag("DataVersion", 2586)
                .compound("Level", level -> level
                        .compounds("Entities", e -> e.string("id", "minecraft:cow")))
                .build());
        writeRegion(dim.resolve("region"), "r.0.0.mca", chunks);

        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, new TrimOptions(6000, 0, false), CURRENT_VERSION, (d, t) -> {
                });
        assertEquals(TrimPlan.Category.ENTITY, scan.plan().categoryAt(ChunkFacts.key(0, 0)));
        assertEquals(TrimPlan.Category.ENTITY, scan.plan().categoryAt(ChunkFacts.key(2, 0)));
        assertEquals(TRIM, scan.plan().categoryAt(ChunkFacts.key(4, 0)));
    }

    @Test
    void protectsShelvesRailsMinecartsPassengersTradedVillagersAnd264Keys() throws IOException {
        final var cursor = new NbtCursor();

        // 26.x shelf block entity & block suffix
        final var shelfBe = NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:shelf").byteTag("align_items_to_bottom", 0))
                .build();
        assertTrue(ChunkFacts.readStreaming(0, 0, 1, cursor, shelfBe, shelfBe.length, false).built());
        assertTrue(ChunkFacts.isBuiltBlock("minecraft:oak_shelf"));
        assertTrue(ChunkFacts.isBuiltBlock("minecraft:poplar_shelf"));

        // Player-only rails and calibrated sculk sensor
        for (final var block : List.of("powered_rail", "detector_rail", "activator_rail", "calibrated_sculk_sensor")) {
            assertTrue(ChunkFacts.isBuiltBlock("minecraft:" + block), block);
        }

        // Rideable minecart & player-filled chest_minecart vs natural loot-table chest_minecart
        final var rideableCart = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:minecart"))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, rideableCart, rideableCart.length).entityProtected());

        final var playerChestCart = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:chest_minecart")
                        .compounds("Items", item -> item.string("id", "minecraft:iron_ingot")))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, playerChestCart, playerChestCart.length).entityProtected());

        final var mineshaftChestCart = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:chest_minecart")
                        .string("LootTable", "minecraft:chests/abandoned_mineshaft"))
                .build();
        assertFalse(ChunkFacts.readEntitiesStreaming(cursor, mineshaftChestCart, mineshaftChestCart.length).entityProtected());

        // Recursive Passengers: wild chicken carrying a text_display hologram or named passenger
        final var passengerHologram = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:chicken")
                        .compounds("Passengers", p -> p.string("id", "minecraft:text_display")))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, passengerHologram, passengerHologram.length).entityProtected());

        // Traded villager (Xp > 0) vs untraded villager (Xp == 0)
        final var tradedVillager = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:villager").intTag("Xp", 12))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, tradedVillager, tradedVillager.length).entityProtected());

        final var naturalVillager = NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:villager").intTag("Xp", 0))
                .build();
        assertFalse(ChunkFacts.readEntitiesStreaming(cursor, naturalVillager, naturalVillager.length).entityProtected());

        // Minecraft 26.4 SulfurCube ("age") and HappyGhast ("still_timeout") must not false-positive as custom plugin keys
        final var entities264 = NbtBuilder.root()
                .compounds("Entities",
                        e -> e.string("id", "minecraft:sulfur_cube").intTag("age", 40),
                        e -> e.string("id", "minecraft:happy_ghast").intTag("still_timeout", 20))
                .build();
        assertTrue(ChunkFacts.readEntitiesStreaming(cursor, entities264, entities264.length).customKeys().isEmpty());
    }

    @Test
    void protectsReferencedSpawnOverrideStructureStartsAndStructurePdc() throws IOException {
        final var dim = temp.resolve("structures");
        final var chunks = new HashMap<Integer, byte[]>();
        // (0,0) untouched monument start chunk (6 chunks away from farm, margin = 0)
        chunks.put(RegionReader.index(0, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (6,0) player guardian farm chunk referencing monument start at (0,0)
        chunks.put(RegionReader.index(6, 0), NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:beacon"))
                .compound("structures", s -> s.compound("References",
                        r -> r.longArrayValues("minecraft:monument", ChunkFacts.key(0, 0))))
                .build());
        // (10,0) untouched mineshaft start chunk (mineshaft has no spawnOverrides -> stays TRIM)
        chunks.put(RegionReader.index(10, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        // (12,0) built chunk overlapping mineshaft reference to (10,0)
        chunks.put(RegionReader.index(12, 0), NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compounds("block_entities", be -> be.string("id", "minecraft:beacon"))
                .compound("structures", s -> s.compound("References",
                        r -> r.longArrayValues("minecraft:mineshaft", ChunkFacts.key(10, 0))))
                .build());
        // (20,0) chunk with Bukkit GeneratedStructure PDC inside structures.starts
        chunks.put(RegionReader.index(20, 0), NbtBuilder.root()
                .intTag("DataVersion", 5000)
                .compound("structures", s -> s.compound("starts",
                        st -> st.compound("minecraft:swamp_hut",
                                hut -> hut.string("id", "minecraft:swamp_hut")
                                        .compound("StructureBukkitValues", pdc -> pdc.intTag("myplugin:claimed_hut", 1)))))
                .build());
        writeRegion(dim.resolve("region"), "r.0.0.mca", chunks);

        final var scan = TrimScanner.scan(dim, temp.resolve("missing"), "minecraft:overworld",
                null, new TrimOptions(6000, 0, false), CURRENT_VERSION, (d, t) -> {
                });
        final var plan = scan.plan();
        assertEquals(TrimPlan.Category.MARGIN, plan.categoryAt(ChunkFacts.key(0, 0)));
        assertEquals(BUILT, plan.categoryAt(ChunkFacts.key(6, 0)));
        assertEquals(TRIM, plan.categoryAt(ChunkFacts.key(10, 0)));
        assertEquals(BUILT, plan.categoryAt(ChunkFacts.key(12, 0)));
        assertEquals(PLUGIN, plan.categoryAt(ChunkFacts.key(20, 0)));
    }

    @Test
    void readsLegacyForcedChunksPaperLevelOverridesAndPlayerEnderPearls() throws IOException {
        final var dim = temp.resolve("world/dimensions/minecraft/overworld");
        final var playersDir = temp.resolve("world/players/data");
        Files.createDirectories(dim.resolve("data/paper"));
        Files.createDirectories(playersDir);

        final var chunks = new HashMap<Integer, byte[]>();
        for (final var x : List.of(1, 2, 3, 4, 5)) {
            chunks.put(RegionReader.index(x, 0), NbtBuilder.root().intTag("DataVersion", 5000).build());
        }
        writeRegion(dim.resolve("region"), "r.0.0.mca", chunks);

        // Legacy <= 1.21.4 data/chunks.dat Forced long[] on (1,0)
        Files.write(dim.resolve("data/chunks.dat"), gzip(NbtBuilder.root()
                .compound("data", d -> d.longArrayValues("Forced", ChunkFacts.key(1, 0)))
                .build()));

        // Pre-26.1 data/chunk_tickets.dat on (2,0)
        Files.write(dim.resolve("data/chunk_tickets.dat"), gzip(NbtBuilder.root()
                .compound("data", d -> d.compounds("tickets",
                        t -> t.intArray("chunk_pos", 2, 0).string("type", "minecraft:forced")))
                .build()));

        // Global level.dat points to worlds:lobby, while data/paper/level_overrides.dat has overworld spawn at (3,0)
        final var levelDat = temp.resolve("world/level.dat");
        Files.write(levelDat, gzip(NbtBuilder.root()
                .compound("Data", d -> d.compound("spawn",
                        s -> s.string("dimension", "worlds:lobby").intArray("pos", 999, 64, 999)))
                .build()));
        Files.write(dim.resolve("data/paper/level_overrides.dat"), gzip(NbtBuilder.root()
                .compound("data", d -> d.compound("spawn", s -> s.intArray("pos", 48, 64, 0)))
                .build()));

        // Player with active Ender Pearl stasis chamber at (4,0)
        Files.write(playersDir.resolve("p1.dat"), gzip(NbtBuilder.root()
                .string("Dimension", "minecraft:the_nether")
                .doubles("Pos", 0.0, 64.0, 0.0)
                .compounds("ender_pearls", p -> p
                        .string("ender_pearl_dimension", "minecraft:overworld")
                        .doubles("Pos", 68.5, 64.0, 4.5))
                .build()));

        final var spawn = TrimScanner.readWorldSpawn(levelDat, dim, "minecraft:overworld");
        assertEquals(ChunkFacts.key(3, 0), spawn);

        final var scan = TrimScanner.scan(dim, playersDir, "minecraft:overworld",
                spawn, new TrimOptions(6000, 0, false), CURRENT_VERSION, (d, t) -> {
                });
        final var plan = scan.plan();
        assertEquals(TrimPlan.Category.FORCED, plan.categoryAt(ChunkFacts.key(1, 0)));
        assertEquals(TrimPlan.Category.FORCED, plan.categoryAt(ChunkFacts.key(2, 0)));
        assertEquals(SPAWN, plan.categoryAt(ChunkFacts.key(3, 0)));
        assertEquals(TrimPlan.Category.PLAYER, plan.categoryAt(ChunkFacts.key(4, 0)));
        assertEquals(TRIM, plan.categoryAt(ChunkFacts.key(5, 0)));
    }
}
