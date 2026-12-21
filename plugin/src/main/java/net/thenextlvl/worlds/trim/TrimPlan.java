package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides which chunks of a dimension to keep and which to trim. This class does no IO.
 *
 * @param categories        the decision per chunk
 * @param counts            the amount of chunks per category
 * @param trimSectors       region file sectors that trimming frees
 * @param warnings          problems that make the result questionable
 * @param customPluginKeys  detected custom direct NBT keys and their chunk counts (excluding ignored keys)
 * @param ignoredPluginKeys blanket keys/markers ignored because they exceeded {@link #PLUGIN_DATA_LIMIT_PERCENT}
 */
@NullMarked
public record TrimPlan(Map<Long, Category> categories, Map<Category, Integer> counts,
                       long trimSectors, List<Warning> warnings,
                       Map<String, Integer> customPluginKeys, Set<String> ignoredPluginKeys,
                       @Nullable RegionTable table, long estimatedTrimBytes, long totalChunks) {

    public TrimPlan(final Map<Long, Category> categories, final Map<Category, Integer> counts,
                    final long trimSectors, final List<Warning> warnings) {
        this(categories, counts, trimSectors, warnings, Map.of(), Set.of(), null, trimSectors * 4096L, categories.size());
    }

    public TrimPlan(final Map<Long, Category> categories, final Map<Category, Integer> counts,
                    final long trimSectors, final List<Warning> warnings,
                    final Map<String, Integer> customPluginKeys, final Set<String> ignoredPluginKeys) {
        this(categories, counts, trimSectors, warnings, customPluginKeys, ignoredPluginKeys, null, trimSectors * 4096L, categories.size());
    }

    /**
     * The reason a chunk is kept, or {@link #TRIM}. Sorted by priority: the first matching one wins.
     */
    public enum Category {
        UNREADABLE(0xE0A030),
        CURRENT(0x4A6FA5),
        INHABITED(0x2E9E4B),
        FORCED(0x9B59B6),
        SPAWN(0xFFFFFF),
        PLAYER(0x1ABC9C),
        BUILT(0xF1C40F),
        PLUGIN(0xE84393),
        ENTITY(0xE67E22),
        POI(0x3498DB),
        MARGIN(0x8FBF8F),
        TRIM(0xC0392B);

        private final int color;

        Category(final int color) {
            this.color = color;
        }

        public int color() {
            return color;
        }

        public boolean kept() {
            return this != TRIM;
        }
    }

    /**
     * Above this share of chunks carrying a plugin key/marker, that key is considered a blanket marker.
     */
    static final int PLUGIN_DATA_LIMIT_PERCENT = 30;

    static final String EXPLICIT_PLUGIN_MARKER = "pdc/mod";

    public enum Warning {
        /**
         * Every chunk has the same inhabited time, it is probably fixed by the server configuration
         */
        FIXED_INHABITED_TIME,
        /**
         * Not a single chunk reached the inhabited time threshold, so it is probably not recorded
         */
        NO_INHABITED_CHUNKS,
        /**
         * Plugin data or custom NBT keys were found on so many chunks that those specific markers were ignored
         */
        PLUGIN_DATA_EVERYWHERE
    }

    public int count(final Category category) {
        return counts.getOrDefault(category, 0);
    }

    public int kept() {
        return (int) Math.max(0, totalChunks - count(Category.TRIM));
    }

    public boolean shouldTrim(final long key) {
        if (table != null) return table.shouldTrim(key);
        return categories.get(key) == Category.TRIM;
    }

    public @Nullable Category categoryAt(final long key) {
        if (table != null) return table.categoryAt(ChunkFacts.keyX(key), ChunkFacts.keyZ(key));
        return categories.get(key);
    }

    public long trimBytes() {
        return estimatedTrimBytes > 0 ? estimatedTrimBytes : trimSectors * 4096L;
    }

    public static TrimPlan create(final Collection<ChunkFacts> chunks, final Set<Long> entityProtected,
                                  final Set<Long> forced, final Set<Long> players,
                                  final TrimOptions options, final int currentDataVersion) {
        return create(chunks, entityProtected, Set.of(), Map.of(), Set.of(), forced, players, null, options, currentDataVersion);
    }

    public static TrimPlan create(final Collection<ChunkFacts> chunks, final Set<Long> entityProtected,
                                  final Set<Long> pluginEntities, final Set<Long> forced, final Set<Long> players,
                                  final TrimOptions options, final int currentDataVersion) {
        return create(chunks, entityProtected, pluginEntities, Map.of(), Set.of(), forced, players, null, options, currentDataVersion);
    }

    /**
     * @param entityProtected  chunks that contain named, tamed, leashed, or player-placed entities
     * @param pluginEntities   chunks whose entities carry explicit PDC / non-vanilla entity IDs
     * @param customEntityKeys chunk key → unknown direct NBT keys found on entities in that chunk
     * @param poiProtected     chunks with protected/non-vanilla POI entries (lodestone, portal, occupied bed)
     * @param forced           force loaded chunks
     * @param players          chunk positions players logged out or respawn at
     * @param spawnChunk       world spawn chunk key, or {@code null}
     */
    public static TrimPlan create(final Collection<ChunkFacts> chunks,
                                  final Set<Long> entityProtected,
                                  final Set<Long> pluginEntities,
                                  final Map<Long, Set<String>> customEntityKeys,
                                  final Set<Long> poiProtected,
                                  final Set<Long> forced,
                                  final Set<Long> players,
                                  final @Nullable Long spawnChunk,
                                  final TrimOptions options,
                                  final int currentDataVersion) {
        final var categories = new HashMap<Long, Category>(chunks.size() * 2);
        final var totalChunks = chunks.size();
        final var keyCounts = new HashMap<String, Integer>();
        var explicitPluginCount = 0;

        for (final var chunk : chunks) {
            final var key = chunk.key();
            if (chunk.plugin() || pluginEntities.contains(key)) explicitPluginCount++;

            final var seenInChunk = mergedCustomKeys(chunk, customEntityKeys.get(key));
            for (final var customKey : seenInChunk) keyCounts.merge(customKey, 1, Integer::sum);
        }

        final var ignoredKeys = new TreeSet<String>();
        final var useExplicitPlugin = !isBlanket(explicitPluginCount, totalChunks);
        if (!useExplicitPlugin) ignoredKeys.add(EXPLICIT_PLUGIN_MARKER);

        final var keptKeyCounts = new ArrayList<Map.Entry<String, Integer>>();
        for (final var entry : keyCounts.entrySet()) {
            if (isBlanket(entry.getValue(), totalChunks)) {
                ignoredKeys.add(entry.getKey());
            } else {
                keptKeyCounts.add(entry);
            }
        }
        keptKeyCounts.sort(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()));
        final var activeCustomCounts = new LinkedHashMap<String, Integer>(keptKeyCounts.size());
        for (final var entry : keptKeyCounts) activeCustomCounts.put(entry.getKey(), entry.getValue());

        final var kept = new ArrayList<Long>();
        for (final var chunk : chunks) {
            final var key = chunk.key();
            final var hasActiveCustomKey = hasAnyActiveKey(chunk, customEntityKeys.get(key), ignoredKeys);
            final var hasPlugin = (useExplicitPlugin && (chunk.plugin() || pluginEntities.contains(key))) || hasActiveCustomKey;
            final var category = classify(chunk, entityProtected, hasPlugin, poiProtected, forced, players, spawnChunk, options, currentDataVersion);
            categories.put(key, category);
            if (category.kept()) kept.add(key);
        }

        // grow the kept area, so the new terrain doesn't end right at a kept chunk
        final var margin = options.margin();
        if (margin > 0) {
            final var grown = new HashSet<Long>();
            for (final var key : kept) {
                final var x = ChunkFacts.keyX(key);
                final var z = ChunkFacts.keyZ(key);
                for (var dx = -margin; dx <= margin; dx++) {
                    for (var dz = -margin; dz <= margin; dz++) {
                        final var neighbor = ChunkFacts.key(x + dx, z + dz);
                        if (categories.get(neighbor) == Category.TRIM) grown.add(neighbor);
                    }
                }
            }
            grown.forEach(key -> categories.put(key, Category.MARGIN));
        }

        // keep spawn-override structure start chunks referenced by player-kept chunks so structure farms keep working
        for (final var chunk : chunks) {
            if (chunk.structureRefs().length == 0) continue;
            final var cat = categories.get(chunk.key());
            if (cat != null && cat.kept() && cat != Category.CURRENT && cat != Category.MARGIN && cat != Category.UNREADABLE) {
                for (final var refKey : chunk.structureRefs()) {
                    if (categories.get(refKey) == Category.TRIM) {
                        categories.put(refKey, Category.MARGIN);
                    }
                }
            }
        }

        final var counts = new EnumMap<Category, Integer>(Category.class);
        categories.values().forEach(category -> counts.merge(category, 1, Integer::sum));

        var trimSectors = 0L;
        for (final var chunk : chunks)
            if (categories.get(chunk.key()) == Category.TRIM) trimSectors += chunk.sectors();

        return new TrimPlan(categories, counts, trimSectors,
                warnings(chunks, options, !ignoredKeys.isEmpty()),
                activeCustomCounts, ignoredKeys);
    }

    private static Set<String> mergedCustomKeys(final ChunkFacts chunk, final @Nullable Set<String> entityKeys) {
        if (entityKeys == null || entityKeys.isEmpty()) return chunk.customKeys();
        if (chunk.customKeys().isEmpty()) return entityKeys;
        final var merged = new HashSet<String>(chunk.customKeys().size() + entityKeys.size());
        merged.addAll(chunk.customKeys());
        merged.addAll(entityKeys);
        return merged;
    }

    private static boolean hasAnyActiveKey(final ChunkFacts chunk, final @Nullable Set<String> entityKeys,
                                           final Set<String> ignoredKeys) {
        for (final var key : chunk.customKeys()) {
            if (!ignoredKeys.contains(key)) return true;
        }
        if (entityKeys != null) {
            for (final var key : entityKeys) {
                if (!ignoredKeys.contains(key)) return true;
            }
        }
        return false;
    }

    private static boolean isBlanket(final int taggedCount, final int totalChunks) {
        return totalChunks >= 20 && (long) taggedCount * 100 > (long) totalChunks * PLUGIN_DATA_LIMIT_PERCENT;
    }

    private static Category classify(final ChunkFacts chunk,
                                     final Set<Long> entityProtected,
                                     final boolean hasPlugin,
                                     final Set<Long> poiProtected,
                                     final Set<Long> forced,
                                     final Set<Long> players,
                                     final @Nullable Long spawnChunk,
                                     final TrimOptions options,
                                     final int currentDataVersion) {
        if (!chunk.readable()) return Category.UNREADABLE;
        // chunks from a newer version than the server can't be judged
        if (chunk.dataVersion() > currentDataVersion) return Category.UNREADABLE;
        if (!options.all() && !chunk.isOld(currentDataVersion)) return Category.CURRENT;
        if (chunk.inhabitedTime() >= options.inhabitedTicks()) return Category.INHABITED;
        final var key = chunk.key();
        if (forced.contains(key)) return Category.FORCED;
        if (spawnChunk != null && spawnChunk == key) return Category.SPAWN;
        if (players.contains(key)) return Category.PLAYER;
        if (chunk.built()) return Category.BUILT;
        if (hasPlugin) return Category.PLUGIN;
        if (chunk.entityProtected() || entityProtected.contains(key)) return Category.ENTITY;
        if (poiProtected.contains(key)) return Category.POI;
        return Category.TRIM;
    }

    private static List<Warning> warnings(final Collection<ChunkFacts> chunks, final TrimOptions options,
                                          final boolean pluginIgnored) {
        final var warnings = new ArrayList<Warning>();
        if (pluginIgnored) warnings.add(Warning.PLUGIN_DATA_EVERYWHERE);
        final var readable = chunks.stream().filter(ChunkFacts::readable).toList();
        if (readable.size() < 2) return warnings;
        final var first = readable.getFirst().inhabitedTime();
        if (readable.stream().allMatch(chunk -> chunk.inhabitedTime() == first) && first != 0)
            warnings.add(Warning.FIXED_INHABITED_TIME);
        if (readable.stream().noneMatch(chunk -> chunk.inhabitedTime() >= options.inhabitedTicks()))
            warnings.add(Warning.NO_INHABITED_CHUNKS);
        return warnings;
    }
}
