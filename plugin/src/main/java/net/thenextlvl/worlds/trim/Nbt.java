package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.DataInput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A minimal, tolerant, read-only NBT parser.
 * <p>
 * Compounds become {@code Map<String, Object>}, lists {@code List<Object>}, primitives their boxed type,
 * strings {@code String} and int arrays {@code int[]}.
 * Byte and long arrays (block data, heightmaps, light) are skipped and returned as {@link #SKIPPED},
 * as are the compounds named in {@code skippedKeys} directly below the root.
 */
@NullMarked
public final class Nbt {
    public static final Object SKIPPED = new Object();

    private static final int MAX_DEPTH = 64;

    private Nbt() {
    }

    /**
     * @param skippedKeys top-level keys whose values are not parsed
     */
    public static Map<String, Object> readRoot(final DataInput in, final Set<String> skippedKeys) throws IOException {
        final var type = in.readByte();
        if (type != 10) throw new IOException("Root tag is not a compound: " + type);
        in.readUTF();
        return readCompound(in, skippedKeys, 0);
    }

    @SuppressWarnings("unchecked")
    public static @Nullable Map<String, Object> compound(final @Nullable Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(final @Nullable Object value) {
        return value instanceof List<?> list ? (List<Object>) list : List.of();
    }

    public static @Nullable String string(final @Nullable Object value) {
        return value instanceof String string ? string : null;
    }

    public static long number(final @Nullable Object value, final long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    private static Map<String, Object> readCompound(final DataInput in, final Set<String> skippedKeys, final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        final var map = new LinkedHashMap<String, Object>();
        while (true) {
            final var type = in.readByte();
            if (type == 0) return map;
            final var name = in.readUTF();
            if (depth == 0 && skippedKeys.contains(name)) {
                skip(in, type, depth + 1);
                map.put(name, SKIPPED);
            } else map.put(name, readPayload(in, type, skippedKeys, depth + 1));
        }
    }

    private static Object readPayload(final DataInput in, final byte type, final Set<String> skippedKeys, final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        return switch (type) {
            case 1 -> in.readByte();
            case 2 -> in.readShort();
            case 3 -> in.readInt();
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7, 12 -> {
                skip(in, type, depth);
                yield SKIPPED;
            }
            case 8 -> in.readUTF();
            case 9 -> {
                final var elementType = in.readByte();
                final var length = in.readInt();
                if (length < 0 || (elementType == 0 && length > 0)) throw new IOException("Invalid list");
                final var list = new ArrayList<Object>(Math.min(length, 1024));
                for (var i = 0; i < length; i++) list.add(readPayload(in, elementType, skippedKeys, depth + 1));
                yield list;
            }
            case 10 -> readCompound(in, skippedKeys, depth);
            case 11 -> {
                final var length = in.readInt();
                if (length < 0) throw new IOException("Invalid int array");
                final var array = new int[length];
                for (var i = 0; i < length; i++) array[i] = in.readInt();
                yield array;
            }
            default -> throw new IOException("Unknown tag type: " + type);
        };
    }

    private static void skip(final DataInput in, final byte type, final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        switch (type) {
            case 1 -> skipBytes(in, 1);
            case 2 -> skipBytes(in, 2);
            case 3, 5 -> skipBytes(in, 4);
            case 4, 6 -> skipBytes(in, 8);
            case 7 -> skipBytes(in, checkedLength(in.readInt(), 1));
            case 8 -> skipBytes(in, in.readUnsignedShort());
            case 9 -> {
                final var elementType = in.readByte();
                final var length = in.readInt();
                if (length < 0 || (elementType == 0 && length > 0)) throw new IOException("Invalid list");
                for (var i = 0; i < length; i++) skip(in, elementType, depth + 1);
            }
            case 10 -> {
                while (true) {
                    final var elementType = in.readByte();
                    if (elementType == 0) return;
                    skipBytes(in, in.readUnsignedShort());
                    skip(in, elementType, depth + 1);
                }
            }
            case 11 -> skipBytes(in, checkedLength(in.readInt(), 4));
            case 12 -> skipBytes(in, checkedLength(in.readInt(), 8));
            default -> throw new IOException("Unknown tag type: " + type);
        }
    }

    private static long checkedLength(final int length, final int size) throws IOException {
        if (length < 0) throw new IOException("Invalid array length");
        return (long) length * size;
    }

    private static void skipBytes(final DataInput in, final long count) throws IOException {
        var remaining = count;
        while (remaining > 0) {
            final var skipped = in.skipBytes((int) Math.min(remaining, Integer.MAX_VALUE));
            if (skipped <= 0) {
                in.readByte();
                remaining--;
            } else remaining -= skipped;
        }
    }
}
