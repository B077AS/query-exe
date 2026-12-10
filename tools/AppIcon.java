// Draws the app icon: run  java tools/AppIcon.java  from the project folder to rewrite src/main/resources/icon.ico and icon.png (and
// src/jpack/icon.png, .github/assets/icon.png). A dev tool, not part of the app; the app just loads icon.ico.
// Pass a second argument (a folder) to also get one PNG per size for review.

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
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
 * The app icon: the database-with-a-bolt outline in white on a neutral grey tile, the same tile as the other apps of the family
 * (#555555, 48-unit master, corners of 6 units = 12.5 %). The grey has no tint and does not follow the accent: it stands out on both a
 * dark and a light taskbar, where darker greys vanish on a dark one.
 * <p>
 * The outline is the 24-unit Lucide "database-zap" drawing, placed on the 48-unit tile at {@link #SCALE} so that it is as tall as the
 * letter of the sibling logos (75 % of the tile) and centred on it. {@code .github/assets/logo.svg} is the same master as an SVG.
 * At 16, 24 and 32 px the stroke is thickened so that it keeps at least {@link #MIN_STROKE_PX} device pixels.
 */
public final class AppIcon {

    static final int[] SIZES = {16, 24, 32, 48, 64, 128, 256};

    static final int TILE = 0x555555;
    static final int GLYPH = 0xffffff;

    /** Tile corner radius in master units (of 48). */
    static final double RADIUS = 6;
    /** Glyph units to tile units. */
    static final double SCALE = 1.6;
    static final double SCALE_16 = 1.72;
    static final double STROKE_16_PX = 1.25;
    /** Stroke width in glyph units. */
    static final double STROKE = 2.5;
    /** The thinnest stroke drawn, in device pixels (small sizes). */
    static final double MIN_STROKE_PX = 1.7;
    /** Where the glyph's visible centre sits in its own 24-unit box (the outline is not symmetric inside it). */
    static final double CENTRE_X = 12.5;
    static final double CENTRE_Y = 11.9;

    private AppIcon() {
    }

    /** The outline in glyph units. */
    static Shape[] outline() {
        Path2D bolt = new Path2D.Double();
        bolt.moveTo(21, 12);
        bolt.lineTo(18, 17);
        bolt.lineTo(22, 17);
        bolt.lineTo(19, 22);
        Shape middle = new Arc2D.Double(3, 9, 18, 6, 180, 106.74, Arc2D.OPEN); // middle ring, from (3, 12) to (14.59, 14.87)
        Shape[] full = {
                new Ellipse2D.Double(3, 2, 18, 6),                      // top of the can: centre (12, 5), radii 9 and 3
                new Line2D.Double(3, 5, 3, 19),                         // left wall
                new Arc2D.Double(3, 16, 18, 6, 180, 109.47, Arc2D.OPEN), // bottom curve, from the left wall to (15, 21.84)
                new Line2D.Double(21, 5, 21, 8),                        // right wall, down to the bolt
                bolt,
                middle,
        };
        return full;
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

            // at 16 px the glyph is drawn a little larger with a hairline stroke, so the three rings of the can stay apart
            double scale = (px <= 16 ? SCALE_16 : SCALE) * unit;
            double stroke = px <= 16 ? STROKE_16_PX / scale : Math.max(STROKE, MIN_STROKE_PX / scale);
            g.setColor(new Color(GLYPH));
            g.setStroke(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            AffineTransform place = new AffineTransform();
            place.translate(px / 2.0 - CENTRE_X * scale, px / 2.0 - CENTRE_Y * scale);
            place.scale(scale, scale);
            g.transform(place);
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
