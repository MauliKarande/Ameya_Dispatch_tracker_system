package com.ameya.invoicetracker.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a Tally commercial invoice PDF into one invoice per purchase order.
 *
 * Each split is redrawn from measurements of the original — the same rules in the same places, the
 * same text at the same coordinates in the same typeface — so it keeps the company's invoice format
 * while holding only the rows of its own purchase order. Redrawing rather than copying page content
 * matters: a copied page keeps every other order's text hidden behind a clip, where text extraction
 * would still find it.
 *
 * The invoice has no horizontal rules between item rows; the rows are laid out on a grid that Tally
 * marks with a white background rectangle per cell. Those rectangles are what give each row its
 * height and the gap to the next, so a split re-stacks genuine rows rather than guessing a pitch.
 *
 * Only commercial-invoice pages are read, and only commercial-invoice pages are written. An e-Way
 * Bill, packing list, certificate or any other document in the source is ignored and never
 * reproduced. The original file is never modified.
 */
class InvoiceSplitEngine {

    // ── parsed model ─────────────────────────────────────────────────────

    enum RowType { PREAMBLE, PO_HEADING, ITEM, CONTINUATION, EMPTY }

    static class Band {
        int srcPage;
        float top, bottom, gapAfter;
        List<InvoiceLayout.Run> runs = new ArrayList<>();
        String text = "";
        float height() { return bottom - top; }
    }

    static class Row {
        RowType type;
        Band band;
        String poNumber;
        int itemNo;
        double qty, rate, amount;
        String description;
    }

    static class Item {
        String po, poDate, description;
        int no;
        double qty, rate, amount;
        final List<Row> rows = new ArrayList<>();   // the item row plus its continuation rows
    }

    /** Everything a split needs to know about the source invoice. */
    static class Source {
        PDDocument doc;
        int pageCount;                                  // commercial-invoice pages only
        List<InvoiceLayout> layouts = new ArrayList<>();
        List<Row> rows = new ArrayList<>();
        List<Row> preamble = new ArrayList<>();         // the marks block, first page only
        List<Item> items = new ArrayList<>();
        List<String> poOrder = new ArrayList<>();
        /** Orders read straight off the page text, as a check on the ones the rows produced. */
        Set<String> poNumbersInText = new LinkedHashSet<>();
        Map<String, String> poDates = new LinkedHashMap<>();

        String invoiceNumber, currency;
        double grandTotal, grandQty;

        float tableLeft, tableRight, tableBottom, headerBottom, firstRowTop, seam;
        /** Left edges of the columns an item row fills. Everything left of the description is marks. */
        float descriptionLeft, colQty, colRate, colAmount;
        /** Where the item rows begin on the first page, below the static marks block. */
        float itemFlowTop;
        /** The marks block and goods description — fixed content at the top of the first page. */
        List<InvoiceLayout.Run> staticFirstPage = new ArrayList<>();

        InvoiceLayout.Run totalQtyRun, totalAmountRun, footerLeft, footerRight;
        float footerY = -1, footerLeftX, footerRightEnd;
        /** The amount in words, which runs to a second line when the figure is long. */
        List<InvoiceLayout.Run> wordsRuns = new ArrayList<>();
        float wordsWrapRight, wordsPitch;
        String wordsPrefix, wordsSuffix;                // e.g. "USD " … " CENT Only."
    }

    // ── patterns ─────────────────────────────────────────────────────────

    // A purchase order number can carry spaces of its own — "859106 REV 2" — so everything between
    // the label and the trailing date belongs to it.
    private static final Pattern PO_HEAD = Pattern.compile(
            "^P\\s*\\.?\\s*O\\s*\\.?\\s*No\\s*\\.?\\s*:?\\s*(\\S.*?)\\s+"
          + "(\\d{1,2}-[A-Za-z]{3}-\\d{2,4})\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORDS = Pattern.compile("^([A-Z]{3})\\s+(.*?)(\\s+[A-Z]+\\s+Only\\.?)$");

    /** A page belongs to the commercial invoice only if it carries the invoice's own header. */
    private static boolean isCommercialPage(InvoiceLayout l) {
        String top = l.textIn(0, 120).toUpperCase();
        return top.contains("COMMERCIAL INVOICE") && top.contains("INVOICE NO");
    }

    // ── parsing ──────────────────────────────────────────────────────────

    static Source parse(PDDocument doc) throws IOException {
        Source s = new Source();
        s.doc = doc;

        for (int i = 0; i < doc.getNumberOfPages(); i++) {
            InvoiceLayout l = InvoiceLayout.of(doc, i);
            if (!isCommercialPage(l)) break;        // stop at the first page that is another document
            s.layouts.add(l);
        }
        s.pageCount = s.layouts.size();
        if (s.pageCount == 0) throw new IllegalStateException("No commercial invoice page found in this PDF");

        InvoiceLayout first = s.layouts.get(0);
        InvoiceLayout last = s.layouts.get(s.pageCount - 1);

        // Table edges and base: the widest rules that are not the page border
        float left = Float.MAX_VALUE, right = -1, bottom = -1;
        for (InvoiceLayout.Line l : first.lines) {
            if (!l.horizontal()) continue;
            float x1 = Math.min(l.x1, l.x2), x2 = Math.max(l.x1, l.x2);
            if (x1 > 5 && x2 < 607 && x2 - x1 > 400) {
                left = Math.min(left, x1); right = Math.max(right, x2); bottom = Math.max(bottom, l.y1);
            }
        }
        s.tableLeft = left; s.tableRight = right; s.tableBottom = bottom;

        // The column separators that run the height of the table. The right-hand four bound the
        // description, quantity, rate and amount cells, which is how an item row is recognised —
        // far steadier than reading the row as a sentence, because a long description wraps onto a
        // second line and a quoted one can leave its closing quote stranded there.
        // They all start at the same rule, so they are found as the set of verticals sharing a top
        // edge: of the sets with enough columns, the one whose rules are longest. Picking simply the
        // longest rules on the page would instead catch the border of the box around the whole page.
        Map<Integer, Map<Integer, Float>> byTop = new TreeMap<>();
        for (InvoiceLayout.Line l : first.lines) {
            if (!l.vertical()) continue;
            byTop.computeIfAbsent(Math.round(l.top() * 2), k -> new TreeMap<>())
                 .merge(Math.round(l.x1 * 2), l.bottom() - l.top(), Math::max);
        }
        List<Float> cols = new ArrayList<>();
        float bestLength = -1;
        for (Map<Integer, Float> group : byTop.values()) {
            if (group.size() < 5) continue;
            float shortest = Float.MAX_VALUE;
            for (float len : group.values()) shortest = Math.min(shortest, len);
            if (shortest <= bestLength) continue;
            bestLength = shortest;
            cols.clear();
            for (int key : group.keySet()) cols.add(key / 2f);
        }
        if (cols.size() < 5)
            throw new IllegalStateException("Could not identify the invoice's item columns");
        Collections.sort(cols);
        int n = cols.size();
        s.colAmount       = cols.get(n - 2);
        s.colRate         = cols.get(n - 3);
        s.colQty          = cols.get(n - 4);
        s.descriptionLeft = cols.get(n - 5);

        List<Band> firstBands = rowBands(first, 0, s.descriptionLeft, s.tableLeft, s.tableRight);
        if (firstBands.isEmpty()) throw new IllegalStateException("Could not find the invoice's item rows");
        s.firstRowTop = firstBands.get(0).top;

        // The rule under the column headings is the last full-width rule above the first row
        float headerBottom = -1;
        for (InvoiceLayout.Line l : first.lines) {
            if (!l.horizontal()) continue;
            float x1 = Math.min(l.x1, l.x2), x2 = Math.max(l.x1, l.x2);
            if (x2 - x1 > 400 && l.y1 < s.firstRowTop - 0.5f) headerBottom = Math.max(headerBottom, l.y1);
        }
        s.headerBottom = headerBottom > 0 ? headerBottom : s.firstRowTop;

        s.seam = seamOf(last, rowHeight(firstBands));
        if (s.seam == Float.MAX_VALUE)
            throw new IllegalStateException("Could not find the invoice's closing block");

        // The item rows start at the first purchase order; everything above is fixed heading text
        s.itemFlowTop = Float.MAX_VALUE;
        for (Band b : firstBands)
            if (classify(s, b).type == RowType.PO_HEADING) { s.itemFlowTop = b.top; break; }
        if (s.itemFlowTop == Float.MAX_VALUE)
            throw new IllegalStateException("No purchase order heading found in this invoice");

        for (int p = 0; p < s.pageCount; p++) {
            float stop = (p == s.pageCount - 1) ? s.seam : Float.MAX_VALUE;
            float from = (p == 0) ? s.itemFlowTop : s.headerBottom;
            for (Band b : rowBands(s.layouts.get(p), p, s.descriptionLeft, s.tableLeft, s.tableRight)) {
                if (b.top < from - 0.5f || b.top >= stop - 0.5f) continue;
                s.rows.add(classify(s, b));
            }
        }

        /*
         * The marks block is one tall merged cell beside the items, not a run of rows — on a long
         * consignee address it reaches past the first purchase order, and it can be taller than any
         * row, so it is carried as fixed content rather than flowed. The goods description above the
         * first order is fixed in the same way.
         */
        for (InvoiceLayout.Run r : first.runs) {
            if (r.y <= s.headerBottom || r.y >= s.seam) continue;
            if (r.x < s.descriptionLeft - 0.5f || r.y < s.itemFlowTop) s.staticFirstPage.add(r);
        }

        for (int p = 0; p < s.pageCount; p++) s.poNumbersInText.addAll(poNumbersOnPage(s.layouts.get(p)));

        assembleItems(s);
        readFooter(s);
        readTotals(s, last);
        return s;
    }

    /**
     * The item rows of a page. Tally paints a white rectangle behind every cell, so a row is found
     * by the rectangle that opens its description column.
     *
     * Keying on that one cell rules out both the backing rectangle behind the whole item area and
     * the marks column beside it, which means a row may be as tall as it likes — and it needs to be,
     * because a wrapped description can run to several lines and such a row used to be dropped.
     */
    private static List<Band> rowBands(InvoiceLayout l, int page, float descriptionLeft,
                                       float tableLeft, float tableRight) {
        TreeMap<Integer, Float> heightByTop = new TreeMap<>();
        for (InvoiceLayout.Fill f : l.fills) {
            if (Math.abs(f.x - descriptionLeft) > 1.5f || f.h < 4f) continue;
            int key = Math.round(f.y * 10);
            Float cur = heightByTop.get(key);
            if (cur == null || f.h < cur) heightByTop.put(key, f.h);
        }
        List<Band> out = new ArrayList<>();
        for (Map.Entry<Integer, Float> e : heightByTop.entrySet()) {
            Band b = new Band();
            b.srcPage = page;
            b.top = e.getKey() / 10f;
            b.bottom = b.top + e.getValue();
            b.runs = l.runsIn(b.top, b.bottom);
            b.text = l.textIn(b.top, b.bottom);
            out.add(b);
        }
        addRowsTallyDidNotPaint(l, out, page, descriptionLeft, tableLeft, tableRight);
        out.sort(Comparator.comparingDouble(b -> b.top));
        for (int i = 0; i < out.size(); i++)
            out.get(i).gapAfter = (i + 1 < out.size()) ? out.get(i + 1).top - out.get(i).bottom : 0f;
        return out;
    }

    /**
     * Recovers rows that have no cell of their own.
     *
     * Tally does not always paint a background behind every row: the first row of a continuation
     * page sits straight on the backing rectangle of the whole item area. When that row is a
     * purchase order heading, reading rows from the cells alone loses the heading, and every item
     * under it is then credited to the order above — so an invoice with five orders yields four
     * split files, one of them carrying two orders' goods.
     *
     * Any line of text in the item area that no cell accounts for is therefore given a row of its
     * own, sized and placed from the rhythm of the rows around it.
     */
    private static void addRowsTallyDidNotPaint(InvoiceLayout l, List<Band> bands, int page,
                                                float descriptionLeft, float tableLeft, float tableRight) {
        if (bands.isEmpty()) return;
        bands.sort(Comparator.comparingDouble(b -> b.top));
        float firstTop = bands.get(0).top;
        float lastBottom = bands.get(bands.size() - 1).bottom;

        // The item area of this page starts at the rule under the column headings. Bounding the
        // search there keeps the invoice's own heading - "COMMERCIAL INVOICE", the exporter block -
        // from being mistaken for rows of goods.
        float areaTop = -1;
        for (float y : l.ruleYs(tableLeft, tableRight))
            if (y < firstTop - 0.5f) areaTop = Math.max(areaTop, y);
        if (areaTop < 0) return;

        // Lines of text in the goods columns that no painted row accounts for
        TreeMap<Integer, Float> orphans = new TreeMap<>();
        for (InvoiceLayout.Run r : l.runs) {
            if (r.text.isBlank() || r.x < descriptionLeft - 0.5f) continue;
            if (r.y <= areaTop || r.y > lastBottom) continue;
            boolean covered = false;
            for (Band b : bands) if (r.y > b.top && r.y <= b.bottom) { covered = true; break; }
            if (!covered) orphans.putIfAbsent(Math.round(r.y * 2), r.y);
        }
        if (orphans.isEmpty()) return;

        // Each orphan belongs to the gap between two painted rows, and takes its size from it:
        // measured from the page rather than assumed, so the row sits exactly where Tally put it.
        Map<Integer, List<Float>> byGap = new LinkedHashMap<>();
        Map<Integer, float[]> gapBounds = new LinkedHashMap<>();
        for (float y : orphans.values()) {
            float gapTop = areaTop, gapBottom = lastBottom;
            for (Band b : bands) {
                if (b.bottom <= y && b.bottom > gapTop) gapTop = b.bottom;
                if (b.top >= y && b.top < gapBottom) gapBottom = b.top;
            }
            int key = Math.round(gapTop * 10);
            byGap.computeIfAbsent(key, k -> new ArrayList<>()).add(y);
            gapBounds.putIfAbsent(key, new float[]{gapTop, gapBottom});
        }

        for (Map.Entry<Integer, List<Float>> e : byGap.entrySet()) {
            float[] bound = gapBounds.get(e.getKey());
            List<Float> ys = e.getValue();
            float slice = (bound[1] - bound[0]) / ys.size();
            if (slice < 4f) continue;                       // too thin to be a real row
            for (int i = 0; i < ys.size(); i++) {
                Band b = new Band();
                b.srcPage = page;
                b.top = bound[0] + i * slice;
                b.bottom = b.top + slice;
                b.runs = l.runsIn(b.top, b.bottom);
                b.text = l.textIn(b.top, b.bottom);
                if (!b.text.isBlank()) bands.add(b);
            }
        }
    }

    /**
     * The purchase orders printed on a page, read by rebuilding its lines of text from scratch.
     *
     * This deliberately shares nothing with the row detection, so that if a heading is ever missed
     * again the two disagree and the split is refused instead of quietly folding one order's goods
     * into another. Totals cannot catch that on their own: nothing is lost, only misattributed.
     */
    private static Set<String> poNumbersOnPage(InvoiceLayout l) {
        TreeMap<Integer, StringBuilder> lines = new TreeMap<>();
        for (InvoiceLayout.Run r : l.runs) {
            if (r.text.isBlank()) continue;
            StringBuilder sb = lines.computeIfAbsent(Math.round(r.y * 2), k -> new StringBuilder());
            if (sb.length() > 0) sb.append(' ');
            sb.append(r.text.trim());
        }
        Set<String> out = new LinkedHashSet<>();
        for (StringBuilder sb : lines.values()) {
            Matcher m = PO_HEAD.matcher(sb.toString().replaceAll("\s+", " ").trim());
            if (m.matches()) out.add(m.group(1));
        }
        return out;
    }

    /** The height Tally gives an ordinary row, taken as the most common one. */
    private static float rowHeight(List<Band> bands) {
        Map<Integer, Integer> counts = new HashMap<>();
        for (Band b : bands) counts.merge(Math.round(b.height() * 10), 1, Integer::sum);
        return counts.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(e -> e.getKey() / 10f).orElse(9.48f);
    }

    /**
     * Where the item area has to stop. The closing block carries no cell backgrounds of its own,
     * so it is located by its first line — the From/packing/weights row — and the item area ends
     * one row above that.
     */
    private static float seamOf(InvoiceLayout last, float rowHeight) {
        float top = Float.MAX_VALUE;
        for (InvoiceLayout.Run r : last.runs) {
            String t = r.text.trim().toUpperCase();
            if (t.startsWith("FROM,") || t.startsWith("GROSS WEIGHT")) top = Math.min(top, r.y);
        }
        return top == Float.MAX_VALUE ? top : top - rowHeight;
    }

    /**
     * Decides what a row is from which cells it fills, not from how its text reads. An item row is
     * the one carrying a quantity, a rate and an amount in their own columns.
     */
    private static Row classify(Source s, Band b) {
        Row r = new Row();
        r.band = b;
        String t = b.text;
        Matcher m = PO_HEAD.matcher(t);
        if (m.matches()) { r.type = RowType.PO_HEADING; r.poNumber = m.group(1); return r; }

        String qty    = cell(b, s.colQty, s.colRate);
        String rate   = cell(b, s.colRate, s.colAmount);
        String amount = cell(b, s.colAmount, s.tableRight + 4f);
        if (isNumber(qty) && isNumber(rate) && isNumber(amount)) {
            List<InvoiceLayout.Run> desc = runsBetween(b, s.descriptionLeft, s.colQty);
            if (!desc.isEmpty() && desc.get(0).text.trim().matches("\\d{1,4}")) {
                r.type = RowType.ITEM;
                r.itemNo = Integer.parseInt(desc.get(0).text.trim());
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i < desc.size(); i++) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(desc.get(i).text.trim());
                }
                r.description = sb.toString().replaceAll("\\s+", " ").trim();
                r.qty = num(qty);
                r.rate = num(rate);
                r.amount = num(amount);
                return r;
            }
        }
        r.type = t.isEmpty() ? RowType.EMPTY : RowType.CONTINUATION;
        return r;
    }

    /** The runs sitting in one cell of a row, left to right. */
    private static List<InvoiceLayout.Run> runsBetween(Band b, float from, float to) {
        List<InvoiceLayout.Run> out = new ArrayList<>();
        for (InvoiceLayout.Run run : b.runs)
            if (run.x >= from - 0.5f && run.x < to - 0.5f && !run.text.isBlank()) out.add(run);
        out.sort((p, q) -> Float.compare(p.x, q.x));
        return out;
    }

    private static String cell(Band b, float from, float to) {
        StringBuilder sb = new StringBuilder();
        for (InvoiceLayout.Run run : runsBetween(b, from, to)) sb.append(run.text.trim());
        return sb.toString().trim();
    }

    private static boolean isNumber(String s) {
        return !s.isEmpty() && s.matches("[\\d,]+(\\.\\d+)?");
    }

    /** Groups rows into items, keeping each item's continuation rows even across a page break. */
    private static void assembleItems(Source s) {
        String po = null, poDate = null;
        Item cur = null;
        for (Row r : s.rows) {
            switch (r.type) {
                case PO_HEADING -> {
                    po = r.poNumber;
                    Matcher m = PO_HEAD.matcher(r.band.text);
                    poDate = m.matches() ? m.group(2) : null;
                    if (!s.poOrder.contains(po)) { s.poOrder.add(po); s.poDates.put(po, poDate); }
                    cur = null;
                }
                case ITEM -> {
                    cur = new Item();
                    cur.po = po; cur.poDate = poDate; cur.no = r.itemNo;
                    cur.description = r.description;
                    cur.qty = r.qty; cur.rate = r.rate; cur.amount = r.amount;
                    cur.rows.add(r);
                    r.poNumber = po;
                    s.items.add(cur);
                }
                case CONTINUATION -> { if (cur != null) cur.rows.add(r); }
                default -> { }
            }
        }
    }

    /** The "INVOICE NO: … PAGE NO. : …" line below the table. */
    private static void readFooter(Source s) {
        InvoiceLayout l = s.layouts.get(0);
        // Tally kerns this line so tightly that its letters may arrive as a dozen separate runs, so
        // each line below the table is judged on its runs joined together rather than one at a time.
        TreeMap<Integer, StringBuilder> byLine = new TreeMap<>();
        for (InvoiceLayout.Run r : l.runs) {
            if (r.y <= s.tableBottom) continue;
            byLine.computeIfAbsent(Math.round(r.y * 2), k -> new StringBuilder()).append(r.text);
        }
        for (Map.Entry<Integer, StringBuilder> e : byLine.entrySet()) {
            if (e.getValue().toString().toUpperCase().replaceAll("\\s", "").startsWith("INVOICENO")) {
                s.footerY = e.getKey() / 2f;
                break;
            }
        }
        if (s.footerY <= 0) return;
        // Tally splits this line into many little runs, so the edges come from the line as a whole
        float left = Float.MAX_VALUE, right = -1;
        for (InvoiceLayout.Run r : l.runs) {
            if (Math.abs(r.y - s.footerY) > 0.5f) continue;
            left = Math.min(left, r.x);
            right = Math.max(right, r.endX);
            if (s.footerLeft == null) s.footerLeft = r;
            if (s.footerRight == null && r.text.toUpperCase().replaceAll("\\s", "").startsWith("PAG"))
                s.footerRight = r;
        }
        s.footerLeftX = left;
        s.footerRightEnd = right;
    }

    private static void readTotals(Source s, InvoiceLayout last) {
        List<InvoiceLayout.Run> closing = new ArrayList<>();
        for (InvoiceLayout.Run r : last.runs) if (r.y >= s.seam) closing.add(r);
        readAmountInWords(s, closing);
        for (InvoiceLayout.Run label : closing) {
            if (!label.text.trim().equalsIgnoreCase("Total")) continue;
            for (InvoiceLayout.Run r : closing) {
                if (Math.abs(r.y - label.y) > 0.5f || r == label) continue;
                String t = r.text.trim();
                if (!t.matches("[\\d,]+(\\.\\d+)?")) continue;
                if (r.x < label.x) { s.totalQtyRun = r; s.grandQty = num(t); }
                else { s.totalAmountRun = r; s.grandTotal = num(t); }
            }
            break;
        }
        s.invoiceNumber = footerInvoiceNumber(s);
        if (s.invoiceNumber == null) throw new IllegalStateException("Could not read the invoice number");
    }

    /**
     * Finds the amount in words, which sits under the "TOTAL AMOUNT CHARGABLE (IN WORDS)" label and
     * carries on to a second line when the figure is long. Both the currency word and the fraction
     * word are read from it, so a EUR or GBP invoice keeps its own wording.
     */
    private static void readAmountInWords(Source s, List<InvoiceLayout.Run> closing) {
        InvoiceLayout.Run label = null;
        for (InvoiceLayout.Run r : closing)
            if (r.text.toUpperCase().contains("IN WORDS")) { label = r; break; }
        if (label == null) return;

        StringBuilder sentence = new StringBuilder();
        for (InvoiceLayout.Run r : closing) {
            if (r.y <= label.y + 0.5f) continue;
            if (Math.abs(r.x - label.x) > 2.0f) continue;        // the same column as the label
            if (r.text.isBlank()) continue;
            s.wordsRuns.add(r);
            sentence.append(r.text);
            if (r.text.trim().toUpperCase().endsWith("ONLY.")) break;
            if (s.wordsRuns.size() >= 4) break;                   // never runs longer than this
        }
        if (s.wordsRuns.isEmpty()) return;

        Matcher m = WORDS.matcher(sentence.toString().replaceAll("\\s+", " ").trim());
        if (m.matches()) {
            s.currency = m.group(1);
            s.wordsPrefix = m.group(1) + " ";
            s.wordsSuffix = m.group(3);
        }

        // How far the line may run: the left edge of whatever sits to its right, else the table edge
        float startX = s.wordsRuns.get(0).x;
        float wrapRight = s.tableRight - 2f;
        for (InvoiceLayout.Run r : closing)
            if (r.x > startX + 40f && r.y > label.y - 12f && r.y < lastOf(s.wordsRuns).y + 12f)
                wrapRight = Math.min(wrapRight, r.x - 2f);
        s.wordsWrapRight = wrapRight;
        s.wordsPitch = s.wordsRuns.size() > 1
                ? s.wordsRuns.get(1).y - s.wordsRuns.get(0).y
                : 9.48f;
    }

    private static InvoiceLayout.Run lastOf(List<InvoiceLayout.Run> rs) { return rs.get(rs.size() - 1); }

    /**
     * The footer states the invoice number plainly — "INVOICE NO: 26182  PAGE NO. : 3" — but Tally
     * kerns it so tightly that its letters can arrive as a dozen separate runs. Reading it from the
     * line with every space taken out sidesteps however it happens to be broken up, and the page
     * label marks where the number ends.
     */
    private static final Pattern FOOTER_INV = Pattern.compile(
            "INVOICENO\\.?:?([A-Z0-9][A-Z0-9/\\-]*?)(?:PAGE|$)");

    private static String footerInvoiceNumber(Source s) {
        if (s.footerY <= 0) return null;
        StringBuilder flat = new StringBuilder();
        for (InvoiceLayout.Run r : s.layouts.get(0).runs)
            if (Math.abs(r.y - s.footerY) < 0.6f) flat.append(r.text);
        Matcher m = FOOTER_INV.matcher(flat.toString().replaceAll("\\s", "").toUpperCase());
        return (m.find() && !m.group(1).isBlank()) ? m.group(1) : null;
    }

    static double num(String s) {
        try { return Double.parseDouble(s.replace(",", "").trim()); } catch (Exception e) { return 0; }
    }

    // ── grouping and reconciliation ──────────────────────────────────────

    static class Group {
        String suffix, po, poDate;
        List<Item> items = new ArrayList<>();
        double total, qty;
    }

    static List<Group> groups(Source s) {
        List<Group> out = new ArrayList<>();
        for (int i = 0; i < s.poOrder.size(); i++) {
            Group g = new Group();
            g.suffix = suffix(i);
            g.po = s.poOrder.get(i);
            g.poDate = s.poDates.get(g.po);
            for (Item it : s.items)
                if (it.po.equals(g.po)) { g.items.add(it); g.total += it.amount; g.qty += it.qty; }
            g.total = Math.round(g.total * 100.0) / 100.0;
            out.add(g);
        }
        return out;
    }

    /** A, B … Z, then AA, AB … so the scheme never runs out. */
    static String suffix(int i) {
        StringBuilder sb = new StringBuilder();
        int n = i;
        while (true) {
            sb.insert(0, (char) ('A' + n % 26));
            n = n / 26 - 1;
            if (n < 0) break;
        }
        return sb.toString();
    }

    static List<String> validate(Source s, List<Group> gs) {
        List<String> problems = new ArrayList<>();
        if (s.items.isEmpty()) problems.add("No invoice line items could be read from the PDF");
        for (Item it : s.items)
            if (it.po == null)
                problems.add("Item " + it.no + " (" + it.description + ") has no purchase order above it");

        Set<Integer> seen = new HashSet<>();
        for (Item it : s.items) if (!seen.add(it.no)) problems.add("Item number " + it.no + " appears twice");
        for (int i = 1; i <= s.items.size(); i++)
            if (!seen.contains(i)) problems.add("Item number " + i + " is missing — an item was not read");

        // One split per purchase order on the page - the rule the whole feature rests on
        for (String po : s.poNumbersInText)
            if (!s.poOrder.contains(po))
                problems.add("Purchase order " + po + " is printed on the invoice but no split was"
                        + " made for it - its goods would be billed under another order");
        if (gs.size() != s.poNumbersInText.size() && !s.poNumbersInText.isEmpty())
            problems.add("The invoice shows " + s.poNumbersInText.size() + " purchase order(s) but "
                    + gs.size() + " split(s) would be made");

        int grouped = gs.stream().mapToInt(g -> g.items.size()).sum();
        if (grouped != s.items.size())
            problems.add("Grouping covers " + grouped + " items but " + s.items.size() + " were read");

        double sum = Math.round(gs.stream().mapToDouble(g -> g.total).sum() * 100.0) / 100.0;
        if (Math.abs(sum - s.grandTotal) > 0.005)
            problems.add(String.format("Split totals come to %,.2f but the invoice total is %,.2f"
                    + " (difference %,.2f)", sum, s.grandTotal, sum - s.grandTotal));
        double q = gs.stream().mapToDouble(g -> g.qty).sum();
        if (s.grandQty > 0 && Math.abs(q - s.grandQty) > 0.001)
            problems.add(String.format("Split quantities come to %s but the invoice shows %s",
                    qty(q), qty(s.grandQty)));
        return problems;
    }

    static String qty(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }
    static String money(double d) { return String.format("%.2f", d); }

    // ── rendering ────────────────────────────────────────────────────────

    /** Builds the split invoice for one PO group. */
    static byte[] render(Source s, Group g) throws IOException {
        try (PDDocument out = new PDDocument()) {
            InvoiceSplitFonts resolver = new InvoiceSplitFonts(out);
            String invNo = s.invoiceNumber + "-" + g.suffix;

            // What to lay out, in blocks that must not be broken across a page: this PO's heading,
            // then each item with its drawing and PO.SR lines.
            List<List<Row>> blocks = new ArrayList<>();
            Row heading = headingRow(s, g.po);
            if (heading != null) blocks.add(List.of(heading));
            Map<Row, Integer> newNumbers = new HashMap<>();
            int n = 1;
            for (Item it : g.items) { newNumbers.put(it.rows.get(0), n++); blocks.add(it.rows); }

            List<List<Row>> pages = paginate(s, blocks);
            PDRectangle size = s.doc.getPage(0).getMediaBox();
            float H = size.getHeight();
            InvoiceLayout headLayout = s.layouts.get(0);
            InvoiceLayout lastLayout = s.layouts.get(s.pageCount - 1);

            for (int pi = 0; pi < pages.size(); pi++) {
                boolean isLast = pi == pages.size() - 1;
                PDPage page = new PDPage(size);
                out.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(out, page,
                        PDPageContentStream.AppendMode.OVERWRITE, true, true)) {

                    // 1. the frame. A middle page is ruled like the source's first page; the final
                    //    page is ruled like its last, which is where the totals block is ruled in.
                    InvoiceLayout frame = isLast ? lastLayout : headLayout;
                    drawFrame(cs, H, frame);

                    // 2. the header, with this split's own invoice number
                    for (InvoiceLayout.Run r : headLayout.runsIn(-1, s.headerBottom))
                        drawRun(cs, H, resolver, r.text.trim().equals(s.invoiceNumber) ? r.withText(invNo) : r);

                    // 3. the marks block and goods description, fixed at the top of the first page
                    if (pi == 0)
                        for (InvoiceLayout.Run r : s.staticFirstPage) drawRun(cs, H, resolver, r);

                    // 4. the rows, re-stacked and renumbered from one. They begin below the marks
                    //    block on the first page and at the top of the table on any page after it.
                    float cursor = (pi == 0) ? s.itemFlowTop : s.firstRowTop;
                    for (Row r : pages.get(pi)) {
                        float dy = cursor - r.band.top;
                        Integer nn = newNumbers.get(r);
                        for (InvoiceLayout.Run run : r.band.runs) {
                            if (run.x < s.descriptionLeft - 0.5f) continue;   // marks block, drawn above
                            InvoiceLayout.Run moved = run.movedTo(run.y + dy);
                            if (nn != null && isItemNumber(run, r)) moved = moved.withText(String.valueOf(nn));
                            drawRun(cs, H, resolver, moved);
                        }
                        cursor += r.band.height() + r.band.gapAfter;
                    }

                    // 5. the closing block, carrying this PO's own totals
                    if (isLast) {
                        for (InvoiceLayout.Run r : lastLayout.runsIn(s.seam - 0.3f, H)) {
                            if (s.footerY > 0 && Math.abs(r.y - s.footerY) < 0.5f) continue;  // drawn below
                            if (s.wordsRuns.contains(r)) continue;                 // rewritten below
                            drawRun(cs, H, resolver, closingText(s, g, r));
                        }
                        drawAmountInWords(cs, H, s, g, resolver);
                    }

                    // 6. the footer, naming the split and this page's own number
                    drawFooter(cs, H, s, resolver, invNo, pi + 1);
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.save(bos);
            return bos.toByteArray();
        }
    }

    /** Every rule and shaded box of the page, copied from the source page it is modelled on. */
    private static void drawFrame(PDPageContentStream cs, float H, InvoiceLayout src) throws IOException {
        for (InvoiceLayout.Fill f : src.fills) {
            if (f.rgb[0] > 0.98f && f.rgb[1] > 0.98f && f.rgb[2] > 0.98f) continue;   // white on white
            cs.setNonStrokingColor(f.rgb[0], f.rgb[1], f.rgb[2]);
            cs.addRect(f.x, H - (f.y + f.h), f.w, f.h);
            cs.fill();
        }
        for (InvoiceLayout.Line l : src.lines) {
            cs.setStrokingColor(l.rgb[0], l.rgb[1], l.rgb[2]);
            cs.setLineWidth(l.width);
            cs.moveTo(l.x1, H - l.y1);
            cs.lineTo(l.x2, H - l.y2);
            cs.stroke();
        }
    }

    /** The line number sits in its own cell at the left of the description column. */
    private static boolean isItemNumber(InvoiceLayout.Run run, Row r) {
        return r.type == RowType.ITEM && run.text.trim().equals(String.valueOf(r.itemNo))
                && run.x < r.band.runs.stream().filter(x -> !x.text.isBlank())
                        .mapToDouble(x -> x.x).min().orElse(0) + 1.0;
    }

    private static Row headingRow(Source s, String po) {
        for (Row r : s.rows) if (r.type == RowType.PO_HEADING && po.equals(r.poNumber)) return r;
        return null;
    }

    /**
     * Fills pages with blocks, never breaking one across a page — an item keeps its drawing and
     * PO.SR lines with it. A page is the final one only when everything still to place fits above
     * the closing block, which has to be left room for.
     */
    private static List<List<Row>> paginate(Source s, List<List<Row>> blocks) {
        List<List<Row>> pages = new ArrayList<>();
        int i = 0;
        while (true) {
            List<Row> cur = new ArrayList<>();
            List<List<Row>> placed = new ArrayList<>();
            // The first page carries the marks block, so its rows start below it
            float start = pages.isEmpty() ? s.itemFlowTop : s.firstRowTop;
            float cursor = start;
            float remaining = 0;
            for (int k = i; k < blocks.size(); k++) remaining += extent(blocks.get(k));
            boolean isLast = cursor + remaining <= s.seam;
            float limit = isLast ? s.seam : s.tableBottom;

            while (i < blocks.size() && cursor + height(blocks.get(i)) <= limit) {
                placed.add(blocks.get(i));
                cur.addAll(blocks.get(i));
                cursor += extent(blocks.get(i));
                i++;
            }
            // Never finish on a page holding nothing but the closing block: hand blocks back until
            // what is left over fits above it on a page of its own.
            if (!isLast && i >= blocks.size()) {
                float carried = 0;
                while (!placed.isEmpty() && (carried == 0 || s.firstRowTop + carried > s.seam)) {
                    List<Row> moved = placed.remove(placed.size() - 1);
                    carried += extent(moved);
                    cur.subList(cur.size() - moved.size(), cur.size()).clear();
                    i--;
                }
            }
            if (cur.isEmpty() && i < blocks.size())
                throw new IllegalStateException("An invoice line is too tall to fit on a page");
            pages.add(cur);
            if (isLast) break;
        }
        return pages;
    }

    /** How far down the page a block reaches, including the gap that follows it. */
    private static float extent(List<Row> block) {
        float h = 0;
        for (Row r : block) h += r.band.height() + r.band.gapAfter;
        return h;
    }

    /** How far down the page a block reaches, ignoring the trailing gap. */
    private static float height(List<Row> block) {
        return Math.max(0, extent(block) - block.get(block.size() - 1).band.gapAfter);
    }

    /**
     * Writes one run in the full version of the typeface the invoice was printed in.
     *
     * Where the run came from the source, every glyph is put back at the exact offset Tally gave
     * it, so the line keeps its original width instead of drifting with the font's own advances.
     * A replaced value has no such offsets and is placed by its alignment.
     */
    private static void drawRun(PDPageContentStream cs, float H, InvoiceSplitFonts resolver,
                                InvoiceLayout.Run r) throws IOException {
        if (r.text == null || r.text.isBlank()) return;
        PDFont font = resolver.fullVersionOf(r.font);
        cs.setNonStrokingColor(r.rgb[0], r.rgb[1], r.rgb[2]);

        if (r.pieces != null && r.pieces.length > 0) {
            List<Object> tj = new ArrayList<>();
            float pen = r.pieceX[0];
            for (int i = 0; i < r.pieces.length; i++) {
                if (i > 0) tj.add((pen - r.pieceX[i]) * 1000f / r.size);
                tj.add(r.pieces[i]);
                pen = r.pieceX[i] + width(font, r.pieces[i], r.size);
            }
            cs.beginText();
            cs.setFont(font, r.size);
            cs.newLineAtOffset(r.pieceX[0], H - r.y);
            cs.showTextWithPositioning(tj.toArray());
            cs.endText();
            return;
        }

        float w = width(font, r.text, r.size);
        float x = switch (r.align) {
            case InvoiceLayout.RIGHT  -> r.endX - w;
            case InvoiceLayout.CENTRE -> (r.x + r.endX) / 2f - w / 2f;
            default                   -> r.x;
        };
        cs.beginText();
        cs.setFont(font, r.size);
        cs.newLineAtOffset(x, H - r.y);
        cs.showText(r.text);
        cs.endText();
    }

    private static float width(PDFont font, String text, float size) {
        try { return font.getStringWidth(text) / 1000f * size; } catch (Exception e) { return 0f; }
    }

    /**
     * Substitutes this PO's own totals and amount in words into the closing block.
     *
     * The two totals are not laid out the same way: the quantity is centred in its cell and the
     * amount sits against the right edge of its own, which is how Tally prints them whatever their
     * length.
     */
    private static InvoiceLayout.Run closingText(Source s, Group g, InvoiceLayout.Run r) {
        if (s.totalAmountRun != null && same(r, s.totalAmountRun))
            return r.withText(money(g.total)).alignedAs(InvoiceLayout.RIGHT);
        if (s.totalQtyRun != null && same(r, s.totalQtyRun))
            return r.withText(qty(g.qty)).alignedAs(InvoiceLayout.CENTRE);
        return r;
    }

    /**
     * Writes this PO's amount in words where the invoice's own was, wrapped at the same place.
     * A split can need more lines than the invoice used or fewer, so the sentence is laid out
     * afresh rather than poured back into whatever lines Tally happened to produce.
     */
    private static void drawAmountInWords(PDPageContentStream cs, float H, Source s, Group g,
                                          InvoiceSplitFonts resolver) throws IOException {
        if (s.wordsRuns.isEmpty()) return;
        InvoiceLayout.Run first = s.wordsRuns.get(0);
        String sentence = AmountInWords.sentence(g.total, s.wordsPrefix, s.wordsSuffix);
        PDFont font = resolver.fullVersionOf(first.font);
        float maxWidth = s.wordsWrapRight - first.x;

        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : sentence.split(" ")) {
            if (word.isEmpty()) continue;
            String candidate = line.length() == 0 ? word : line + " " + word;
            if (line.length() > 0 && width(font, candidate, first.size) > maxWidth) {
                lines.add(line.toString());
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(candidate);
            }
        }
        if (line.length() > 0) lines.add(line.toString());

        for (int i = 0; i < lines.size(); i++)
            drawRun(cs, H, resolver,
                    first.withText(lines.get(i)).movedTo(first.y + i * s.wordsPitch));
    }

    private static boolean same(InvoiceLayout.Run a, InvoiceLayout.Run b) {
        return Math.abs(a.y - b.y) < 0.3f && Math.abs(a.x - b.x) < 0.3f && a.text.equals(b.text);
    }

    /** The footer carries the split's invoice number and this page's own number. */
    private static void drawFooter(PDPageContentStream cs, float H, Source s, InvoiceSplitFonts resolver,
                                   String invNo, int pageNo) throws IOException {
        if (s.footerLeft == null) return;
        InvoiceLayout.Run left = new InvoiceLayout.Run(s.footerLeft.font, s.footerLeft.size,
                s.footerLeftX, s.footerY, s.footerRightEnd, "INVOICE NO: " + invNo,
                s.footerLeft.rgb, null, null, InvoiceLayout.LEFT);
        drawRun(cs, H, resolver, left);
        // The page label keeps its own place, or failing that the right edge of the line
        InvoiceLayout.Run anchor = s.footerRight != null ? s.footerRight : s.footerLeft;
        InvoiceLayout.Run right = new InvoiceLayout.Run(anchor.font, anchor.size,
                anchor.x, s.footerY, s.footerRightEnd, "PAGE NO. : " + pageNo,
                anchor.rgb, null, null, InvoiceLayout.RIGHT);
        drawRun(cs, H, resolver, right);
    }

}
