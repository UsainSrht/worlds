package net.thenextlvl.worlds.trim;

import org.jspecify.annotations.NullMarked;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Draws a trim plan as a PNG with outlier-resistant IQR auto-zoom and an embedded legend.
 * Supports streaming directly from a compact {@link RegionTable} so 900 GB worlds render in &lt; 5 MB RAM.
 */
@NullMarked
public final class TrimMapRenderer {
    private static final int MAX_SIZE = 2048;
    private static final int MIN_SIZE = 768;
    private static final int BACKGROUND = 0x1E1E1E;
    private static final int LEGEND_BG = 0x141414;
    private static final int LEGEND_TEXT = 0xE6E6E6;
    private static final int LEGEND_MUTED = 0xA0A0A0;
    private static final int OUTLIER_PADDING = 32;
    private static final int OUTLIER_MIN_CHUNKS = 100;
    private static final TrimPlan.Category[] CATEGORIES = TrimPlan.Category.values();

    private TrimMapRenderer() {
    }

    public record RenderResult(boolean written, int width, int height, int step,
                               long croppedOutliers, int minChunkX, int maxChunkX,
                               int minChunkZ, int maxChunkZ) {
        public static final RenderResult EMPTY = new RenderResult(false, 0, 0, 1, 0, 0, 0, 0, 0);
    }

    /**
     * @return whether an image was written, {@code false} if there was nothing to draw
     */
    public static boolean render(final Map<Long, TrimPlan.Category> categories, final Path output) throws IOException {
        return render(categories, output, false).written();
    }

    public static RenderResult render(final Map<Long, TrimPlan.Category> categories, final Path output,
                                      final boolean fullBounds) throws IOException {
        if (categories.isEmpty()) return RenderResult.EMPTY;
        final var table = new RegionTable();
        for (final var entry : categories.entrySet()) {
            final var cx = ChunkFacts.keyX(entry.getKey());
            final var cz = ChunkFacts.keyZ(entry.getKey());
            table.getOrCreate(cx >> 5, cz >> 5, 0L).setCategory(RegionReader.index(cx & 31, cz & 31), entry.getValue());
        }
        return render(table, output, fullBounds);
    }

    /**
     * Renders directly from a {@link RegionTable} without allocating per-chunk coordinate arrays.
     */
    public static RenderResult render(final RegionTable table, final Path output,
                                      final boolean fullBounds) throws IOException {
        final var regionCount = table.regionCount();
        if (regionCount == 0) return RenderResult.EMPTY;

        final var rxs = new int[regionCount];
        final var rzs = new int[regionCount];
        final var counts = new EnumMap<TrimPlan.Category, Long>(TrimPlan.Category.class);
        final var rawBounds = new int[]{Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE};
        final var idx = new int[1];
        final var totalChunks = new long[1];

        table.forEachRegion((rkey, data) -> {
            final var rx = ChunkFacts.keyX(rkey);
            final var rz = ChunkFacts.keyZ(rkey);
            rxs[idx[0]] = rx;
            rzs[idx[0]] = rz;
            idx[0]++;

            final var baseX = rx << 5;
            final var baseZ = rz << 5;
            final var cats = data.rawCategories();
            for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & 0x3F;
                if (code == 0) continue;
                totalChunks[0]++;
                counts.merge(CATEGORIES[code - 1], 1L, Long::sum);
                final var cx = baseX + (i & 31);
                final var cz = baseZ + (i >> 5);
                if (cx < rawBounds[0]) rawBounds[0] = cx;
                if (cx > rawBounds[1]) rawBounds[1] = cx;
                if (cz < rawBounds[2]) rawBounds[2] = cz;
                if (cz > rawBounds[3]) rawBounds[3] = cz;
            }
        });

        if (totalChunks[0] == 0) return RenderResult.EMPTY;

        Arrays.sort(rxs);
        Arrays.sort(rzs);

        var minX = rawBounds[0];
        var maxX = rawBounds[1];
        var minZ = rawBounds[2];
        var maxZ = rawBounds[3];

        if (!fullBounds && totalChunks[0] >= OUTLIER_MIN_CHUNKS) {
            final int q1x, q3x, q1z, q3z;
            if (regionCount >= 16) {
                // Fast O(regions) IQR fence for huge worlds (380k+ regions -> < 3 MB)
                q1x = rxs[regionCount / 4] << 5;
                q3x = (rxs[(regionCount * 3) / 4] << 5) + 31;
                q1z = rzs[regionCount / 4] << 5;
                q3z = (rzs[(regionCount * 3) / 4] << 5) + 31;
            } else {
                // Exact chunk-level IQR fence when only a handful of regions exist
                final var cxs = new int[(int) totalChunks[0]];
                final var czs = new int[(int) totalChunks[0]];
                final var ci = new int[1];
                table.forEachRegion((rkey, data) -> {
                    final var bx = ChunkFacts.keyX(rkey) << 5;
                    final var bz = ChunkFacts.keyZ(rkey) << 5;
                    final var cats = data.rawCategories();
                    for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                        if ((cats[i] & 0x3F) == 0) continue;
                        cxs[ci[0]] = bx + (i & 31);
                        czs[ci[0]] = bz + (i >> 5);
                        ci[0]++;
                    }
                });
                Arrays.sort(cxs);
                Arrays.sort(czs);
                q1x = cxs[cxs.length / 4];
                q3x = cxs[(cxs.length * 3) / 4];
                q1z = czs[czs.length / 4];
                q3z = czs[(czs.length * 3) / 4];
            }
            final var iqrX = Math.max(OUTLIER_PADDING, q3x - q1x);
            final var iqrZ = Math.max(OUTLIER_PADDING, q3z - q1z);

            final var coreMinX = Math.max(rawBounds[0], q1x - Math.max(OUTLIER_PADDING, iqrX * 2));
            final var coreMaxX = Math.min(rawBounds[1], q3x + Math.max(OUTLIER_PADDING, iqrX * 2));
            final var coreMinZ = Math.max(rawBounds[2], q1z - Math.max(OUTLIER_PADDING, iqrZ * 2));
            final var coreMaxZ = Math.min(rawBounds[3], q3z + Math.max(OUTLIER_PADDING, iqrZ * 2));

            final var rawW = (long) rawBounds[1] - rawBounds[0] + 1;
            final var rawH = (long) rawBounds[3] - rawBounds[2] + 1;
            final var coreW = (long) coreMaxX - coreMinX + 1;
            final var coreH = (long) coreMaxZ - coreMinZ + 1;
            if (rawW > coreW * 1.5 || rawH > coreH * 1.5) {
                minX = coreMinX;
                maxX = coreMaxX;
                minZ = coreMinZ;
                maxZ = coreMaxZ;
            }
        }

        final var width = Math.max(1, maxX - minX + 1);
        final var height = Math.max(1, maxZ - minZ + 1);
        final var step = Math.max(1, (int) Math.ceil(Math.max(width, height) / (double) MAX_SIZE));
        final var imageWidth = (width + step - 1) / step;
        final var imageHeight = (height + step - 1) / step;

        final var winners = new byte[imageWidth * imageHeight];
        final var cropped = new long[1];
        final var fMinX = minX;
        final var fMaxX = maxX;
        final var fMinZ = minZ;
        final var fMaxZ = maxZ;

        table.forEachRegion((rkey, data) -> {
            final var baseX = ChunkFacts.keyX(rkey) << 5;
            final var baseZ = ChunkFacts.keyZ(rkey) << 5;
            final var cats = data.rawCategories();
            if (baseX + 31 < fMinX || baseX > fMaxX || baseZ + 31 < fMinZ || baseZ > fMaxZ) {
                for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                    if ((cats[i] & 0x3F) != 0) cropped[0]++;
                }
                return;
            }
            for (var i = 0; i < RegionTable.CHUNKS_PER_REGION; i++) {
                final var code = cats[i] & 0x3F;
                if (code == 0) continue;
                final var cx = baseX + (i & 31);
                final var cz = baseZ + (i >> 5);
                if (cx < fMinX || cx > fMaxX || cz < fMinZ || cz > fMaxZ) {
                    cropped[0]++;
                    continue;
                }
                final var x = (cx - fMinX) / step;
                final var z = (cz - fMinZ) / step;
                final var cell = z * imageWidth + x;
                final var current = winners[cell] & 0xFF;
                if (current == 0 || code < current) winners[cell] = (byte) code;
            }
        });

        final var scale = Math.max(1, Math.min(16, MIN_SIZE / Math.max(imageWidth, imageHeight)));
        final var mapWidth = imageWidth * scale;
        final var mapHeight = imageHeight * scale;
        final var canvasWidth = Math.max(mapWidth, 640);
        final var legendHeight = computeLegendHeight(counts, canvasWidth);

        final var image = new BufferedImage(canvasWidth, mapHeight + legendHeight, BufferedImage.TYPE_INT_RGB);
        final var offsetX = (canvasWidth - mapWidth) / 2;

        for (var y = 0; y < mapHeight; y++) {
            for (var x = 0; x < canvasWidth; x++) image.setRGB(x, y, BACKGROUND);
        }
        for (var z = 0; z < imageHeight; z++) {
            for (var x = 0; x < imageWidth; x++) {
                final var code = winners[z * imageWidth + x] & 0xFF;
                final var color = code == 0 ? BACKGROUND : CATEGORIES[code - 1].color();
                for (var dx = 0; dx < scale; dx++) {
                    for (var dz = 0; dz < scale; dz++) {
                        image.setRGB(offsetX + x * scale + dx, z * scale + dz, color);
                    }
                }
            }
        }

        drawLegend(image, mapHeight, canvasWidth, legendHeight, counts, step, cropped[0], minX, maxX, minZ, maxZ);

        if (output.getParent() != null) Files.createDirectories(output.getParent());
        final var written = ImageIO.write(image, "png", output.toFile());
        return new RenderResult(written, canvasWidth, mapHeight + legendHeight, step, cropped[0], minX, maxX, minZ, maxZ);
    }

    private static int computeLegendHeight(final Map<TrimPlan.Category, Long> counts, final int width) {
        final var items = (int) Arrays.stream(CATEGORIES).filter(c -> counts.getOrDefault(c, 0L) > 0).count();
        final var perRow = Math.max(1, (width - 24) / 170);
        final var rows = Math.max(1, (items + perRow - 1) / perRow);
        return 34 + rows * 20 + 8;
    }

    private static void drawLegend(final BufferedImage image, final int top, final int width, final int height,
                                   final Map<TrimPlan.Category, Long> counts, final int step, final long cropped,
                                   final int minX, final int maxX, final int minZ, final int maxZ) {
        final Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(LEGEND_BG));
            g.fillRect(0, top, width, height);
            g.setColor(new Color(0x333333));
            g.drawLine(0, top, width, top);

            final var headerFont = new Font(Font.SANS_SERIF, Font.BOLD, 12);
            final var bodyFont = new Font(Font.SANS_SERIF, Font.PLAIN, 12);

            final var scaleLabel = step == 1 ? "1 cell = 1 chunk (16x16 blocks)" : "1 cell = " + step + "x" + step + " chunks";
            final var rangeLabel = String.format(Locale.ROOT, "Chunks [%d..%d, %d..%d]", minX, maxX, minZ, maxZ);
            final var header = cropped > 0
                    ? scaleLabel + "  |  " + rangeLabel + "  |  +" + cropped + " outlier chunks cropped"
                    : scaleLabel + "  |  " + rangeLabel;

            g.setFont(headerFont);
            g.setColor(new Color(LEGEND_MUTED));
            g.drawString(header, 12, top + 20);

            g.setFont(bodyFont);
            final var perRow = Math.max(1, (width - 24) / 170);
            var i = 0;
            for (final var category : CATEGORIES) {
                final var c = counts.getOrDefault(category, 0L);
                if (c <= 0) continue;
                final var col = i % perRow;
                final var row = i / perRow;
                final var x = 12 + col * 170;
                final var y = top + 34 + row * 20;

                g.setColor(new Color(category.color()));
                g.fillRect(x, y + 2, 12, 12);
                g.setColor(new Color(0x555555));
                g.drawRect(x, y + 2, 12, 12);
                g.setColor(new Color(LEGEND_TEXT));
                g.drawString(formatCategory(category) + ": " + c, x + 18, y + 12);
                i++;
            }
        } finally {
            g.dispose();
        }
    }

    private static String formatCategory(final TrimPlan.Category category) {
        final var name = category.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
