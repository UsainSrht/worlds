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
 * Draws a trim plan as a PNG with outlier-resistant auto-zoom and an embedded legend.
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

    private TrimMapRenderer() {
    }

    public record RenderResult(boolean written, int width, int height, int step,
                               int croppedOutliers, int minChunkX, int maxChunkX,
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

        final var count = categories.size();
        final var xs = new int[count];
        final var zs = new int[count];
        final var counts = new EnumMap<TrimPlan.Category, Integer>(TrimPlan.Category.class);
        var idx = 0;
        for (final var entry : categories.entrySet()) {
            xs[idx] = ChunkFacts.keyX(entry.getKey());
            zs[idx] = ChunkFacts.keyZ(entry.getKey());
            counts.merge(entry.getValue(), 1, Integer::sum);
            idx++;
        }
        Arrays.sort(xs);
        Arrays.sort(zs);

        final var rawMinX = xs[0];
        final var rawMaxX = xs[count - 1];
        final var rawMinZ = zs[0];
        final var rawMaxZ = zs[count - 1];

        var minX = rawMinX;
        var maxX = rawMaxX;
        var minZ = rawMinZ;
        var maxZ = rawMaxZ;

        if (!fullBounds && count >= OUTLIER_MIN_CHUNKS) {
            // IQR fence around the central 50% keeps dense spawn/base clusters readable even with thousands of RTP outliers
            final var q1x = xs[count / 4];
            final var q3x = xs[(count * 3) / 4];
            final var q1z = zs[count / 4];
            final var q3z = zs[(count * 3) / 4];
            final var iqrX = Math.max(OUTLIER_PADDING, q3x - q1x);
            final var iqrZ = Math.max(OUTLIER_PADDING, q3z - q1z);

            final var coreMinX = Math.max(rawMinX, q1x - Math.max(OUTLIER_PADDING, iqrX * 2));
            final var coreMaxX = Math.min(rawMaxX, q3x + Math.max(OUTLIER_PADDING, iqrX * 2));
            final var coreMinZ = Math.max(rawMinZ, q1z - Math.max(OUTLIER_PADDING, iqrZ * 2));
            final var coreMaxZ = Math.min(rawMaxZ, q3z + Math.max(OUTLIER_PADDING, iqrZ * 2));

            final var rawW = (long) rawMaxX - rawMinX + 1;
            final var rawH = (long) rawMaxZ - rawMinZ + 1;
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
        // huge worlds are drawn at a lower resolution, a cell shows the highest priority category inside it
        final var step = Math.max(1, (int) Math.ceil(Math.max(width, height) / (double) MAX_SIZE));
        final var imageWidth = (width + step - 1) / step;
        final var imageHeight = (height + step - 1) / step;

        final var winners = new TrimPlan.Category[imageWidth * imageHeight];
        var cropped = 0;
        for (final var entry : categories.entrySet()) {
            final var cx = ChunkFacts.keyX(entry.getKey());
            final var cz = ChunkFacts.keyZ(entry.getKey());
            if (cx < minX || cx > maxX || cz < minZ || cz > maxZ) {
                cropped++;
                continue;
            }
            final var x = (cx - minX) / step;
            final var z = (cz - minZ) / step;
            final var cell = z * imageWidth + x;
            final var current = winners[cell];
            if (current == null || entry.getValue().ordinal() < current.ordinal()) winners[cell] = entry.getValue();
        }

        // small worlds are enlarged so they are readable, one chunk is up to 16 pixels
        final var scale = Math.max(1, Math.min(16, MIN_SIZE / Math.max(imageWidth, imageHeight)));
        final var mapWidth = imageWidth * scale;
        final var mapHeight = imageHeight * scale;
        final var canvasWidth = Math.max(mapWidth, 640);
        final var legendHeight = computeLegendHeight(counts, canvasWidth);

        final var image = new BufferedImage(canvasWidth, mapHeight + legendHeight, BufferedImage.TYPE_INT_RGB);
        final var offsetX = (canvasWidth - mapWidth) / 2;

        // fill background
        for (var y = 0; y < mapHeight; y++) {
            for (var x = 0; x < canvasWidth; x++) image.setRGB(x, y, BACKGROUND);
        }

        for (var z = 0; z < imageHeight; z++) {
            for (var x = 0; x < imageWidth; x++) {
                final var category = winners[z * imageWidth + x];
                final var color = category == null ? BACKGROUND : category.color();
                for (var dx = 0; dx < scale; dx++) {
                    for (var dz = 0; dz < scale; dz++) {
                        image.setRGB(offsetX + x * scale + dx, z * scale + dz, color);
                    }
                }
            }
        }

        drawLegend(image, mapHeight, canvasWidth, legendHeight, counts, step, cropped, minX, maxX, minZ, maxZ);

        if (output.getParent() != null) Files.createDirectories(output.getParent());
        final var written = ImageIO.write(image, "png", output.toFile());
        return new RenderResult(written, canvasWidth, mapHeight + legendHeight, step, cropped, minX, maxX, minZ, maxZ);
    }

    private static int computeLegendHeight(final Map<TrimPlan.Category, Integer> counts, final int width) {
        final var items = (int) Arrays.stream(TrimPlan.Category.values()).filter(c -> counts.getOrDefault(c, 0) > 0).count();
        final var perRow = Math.max(1, (width - 24) / 160);
        final var rows = Math.max(1, (items + perRow - 1) / perRow);
        return 34 + rows * 20 + 8;
    }

    private static void drawLegend(final BufferedImage image, final int top, final int width, final int height,
                                   final Map<TrimPlan.Category, Integer> counts, final int step, final int cropped,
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
            final var perRow = Math.max(1, (width - 24) / 160);
            var i = 0;
            for (final var category : TrimPlan.Category.values()) {
                final var c = counts.getOrDefault(category, 0);
                if (c <= 0) continue;
                final var col = i % perRow;
                final var row = i / perRow;
                final var x = 12 + col * 160;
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
