package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.io.UTFDataFormatException;

/**
 * Zero-DOM streaming cursor over uncompressed binary NBT bytes.
 * <p>
 * Designed for high-throughput chunk scanning without allocating maps, lists,
 * boxed primitives, or skipped strings.
 */
@NullMarked
public final class NbtCursor {
    public static final int MAX_DEPTH = 64;

    private byte[] data = new byte[0];
    private int pos;
    private int limit;

    public void reset(final byte[] data, final int offset, final int length) {
        this.data = data;
        this.pos = offset;
        this.limit = offset + length;
    }

    /**
     * Verifies that the root tag is a compound and skips its name.
     */
    public void beginRoot() throws IOException {
        final var type = readByte();
        if (type != 10) throw new IOException("Root tag is not a compound: " + type);
        skipString();
    }

    public byte readByte() throws IOException {
        ensure(1);
        return data[pos++];
    }

    public int readUnsignedByte() throws IOException {
        return readByte() & 0xFF;
    }

    public short readShort() throws IOException {
        ensure(2);
        final var v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return (short) v;
    }

    public int readUnsignedShort() throws IOException {
        ensure(2);
        final var v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return v;
    }

    public int readInt() throws IOException {
        ensure(4);
        final var v = ((data[pos] & 0xFF) << 24)
                | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8)
                | (data[pos + 3] & 0xFF);
        pos += 4;
        return v;
    }

    public long readLong() throws IOException {
        ensure(8);
        final var v = ((long) (data[pos] & 0xFF) << 56)
                | ((long) (data[pos + 1] & 0xFF) << 48)
                | ((long) (data[pos + 2] & 0xFF) << 40)
                | ((long) (data[pos + 3] & 0xFF) << 32)
                | ((long) (data[pos + 4] & 0xFF) << 24)
                | ((long) (data[pos + 5] & 0xFF) << 16)
                | ((long) (data[pos + 6] & 0xFF) << 8)
                | (data[pos + 7] & 0xFF);
        pos += 8;
        return v;
    }

    public long readNumber(final byte type) throws IOException {
        return switch (type) {
            case 1 -> readByte();
            case 2 -> readShort();
            case 3 -> readInt();
            case 4 -> readLong();
            case 5 -> {
                final var bits = readInt();
                yield (long) Float.intBitsToFloat(bits);
            }
            case 6 -> {
                final var bits = readLong();
                yield (long) Double.longBitsToDouble(bits);
            }
            default -> {
                skipPayload(type, 0);
                yield 0L;
            }
        };
    }

    /**
     * Reads a Modified UTF-8 string (same encoding as {@link java.io.DataInput#readUTF()}).
     */
    public String readString() throws IOException {
        final var length = readUnsignedShort();
        ensure(length);
        final var start = pos;
        final var end = start + length;
        pos = end;

        // fast path for pure ASCII (almost all NBT keys and identifiers)
        var ascii = true;
        for (var i = start; i < end; i++) {
            if (data[i] < 0) {
                ascii = false;
                break;
            }
        }
        if (ascii) return new String(data, start, length, java.nio.charset.StandardCharsets.ISO_8859_1);

        final var chars = new char[length];
        var charCount = 0;
        var i = start;
        while (i < end) {
            final var c = data[i] & 0xFF;
            if (c < 128) {
                i++;
                chars[charCount++] = (char) c;
            } else if ((c >> 4) == 12 || (c >> 4) == 13) {
                i += 2;
                if (i > end) throw new UTFDataFormatException("Malformed input: partial character at end");
                final var c2 = data[i - 1];
                if ((c2 & 0xC0) != 0x80) throw new UTFDataFormatException("Malformed input around byte " + (i - start));
                chars[charCount++] = (char) (((c & 0x1F) << 6) | (c2 & 0x3F));
            } else if ((c >> 4) == 14) {
                i += 3;
                if (i > end) throw new UTFDataFormatException("Malformed input: partial character at end");
                final var c2 = data[i - 2];
                final var c3 = data[i - 1];
                if (((c2 & 0xC0) != 0x80) || ((c3 & 0xC0) != 0x80))
                    throw new UTFDataFormatException("Malformed input around byte " + (i - start - 1));
                chars[charCount++] = (char) (((c & 0x0F) << 12) | ((c2 & 0x3F) << 6) | (c3 & 0x3F));
            } else {
                throw new UTFDataFormatException("Malformed input around byte " + (i - start));
            }
        }
        return new String(chars, 0, charCount);
    }

    public void skipString() throws IOException {
        final var length = readUnsignedShort();
        skipBytes(length);
    }

    /**
     * Checks whether the compound payload starting at the current position is non-empty,
     * and skips the entire compound payload.
     */
    public boolean skipCompoundAndCheckNonEmpty(final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        final var first = readByte();
        if (first == 0) return false;
        skipString();
        skipPayload(first, depth + 1);
        skipCompoundBody(depth);
        return true;
    }

    /**
     * Reads every direct child key name in a compound payload, skipping their values.
     *
     * @return whether the compound was non-empty
     */
    public boolean readCompoundKeysAndSkip(final int depth, final java.util.function.Consumer<String> onKey) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        var nonEmpty = false;
        while (true) {
            final var type = readByte();
            if (type == 0) return nonEmpty;
            nonEmpty = true;
            final var key = readString();
            onKey.accept(key);
            skipPayload(type, depth + 1);
        }
    }

    /**
     * Checks whether a list payload starting at the current position has length &gt; 0,
     * and skips the entire list payload.
     */
    public boolean skipListAndCheckNonEmpty(final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        final var elementType = readByte();
        final var length = readInt();
        if (length < 0 || (elementType == 0 && length > 0)) throw new IOException("Invalid list");
        for (var i = 0; i < length; i++) skipPayload(elementType, depth + 1);
        return length > 0;
    }

    public int readListHeader(final byte[] elementTypeOut) throws IOException {
        final var elementType = readByte();
        final var length = readInt();
        if (length < 0 || (elementType == 0 && length > 0)) throw new IOException("Invalid list");
        elementTypeOut[0] = elementType;
        return length;
    }

    public void skipCompoundBody(final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        while (true) {
            final var type = readByte();
            if (type == 0) return;
            skipString();
            skipPayload(type, depth + 1);
        }
    }

    public void skipPayload(final byte type, final int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("NBT is nested too deeply");
        switch (type) {
            case 1 -> skipBytes(1);
            case 2 -> skipBytes(2);
            case 3, 5 -> skipBytes(4);
            case 4, 6 -> skipBytes(8);
            case 7 -> skipBytes(checkedLength(readInt(), 1));
            case 8 -> skipString();
            case 9 -> {
                final var elementType = readByte();
                final var length = readInt();
                if (length < 0 || (elementType == 0 && length > 0)) throw new IOException("Invalid list");
                switch (elementType) {
                    case 1 -> skipBytes(length);
                    case 2 -> skipBytes((long) length * 2);
                    case 3, 5 -> skipBytes((long) length * 4);
                    case 4, 6 -> skipBytes((long) length * 8);
                    default -> {
                        for (var i = 0; i < length; i++) skipPayload(elementType, depth + 1);
                    }
                }
            }
            case 10 -> skipCompoundBody(depth);
            case 11 -> skipBytes(checkedLength(readInt(), 4));
            case 12 -> skipBytes(checkedLength(readInt(), 8));
            default -> throw new IOException("Unknown tag type: " + type);
        }
    }

    private static long checkedLength(final int length, final int size) throws IOException {
        if (length < 0) throw new IOException("Invalid array length");
        return (long) length * size;
    }

    private void skipBytes(final long count) throws IOException {
        if (count < 0 || count > limit - pos) throw new IOException("Unexpected end of NBT data");
        pos += (int) count;
    }

    private void ensure(final int count) throws IOException {
        if (count < 0 || count > limit - pos) throw new IOException("Unexpected end of NBT data");
    }
}
