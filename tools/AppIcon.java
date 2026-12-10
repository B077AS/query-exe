// Draws the app icon: run  java tools/AppIcon.java  from the project folder to rewrite src/main/resources/icon.ico and icon.png (and
// src/jpack/icon.png, .github/assets/icon.png). A dev tool, not part of the app; the app just loads icon.ico.
// Pass a second argument (a folder) to also get one PNG per size for review.

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The app icon: a "Q" with a terminal-cursor tail (a ring and an underscore) in white on a neutral grey tile, the same tile as the other
 * apps of the family (#555555, 48-unit master, corners of 6 units = 12.5 %). The grey has no tint and does not follow the accent: it
 * stands out on both a dark and a light taskbar, where darker greys vanish on a dark one.
 * <p>
 * The glyph is drawn straight in the 48-unit tile space with a stroke of 4.6 units (never under {@link #MIN_STROKE_PX} device pixels).
 * {@code .github/assets/logo.svg} is the large version as an SVG.
 */
public final class AppIcon {

    static final int[] SIZES = {16, 24, 32, 48, 64, 128, 256};

    static final int TILE = 0x555555;
    static final int GLYPH = 0xffffff;

    /** Tile corner radius in master units (of 48). */
    static final double RADIUS = 6;
    /** The stroke on the tile, in tile units (of 48). */
    static final double STROKE_TILE = 4.6;
    /** The thinnest stroke drawn, in device pixels, so the lines of the small sizes do not fade out. */
    static final double MIN_STROKE_PX = 1.4;

    /** The glyph in tile units: the ring of the Q, then its underscore tail. */
    static Shape[] outline() {
        return new Shape[]{
                new Ellipse2D.Double(22 - 12.5, 21 - 12.5, 25, 25),
                new Line2D.Double(30, 39.5, 40, 39.5),
        };
    }

    static BufferedImage draw(int px) {
        BufferedImage image = new BufferedImage(px, px, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            double unit = px / 48.0;
            double radius = RADIUS * unit;
            g.setColor(new Color(TILE));
            g.fill(new RoundRectangle2D.Double(0, 0, px, px, radius * 2, radius * 2));

            double stroke = Math.max(STROKE_TILE, MIN_STROKE_PX * 48 / px);
            g.setColor(new Color(GLYPH));
            g.setStroke(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.scale(unit, unit);
            for (Shape s : outline()) {
                g.draw(s);
            }
        } finally {
            g.dispose();
        }
        return image;
    }

    /** @return an .ico holding the icon at every size of {@link #SIZES}, each as PNG */
    public static byte[] ico() {
        byte[][] pngs = new byte[SIZES.length][];
        for (int i = 0; i < SIZES.length; i++) {
            pngs[i] = png(draw(SIZES[i]));
        }
        int offset = 6 + 16 * SIZES.length;
        int total = offset;
        for (byte[] png : pngs) {
            total += png.length;
        }
        ByteBuffer out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        out.putShort((short) 0).putShort((short) 1).putShort((short) SIZES.length);
        for (int i = 0; i < SIZES.length; i++) {
            int size = SIZES[i];
            out.put((byte) (size == 256 ? 0 : size)).put((byte) (size == 256 ? 0 : size));
            out.put((byte) 0).put((byte) 0).putShort((short) 1).putShort((short) 32);
            out.putInt(pngs[i].length).putInt(offset);
            offset += pngs[i].length;
        }
        for (byte[] png : pngs) {
            out.put(png);
        }
        return out.array();
    }

    private static byte[] png(BufferedImage image) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes {@code icon.ico} and {@code icon.png} (256 px) into the folder given, and the copies other tools read. */
    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "src/main/resources");
        Files.createDirectories(dir);
        Files.write(dir.resolve("icon.ico"), ico());
        Files.write(dir.resolve("icon.png"), png(draw(256)));
        // the AppImage icon (jpack takes src/jpack/icon.png) and the README logo are the same picture
        for (String copy : new String[]{"src/jpack", ".github/assets"}) {
            Path folder = Path.of(copy);
            if (Files.isDirectory(folder)) {
                Files.write(folder.resolve("icon.png"), png(draw(256)));
            }
        }
        if (args.length > 1) {
            Path review = Path.of(args[1]);
            Files.createDirectories(review);
            for (int size : SIZES) {
                Files.write(review.resolve("icon-" + size + ".png"), png(draw(size)));
            }
        }
    }
}
