package net.thenextlvl.worlds.trim;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NbtCursorTest {

    @Test
    void readsPrimitivesUtf8AndSkipsNestedStructures() throws IOException {
        final var bytes = NbtBuilder.root()
                .intTag("DataVersion", 5136)
                .longTag("InhabitedTime", 987654L)
                .string("label", "äöü✓")
                .longArray("big", 512)
                .intArray("coords", 1, -2, 3)
                .compound("empty", c -> {
                })
                .compound("filled", c -> c.string("k", "v"))
                .compounds("emptyList")
                .compounds("nonEmptyList", e -> e.intTag("x", 1))
                .build();

        final var cursor = new NbtCursor();
        cursor.reset(bytes, 0, bytes.length);
        cursor.beginRoot();

        assertEquals(3, cursor.readByte());
        assertEquals("DataVersion", cursor.readString());
        assertEquals(5136, cursor.readInt());

        assertEquals(4, cursor.readByte());
        assertEquals("InhabitedTime", cursor.readString());
        assertEquals(987654L, cursor.readLong());

        assertEquals(8, cursor.readByte());
        assertEquals("label", cursor.readString());
        assertEquals("äöü✓", cursor.readString());

        assertEquals(12, cursor.readByte());
        assertEquals("big", cursor.readString());
        cursor.skipPayload((byte) 12, 1);

        assertEquals(11, cursor.readByte());
        assertEquals("coords", cursor.readString());
        cursor.skipPayload((byte) 11, 1);

        assertEquals(10, cursor.readByte());
        assertEquals("empty", cursor.readString());
        assertFalse(cursor.skipCompoundAndCheckNonEmpty(1));

        assertEquals(10, cursor.readByte());
        assertEquals("filled", cursor.readString());
        assertTrue(cursor.skipCompoundAndCheckNonEmpty(1));

        assertEquals(9, cursor.readByte());
        assertEquals("emptyList", cursor.readString());
        assertFalse(cursor.skipListAndCheckNonEmpty(1));

        assertEquals(9, cursor.readByte());
        assertEquals("nonEmptyList", cursor.readString());
        assertTrue(cursor.skipListAndCheckNonEmpty(1));

        assertEquals(0, cursor.readByte());
    }

    @Test
    void rejectsNonCompoundRootAndTruncatedPayload() throws IOException {
        final var cursor = new NbtCursor();
        final var badRoot = new byte[]{9, 0, 0};
        cursor.reset(badRoot, 0, badRoot.length);
        assertThrows(IOException.class, cursor::beginRoot);

        final var bytes = NbtBuilder.root().string("hello", "world").build();
        final var truncated = Arrays.copyOf(bytes, bytes.length - 3);
        cursor.reset(truncated, 0, truncated.length);
        cursor.beginRoot();
        final var type = cursor.readByte();
        cursor.skipString();
        assertThrows(IOException.class, () -> cursor.skipPayload(type, 1));
    }
}
