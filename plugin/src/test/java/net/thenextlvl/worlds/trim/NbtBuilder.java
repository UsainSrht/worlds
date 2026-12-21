package net.thenextlvl.worlds.trim;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Writes uncompressed NBT for tests
 */
final class NbtBuilder {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(bytes);

    static NbtBuilder root() throws IOException {
        final var builder = new NbtBuilder();
        builder.out.writeByte(10);
        builder.out.writeUTF("");
        return builder;
    }

    NbtBuilder byteTag(final String name, final int value) throws IOException {
        header(1, name);
        out.writeByte(value);
        return this;
    }

    NbtBuilder intTag(final String name, final int value) throws IOException {
        header(3, name);
        out.writeInt(value);
        return this;
    }

    NbtBuilder longTag(final String name, final long value) throws IOException {
        header(4, name);
        out.writeLong(value);
        return this;
    }

    NbtBuilder string(final String name, final String value) throws IOException {
        header(8, name);
        out.writeUTF(value);
        return this;
    }

    NbtBuilder longArray(final String name, final int length) throws IOException {
        header(12, name);
        out.writeInt(length);
        for (var i = 0; i < length; i++) out.writeLong(i);
        return this;
    }

    NbtBuilder longArrayValues(final String name, final long... values) throws IOException {
        header(12, name);
        out.writeInt(values.length);
        for (final var value : values) out.writeLong(value);
        return this;
    }

    NbtBuilder intArray(final String name, final int... values) throws IOException {
        header(11, name);
        out.writeInt(values.length);
        for (final var value : values) out.writeInt(value);
        return this;
    }

    NbtBuilder compound(final String name, final Nested nested) throws IOException {
        header(10, name);
        nested.write(this);
        out.writeByte(0);
        return this;
    }

    /**
     * A list of compounds
     */
    NbtBuilder compounds(final String name, final Nested... entries) throws IOException {
        header(9, name);
        out.writeByte(10);
        out.writeInt(entries.length);
        for (final var entry : entries) {
            entry.write(this);
            out.writeByte(0);
        }
        return this;
    }

    NbtBuilder doubles(final String name, final double... values) throws IOException {
        header(9, name);
        out.writeByte(6);
        out.writeInt(values.length);
        for (final var value : values) out.writeDouble(value);
        return this;
    }

    byte[] build() throws IOException {
        out.writeByte(0);
        return bytes.toByteArray();
    }

    private void header(final int type, final String name) throws IOException {
        out.writeByte(type);
        out.writeUTF(name);
    }

    @FunctionalInterface
    interface Nested {
        void write(NbtBuilder builder) throws IOException;
    }
}
