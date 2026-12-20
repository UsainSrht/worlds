package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Optional diagnostic collector populated only when {@code --debug} is passed to {@code /world trim}.
 * Zero cost when disabled.
 */
@NullMarked
public final class TrimDebugCollector {
    private static final int MAX_SAMPLES = 5;
    private static final int MAX_TRIM_SAMPLES = 20;
    private static final int MAX_TOP_REGIONS = 10;

    public static final class Bucket {
        private final LongAdder count = new LongAdder();
        private final List<String> samples = new ArrayList<>(MAX_SAMPLES);

        void record(final int chunkX, final int chunkZ) {
            count.increment();
            if (samples.size() < MAX_SAMPLES) {
                synchronized (samples) {
                    if (samples.size() < MAX_SAMPLES) {
                        samples.add(formatCoord(chunkX, chunkZ));
                    }
                }
            }
        }

        public long count() {
            return count.sum();
        }

        public List<String> samples() {
            synchronized (samples) {
                return List.copyOf(samples);
            }
        }
    }

    private final ConcurrentHashMap<String, Bucket> pluginTags = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Bucket> customKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Bucket> builtTriggers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Bucket> entityTriggers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Bucket> poiTriggers = new ConcurrentHashMap<>();
    private final Map<String, Long> stageMillis = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private final List<String> unreadableDetails = java.util.Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger forcedCount = new AtomicInteger();
    private final AtomicInteger playerCount = new AtomicInteger();
    private final AtomicInteger secondarySkipped = new AtomicInteger();
    private final AtomicInteger entitiesScanned = new AtomicInteger();
    private final AtomicInteger poisScanned = new AtomicInteger();
    private final ConcurrentHashMap<Integer, LongAdder> dataVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> regionSizes = new ConcurrentHashMap<>();
    private volatile @Nullable Long spawnChunk;

    public void recordDataVersion(final int dataVersion) {
        dataVersions.computeIfAbsent(dataVersion, ignored -> new LongAdder()).increment();
    }

    public void recordRegionSize(final int regionX, final int regionZ, final long bytes) {
        regionSizes.put(ChunkFacts.key(regionX, regionZ), bytes);
    }

    public void recordPluginTag(final String tag, final int chunkX, final int chunkZ) {
        pluginTags.computeIfAbsent(tag, ignored -> new Bucket()).record(chunkX, chunkZ);
    }

    public void recordCustomKey(final String key, final int chunkX, final int chunkZ) {
        customKeys.computeIfAbsent(key, ignored -> new Bucket()).record(chunkX, chunkZ);
    }

    public void recordBuiltTrigger(final String trigger, final int chunkX, final int chunkZ) {
        builtTriggers.computeIfAbsent(trigger, ignored -> new Bucket()).record(chunkX, chunkZ);
    }

    public void recordEntityTrigger(final String trigger, final int chunkX, final int chunkZ) {
        entityTriggers.computeIfAbsent(trigger, ignored -> new Bucket()).record(chunkX, chunkZ);
    }

    public void recordPoiTrigger(final String trigger, final int chunkX, final int chunkZ) {
        poiTriggers.computeIfAbsent(trigger, ignored -> new Bucket()).record(chunkX, chunkZ);
    }

    public void recordUnreadable(final int chunkX, final int chunkZ, final String regionFile, final Throwable error) {
        if (unreadableDetails.size() >= 100) return;
        final var msg = error.getMessage() != null ? " (" + error.getMessage() + ")" : "";
        unreadableDetails.add(formatCoord(chunkX, chunkZ) + " in " + regionFile + ": " + error.getClass().getSimpleName() + msg);
    }

    public void recordStageMillis(final String stage, final long millis) {
        stageMillis.put(stage, millis);
    }

    public void setScanContext(final @Nullable Long spawnChunk, final int forced, final int players) {
        this.spawnChunk = spawnChunk;
        this.forcedCount.set(forced);
        this.playerCount.set(players);
    }

    public void setSecondaryStats(final int skipped, final int entities, final int pois) {
        this.secondarySkipped.set(skipped);
        this.entitiesScanned.set(entities);
        this.poisScanned.set(pois);
    }

    public Map<String, Bucket> pluginTags() {
        return pluginTags;
    }

    public Map<String, Bucket> builtTriggers() {
        return builtTriggers;
    }

    public Map<String, Bucket> entityTriggers() {
        return entityTriggers;
    }

    public Map<String, Bucket> poiTriggers() {
        return poiTriggers;
    }

    /**
     * Computes how many regions will be fully deleted vs compacted if trimmed.
     */
    public record RegionImpact(int totalRegions, int untouched, int compacted, int deleted,
                               List<RegionEntry> topTrimmed) {
    }

    public record RegionEntry(int regionX, int regionZ, int totalChunks, int trimChunks, long trimBytes) {
        public String fileName() {
            return "r." + regionX + "." + regionZ + ".mca";
        }
    }

    public static RegionImpact analyzeRegions(final TrimScanner.Scan scan) {
        final var plan = scan.plan();
        final var table = plan.table();
        if (table != null) {
            final var entries = new ArrayList<RegionEntry>();
            final var counters = new int[3]; // untouched, compacted, deleted
            final var totalRegions = new int[1];
            table.forEachRegion((rkey, data) -> {
                totalRegions[0]++;
                final var cats = data.rawCategories();
                var total = 0;
                var trim = 0;
                for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                    final var code = cats[i] & 0x3F;
                    if (code != 0) {
                        total++;
                        if (code == TrimPlan.Category.TRIM.ordinal() + 1) trim++;
                    }
                }
                if (trim == 0) counters[0]++;
                else if (trim == total) counters[2]++;
                else counters[1]++;
                if (trim > 0 && total > 0) {
                    final var fileBytes = scan.regionSizes().getOrDefault(rkey, total * 4096L);
                    final var trimBytes = trim == total ? fileBytes : (fileBytes * trim) / total;
                    entries.add(new RegionEntry(ChunkFacts.keyX(rkey), ChunkFacts.keyZ(rkey), total, trim, trimBytes));
                }
            });
            entries.sort(Comparator.comparingLong(RegionEntry::trimBytes).reversed());
            return new RegionImpact(totalRegions[0], counters[0], counters[1], counters[2],
                    entries.subList(0, Math.min(MAX_TOP_REGIONS, entries.size())));
        }

        final var totalByRegion = new HashMap<Long, Integer>();
        final var trimByRegion = new HashMap<Long, Integer>();
        final var bytesByRegion = new HashMap<Long, Long>();

        for (final var chunk : scan.chunks()) {
            final var rx = Math.floorDiv(chunk.x(), 32);
            final var rz = Math.floorDiv(chunk.z(), 32);
            final var rkey = ChunkFacts.key(rx, rz);
            totalByRegion.merge(rkey, 1, Integer::sum);
            if (plan.shouldTrim(chunk.key())) {
                trimByRegion.merge(rkey, 1, Integer::sum);
                bytesByRegion.merge(rkey, chunk.sectors() * 4096L, Long::sum);
            }
        }

        var untouched = 0;
        var compacted = 0;
        var deleted = 0;
        final var entries = new ArrayList<RegionEntry>(totalByRegion.size());
        for (final var entry : totalByRegion.entrySet()) {
            final var rkey = entry.getKey();
            final var total = entry.getValue();
            final var trim = trimByRegion.getOrDefault(rkey, 0);
            if (trim == 0) untouched++;
            else if (trim == total) deleted++;
            else compacted++;
            if (trim > 0) {
                entries.add(new RegionEntry(ChunkFacts.keyX(rkey), ChunkFacts.keyZ(rkey),
                        total, trim, bytesByRegion.getOrDefault(rkey, 0L)));
            }
        }
        entries.sort(Comparator.comparingLong(RegionEntry::trimBytes).reversed());
        return new RegionImpact(totalByRegion.size(), untouched, compacted, deleted,
                entries.subList(0, Math.min(MAX_TOP_REGIONS, entries.size())));
    }

    public static Map<Integer, Long> dataVersionHistogram(final TrimScanner.Scan scan) {
        final var versions = new TreeMap<Integer, Long>(Comparator.reverseOrder());
        if (!scan.dataVersions().isEmpty()) {
            versions.putAll(scan.dataVersions());
            return versions;
        }
        for (final var chunk : scan.chunks()) {
            if (chunk.readable()) versions.merge(chunk.dataVersion(), 1L, Long::sum);
        }
        return versions;
    }

    public void writeReport(final Path output, final String worldKey, final TrimScanner.Scan scan,
                            final TrimOptions options, final int currentDataVersion) throws IOException {
        final var sb = new StringBuilder(8192);
        final var plan = scan.plan();
        final var totalChunks = scan.totalChunks();
        final var impact = analyzeRegions(scan);
        final var versions = dataVersionHistogram(scan);

        sb.append("=== Worlds Trim Debug Report ===\n");
        sb.append("World: ").append(worldKey).append('\n');
        sb.append("Server DataVersion: ").append(currentDataVersion).append('\n');
        sb.append("Options: inhabited=").append(options.inhabitedTicks() / 20)
                .append("s, margin=").append(options.margin())
                .append(", all=").append(options.all()).append('\n');
        sb.append("Spawn chunk: ").append(spawnChunk != null
                ? formatCoord(ChunkFacts.keyX(spawnChunk), ChunkFacts.keyZ(spawnChunk))
                : "none").append('\n');
        sb.append("Forced ticket chunks: ").append(forcedCount.get()).append('\n');
        sb.append("Player logout/respawn chunks: ").append(playerCount.get()).append('\n');
        sb.append("Chunks scanned: ").append(totalChunks).append(" across ").append(scan.regions()).append(" regions\n");
        sb.append("Total size scanned: ").append(formatBytes(scan.bytes())).append('\n');
        sb.append("Elapsed: ").append(scan.millis()).append(" ms\n");
        if (scan.millis() > 0) {
            sb.append("Throughput: ")
                    .append(String.format(Locale.ROOT, "%.1f MB/s", (scan.bytes() / (1024d * 1024d)) / (scan.millis() / 1000d)))
                    .append(" (").append(String.format(Locale.ROOT, "%.0f chunks/s", totalChunks / (scan.millis() / 1000d)))
                    .append(")\n");
        }
        sb.append("Secondary scan: skipped ").append(secondarySkipped.get())
                .append(" pre-kept chunks, read ").append(entitiesScanned.get())
                .append(" entity entries, ").append(poisScanned.get()).append(" POI entries\n");

        synchronized (stageMillis) {
            if (!stageMillis.isEmpty()) {
                sb.append("\n--- Stage Timings ---\n");
                stageMillis.forEach((stage, ms) -> sb.append("  ").append(stage).append(": ").append(ms).append(" ms\n"));
            }
        }

        sb.append("\n--- Categories ---\n");
        final var counts = new EnumMap<TrimPlan.Category, Integer>(TrimPlan.Category.class);
        counts.putAll(plan.counts());
        for (final var category : TrimPlan.Category.values()) {
            final var c = counts.getOrDefault(category, 0);
            if (c == 0) continue;
            final var pct = totalChunks > 0 ? (c * 100d / totalChunks) : 0d;
            sb.append(String.format(Locale.ROOT, "  %-12s %8d  (%5.2f%%)\n", category.name(), c, pct));
        }
        sb.append("Estimated trim size: ").append(formatBytes(plan.trimBytes())).append('\n');

        sb.append("\n--- Region Impact ---\n");
        sb.append("  Total regions: ").append(impact.totalRegions())
                .append(" (untouched: ").append(impact.untouched())
                .append(", compacted: ").append(impact.compacted())
                .append(", deleted: ").append(impact.deleted()).append(")\n");
        if (!impact.topTrimmed().isEmpty()) {
            sb.append("  Top regions by bytes freed:\n");
            for (final var r : impact.topTrimmed()) {
                sb.append(String.format(Locale.ROOT, "    %-16s trim %4d / %4d chunks  (~%s)%s\n",
                        r.fileName(), r.trimChunks(), r.totalChunks(), formatBytes(r.trimBytes()),
                        r.trimChunks() == r.totalChunks() ? " [DELETE]" : ""));
            }
        }

        sb.append("\n--- Chunk DataVersion Histogram ---\n");
        for (final var entry : versions.entrySet()) {
            final var pct = totalChunks > 0 ? (entry.getValue() * 100d / totalChunks) : 0d;
            sb.append(String.format(Locale.ROOT, "  %6d: %8d chunks (%5.2f%%)%s\n",
                    entry.getKey(), entry.getValue(), pct,
                    entry.getKey() == currentDataVersion ? " [CURRENT]"
                            : (entry.getKey() > currentDataVersion ? " [NEWER]" : "")));
        }

        if (!plan.warnings().isEmpty()) {
            sb.append("\n--- Warnings ---\n");
            for (final var w : plan.warnings()) sb.append("  ").append(w.name()).append('\n');
            if (!plan.ignoredPluginKeys().isEmpty()) {
                sb.append("  Ignored blanket keys: ").append(String.join(", ", plan.ignoredPluginKeys())).append('\n');
            }
        }

        appendBuckets(sb, "Plugin / PDC / Non-Vanilla IDs", pluginTags, plan.ignoredPluginKeys());
        appendBuckets(sb, "Custom Direct NBT Keys", customKeys, plan.ignoredPluginKeys());
        appendBuckets(sb, "Built Triggers", builtTriggers, Set.of());
        appendBuckets(sb, "Entity Protection Triggers", entityTriggers, Set.of());
        appendBuckets(sb, "POI Protection Triggers", poiTriggers, Set.of());

        synchronized (unreadableDetails) {
            if (!unreadableDetails.isEmpty()) {
                sb.append("\n--- Unreadable Chunks (").append(scan.unreadable()).append(" total) ---\n");
                for (final var line : unreadableDetails) sb.append("  ").append(line).append('\n');
            }
        }

        sb.append("\n--- Sample TRIM Chunks ---\n");
        final var table = plan.table();
        if (table != null) {
            final var samples = new int[1];
            table.forEachRegion((rkey, data) -> {
                if (samples[0] >= MAX_TRIM_SAMPLES) return;
                final var baseX = ChunkFacts.keyX(rkey) << 5;
                final var baseZ = ChunkFacts.keyZ(rkey) << 5;
                final var cats = data.rawCategories();
                for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                    if ((cats[i] & 0x3F) == TrimPlan.Category.TRIM.ordinal() + 1) {
                        sb.append("  ").append(formatCoord(baseX + (i & 31), baseZ + (i >> 5))).append('\n');
                        samples[0]++;
                        break; // one sample per distinct region
                    }
                }
            });
        } else {
            final var seenRegions = new java.util.HashSet<Long>();
            var samples = 0;
            for (final var chunk : scan.chunks()) {
                if (!plan.shouldTrim(chunk.key())) continue;
                final var rkey = ChunkFacts.key(Math.floorDiv(chunk.x(), 32), Math.floorDiv(chunk.z(), 32));
                if (!seenRegions.add(rkey) && samples < MAX_TRIM_SAMPLES / 2) continue;
                sb.append(String.format(Locale.ROOT, "  %s  dv=%d  inhabited=%dt  sectors=%d  blending=%s\n",
                        formatCoord(chunk.x(), chunk.z()), chunk.dataVersion(), chunk.inhabitedTime(),
                        chunk.sectors(), chunk.blending()));
                if (++samples >= MAX_TRIM_SAMPLES) break;
            }
        }

        if (output.getParent() != null) Files.createDirectories(output.getParent());
        Files.writeString(output, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendBuckets(final StringBuilder sb, final String title,
                                      final Map<String, Bucket> map, final Set<String> ignored) {
        sb.append("\n--- ").append(title).append(" (").append(map.size()).append(") ---\n");
        if (map.isEmpty()) {
            sb.append("  (none)\n");
            return;
        }
        final var sorted = new ArrayList<>(map.entrySet());
        sorted.sort(Comparator.<Map.Entry<String, Bucket>>comparingLong(e -> e.getValue().count()).reversed()
                .thenComparing(Map.Entry::getKey));
        for (final var entry : sorted) {
            final var tag = entry.getKey();
            final var bucket = entry.getValue();
            sb.append(String.format(Locale.ROOT, "  %-48s %7d  samples: %s%s\n",
                    tag, bucket.count(), String.join(", ", bucket.samples()),
                    ignored.contains(tag) ? " [IGNORED]" : ""));
        }
    }

    public static String formatCoord(final int chunkX, final int chunkZ) {
        return "(" + chunkX + "," + chunkZ + " /tp " + (chunkX * 16 + 8) + " ~ " + (chunkZ * 16 + 8) + ")";
    }

    private static String formatBytes(final long bytes) {
        if (bytes < 1024) return bytes + " B";
        final var units = new String[]{"KB", "MB", "GB", "TB", "PB"};
        var value = bytes / 1024d;
        var unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024d;
            unit++;
        }
        return String.format(Locale.ROOT, "%.2f %s", value, units[unit]);
    }
}
