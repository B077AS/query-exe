package io.github.b077as.queryexe.app;

import java.time.Duration;

import io.github.b077as.jolt.Placeholder;
import io.github.b077as.jolt.Placeholder.Block;

/**
 * What the main window shows while the web view starts (Jolt's {@link Placeholder}, drawn by the operating system): the shell's
 * frame, so the window is on screen a fraction of a second after launch and the page then fills in the same places.
 *
 * <p>Mirrors the fixed geometry of {@code Workspace.vue}, {@code ConnectionsTree.vue} and {@code Splitter.vue}: the sidebar at the
 * saved width (a header with the title and four icon buttons, the filter field, the first rows of the tree), the 1px splitter, and in
 * the main area the toolbar (41px with its bottom border, the Run, Run statement, Explain and Stop buttons). The colours are the
 * tokens of {@code tokens.css}; change them together. The tabs and the editor stay empty: whether there are tabs to restore is only
 * known once the page has read them.
 */
public final class Skeleton {

    static final int TOOLBAR = 41;
    static final int SIDEBAR_DEFAULT = 256;
    static final int SIDEBAR_MIN = 220;
    static final int SIDEBAR_MAX = 560;

    /** The colours of one theme, from {@code tokens.css}. */
    record Palette(int bg, int side, int raised, int border, int borderStrong, int line) {
        static final Palette DARK = new Palette(0x1E1F22, 0x2B2D30, 0x2B2D30, 0x3D3F45, 0x50545B, 0x34373C);
        static final Palette LIGHT = new Palette(0xFCFCFB, 0xF3F3F1, 0xFFFFFF, 0xE2E2DE, 0xCFCFCA, 0xEBEBE8);
    }

    private Skeleton() {
    }

    /**
     * The placeholder for this theme and sidebar width, or {@code null} when the theme is not known: a light skeleton before a dark
     * page (or the reverse) would be a worse flash than none.
     *
     * @param scheme       "light" or "dark", what the theme resolved to when the app last ran; {@code null} if never saved
     * @param sidebarWidth the saved width of the sidebar in px, or {@code null} for the default
     */
    public static Placeholder of(String scheme, Integer sidebarWidth, Duration revealTimeout) {
        if (scheme == null) {
            return null;
        }
        Palette p = "dark".equals(scheme) ? Palette.DARK : Palette.LIGHT;
        int sidebar = Math.clamp(sidebarWidth == null ? SIDEBAR_DEFAULT : sidebarWidth, SIDEBAR_MIN, SIDEBAR_MAX);
        Placeholder skeleton = Placeholder.create()
                .withBackgroundColor(p.side())
                .withRevealTimeout(revealTimeout)
                // the main area (editor colour), the toolbar's bottom border, and the splitter between the two panes
                .withBlock(Block.of(p.bg()).left(sidebar + 1).top(0).right(0).bottom(0))
                .withBlock(Block.of(p.border()).left(sidebar + 1).top(TOOLBAR - 1).right(0).height(1))
                .withBlock(Block.of(p.border()).left(sidebar).top(0).bottom(0).width(1));

        // sidebar header: the title, and four 28px icon buttons (2px apart, 6px from the edge) with a 14px icon each
        skeleton = skeleton.withBlock(Block.at(12, 17, 84, 10, p.line()).radius(2));
        for (int i = 0; i < 4; i++) {
            skeleton = skeleton.withBlock(Block.at(sidebar - 27 - i * 30, 15, 14, 14, p.line()).radius(3));
        }
        // the filter field: 28px under the header, with its hairline border
        skeleton = outlined(skeleton, p, 8, 42, sidebar - 16, 28, p.raised());
        skeleton = skeleton.withBlock(Block.at(36, 52, Math.min(150, sidebar - 60), 8, p.line()).radius(2));

        // a few rows of the tree (26px each): an icon and a label, shorter than the sidebar so they read as text
        int[] widths = {112, 84, 132, 100, 124, 76};
        int y = 78;
        for (int width : widths) {
            skeleton = skeleton.withBlock(Block.at(30, y + 6, 14, 14, p.line()).radius(3));
            skeleton = skeleton.withBlock(Block.at(52, y + 8, Math.min(width, sidebar - 52 - 16), 10, p.line()).radius(2));
            y += 26;
        }

        // the toolbar buttons: Run, Run statement, Explain, Stop (28px, 6px apart, 10px from the edge)
        int[] buttons = {84, 148, 82, 70};
        int x = sidebar + 1 + 10;
        for (int width : buttons) {
            skeleton = outlined(skeleton, p, x, 6, width, 28, p.raised());
            skeleton = skeleton.withBlock(Block.at(x + 10, 15, 14, 10, p.line()).radius(2));
            skeleton = skeleton.withBlock(Block.at(x + 30, 15, width - 42, 10, p.line()).radius(2));
            x += width + 6;
        }
        return skeleton;
    }

    /** A box with a 1px hairline: border colour first, then the fill inside it (a block has no outline of its own). */
    private static Placeholder outlined(Placeholder skeleton, Palette p, int x, int y, int width, int height, int fill) {
        return skeleton
                .withBlock(Block.at(x, y, width, height, p.borderStrong()).radius(4))
                .withBlock(Block.at(x + 1, y + 1, width - 2, height - 2, fill).radius(3));
    }
}
