package com.ameya.invoicetracker.service;

import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * Reads one page of a Tally commercial invoice into the pieces a split needs: the text runs with
 * their position, font and size; the rules that divide the table into rows; and any filled shapes.
 *
 * A split is then drawn from these pieces rather than by copying page content, so the result holds
 * only the rows that belong to it — the text of the other purchase orders is genuinely absent, not
 * merely hidden behind a clip.
 *
 * All y values are top-down (0 = top of the page), matching how the invoice reads.
 */
class InvoiceLayout extends PDFGraphicsStreamEngine {

    static final int LEFT = 0, CENTRE = 1, RIGHT = 2;

    /**
     * A piece of text drawn as one unit, with everything needed to redraw it identically.
     *
     * Tally positions each glyph itself rather than letting the font's advances fall where they
     * may, so a run also carries where every glyph started. Redrawing with those offsets keeps the
     * text the exact width it was, which is what stops a long line from creeping past its cell.
     * A run whose text has been replaced has no such offsets and is placed by its alignment.
     */
    static class Run {
        final PDFont font; final float size, x, y, endX; final String text; final float[] rgb;
        final String[] pieces; final float[] pieceX;   // null once the text has been replaced
        final int align;

        Run(PDFont font, float size, float x, float y, float endX, String text, float[] rgb,
            String[] pieces, float[] pieceX, int align) {
            this.font = font; this.size = size; this.x = x; this.y = y; this.endX = endX;
            this.text = text; this.rgb = rgb; this.pieces = pieces; this.pieceX = pieceX;
            this.align = align;
        }
        Run movedTo(float newY) {
            return new Run(font, size, x, newY, endX, text, rgb, pieces, pieceX, align);
        }
        Run withText(String t) {
            return new Run(font, size, x, y, endX, t, rgb, null, null, align);
        }
        Run alignedAs(int a) {
            return new Run(font, size, x, y, endX, text, rgb, pieces, pieceX, a);
        }
        public String toString() { return String.format("y=%.2f x=%.2f '%s'", y, x, text); }
    }

    /** A stroked line, kept with the pen that drew it. */
    static class Line {
        final float x1, y1, x2, y2, width; final float[] rgb;
        Line(float x1, float y1, float x2, float y2, float width, float[] rgb) {
            this.x1 = x1; this.y1 = y1; this.x2 = x2; this.y2 = y2; this.width = width; this.rgb = rgb;
        }
        boolean horizontal() { return Math.abs(y1 - y2) < 0.4f && Math.abs(x1 - x2) > 0.4f; }
        boolean vertical()   { return Math.abs(x1 - x2) < 0.4f && Math.abs(y1 - y2) > 0.4f; }
        float top()    { return Math.min(y1, y2); }
        float bottom() { return Math.max(y1, y2); }
    }

    /** A filled rectangle — Tally uses these for the shaded cells. */
    static class Fill {
        final float x, y, w, h; final float[] rgb;
        Fill(float x, float y, float w, float h, float[] rgb) {
            this.x = x; this.y = y; this.w = w; this.h = h; this.rgb = rgb;
        }
    }

    /** One band of the table between two horizontal rules. */
    static class Band {
        int srcPage;
        float top, bottom;
        final List<Run> runs = new ArrayList<>();
        String text = "";
        float height() { return bottom - top; }
        /** Vertical space before the next band — carried over so the rhythm survives re-stacking. */
        float gapAfter;
    }

    private final float pageHeight;
    private Point2D cur, start;
    private final List<float[]> pending = new ArrayList<>();   // path being built: x1,y1,x2,y2

    final List<Run> runs = new ArrayList<>();
    final List<Line> lines = new ArrayList<>();
    final List<Fill> fills = new ArrayList<>();

    private final StringBuilder buf = new StringBuilder();
    private final List<String> bufPieces = new ArrayList<>();
    private final List<Float> bufPieceX = new ArrayList<>();
    private PDFont bufFont; private float bufSize, bufX, bufY, bufEndX; private float[] bufRgb;

    InvoiceLayout(PDPage page) {
        super(page);
        this.pageHeight = page.getMediaBox().getHeight();
    }

    private float flip(float y) { return pageHeight - y; }

    // ── path capture ─────────────────────────────────────────────────────

    @Override public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
        edge(p0, p1); edge(p1, p2); edge(p2, p3); edge(p3, p0);
    }
    private void edge(Point2D a, Point2D b) {
        pending.add(new float[]{(float) a.getX(), flip((float) a.getY()),
                                (float) b.getX(), flip((float) b.getY())});
    }
    @Override public void moveTo(float x, float y) { cur = new Point2D.Float(x, y); start = cur; }
    @Override public void lineTo(float x, float y) {
        if (cur != null) pending.add(new float[]{(float) cur.getX(), flip((float) cur.getY()), x, flip(y)});
        cur = new Point2D.Float(x, y);
    }
    @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
        cur = new Point2D.Float(x3, y3);
    }
    @Override public Point2D getCurrentPoint() { return cur; }
    @Override public void closePath() {
        if (cur != null && start != null) lineTo((float) start.getX(), (float) start.getY());
    }
    @Override public void endPath() { pending.clear(); }

    @Override public void strokePath() {
        float w = (float) getGraphicsState().getLineWidth();
        float[] rgb = strokingRgb();
        for (float[] p : pending) lines.add(new Line(p[0], p[1], p[2], p[3], w <= 0 ? 0.4f : w, rgb));
        pending.clear();
    }
    @Override public void fillPath(int windingRule) { recordFill(); }
    @Override public void fillAndStrokePath(int windingRule) { strokePathKeepingFill(); }
    private void strokePathKeepingFill() {
        List<float[]> copy = new ArrayList<>(pending);
        recordFill();
        pending.addAll(copy);
        strokePath();
    }
    /**
     * Tally draws most of the table's rules as very thin filled rectangles rather than as strokes,
     * so a sliver of a fill is recorded as the line it visually is. Anything with real area stays
     * a fill.
     */
    private void recordFill() {
        if (!pending.isEmpty()) {
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -1e9f, maxY = -1e9f;
            for (float[] p : pending) {
                minX = Math.min(minX, Math.min(p[0], p[2])); maxX = Math.max(maxX, Math.max(p[0], p[2]));
                minY = Math.min(minY, Math.min(p[1], p[3])); maxY = Math.max(maxY, Math.max(p[1], p[3]));
            }
            float w = maxX - minX, h = maxY - minY;
            float[] rgb = nonStrokingRgb();
            if (h <= 2.0f && w > 2.0f) {
                float mid = (minY + maxY) / 2f;
                lines.add(new Line(minX, mid, maxX, mid, Math.max(h, 0.1f), rgb));
            } else if (w <= 2.0f && h > 2.0f) {
                float mid = (minX + maxX) / 2f;
                lines.add(new Line(mid, minY, mid, maxY, Math.max(w, 0.1f), rgb));
            } else if (w > 0.05f && h > 0.05f) {
                fills.add(new Fill(minX, minY, w, h, rgb));
            }
        }
        pending.clear();
    }
    @Override public void clip(int windingRule) { }
    @Override public void drawImage(PDImage pdImage) { }
    @Override public void shadingFill(COSName shadingName) { }

    private float[] strokingRgb() {
        try {
            float[] c = getGraphicsState().getStrokingColor().getComponents();
            return toRgb(c);
        } catch (Exception e) { return new float[]{0, 0, 0}; }
    }
    private float[] nonStrokingRgb() {
        try {
            float[] c = getGraphicsState().getNonStrokingColor().getComponents();
            return toRgb(c);
        } catch (Exception e) { return new float[]{0, 0, 0}; }
    }
    private static float[] toRgb(float[] c) {
        if (c.length >= 3) return new float[]{c[0], c[1], c[2]};
        if (c.length == 1) return new float[]{c[0], c[0], c[0]};
        return new float[]{0, 0, 0};
    }

    // ── text capture ─────────────────────────────────────────────────────

    @Override
    protected void showGlyph(Matrix trm, PDFont font, int code, String unicode, Vector disp) throws IOException {
        float size = trm.getScalingFactorY();
        float x = trm.getTranslateX(), y = flip(trm.getTranslateY());
        float[] rgb = nonStrokingRgb();
        // Glyphs continue a run while they share a font, a size, a baseline and a sensible gap
        boolean same = bufFont == font && Math.abs(bufSize - size) < 0.01f
                && Math.abs(bufY - y) < 0.3f && x - bufEndX < 1.2f && x >= bufEndX - 1.2f;
        if (!same) { flushRun(); bufFont = font; bufSize = size; bufX = x; bufY = y; bufRgb = rgb; }
        // A glyph the font cannot name is a space when it still advances the pen, and keeping it
        // matters: without it the extracted text would read "PH NO.:978-744-5690".
        String piece = (unicode == null || unicode.isEmpty())
                ? (disp.getX() > 0 ? " " : "") : unicode;
        buf.append(piece);
        bufPieces.add(piece);
        bufPieceX.add(x);
        bufEndX = x + disp.getX() * size;
        super.showGlyph(trm, font, code, unicode, disp);
    }

    void flushRun() {
        if (buf.length() > 0) {
            String[] pieces = bufPieces.toArray(new String[0]);
            float[] xs = new float[bufPieceX.size()];
            for (int i = 0; i < xs.length; i++) xs[i] = bufPieceX.get(i);
            runs.add(new Run(bufFont, bufSize, bufX, bufY, bufEndX, buf.toString(),
                    bufRgb == null ? new float[]{0, 0, 0} : bufRgb, pieces, xs, LEFT));
        }
        buf.setLength(0);
        bufPieces.clear();
        bufPieceX.clear();
    }

    // ── derived structure ────────────────────────────────────────────────

    /**
     * The y of every horizontal rule that spans the whole table. Tally tiles some rules out of
     * two or three segments, so coverage is tested on the merged x intervals, not per segment.
     */
    List<Float> ruleYs(float left, float right) {
        TreeMap<Integer, List<Line>> byY = new TreeMap<>();
        for (Line l : lines) {
            if (!l.horizontal()) continue;
            float x1 = Math.min(l.x1, l.x2), x2 = Math.max(l.x1, l.x2);
            // the page border runs wider than the table and must not be read as a row rule
            if (x1 < left - 1.0f || x2 > right + 1.0f) continue;
            byY.computeIfAbsent(Math.round(l.y1 * 10), k -> new ArrayList<>()).add(l);
        }
        List<Float> out = new ArrayList<>();
        for (List<Line> group : byY.values()) {
            group.sort((a, b) -> Float.compare(Math.min(a.x1, a.x2), Math.min(b.x1, b.x2)));
            float reach = left;
            for (Line l : group) {
                float x1 = Math.min(l.x1, l.x2), x2 = Math.max(l.x1, l.x2);
                if (x1 > reach + 1.0f) break;            // a hole: this y does not span the table
                reach = Math.max(reach, x2);
            }
            if (reach >= right - 1.0f) out.add(group.get(0).y1);
        }
        Collections.sort(out);
        return out;
    }

    /** Reads one page and returns its layout. */
    static InvoiceLayout of(PDDocument doc, int pageIndex) throws IOException {
        PDPage page = doc.getPage(pageIndex);
        InvoiceLayout l = new InvoiceLayout(page);
        l.processPage(page);
        l.flushRun();
        l.runs.sort((a, b) -> {
            int c = Float.compare(a.y, b.y);
            return c != 0 ? c : Float.compare(a.x, b.x);
        });
        return l;
    }

    /** All runs whose baseline falls inside (top, bottom]. */
    List<Run> runsIn(float top, float bottom) {
        List<Run> out = new ArrayList<>();
        for (Run r : runs) if (r.y > top && r.y <= bottom) out.add(r);
        return out;
    }

    String textIn(float top, float bottom) {
        StringBuilder sb = new StringBuilder();
        for (Run r : runsIn(top, bottom)) { if (sb.length() > 0) sb.append(' '); sb.append(r.text.trim()); }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }
}
