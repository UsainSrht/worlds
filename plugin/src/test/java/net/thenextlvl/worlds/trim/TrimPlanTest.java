package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static net.thenextlvl.worlds.trim.TrimPlan.Category.BUILT;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.CURRENT;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.ENTITY;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.FORCED;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.INHABITED;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.MARGIN;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.PLAYER;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.TRIM;
import static net.thenextlvl.worlds.trim.TrimPlan.Category.UNREADABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrimPlanTest {
    private static final int CURRENT_VERSION = 5136;
    private static final long THRESHOLD = 6000;

    private static ChunkFacts old(final int x, final int z, final long inhabited) {
        return new ChunkFacts(x, z, 2, true, 5023, inhabited, false, false);
    }

    private static TrimPlan plan(final List<ChunkFacts> chunks, final TrimOptions options) {
        return TrimPlan.create(chunks, Set.of(), Set.of(), Set.of(), options, CURRENT_VERSION);
    }

    private static TrimOptions options(final int margin, final boolean all) {
        return new TrimOptions(THRESHOLD, margin, all);
    }

    @Test
    void trimsUntouchedOldChunksAndKeepsInhabitedOnes() {
        final var plan = plan(List.of(old(0, 0, 0), old(10, 10, THRESHOLD), old(20, 20, THRESHOLD - 1)), options(0, false));
        assertEquals(TRIM, plan.categories().get(ChunkFacts.key(0, 0)));
        assertEquals(INHABITED, plan.categories().get(ChunkFacts.key(10, 10)));
        assertEquals(TRIM, plan.categories().get(ChunkFacts.key(20, 20)));
        assertEquals(4, plan.trimSectors());
    }

    @Test
    void keepsCurrentChunksUnlessAllIsSet() {
        final var current = new ChunkFacts(0, 0, 1, true, CURRENT_VERSION, 0, false, false);
        assertEquals(CURRENT, plan(List.of(current), options(0, false)).categories().get(current.key()));
        assertEquals(TRIM, plan(List.of(current), options(0, true)).categories().get(current.key()));
    }

    @Test
    void blendingDataMarksChunkAsOldEvenWithCurrentVersion() {
        final var resaved = new ChunkFacts(0, 0, 1, true, CURRENT_VERSION, 0, true, false);
        assertEquals(TRIM, plan(List.of(resaved), options(0, false)).categories().get(resaved.key()));
    }

    @Test
    void neverTrimsUnreadableOrNewerChunks() {
        final var unreadable = ChunkFacts.unreadable(0, 0, 1);
        final var newer = new ChunkFacts(1, 0, 1, true, CURRENT_VERSION + 1, 0, false, false);
        final var plan = plan(List.of(unreadable, newer), options(0, true));
        assertEquals(UNREADABLE, plan.categories().get(unreadable.key()));
        assertEquals(UNREADABLE, plan.categories().get(newer.key()));
        assertEquals(0, plan.trimSectors());
    }

    @Test
    void appliesTheProtectionRulesInPriorityOrder() {
        final var chunks = new ArrayList<ChunkFacts>();
        for (var i = 0; i < 4; i++) chunks.add(old(i * 100, 0, 0));
        chunks.set(3, new ChunkFacts(300, 0, 2, true, 5023, 0, false, true));
        final var plan = TrimPlan.create(chunks,
                Set.of(ChunkFacts.key(0, 0), ChunkFacts.key(300, 0)),
                Set.of(ChunkFacts.key(0, 0)),
                Set.of(ChunkFacts.key(100, 0), ChunkFacts.key(0, 0)),
                options(0, false), CURRENT_VERSION);
        assertEquals(FORCED, plan.categories().get(ChunkFacts.key(0, 0)));
        assertEquals(PLAYER, plan.categories().get(ChunkFacts.key(100, 0)));
        assertEquals(TRIM, plan.categories().get(ChunkFacts.key(200, 0)));
        assertEquals(BUILT, plan.categories().get(ChunkFacts.key(300, 0)));

        final var entity = TrimPlan.create(List.of(old(0, 0, 0)), Set.of(ChunkFacts.key(0, 0)), Set.of(), Set.of(),
                options(0, false), CURRENT_VERSION);
        assertEquals(ENTITY, entity.categories().get(ChunkFacts.key(0, 0)));
    }

    @Test
    void growsTheKeptAreaByTheMargin() {
        final var chunks = new ArrayList<ChunkFacts>();
        for (var x = -5; x <= 5; x++) for (var z = -5; z <= 5; z++) chunks.add(old(x, z, x == 0 && z == 0 ? THRESHOLD : 0));
        final var plan = plan(chunks, options(2, false));
        assertEquals(1, plan.count(INHABITED));
        assertEquals(24, plan.count(MARGIN));
        assertEquals(121 - 25, plan.count(TRIM));
        assertEquals(MARGIN, plan.categories().get(ChunkFacts.key(2, -2)));
        assertEquals(TRIM, plan.categories().get(ChunkFacts.key(3, 0)));
    }

    @Test
    void marginWorksAcrossNegativeCoordinates() {
        final var plan = plan(List.of(old(-1, -1, THRESHOLD), old(0, 0, 0), old(-2, -2, 0), old(1, 1, 0)), options(1, false));
        assertEquals(MARGIN, plan.categories().get(ChunkFacts.key(0, 0)));
        assertEquals(MARGIN, plan.categories().get(ChunkFacts.key(-2, -2)));
        assertEquals(TRIM, plan.categories().get(ChunkFacts.key(1, 1)));
    }

    @Test
    void marginDoesNotOverwriteOtherCategories() {
        final var plan = plan(List.of(old(0, 0, THRESHOLD), new ChunkFacts(1, 0, 1, true, CURRENT_VERSION, 0, false, false)),
                options(1, false));
        assertEquals(CURRENT, plan.categories().get(ChunkFacts.key(1, 0)));
    }

    @Test
    void warnsWhenInhabitedTimeIsNotMeaningful() {
        final var fixed = plan(List.of(old(0, 0, 500), old(1, 0, 500), old(2, 0, 500)), options(0, false));
        assertTrue(fixed.warnings().contains(TrimPlan.Warning.FIXED_INHABITED_TIME));
        assertTrue(fixed.warnings().contains(TrimPlan.Warning.NO_INHABITED_CHUNKS));

        final var healthy = plan(List.of(old(0, 0, 0), old(1, 0, THRESHOLD)), options(0, false));
        assertTrue(healthy.warnings().isEmpty());

        final var zeros = plan(List.of(old(0, 0, 0), old(1, 0, 0)), options(0, false));
        assertFalse(zeros.warnings().contains(TrimPlan.Warning.FIXED_INHABITED_TIME));
        assertTrue(zeros.warnings().contains(TrimPlan.Warning.NO_INHABITED_CHUNKS));
    }

    @Test
    void chunkKeysRoundTrip() {
        for (final var x : new int[]{0, 1, -1, 1_000_000, -1_000_000}) {
            for (final var z : new int[]{0, 7, -7, 1_000_000, -1_000_000}) {
                final var key = ChunkFacts.key(x, z);
                assertEquals(x, ChunkFacts.keyX(key));
                assertEquals(z, ChunkFacts.keyZ(key));
            }
        }
    }

    // ---- extraction from real NBT ----

    private static ChunkFacts facts(final byte[] nbt) throws IOException {
        try (final var in = new DataInputStream(new java.io.ByteArrayInputStream(nbt))) {
            return ChunkFacts.of(3, -4, 1, Nbt.readRoot(in, ChunkFacts.SKIPPED_KEYS));
        }
    }

    @Test
    void extractsFactsFromAModernChunk() throws IOException {
        final var chunk = facts(NbtBuilder.root()
                .intTag("DataVersion", 5023)
                .longTag("InhabitedTime", 77)
                .string("status", "minecraft:full")
                .compound("blending_data", n -> n.intTag("min_section", -4))
                .compounds("sections", s -> s.compound("block_states", b -> b
                        .compounds("palette", p -> p.string("Name", "minecraft:stone"), p -> p.string("Name", "minecraft:white_concrete"))
                        .longArray("data", 256)))
                .build());
        assertEquals(5023, chunk.dataVersion());
        assertEquals(77, chunk.inhabitedTime());
        assertTrue(chunk.blending());
        assertTrue(chunk.built());
        assertEquals(3, chunk.x());
        assertEquals(-4, chunk.z());
    }

    @Test
    void naturalChunksAreNotBuilt() throws IOException {
        final var chunk = facts(NbtBuilder.root()
                .intTag("DataVersion", 5023)
                .compounds("block_entities", e -> e.string("id", "minecraft:chest"), e -> e.string("id", "minecraft:mob_spawner"))
                .compounds("sections", s -> s.compound("block_states", b -> b
                        .compounds("palette", p -> p.string("Name", "minecraft:stone"), p -> p.string("Name", "minecraft:oak_planks"))))
                .build());
        assertFalse(chunk.built());
        assertFalse(chunk.blending());
        assertEquals(0, chunk.inhabitedTime());
    }

    @Test
    void detectsBuiltBlockEntities() throws IOException {
        for (final var id : List.of("minecraft:beacon", "minecraft:oak_sign", "minecraft:sign", "minecraft:hanging_sign",
                "minecraft:command_block", "minecraft:end_portal", "minecraft:shulker_box")) {
            assertTrue(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", id)).build()).built(), id);
        }
    }

    @Test
    void understandsTheLegacyLevelWrapper() throws IOException {
        final var chunk = facts(NbtBuilder.root()
                .intTag("DataVersion", 2975)
                .compound("Level", level -> level
                        .longTag("InhabitedTime", 900)
                        .compounds("TileEntities", e -> e.string("id", "minecraft:beacon")))
                .build());
        assertEquals(900, chunk.inhabitedTime());
        assertTrue(chunk.built());
        assertEquals(2975, chunk.dataVersion());
    }

    @Test
    void detectsProtectedEntities() throws IOException {
        final var named = Nbt.readRoot(new DataInputStream(new java.io.ByteArrayInputStream(NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:cow"), e -> e.string("id", "minecraft:wolf").intArray("Owner", 1, 2, 3, 4))
                .build())), Set.of());
        assertTrue(ChunkFacts.hasProtectedEntity(named));

        final var wild = Nbt.readRoot(new DataInputStream(new java.io.ByteArrayInputStream(NbtBuilder.root()
                .compounds("Entities", e -> e.string("id", "minecraft:cow").intTag("PersistenceRequired", 1))
                .build())), Set.of());
        assertFalse(ChunkFacts.hasProtectedEntity(wild));
    }

    // ---- plugin data, containers, entities, block list ----

    private static java.util.Map<String, Object> entities(final byte[] nbt) throws IOException {
        return Nbt.readRoot(new DataInputStream(new java.io.ByteArrayInputStream(nbt)), Set.of());
    }

    @Test
    void emptyChunkPluginDataIsNotASignal() throws IOException {
        assertFalse(facts(NbtBuilder.root().compound("ChunkBukkitValues", n -> {
        }).build()).plugin());
        assertTrue(facts(NbtBuilder.root().compound("ChunkBukkitValues", n -> n.compound("plugin:key", k -> k.intTag("v", 1)))
                .build()).plugin());
    }

    @Test
    void detectsPluginBlocksAndBlockEntities() throws IOException {
        assertTrue(facts(NbtBuilder.root().compounds("sections", s -> s.compound("block_states", b -> b
                .compounds("palette", p -> p.string("Name", "itemsadder:ruby_block"))))
                .build()).plugin());
        assertTrue(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "mod:machine")).build()).plugin());
        assertTrue(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:chest")
                .compound("PublicBukkitValues", n -> n.intTag("a", 1))).build()).plugin());
        assertFalse(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:chest")
                .compound("PublicBukkitValues", n -> {
                })).build()).plugin());
    }

    @Test
    void chestsWithItemsAndNoLootTableAreBuilt() throws IOException {
        final var stored = facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:chest")
                .compounds("Items", i -> i.string("id", "minecraft:diamond"))).build());
        assertTrue(stored.built());

        final var generated = facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:chest")
                .string("LootTable", "minecraft:chests/simple_dungeon")).build());
        assertFalse(generated.built());

        final var looted = facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:chest")).build());
        assertFalse(looted.built());
    }

    @Test
    void namedBlockEntitiesAreBuilt() throws IOException {
        assertTrue(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:furnace")
                .string("CustomName", "x")).build()).built());
        assertTrue(facts(NbtBuilder.root().compounds("block_entities", e -> e.string("id", "minecraft:barrel")
                .compound("components", c -> c.string("minecraft:custom_name", "x"))).build()).built());
    }

    @Test
    void generatedBlocksAreNotBuilt() {
        for (final var block : List.of("crafting_table", "bookshelf", "lectern", "grindstone", "composter", "hay_block",
                "bell", "farmland", "oak_planks", "rail", "white_wool", "gold_block", "glass_pane", "sea_lantern", "yellow_glazed_terracotta",
                "glowstone", "stonecutter", "loom", "obsidian", "crying_obsidian", "furnace", "torch", "tnt"))
            assertFalse(ChunkFacts.isBuiltBlock("minecraft:" + block), block);
        for (final var block : List.of("red_concrete", "lime_concrete_powder", "beacon",
                "nether_portal", "diamond_block", "command_block", "hopper", "blue_stained_glass", "anvil"))
            assertTrue(ChunkFacts.isBuiltBlock("minecraft:" + block), block);
    }

    @Test
    void detectsPlayerRelatedEntities() throws IOException {
        for (final var reason : List.of("BREEDING", "SPAWNER_EGG", "BUILD_SNOWMAN", "CUSTOM")) {
            assertTrue(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                    e -> e.string("id", "minecraft:cow").string("Paper.SpawnReason", reason)).build())), reason);
        }
        for (final var reason : List.of("NATURAL", "CHUNK_GEN", "DEFAULT", "JOCKEY")) {
            assertFalse(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                    e -> e.string("id", "minecraft:cow").string("Paper.SpawnReason", reason)).build())), reason);
        }
        assertTrue(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:armor_stand")).build())));
        assertTrue(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:oak_boat")).build())));
        assertTrue(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:item_frame").compound("Item", i -> i.string("id", "minecraft:stone"))).build())));
        assertFalse(ChunkFacts.hasProtectedEntity(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:item_frame").compound("Item", i -> i.string("id", "minecraft:elytra"))).build())));
    }

    @Test
    void detectsPluginEntityData() throws IOException {
        assertTrue(ChunkFacts.hasPluginEntityData(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:cow").compound("BukkitValues", n -> n.intTag("a", 1))).build())));
        assertTrue(ChunkFacts.hasPluginEntityData(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "mymod:thing")).build())));
        assertFalse(ChunkFacts.hasPluginEntityData(entities(NbtBuilder.root().compounds("Entities",
                e -> e.string("id", "minecraft:cow").compound("BukkitValues", n -> {
                })).build())));
    }

    @Test
    void pluginDataKeepsChunksUnlessItIsEverywhere() {
        final var few = new ArrayList<ChunkFacts>();
        for (var i = 0; i < 40; i++) few.add(new ChunkFacts(i * 10, 0, 1, true, 5023, 0, false, false, i == 0));
        final var plan = TrimPlan.create(few, Set.of(), Set.of(), Set.of(), new TrimOptions(THRESHOLD, 0, false), CURRENT_VERSION);
        assertEquals(TrimPlan.Category.PLUGIN, plan.categories().get(ChunkFacts.key(0, 0)));
        assertEquals(39, plan.count(TRIM));
        assertTrue(plan.warnings().stream().noneMatch(w -> w == TrimPlan.Warning.PLUGIN_DATA_EVERYWHERE));

        final var many = new ArrayList<ChunkFacts>();
        for (var i = 0; i < 40; i++) many.add(new ChunkFacts(i * 10, 0, 1, true, 5023, 0, false, false, i % 2 == 0));
        final var ignored = TrimPlan.create(many, Set.of(), Set.of(), Set.of(), new TrimOptions(THRESHOLD, 0, false), CURRENT_VERSION);
        assertEquals(40, ignored.count(TRIM));
        assertTrue(ignored.warnings().contains(TrimPlan.Warning.PLUGIN_DATA_EVERYWHERE));
    }
}
