package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Compact, GC-friendly per-region chunk classification table.
 * <p>
 * Stores one {@code byte[1024]} per 32×32 region (~1 KB/region, ~380 MB for a 900 GB world)
 * instead of boxed {@code Long → ChunkFacts} maps (~20–45 GB).
 */
@NullMarked
public final class RegionTable {
    public static final int CHUNKS_PER_REGION = 1024;
    static final int FLAG_EXPLICIT_PLUGIN = 0x40;
    private static final int CATEGORY_MASK = 0x3F;
    private static final TrimPlan.Category[] CATEGORIES = TrimPlan.Category.values();
    private static final byte TRIM_CODE = (byte) (TrimPlan.Category.TRIM.ordinal() + 1);
    private static final byte MARGIN_CODE = (byte) (TrimPlan.Category.MARGIN.ordinal() + 1);

    public static final class RegionData {
        private final byte[] categories;
        private long lastModified;

        public RegionData(final long lastModified) {
            this.categories = new byte[CHUNKS_PER_REGION];
            this.lastModified = lastModified;
        }

        RegionData(final byte[] categories, final long lastModified) {
            this.categories = categories;
            this.lastModified = lastModified;
        }

        public byte[] rawCategories() {
            return categories;
        }

        public long lastModified() {
            return lastModified;
        }

        public void lastModified(final long lastModified) {
            this.lastModified = lastModified;
        }

        public boolean isPresent(final int index) {
            return (categories[index] & CATEGORY_MASK) != 0;
        }

        public boolean hasExplicitPluginFlag(final int index) {
            return (categories[index] & FLAG_EXPLICIT_PLUGIN) != 0;
        }

        public void markExplicitPlugin(final int index) {
            categories[index] |= FLAG_EXPLICIT_PLUGIN;
        }

        public void clearExplicitPlugin(final int index) {
            categories[index] &= CATEGORY_MASK;
        }

        public void setCategory(final int index, final TrimPlan.Category category) {
            final var flag = categories[index] & FLAG_EXPLICIT_PLUGIN;
            categories[index] = (byte) ((category.ordinal() + 1) | flag);
        }

        public TrimPlan.@Nullable Category category(final int index) {
            final var code = categories[index] & CATEGORY_MASK;
            return code == 0 ? null : CATEGORIES[code - 1];
        }

        public int categoryCode(final int index) {
            return categories[index] & CATEGORY_MASK;
        }

        public boolean hasAnyCandidateForSecondary() {
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var code = categories[i] & CATEGORY_MASK;
                if (code == TRIM_CODE) return true;
            }
            return false;
        }

        /**
         * Packs the {@code TRIM} decisions for this region into 16 longs (128 bytes).
         */
        public long[] packTrimBits() {
            final var bits = new long[16];
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                if ((categories[i] & CATEGORY_MASK) == TRIM_CODE) {
                    bits[i >>> 6] |= 1L << (i & 63);
                }
            }
            return bits;
        }

        public int countTrimChunks() {
            var count = 0;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                if ((categories[i] & CATEGORY_MASK) == TRIM_CODE) count++;
            }
            return count;
        }
    }

    private final ConcurrentHashMap<Long, RegionData> regions = new ConcurrentHashMap<>();

    public RegionData getOrCreate(final int regionX, final int regionZ, final long lastModified) {
        final var key = ChunkFacts.key(regionX, regionZ);
        final var existing = regions.get(key);
        if (existing != null) return existing;
        return regions.computeIfAbsent(key, ignored -> new RegionData(lastModified));
    }

    public void put(final int regionX, final int regionZ, final RegionData data) {
        regions.put(ChunkFacts.key(regionX, regionZ), data);
    }

    public @Nullable RegionData get(final int regionX, final int regionZ) {
        return regions.get(ChunkFacts.key(regionX, regionZ));
    }

    public @Nullable RegionData getByKey(final long regionKey) {
        return regions.get(regionKey);
    }

    public boolean containsRegion(final int regionX, final int regionZ) {
        return regions.containsKey(ChunkFacts.key(regionX, regionZ));
    }

    public int regionCount() {
        return regions.size();
    }

    public void forEachRegion(final BiConsumer<Long, RegionData> consumer) {
        regions.forEach(consumer);
    }

    public TrimPlan.@Nullable Category categoryAt(final int chunkX, final int chunkZ) {
        final var data = regions.get(ChunkFacts.key(chunkX >> 5, chunkZ >> 5));
        if (data == null) return null;
        return data.category(RegionReader.index(chunkX & 31, chunkZ & 31));
    }

    public void setCategoryIfPresent(final int chunkX, final int chunkZ, final TrimPlan.Category category) {
        final var data = regions.get(ChunkFacts.key(chunkX >> 5, chunkZ >> 5));
        if (data == null) return;
        final var index = RegionReader.index(chunkX & 31, chunkZ & 31);
        if (data.isPresent(index)) data.setCategory(index, category);
    }

    public boolean shouldTrim(final long chunkKey) {
        final var cx = ChunkFacts.keyX(chunkKey);
        final var cz = ChunkFacts.keyZ(chunkKey);
        final var data = regions.get(ChunkFacts.key(cx >> 5, cz >> 5));
        if (data == null) return false;
        return data.categoryCode(RegionReader.index(cx & 31, cz & 31)) == TRIM_CODE;
    }

    /**
     * Expands {@code MARGIN} around every kept chunk directly inside the table using
     * only local coordinate math (zero giant {@code HashSet<Long>} allocation).
     * <p>
     * Two-pass within {@code byte[1024]}: first marks newly grown trim cells with {@code MARGIN_CODE},
     * never triggering cascading growth because only original kept cells (neither {@code TRIM} nor {@code MARGIN})
     * radiate margin.
     */
    public void expandMargin(final int margin) {
        if (margin <= 0) return;
        for (final var entry : regions.entrySet()) {
            final var rx = ChunkFacts.keyX(entry.getKey());
            final var rz = ChunkFacts.keyZ(entry.getKey());
            final var baseX = rx << 5;
            final var baseZ = rz << 5;
            final var cats = entry.getValue().categories;

            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & CATEGORY_MASK;
                if (code == 0 || code == TRIM_CODE || code == MARGIN_CODE) continue;
                final var cx = baseX + (i & 31);
                final var cz = baseZ + (i >> 5);

                // fast interior path when the full margin square stays inside the same region
                final var lx = i & 31;
                final var lz = i >> 5;
                if (lx >= margin && lx + margin < 32 && lz >= margin && lz + margin < 32) {
                    for (var dz = -margin; dz <= margin; dz++) {
                        final var row = (lz + dz) << 5;
                        for (var dx = -margin; dx <= margin; dx++) {
                            final var idx = row + (lx + dx);
                            if ((cats[idx] & CATEGORY_MASK) == TRIM_CODE) {
                                cats[idx] = (byte) ((cats[idx] & FLAG_EXPLICIT_PLUGIN) | MARGIN_CODE);
                            }
                        }
                    }
                } else {
                    for (var dz = -margin; dz <= margin; dz++) {
                        final var nz = cz + dz;
                        final var nrz = nz >> 5;
                        final var nlz = nz & 31;
                        for (var dx = -margin; dx <= margin; dx++) {
                            final var nx = cx + dx;
                            final var nrx = nx >> 5;
                            final var nlx = nx & 31;
                            final var target = (nrx == rx && nrz == rz) ? entry.getValue() : regions.get(ChunkFacts.key(nrx, nrz));
                            if (target == null) continue;
                            final var nidx = (nlz << 5) + nlx;
                            if ((target.categories[nidx] & CATEGORY_MASK) == TRIM_CODE) {
                                target.categories[nidx] = (byte) ((target.categories[nidx] & FLAG_EXPLICIT_PLUGIN) | MARGIN_CODE);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Converts explicit plugin flags on still-trim chunks into {@link TrimPlan.Category#PLUGIN}
     * (when {@code keepExplicitPlugin} is {@code true}) and clears the flag bits.
     */
    public void finalizeExplicitPlugin(final boolean keepExplicitPlugin) {
        final var pluginCode = (byte) (TrimPlan.Category.PLUGIN.ordinal() + 1);
        for (final var data : regions.values()) {
            final var cats = data.categories;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var raw = cats[i];
                if ((raw & FLAG_EXPLICIT_PLUGIN) == 0) continue;
                final var code = raw & CATEGORY_MASK;
                cats[i] = (byte) (keepExplicitPlugin && code == TRIM_CODE ? pluginCode : code);
            }
        }
    }

    public long totalChunks() {
        var total = 0L;
        for (final var data : regions.values()) {
            final var cats = data.categories;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                if ((cats[i] & CATEGORY_MASK) != 0) total++;
            }
        }
        return total;
    }

    public Map<TrimPlan.Category, Integer> countByCategory() {
        final var counts = new long[CATEGORIES.length];
        for (final var data : regions.values()) {
            final var cats = data.categories;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & CATEGORY_MASK;
                if (code != 0) counts[code - 1]++;
            }
        }
        final var map = new EnumMap<TrimPlan.Category, Integer>(TrimPlan.Category.class);
        for (var i = 0; i < CATEGORIES.length; i++) {
            if (counts[i] > 0) map.put(CATEGORIES[i], (int) Math.min(Integer.MAX_VALUE, counts[i]));
        }
        return map;
    }

    public Map<TrimPlan.Category, Long> countByCategoryLong() {
        final var counts = new long[CATEGORIES.length];
        for (final var data : regions.values()) {
            final var cats = data.categories;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & CATEGORY_MASK;
                if (code != 0) counts[code - 1]++;
            }
        }
        final var map = new EnumMap<TrimPlan.Category, Long>(TrimPlan.Category.class);
        for (var i = 0; i < CATEGORIES.length; i++) {
            if (counts[i] > 0) map.put(CATEGORIES[i], counts[i]);
        }
        return map;
    }

    public Map<Long, TrimPlan.Category> toCategoryMap() {
        final var map = new java.util.HashMap<Long, TrimPlan.Category>((int) Math.min(Integer.MAX_VALUE / 2, totalChunks() * 2));
        regions.forEach((rkey, data) -> {
            final var baseX = ChunkFacts.keyX(rkey) << 5;
            final var baseZ = ChunkFacts.keyZ(rkey) << 5;
            final var cats = data.categories;
            for (var i = 0; i < CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & CATEGORY_MASK;
                if (code != 0) {
                    map.put(ChunkFacts.key(baseX + (i & 31), baseZ + (i >> 5)), CATEGORIES[code - 1]);
                }
            }
        });
        return map;
    }
}
