package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NbtTest {
    private static DataInputStream stream(final byte[] bytes) {
        return new DataInputStream(new java.io.ByteArrayInputStream(bytes));
    }

    @Test
    void readsValuesAndSkipsArrays() throws IOException {
        final var bytes = NbtBuilder.root()
                .intTag("DataVersion", 5136)
                .longTag("InhabitedTime", 1234L)
                .longArray("big", 4096)
                .intArray("pos", 1, 2)
                .string("status", "minecraft:full")
                .build();
        final var root = Nbt.readRoot(stream(bytes), Set.of());
        assertEquals(5136, root.get("DataVersion"));
        assertEquals(1234L, root.get("InhabitedTime"));
        assertSame(Nbt.SKIPPED, root.get("big"));
        assertEquals("minecraft:full", root.get("status"));
        assertEquals(2, ((int[]) root.get("pos")).length);
    }

    @Test
    void skipsRequestedTopLevelKeysIncludingNestedData() throws IOException {
        final var bytes = NbtBuilder.root()
                .compound("structures", nested -> nested
                        .longArray("data", 10)
                        .compounds("starts", n -> n.string("id", "village"), n -> n.string("id", "mansion")))
                .intTag("after", 7)
                .build();
        final var root = Nbt.readRoot(stream(bytes), Set.of("structures"));
        assertSame(Nbt.SKIPPED, root.get("structures"));
        assertEquals(7, root.get("after"));
    }

    @Test
    void readsListsOfCompounds() throws IOException {
        final var bytes = NbtBuilder.root()
                .compounds("block_entities", n -> n.string("id", "minecraft:chest"), n -> n.string("id", "minecraft:beacon"))
                .build();
        final var root = Nbt.readRoot(stream(bytes), Set.of());
        assertEquals(2, Nbt.list(root.get("block_entities")).size());
        assertEquals("minecraft:beacon", Nbt.compound(Nbt.list(root.get("block_entities")).get(1)).get("id"));
    }

    @Test
    void rejectsTruncatedAndNonCompoundData() throws IOException {
        final var bytes = NbtBuilder.root().string("a", "b").build();
        final var truncated = java.util.Arrays.copyOf(bytes, bytes.length - 4);
        assertThrows(IOException.class, () -> Nbt.readRoot(stream(truncated), Set.of()));
        assertThrows(IOException.class, () -> Nbt.readRoot(stream(new byte[]{9, 0, 0}), Set.of()));
        assertInstanceOf(java.util.Map.class, Nbt.readRoot(stream(NbtBuilder.root().build()), Set.of()));
    }
}
